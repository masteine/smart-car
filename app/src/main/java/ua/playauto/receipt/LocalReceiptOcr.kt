package ua.playauto

import android.content.Context
import android.graphics.ImageDecoder
import com.googlecode.tesseract.android.TessBaseAPI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.sqrt

/** The OCR layer returns only text; interpretation and confirmation are independent of the engine. */
internal fun interface ReceiptOcr {
    suspend fun recognize(file: File): String
}

/** Works offline on a fresh install: both language models are APK assets, not downloads. */
internal class LocalReceiptOcr(context: Context) : ReceiptOcr {
    private val context = context.applicationContext

    override suspend fun recognize(file: File): String = mutex.withLock {
        withContext(Dispatchers.IO) {
            val models = File(context.noBackupFilesDir, "tesseract-4.1.0-fast")
            prepareModels(models)
            // ImageDecoder handles EXIF orientation and bounds allocation by sampling to at most 4 MP.
            val bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val (width, height) = info.size.run { width to height }
                val scale = minOf(1.0, sqrt(MAX_PIXELS.toDouble() / (width.toLong() * height)),
                    MAX_EDGE.toDouble() / maxOf(width, height))
                decoder.setTargetSize((width * scale).toInt().coerceAtLeast(1), (height * scale).toInt().coerceAtLeast(1))
            }
            try {
                val engine = TessBaseAPI()
                try {
                    check(engine.init(models.absolutePath, "ukr+eng", TessBaseAPI.OEM_LSTM_ONLY)) {
                        "Не вдалося запустити локальне розпізнавання."
                    }
                    engine.setPageSegMode(TessBaseAPI.PageSegMode.PSM_SINGLE_BLOCK)
                    engine.setImage(bitmap)
                    engine.getUTF8Text().orEmpty()
                } finally {
                    engine.recycle()
                }
            } finally {
                bitmap.recycle()
            }
        }
    }

    private fun prepareModels(root: File) {
        val directory = File(root, "tessdata")
        check(directory.isDirectory || directory.mkdirs()) { "Не вдалося підготувати OCR." }
        for ((name, bytes) in MODELS) {
            val output = File(directory, name)
            if (output.length() == bytes) continue
            // Same-directory rename avoids retaining a truncated model after process death.
            val pending = File(directory, "$name.part")
            try {
                context.assets.open("tessdata/$name").use { source ->
                    pending.outputStream().use { sink -> source.copyTo(sink) }
                }
                check(pending.length() == bytes && pending.renameTo(output)) { "Не вдалося підготувати OCR." }
            } finally {
                pending.delete()
            }
        }
    }

    private companion object {
        // The native library is not thread-safe per instance; serialize to bound peak memory as well.
        val mutex = Mutex()
        val MODELS = mapOf("ukr.traineddata" to 3_825_102L, "eng.traineddata" to 4_113_088L)
        const val MAX_PIXELS = 4_000_000
        const val MAX_EDGE = 4096
    }
}
