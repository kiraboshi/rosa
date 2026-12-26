package com.mobiinfer.demo.agent

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.media.ExifInterface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.coroutines.resume
import kotlin.math.max
import kotlin.math.min

/** A photo, shrunk for the model: the file it is kept in and the same bytes as base64. */
class CapturedPhoto(val file: File, val base64: String)

/**
 * Takes a picture and listens for a few seconds on the agent's behalf: both
 * need a screen of the app's own, a transparent one that closes as soon as it
 * is done. The result goes back inside the process; nothing is exported and
 * nothing is read from the Intent.
 */
class AgentCaptureActivity : ComponentActivity() {

    private var recognizer: SpeechRecognizer? = null
    private var target: File? = null
    private val handler = Handler(Looper.getMainLooper())

    private val shoot = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) deliver(target) else close(null)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        arrived = true
        target = savedInstanceState?.getString(STATE_TARGET)?.let(::File)
        when (intent?.action) {
            ACTION_PHOTO -> {
                // Opened again while the camera is up, as after a fold: the result is on its way.
                if (target == null) startPhoto(intent?.getBooleanExtra(EXTRA_FRONT, false) ?: false)
            }
            ACTION_SPEECH -> if (savedInstanceState == null) startSpeech(intent?.getIntExtra(EXTRA_SECONDS, DEFAULT_SECONDS) ?: DEFAULT_SECONDS) else close(null)
            else -> close(null)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        target?.let { outState.putString(STATE_TARGET, it.absolutePath) }
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        recognizer?.destroy()
        recognizer = null
        close(null)
        super.onDestroy()
    }

    private fun startPhoto(front: Boolean) {
        val directory = File(cacheDir, "agent_capture").apply { mkdirs() }
        val file = try {
            File.createTempFile("shot-", ".jpg", directory)
        } catch (e: Exception) {
            null
        }
        if (file == null) {
            close(null)
            return
        }
        target = file
        val uri = try {
            FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        } catch (e: Exception) {
            null
        }
        if (uri == null) {
            close(null)
            return
        }
        val intent = Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE)
            .putExtra(android.provider.MediaStore.EXTRA_OUTPUT, uri)
        // Honoured by some camera apps only; the rest open with their usual camera.
        if (front) intent.putExtra("android.intent.extras.CAMERA_FACING", CameraCharacteristics.LENS_FACING_FRONT)
        try {
            shoot.launch(intent)
        } catch (e: Exception) {
            close(null)
        }
    }

    private fun deliver(file: File?) {
        if (file == null || !file.isFile || file.length() == 0L) {
            close(null)
            return
        }
        lifecycleScope.launch(Dispatchers.IO) {
            val photo = runCatching { shrink(file) }.getOrNull()
            withContext(Dispatchers.Main) { close(photo) }
        }
    }

    /** Shrinks the shot to what the model needs and keeps that copy; the camera's own file is deleted. */
    private fun shrink(source: File): CapturedPhoto? {
        try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(source.path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            var sample = 1
            while (max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_EDGE) sample *= 2
            val decoded = BitmapFactory.decodeFile(source.path, BitmapFactory.Options().apply { inSampleSize = sample })
                ?: return null
            val upright = turn(decoded, degrees(source))
            val scale = min(1f, MAX_EDGE.toFloat() / max(upright.width, upright.height))
            val sized = if (scale < 1f) {
                Bitmap.createScaledBitmap(
                    upright,
                    max(1, (upright.width * scale).toInt()),
                    max(1, (upright.height * scale).toInt()),
                    true,
                )
            } else {
                upright
            }
            val directory = File(filesDir, "agent/captures").apply { mkdirs() }
            val file = File(directory, "photo-${System.currentTimeMillis()}.jpg")
            file.outputStream().use { sized.compress(Bitmap.CompressFormat.JPEG, 82, it) }
            return CapturedPhoto(file, Base64.encodeToString(file.readBytes(), Base64.NO_WRAP))
        } finally {
            source.delete()
        }
    }

    /** How far the camera app turned the picture, from what it wrote about itself. */
    private fun degrees(source: File): Float = when (ExifInterface(source.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
        ExifInterface.ORIENTATION_ROTATE_90, ExifInterface.ORIENTATION_TRANSPOSE -> 90f
        ExifInterface.ORIENTATION_ROTATE_180 -> 180f
        ExifInterface.ORIENTATION_ROTATE_270, ExifInterface.ORIENTATION_TRANSVERSE -> 270f
        else -> 0f
    }

    private fun turn(bitmap: Bitmap, degrees: Float): Bitmap {
        if (degrees == 0f) return bitmap
        val matrix = Matrix().apply { postRotate(degrees) }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    private fun startSpeech(seconds: Int) {
        val allowed = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!allowed || !SpeechRecognizer.isRecognitionAvailable(this)) {
            close(null)
            return
        }
        val limit = seconds.coerceIn(1, 30)
        val made = SpeechRecognizer.createSpeechRecognizer(this)
        recognizer = made
        made.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                handler.postDelayed(stopListening, limit * 1000L)
            }

            override fun onResults(results: Bundle) {
                close(results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull())
            }

            override fun onError(error: Int) = close(null)

            override fun onBeginningOfSpeech() = Unit
            override fun onBufferReceived(buffer: ByteArray) = Unit
            override fun onEndOfSpeech() = Unit
            override fun onEvent(eventType: Int, params: Bundle?) = Unit
            override fun onPartialResults(partialResults: Bundle) = Unit
            override fun onRmsChanged(rmsdB: Float) = Unit
        })
        try {
            made.startListening(
                Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true),
            )
        } catch (e: Exception) {
            close(null)
            return
        }
        // A microphone that never warms up, or a silence that never ends, must not hold the run.
        handler.postDelayed({ close(null) }, (limit + WARM_UP_SECONDS) * 1000L)
    }

    private val stopListening = Runnable { runCatching { recognizer?.stopListening() } }

    private fun close(value: Any?) {
        answer(value)
        finish()
    }

    companion object {
        private const val ACTION_PHOTO = "com.mobiinfer.demo.agent.PHOTO"
        private const val ACTION_SPEECH = "com.mobiinfer.demo.agent.SPEECH"
        private const val EXTRA_FRONT = "front"
        private const val EXTRA_SECONDS = "seconds"
        private const val STATE_TARGET = "target"
        private const val MAX_EDGE = 768
        private const val DEFAULT_SECONDS = 8
        private const val WARM_UP_SECONDS = 8
        private const val PHOTO_TIMEOUT_MS = 3L * 60 * 1000L

        /** What came back, and whether the screen opened at all. */
        class Outcome(val value: Any?, val opened: Boolean)

        @Volatile
        private var arrived = false

        @Volatile
        private var waiting: CancellableContinuation<Any?>? = null

        /** Lets the user take one picture; the photo is shrunk and kept under the agent's captures. */
        suspend fun photo(context: Context, front: Boolean): Outcome =
            request(context, Intent(context, AgentCaptureActivity::class.java).setAction(ACTION_PHOTO).putExtra(EXTRA_FRONT, front), PHOTO_TIMEOUT_MS)

        /** Listens for [seconds] and returns the first thing made out of them. */
        suspend fun speech(context: Context, seconds: Int): Outcome =
            request(
                context,
                Intent(context, AgentCaptureActivity::class.java).setAction(ACTION_SPEECH).putExtra(EXTRA_SECONDS, seconds),
                (seconds.coerceIn(1, 30) + WARM_UP_SECONDS + 2) * 1000L,
            )

        private suspend fun request(context: Context, intent: Intent, timeoutMillis: Long): Outcome = withContext(Dispatchers.Main) {
            arrived = false
            val value = withTimeoutOrNull(timeoutMillis) {
                suspendCancellableCoroutine<Any?> { continuation ->
                    // One at a time; a run that ended left its request behind.
                    waiting?.cancel()
                    waiting = continuation
                    continuation.invokeOnCancellation { if (waiting === continuation) waiting = null }
                    try {
                        context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION))
                    } catch (e: Exception) {
                        if (waiting === continuation) waiting = null
                        continuation.resume(null)
                    }
                }
            }
            Outcome(value, arrived)
        }

        private fun answer(value: Any?) {
            waiting?.let { continuation ->
                waiting = null
                if (continuation.isActive) continuation.resume(value)
            }
        }
    }
}
