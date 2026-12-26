package com.mobiinfer.demo.agent.device

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.mobiinfer.demo.agent.ContentBlock
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min

/** A picture of the screen, shrunk to what the model can look at without spending the context on it. */
object ScreenShots {

    /** The longest side of what the model sees, in pixels. */
    const val MAX_EDGE = 768
    private const val JPEG_QUALITY = 80

    /** The picture in [bytes], the way screencap writes it; null when it is no picture. */
    fun image(bytes: ByteArray): ContentBlock.Image? = shrink(decode(bytes))?.let(::encode)

    /** [bitmap], shrunk; null when there is nothing in it. */
    fun image(bitmap: Bitmap?): ContentBlock.Image? = shrink(bitmap)?.let(::encode)

    /**
     * How much smaller the decoder may read a picture of this size at once: a
     * power of two that keeps the longest side at or above [MAX_EDGE], so that
     * the last step down to the limit is a plain scaling.
     */
    fun sampleSize(width: Int, height: Int): Int {
        var sample = 1
        while (max(width, height) / (sample * 2) >= MAX_EDGE) sample *= 2
        return sample
    }

    /** By how much a picture of this size still has to shrink; 1 when it is small enough. */
    fun scaleFor(width: Int, height: Int): Float = min(1f, MAX_EDGE.toFloat() / max(width, height))

    /** The picture in [bytes] at the size the decoder may read at once; null when it is no picture. */
    fun decode(bytes: ByteArray): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight) }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    /** [source] scaled down to [MAX_EDGE] on its longest side; [source] itself when it is small enough. */
    fun shrink(source: Bitmap?): Bitmap? {
        source ?: return null
        val scale = scaleFor(source.width, source.height)
        if (scale >= 1f) return source
        return Bitmap.createScaledBitmap(
            source,
            max(1, (source.width * scale).toInt()),
            max(1, (source.height * scale).toInt()),
            true,
        )
    }

    private fun encode(bitmap: Bitmap): ContentBlock.Image {
        val stream = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, stream)
        return ContentBlock.Image(Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP), "image/jpeg")
    }
}
