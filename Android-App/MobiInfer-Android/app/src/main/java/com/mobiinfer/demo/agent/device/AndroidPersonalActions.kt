package com.mobiinfer.demo.agent.device

import android.content.ContentValues
import android.content.Context
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.CalendarContract
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.telephony.SmsManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import androidx.core.os.CancellationSignal
import androidx.core.location.LocationManagerCompat
import com.mobiinfer.demo.agent.AgentCaptureActivity
import com.mobiinfer.demo.agent.CapturedPhoto
import com.mobiinfer.demo.agent.ContentBlock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.coroutines.resume

/**
 * [PersonalActions] on a real phone. Everything here runs only after the
 * guard said yes, and Android's own refusal of a permission is reported to
 * the model, never worked around.
 */
class AndroidPersonalActions(private val context: Context) : PersonalActions {

    private val app get() = context.applicationContext

    override suspend fun location(): String {
        val manager = app.getSystemService(LocationManager::class.java)
            ?: throw IllegalStateException("This phone has no location service.")
        if (!LocationManagerCompat.isLocationEnabled(manager)) return "Location is switched off on this phone, so its position is unknown."
        val recent = try {
            manager.getProviders(true).mapNotNull { manager.getLastKnownLocation(it) }.maxByOrNull { it.time }
        } catch (_: SecurityException) {
            null
        }
        // A fix from the last couple of minutes will do; otherwise one is asked for and waited on briefly.
        val fix = recent?.takeIf { SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos < TWO_MINUTES_NS }
            ?: fix(manager)
        if (fix == null) {
            val last = recent?.let { " The last position known was at ${time(it.time)}: ${describe(it)}." }
            return "No position could be found just now.$last"
        }
        val address = address(fix.latitude, fix.longitude)
        return if (address == null) describe(fix) else describe(fix) + "\nNear: " + address
    }

    private suspend fun fix(manager: LocationManager): Location? = withTimeoutOrNull(FIX_TIMEOUT_MS) {
        val provider = manager.getProviders(true).firstOrNull { it != LocationManager.PASSIVE_PROVIDER }
            ?: return@withTimeoutOrNull null
        suspendCancellableCoroutine<Location?> { continuation ->
            val signal = CancellationSignal()
            continuation.invokeOnCancellation { signal.cancel() }
            try {
                LocationManagerCompat.getCurrentLocation(manager, provider, signal, ContextCompat.getMainExecutor(app)) { location ->
                    if (continuation.isActive) continuation.resume(location)
                }
            } catch (_: SecurityException) {
                if (continuation.isActive) continuation.resume(null)
            }
        }
    }

    private fun describe(fix: Location): String =
        String.format(Locale.US, "%.5f, %.5f (±%d m)", fix.latitude, fix.longitude, fix.accuracy.toInt())

