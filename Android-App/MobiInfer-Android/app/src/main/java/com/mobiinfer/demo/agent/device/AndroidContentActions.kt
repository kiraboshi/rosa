package com.mobiinfer.demo.agent.device

import android.content.Context
import android.net.Uri
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * What the phone kept, read from Android: the message store, the call log
 * and the app's own notes of notifications. Only what the tools asked for is
 * read, and only after the guard has seen Android's grant for it; a number is
 * named by the contact it belongs to when the contacts may be read.
 */
class AndroidContentActions(private val context: Context) : ContentActions {
    private val app get() = context.applicationContext

    /** The names found so far, by number; a thread with one person is many messages. */
    private val names = java.util.concurrent.ConcurrentHashMap<String, String>()

    override suspend fun sms(limit: Int, with: String?): List<Message> = withContext(Dispatchers.IO) {
        val wanted = with?.trim().orEmpty()
        // The store knows numbers, not names: a query with a digit in it narrows there, and one without is matched on the contact's name.
        val byNumber = wanted.any { it.isDigit() }
        // What came in and what was sent: drafts and what failed to go are not a correspondence.
        val where = "${Telephony.Sms.TYPE} IN (${Telephony.Sms.MESSAGE_TYPE_INBOX}, ${Telephony.Sms.MESSAGE_TYPE_SENT})" +
            (if (byNumber) " AND ${Telephony.Sms.ADDRESS} LIKE ?" else "")
        val arguments = if (byNumber) arrayOf("%" + wanted.replace("%", "").replace("_", "") + "%") else null
        read(
            Telephony.Sms.CONTENT_URI.buildUpon().appendQueryParameter("limit", (if (byNumber) limit else limit * 8).coerceAtMost(400).toString()).build(),
            arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.DATE, Telephony.Sms.BODY, Telephony.Sms.TYPE),
            where, arguments, "${Telephony.Sms.DATE} DESC",
        ) { row ->
            val number = row.string(Telephony.Sms.ADDRESS).orEmpty()
            val who = name(number) ?: number.ifEmpty { "unknown number" }
            if (!byNumber && wanted.isNotEmpty() && !who.contains(wanted, ignoreCase = true)) null
            else Message(row.long(Telephony.Sms.DATE), who, row.string(Telephony.Sms.BODY).orEmpty(), row.int(Telephony.Sms.TYPE) == Telephony.Sms.MESSAGE_TYPE_SENT)
        }.filterNotNull().take(limit)
    }

    override suspend fun calls(limit: Int): List<Call> = withContext(Dispatchers.IO) {
        read(
            CallLog.Calls.CONTENT_URI.buildUpon().appendQueryParameter("limit", limit.coerceAtMost(400).toString()).build(),
            arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.DATE, CallLog.Calls.DURATION, CallLog.Calls.TYPE, CallLog.Calls.CACHED_NAME),
            null, null, "${CallLog.Calls.DATE} DESC",
        ) { row ->
            val number = row.string(CallLog.Calls.NUMBER).orEmpty()
            val who = row.string(CallLog.Calls.CACHED_NAME)?.takeIf { it.isNotBlank() } ?: name(number) ?: number.ifEmpty { "unknown number" }
            Call(row.long(CallLog.Calls.DATE), who, KINDS[row.int(CallLog.Calls.TYPE)] ?: "missed", row.int(CallLog.Calls.DURATION))
        }.take(limit)
    }

    override suspend fun listenerOn(): Boolean = NotificationInbox.enabled(app)

    override suspend fun notifications(limit: Int, of: String?): List<Posted> = withContext(Dispatchers.IO) {
        NotificationInbox.log(app).recent(limit, of).map { Posted(it.at, it.app, it.title, it.text, label(it.app)) }
    }

    /** What the user knows an app by, such as "WhatsApp"; its package name when that cannot be read. */
    private fun label(pkg: String): String? = runCatching {
        app.packageManager.getApplicationLabel(app.packageManager.getApplicationInfo(pkg, 0)).toString()
    }.getOrNull()

    /** The contact's name for a number, or null; found once a call, since a thread with one person is many messages. */
    private fun name(number: String): String? {
        if (number.isBlank()) return null
        // The contacts are a permission of their own: without it the number stays a number.
        val found = names[number] ?: runCatching {
            app.contentResolver.query(
                Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, number),
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME), null, null, null,
            )?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull().orEmpty().also { names[number] = it }
        return found.ifEmpty { null }
    }

    /** Reads rows until there are no more; a failure is the tool's to report, not an empty answer. */
    private fun <T> read(uri: Uri, columns: Array<String>, where: String?, arguments: Array<String>?, order: String, row: (CursorRow) -> T): List<T> =
        app.contentResolver.query(uri, columns, where, arguments, order)?.use { cursor ->
            val rows = ArrayList<T>()
            while (cursor.moveToNext()) rows += row(CursorRow(cursor))
            rows
        }.orEmpty()

    private class CursorRow(private val cursor: android.database.Cursor) {
        fun string(column: String): String? = cursor.getColumnIndex(column).takeIf { it >= 0 }?.let { cursor.getString(it) }
        fun long(column: String): Long = cursor.getColumnIndex(column).takeIf { it >= 0 }?.let { cursor.getLong(it) } ?: 0L
        fun int(column: String): Int = cursor.getColumnIndex(column).takeIf { it >= 0 }?.let { cursor.getInt(it) } ?: 0
    }

    private companion object {
        val KINDS = mapOf(
            CallLog.Calls.INCOMING_TYPE to "incoming",
            CallLog.Calls.OUTGOING_TYPE to "outgoing",
            CallLog.Calls.MISSED_TYPE to "missed",
            CallLog.Calls.VOICEMAIL_TYPE to "voicemail",
            CallLog.Calls.BLOCKED_TYPE to "blocked",
            CallLog.Calls.ANSWERED_EXTERNALLY_TYPE to "answered elsewhere",
        )
    }
}
