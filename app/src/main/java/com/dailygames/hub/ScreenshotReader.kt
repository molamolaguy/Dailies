package com.dailygames.hub

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import com.google.mlkit.common.MlKitException
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Reads the text in a screenshot (a game's result screen) on the phone, with ML Kit text recognition
 * from Google Play services. Nothing is uploaded.
 *
 * [readDetailed] delivers `(text, error)` where `error` is null on success (even when `text` is
 * empty `""`), or `"unreadable_image"`, `"model_unavailable"`, or `"ocr_failed"` on failure.
 */
object ScreenshotReader {
    private const val MIN_TARGET_WIDTH = 900
    private const val MAX_PIXELS = 6_000_000L
    private const val MAX_IMAGE_BYTES = 24 * 1024 * 1024
    private const val MAX_RAW_DIMENSION = 32_768

    const val ERR_UNREADABLE = "unreadable_image"
    const val ERR_MODEL_UNAVAILABLE = "model_unavailable"
    const val ERR_OCR_FAILED = "ocr_failed"

    private val ocrExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "screenshot-ocr").apply { isDaemon = true }
    }
    @Volatile private var cachedRecognizer: TextRecognizer? = null

    private fun recognizer(): TextRecognizer? {
        cachedRecognizer?.let { return it }
        return runCatching { TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) }
            .getOrNull()
            ?.also { cachedRecognizer = it }
    }

    fun read(ctx: Context, uri: Uri, done: (String?) -> Unit) {
        readDetailed(ctx, uri) { text, _ -> done(text) }
    }

    fun readDetailed(ctx: Context, uri: Uri, done: (text: String?, error: String?) -> Unit) {
        val app = ctx.applicationContext
        val finished = AtomicBoolean(false)
        fun finish(text: String?, error: String?) {
            if (finished.compareAndSet(false, true)) done(text, error)
        }
        ocrExecutor.execute {
            var bitmap: Bitmap? = null
            try {
                bitmap = decodeSampledAndOriented(app, uri)
                if (bitmap == null) {
                    finish(null, ERR_UNREADABLE)
                    return@execute
                }
                val image = InputImage.fromBitmap(bitmap, 0)
                val rec = recognizer()
                if (rec == null) {
                    runCatching { bitmap.recycle() }
                    finish(null, ERR_MODEL_UNAVAILABLE)
                    return@execute
                }
                val bmpRef = bitmap
                bitmap = null
                rec.process(image)
                    .addOnSuccessListener { finish(it.text, null) }
                    .addOnFailureListener { e -> finish(null, classifyError(e)) }
                    .addOnCanceledListener { finish(null, ERR_OCR_FAILED) }
                    .addOnCompleteListener {
                        ocrExecutor.execute {
                            runCatching { if (!bmpRef.isRecycled) bmpRef.recycle() }
                        }
                    }
            } catch (e: Throwable) {
                runCatching { if (bitmap != null && !bitmap.isRecycled) bitmap.recycle() }
                finish(null, classifyError(e))
            }
        }
    }

    private fun readBytesBounded(ctx: Context, uri: Uri): ByteArray? = runCatching {
        ctx.contentResolver.openInputStream(uri)?.use { stream ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = stream.read(buf)
                if (n <= 0) break
                if (out.size() + n > MAX_IMAGE_BYTES) return null
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }
    }.getOrNull()

    private fun decodeSampledAndOriented(ctx: Context, uri: Uri): Bitmap? {
        val bytes = readBytesBounded(ctx, uri) ?: return null
        if (bytes.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val rawW = bounds.outWidth
        val rawH = bounds.outHeight
        if (rawW <= 0 || rawH <= 0 || rawW > MAX_RAW_DIMENSION || rawH > MAX_RAW_DIMENSION) {
            return null
        }

        var inSampleSize = 1
        while (true) {
            val next = inSampleSize * 2
            val w = rawW / inSampleSize
            val h = rawH / inSampleSize
            val pixels = w.toLong() * h.toLong()
            if (pixels <= MAX_PIXELS) break
            if (rawW / next < MIN_TARGET_WIDTH && pixels <= MAX_PIXELS * 2L) break
            inSampleSize = next
        }

        val orientation = runCatching {
            ExifInterface(ByteArrayInputStream(bytes))
                .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val decodeOpts = BitmapFactory.Options().apply {
            this.inSampleSize = inSampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts) }.getOrNull()
            ?: return null
        val matrix = Matrix().apply {
            when (orientation) {
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> postScale(-1f, 1f)
                ExifInterface.ORIENTATION_ROTATE_180 -> postRotate(180f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> postScale(1f, -1f)
                ExifInterface.ORIENTATION_TRANSPOSE -> {
                    postRotate(90f)
                    postScale(-1f, 1f)
                }
                ExifInterface.ORIENTATION_ROTATE_90 -> postRotate(90f)
                ExifInterface.ORIENTATION_TRANSVERSE -> {
                    postRotate(270f)
                    postScale(-1f, 1f)
                }
                ExifInterface.ORIENTATION_ROTATE_270 -> postRotate(270f)
                else -> return decoded
            }
        }
        val transformed = runCatching {
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        }.getOrNull() ?: return decoded
        if (transformed !== decoded) runCatching { decoded.recycle() }
        return transformed
    }

    private fun classifyError(e: Throwable?): String {
        if (e is MlKitException) {
            return when (e.errorCode) {
                MlKitException.UNAVAILABLE,
                MlKitException.UNIMPLEMENTED,
                MlKitException.MODEL_INCOMPATIBLE_WITH_TFLITE,
                MlKitException.NOT_ENOUGH_SPACE,
                MlKitException.MODEL_HASH_MISMATCH,
                MlKitException.NOT_FOUND,
                MlKitException.FAILED_PRECONDITION -> ERR_MODEL_UNAVAILABLE
                else -> ERR_OCR_FAILED
            }
        }
        val msg = e?.message.orEmpty()
        if (msg.contains("model", ignoreCase = true) ||
            msg.contains("play services", ignoreCase = true) ||
            msg.contains("unavailable", ignoreCase = true)
        ) {
            return ERR_MODEL_UNAVAILABLE
        }
        return ERR_OCR_FAILED
    }
}