    /** Best effort: it needs a network, and is in no way needed for the answer. */
    private suspend fun address(latitude: Double, longitude: Double): String? {
        if (!Geocoder.isPresent()) return null
        val geocoder = Geocoder(app, Locale.getDefault())
        return try {
            withTimeoutOrNull(GEOCODE_TIMEOUT_MS) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    suspendCancellableCoroutine<String?> { continuation ->
                        geocoder.getFromLocation(
                            latitude, longitude, 1,
                            object : Geocoder.GeocodeListener {
                                override fun onGeocode(addresses: MutableList<Address>) {
                                    if (continuation.isActive) continuation.resume(line(addresses.firstOrNull()))
                                }

                                override fun onError(errorMessage: String?) {
                                    if (continuation.isActive) continuation.resume(null)
                                }
                            },
                        )
                    }
                } else {
                    @Suppress("DEPRECATION")
                    withContext(Dispatchers.IO) { line(runCatching { geocoder.getFromLocation(latitude, longitude, 1) }.getOrNull()?.firstOrNull()) }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    private fun line(address: Address?): String? {
        address ?: return null
        val parts = listOfNotNull(
            address.thoroughfare?.takeIf { it.isNotBlank() },
            address.locality?.takeIf { it.isNotBlank() } ?: address.subAdminArea?.takeIf { it.isNotBlank() },
            address.adminArea?.takeIf { it.isNotBlank() },
            address.countryName?.takeIf { it.isNotBlank() },
        ).distinct()
        return parts.joinToString(", ").takeIf { it.isNotEmpty() }
    }

    override suspend fun findContact(query: String): String = withContext(Dispatchers.IO) {
        val wanted = query.trim()
        if (wanted.isEmpty()) throw IllegalArgumentException("Give part of a name or of a number")
        val like = "%" + wanted.replace("%", "").replace("_", "") + "%"
        val cursor = try {
            app.contentResolver.query(
                Phone.CONTENT_URI,
                arrayOf(Phone.DISPLAY_NAME, Phone.NUMBER),
                Phone.DISPLAY_NAME + " LIKE ? OR " + Phone.NUMBER + " LIKE ?",
                arrayOf(like, like),
                Phone.DISPLAY_NAME + " ASC",
            )
        } catch (e: SecurityException) {
            throw IllegalStateException("Android has not allowed this app to read contacts")
        } ?: throw IllegalStateException("Contacts could not be read")
        val found = LinkedHashMap<String, MutableList<String>>()
        cursor.use {
            while (it.moveToNext()) {
                val name = it.getString(0)?.trim().orEmpty().ifEmpty { "(no name)" }
                val number = it.getString(1)?.trim().orEmpty()
                if (number.isEmpty()) continue
                val numbers = found.getOrPut(name) { mutableListOf() }
                if (number !in numbers) numbers += number
                // A few contacts, with all of their numbers.
                if (found.size > MAX_CONTACTS) {
                    found.remove(name)
                    break
                }
            }
        }
        if (found.isEmpty()) "No contact matches \"$wanted\"." else found.entries.joinToString("\n") { (name, numbers) -> "- $name: ${numbers.joinToString(", ")}" }
    }

    override suspend fun calendarEvents(from: Long, to: Long): String = withContext(Dispatchers.IO) {
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon()
            .appendPath(from.toString()).appendPath(to.toString()).build()
        val projection = arrayOf(
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.ALL_DAY,
            CalendarContract.Instances.EVENT_LOCATION,
        )
        val cursor = try {
            app.contentResolver.query(uri, projection, null, null, CalendarContract.Instances.BEGIN + " ASC")
        } catch (e: SecurityException) {
            throw IllegalStateException("Android has not allowed this app to read the calendar")
        } ?: throw IllegalStateException("The calendar could not be read")
        val lines = ArrayList<String>()
        cursor.use {
            while (it.moveToNext() && lines.size < MAX_EVENTS) {
                val start = it.getLong(0)
                val end = it.getLong(1)
                val allDay = it.getInt(3) == 1
                val timing = if (allDay) "all of " + date(start) else time(start) + " – " + time(end)
                val where = it.getString(4)?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""
                lines += "- $timing: ${it.getString(2)?.trim().orEmpty()}$where"
            }
        }
        if (lines.isEmpty()) "No events in that time." else lines.joinToString("\n")
    }

    override suspend fun addCalendarEvent(event: CalendarEvent): String = withContext(Dispatchers.IO) {
        val resolver = app.contentResolver
        val calendars = try {
            resolver.query(
                CalendarContract.Calendars.CONTENT_URI,
                arrayOf(
                    CalendarContract.Calendars._ID,
                    CalendarContract.Calendars.ACCOUNT_TYPE,
                ),
                CalendarContract.Calendars.VISIBLE + " = 1 AND " + CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL +
                    " >= " + CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR,
                null,
                null,
            )
        } catch (e: SecurityException) {
            throw IllegalStateException("Android has not allowed this app to change the calendar")
        }
        val writable = ArrayList<Pair<Long, String>>()
        calendars?.use {
            while (it.moveToNext()) writable += it.getLong(0) to it.getString(1).orEmpty()
        }
        // The phone's own calendar first: an account's may refuse other apps, or sync the event away.
        val calendar = writable.firstOrNull { it.second == CalendarContract.ACCOUNT_TYPE_LOCAL } ?: writable.firstOrNull()
            ?: throw IllegalStateException("This phone has no calendar that other apps can write to; add an account or a local calendar first")
        val values = ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, calendar.first)
            put(CalendarContract.Events.TITLE, event.title)
            put(CalendarContract.Events.DTSTART, event.start)
            put(CalendarContract.Events.DTEND, event.end ?: (event.start + DAY_MILLIS))
            put(CalendarContract.Events.ALL_DAY, if (event.allDay) 1 else 0)
            put(CalendarContract.Events.EVENT_TIMEZONE, TimeZone.getDefault().id)
            event.description?.let { put(CalendarContract.Events.DESCRIPTION, it) }
            event.location?.let { put(CalendarContract.Events.EVENT_LOCATION, it) }
        }
        val inserted = try {
            resolver.insert(CalendarContract.Events.CONTENT_URI, values)
        } catch (e: SecurityException) {
            throw IllegalStateException("Android has not allowed this app to change the calendar")
        } catch (e: Exception) {
            null
        } ?: throw IllegalStateException("The calendar did not take the event")
        val timing = if (event.allDay) "all of " + date(event.start) else time(event.start) + " – " + time(event.end ?: event.start)
        "Added \"" + event.title + "\" for " + timing + (event.location?.let { ", at $it" } ?: "") + "."
    }

