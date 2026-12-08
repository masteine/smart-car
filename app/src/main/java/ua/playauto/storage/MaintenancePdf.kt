package ua.playauto

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt

internal data class PdfPreview(val bitmap: Bitmap, val pageCount: Int)

/**
 * Untrusted PDF parsing is kept out of PlayApp's data-owning process. The isolated,
 * non-exported service receives only bounded read/write file descriptors, not paths.
 * It has no application permissions or access to private data other than those descriptors.
 */
internal object MaintenancePdf {
    suspend fun validate(context: Context, source: File) = withContext(Dispatchers.IO) {
        ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY).use { input ->
            request(context, input, null, -1)
        }
        Unit
    }

    suspend fun render(context: Context, file: File, page: Int = 0): PdfPreview = withContext(Dispatchers.IO) {
        require(page >= 0) { "Некоректна сторінка PDF." }
        val output = File.createTempFile("m4-preview-", ".png", context.cacheDir)
        try {
            val count = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { input ->
                ParcelFileDescriptor.open(output, ParcelFileDescriptor.MODE_WRITE_ONLY or
                    ParcelFileDescriptor.MODE_TRUNCATE).use { destination ->
                    request(context, input, destination, page)
                }
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            require(output.length() in 1L..MAX_PREVIEW_BYTES) { "Сторінка PDF пошкоджена або завелика." }
            BitmapFactory.decodeFile(output.absolutePath, bounds)
            require(bounds.outMimeType == "image/png" && bounds.outWidth in 1..MAX_PREVIEW_EDGE &&
                bounds.outHeight in 1..MAX_PREVIEW_EDGE) { "Сторінка PDF пошкоджена або завелика." }
            val bitmap = requireNotNull(BitmapFactory.decodeFile(output.absolutePath)) { "Не вдалося відкрити сторінку PDF." }
            PdfPreview(bitmap, count)
        } finally {
            output.delete()
        }
    }

    private suspend fun request(context: Context, input: ParcelFileDescriptor, output: ParcelFileDescriptor?,
                                page: Int): Int = withContext(Dispatchers.Main.immediate) {
        val app = context.applicationContext
        var connection: ServiceConnection? = null
        var bound = false
        try {
            withTimeoutOrNull(20_000L) {
                suspendCancellableCoroutine<Int> { caller ->
                    fun fail() {
                        if (caller.isActive) caller.resumeWithException(IOException("Не вдалося прочитати PDF. Перевірте файл."))
                    }
                    val responses = Messenger(Handler(Looper.getMainLooper()) { message ->
                        val count = message.arg1
                        if (message.what != PDF_RESULT || count !in 1..MAX_PAGES) fail()
                        else if (caller.isActive) caller.resume(count)
                        true
                    })
                    val serviceConnection = object : ServiceConnection {
                        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                            if (!caller.isActive) return
                            try {
                                Messenger(binder).send(Message.obtain(null, PDF_REQUEST).apply {
                                    arg1 = page
                                    data = Bundle().apply {
                                        putParcelable("input", input)
                                        putParcelable("output", output)
                                    }
                                    replyTo = responses
                                })
                            } catch (_: Exception) {
                                fail()
                            }
                        }
                        override fun onServiceDisconnected(name: ComponentName) = fail()
                        override fun onBindingDied(name: ComponentName) = fail()
                        override fun onNullBinding(name: ComponentName) = fail()
                    }
                    connection = serviceConnection
                    bound = app.bindService(Intent(app, MaintenancePdfService::class.java), serviceConnection, Context.BIND_AUTO_CREATE)
                    if (!bound) fail()
                }
            } ?: throw IOException("Перевищено час обробки PDF.")
        } finally {
            if (bound) connection?.let(app::unbindService)
        }
    }
}

private const val PDF_REQUEST = 1
private const val PDF_RESULT = 2
private const val MAX_PAGES = 500
private const val MAX_PREVIEW_EDGE = 1200
private const val MAX_PREVIEW_BYTES = 8L * 1024 * 1024
private const val MAX_PAGE_POINTS = 100_000

class MaintenancePdfService : Service() {
    private val worker = HandlerThread("MaintenancePdf")
    private lateinit var messenger: Messenger

    override fun onCreate() {
        super.onCreate()
        worker.start()
        messenger = Messenger(Handler(worker.looper) { message ->
            if (message.what != PDF_REQUEST) return@Handler false
            val count = runCatching { process(message.data, message.arg1) }.getOrDefault(0)
            runCatching { message.replyTo?.send(Message.obtain(null, PDF_RESULT).apply { arg1 = count }) }
            true
        })
    }

    override fun onBind(intent: Intent): IBinder = messenger.binder
    override fun onDestroy() {
        worker.quitSafely()
        super.onDestroy()
    }

    @Suppress("DEPRECATION") // Parcelable class overload was added in API 33; minSdk is 29.
    private fun process(data: Bundle, pageIndex: Int): Int {
        val output = data.getParcelable<ParcelFileDescriptor>("output")
        try {
            val input = requireNotNull(data.getParcelable<ParcelFileDescriptor>("input"))
            return input.use { descriptor ->
                PdfRenderer(descriptor).use { renderer ->
                    val count = renderer.pageCount
                    require(count in 1..MAX_PAGES)
                    if (pageIndex == -1) {
                        // A signature alone is insufficient; each page must be readable.
                        for (index in 0 until count) renderer.openPage(index).use(::validateDimensions)
                    } else {
                        require(pageIndex in 0 until count && output != null)
                        renderer.openPage(pageIndex).use { page ->
                            validateDimensions(page)
                            val scale = MAX_PREVIEW_EDGE.toDouble() / maxOf(page.width, page.height)
                            val bitmap = Bitmap.createBitmap((page.width * scale).roundToInt().coerceAtLeast(1),
                                (page.height * scale).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                            try {
                                bitmap.eraseColor(Color.WHITE)
                                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                ParcelFileDescriptor.AutoCloseOutputStream(output).use {
                                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                                }
                            } finally {
                                bitmap.recycle()
                            }
                        }
                    }
                    count
                }
            }
        } finally {
            output?.close()
        }
    }

    private fun validateDimensions(page: PdfRenderer.Page) {
        require(page.width in 1..MAX_PAGE_POINTS && page.height in 1..MAX_PAGE_POINTS)
    }
}