    override suspend fun sendSms(to: String, text: String): String {
        val squashed = to.filter { it.isDigit() || it == '+' }
        val number = if (to.all { it.isDigit() || it == '+' || it.isWhitespace() || it in "-()" } && squashed.count { it.isDigit() } >= 3) {
            squashed
        } else {
            // A name, then: a contact with exactly one number will do.
            findContact(to).lines().filter { it.startsWith("- ") }.singleOrNull()
                ?.substringAfter(": ")?.takeIf { ',' !in it && it.isNotEmpty() }
                ?: throw IllegalArgumentException("Give a phone number, or the name of a contact with exactly one number")
        }
        val manager = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            app.getSystemService(SmsManager::class.java)
        } else {
            @Suppress("DEPRECATION")
            SmsManager.getDefault()
        }
        if (manager == null || app.getSystemService(TelephonyManager::class.java)?.isSmsCapable != true) {
            throw IllegalStateException("This phone cannot send text messages")
        }
        val parts = manager.divideMessage(text)
        try {
            manager.sendMultipartTextMessage(number, null, parts, null, null)
        } catch (e: SecurityException) {
            throw IllegalStateException("Android has not allowed this app to send text messages")
        }
        val count = if (parts.size == 1) "a text message" else "${parts.size} text messages"
        return "Sent $count to $number."
    }

    override suspend fun takePhoto(front: Boolean): Photo? {
        val outcome = AgentCaptureActivity.photo(app, front)
        val photo = outcome.value as? CapturedPhoto
        return when {
            photo != null -> Photo(ContentBlock.Image(photo.base64, "image/jpeg"), photo.file.absolutePath)
            // Android keeps an app in the background from opening a screen; the bubble's panel counts as being in front.
            !outcome.opened -> throw IllegalStateException("The camera could not be opened: MobiInfer has to be in front on the phone, or its assistant bubble's panel open")
            else -> null
        }
    }

    @Suppress("DEPRECATION")
    override suspend fun speak(text: String) {
        var made: TextToSpeech? = null
        val engine = withTimeoutOrNull(INIT_TIMEOUT_MS) {
            suspendCancellableCoroutine<TextToSpeech?> { continuation ->
                made = TextToSpeech(app) { status ->
                    if (continuation.isActive) continuation.resume(if (status == TextToSpeech.SUCCESS) made else null)
                }
            }
        } ?: throw IllegalStateException("This phone has no speech output")
        try {
            val language = engine.setLanguage(Locale.getDefault())
            if (language == TextToSpeech.LANG_MISSING_DATA || language == TextToSpeech.LANG_NOT_SUPPORTED) {
                throw IllegalStateException("No voice is installed on this phone for " + Locale.getDefault().getDisplayLanguage())
            }
            // Returns when it has all been said; a long text is cut off rather than holding the run for good.
            withTimeoutOrNull(SPEAK_TIMEOUT_MS) {
                suspendCancellableCoroutine<Unit?> { continuation ->
                    engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) = Unit

                        override fun onDone(utteranceId: String?) {
                            if (continuation.isActive) continuation.resume(null)
                        }

                        override fun onError(utteranceId: String?) {
                            if (continuation.isActive) continuation.resume(null)
                        }
                    })
                    if (engine.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), "agent-" + System.nanoTime()) != TextToSpeech.SUCCESS && continuation.isActive) {
                        continuation.resume(null)
                    }
                }
            }
        } finally {
            engine.shutdown()
        }
    }

    override suspend fun listen(seconds: Int): String? {
        val outcome = AgentCaptureActivity.speech(app, seconds)
        val heard = outcome.value as? String
        if (!outcome.opened && heard == null) {
            throw IllegalStateException("The microphone could not be opened: MobiInfer has to be in front on the phone, or its assistant bubble's panel open")
        }
        return heard
    }

    private fun time(millis: Long): String = SimpleDateFormat("EEE d MMM HH:mm", Locale.getDefault()).format(Date(millis))

    private fun date(millis: Long): String = SimpleDateFormat("EEE d MMM yyyy", Locale.getDefault()).format(Date(millis))

    private companion object {
        const val TWO_MINUTES_NS = 2L * 60 * 1_000_000_000L
        const val FIX_TIMEOUT_MS = 12_000L
        const val GEOCODE_TIMEOUT_MS = 6_000L
        const val MAX_CONTACTS = 5
        const val MAX_EVENTS = 25
        const val DAY_MILLIS = 24L * 60 * 60 * 1000L
        const val INIT_TIMEOUT_MS = 8_000L
        const val SPEAK_TIMEOUT_MS = 90_000L
    }
}
