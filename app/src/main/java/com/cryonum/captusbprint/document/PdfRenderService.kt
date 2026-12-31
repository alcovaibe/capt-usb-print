package com.cryonum.captusbprint.document

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.pdf.PdfRenderer
import android.os.*
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CancellationException
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Per-binding isolated worker. The request contains neither a path nor URI nor a queue identity. */
private object PdfWire {
    const val OPEN = 1
    const val PAGE = 2
    const val TILE = 3
    const val ERROR = 4
    const val TIMEOUT_MS = 20_000L
    const val MAX_PIXELS = 2_400_000
}

internal open class PdfRenderService : Service() {
    private val worker = HandlerThread("pdf-render")
    private lateinit var endpoint: Messenger
    private var pdf: PdfRenderer? = null
    private var page: PdfRenderer.Page? = null
    private var bitmap: Bitmap? = null
    private var memory: SharedMemory? = null
    private var pixels: ByteBuffer? = null

    override fun onCreate() {
        super.onCreate()
        check(Process.isIsolated())
        worker.start()
        endpoint = Messenger(Handler(worker.looper) { request ->
            val response = Message.obtain().apply { what = request.what }
            try {
                when (request.what) {
                    PdfWire.OPEN -> {
                        check(pdf == null)
                        @Suppress("DEPRECATION")
                        val fd = requireNotNull(request.data.getParcelable<ParcelFileDescriptor>("pdf"))
                        pdf = try { PdfRenderer(fd) } catch (failure: Throwable) {
                            fd.close()
                            throw failure
                        }
                        response.arg1 = requireNotNull(pdf).pageCount
                    }
                    PdfWire.PAGE -> {
                        page?.close()
                        page = requireNotNull(pdf).openPage(request.arg1)
                        response.arg1 = requireNotNull(page).width
                        response.arg2 = requireNotNull(page).height
                    }
                    PdfWire.TILE -> {
                        draw(request)
                        if (request.data.getBoolean("sample")) {
                            // Include the native renderer and mapped tile. Only a numeric
                            // memory measurement can leave this isolated process.
                            response.arg1 = residentKiB()
                        }
                    }
                    else -> error("PDF_UNKNOWN_REQUEST")
                }
            } catch (_: Throwable) {
                // Return only a fixed code. Never propagate native errors or document metadata.
                response.what = PdfWire.ERROR
            }
            runCatching { request.replyTo.send(response) }
            true
        })
    }

    private fun residentKiB(): Int {
        val status = File("/proc/self/status").bufferedReader().useLines { lines ->
            lines.take(128).first { it.startsWith("VmRSS:") }
        }
        val fields = status.substringAfter(':').trim().split(Regex("\\s+"))
        require(fields.size == 2 && fields[1] == "kB")
        return fields[0].toInt().also { require(it > 0) }
    }

    protected open fun draw(request: Message) {
        val width = request.arg1
        val height = request.arg2
        require(width in 1..4960 && height in 1..2200 && width * height <= PdfWire.MAX_PIXELS)
        val data = request.data
        @Suppress("DEPRECATION")
        val clip = requireNotNull(data.getParcelable<Rect>("clip"))
        require(!clip.isEmpty && Rect(0, 0, width, height).contains(clip))
        val values = requireNotNull(data.getFloatArray("matrix"))
        require(values.size == 9 && values.all { it.isFinite() })
        val transform = Matrix().apply { setValues(values) }
        if (bitmap == null) {
            @Suppress("DEPRECATION")
            val region = requireNotNull(data.getParcelable<SharedMemory>("tile"))
            require(region.size == width * height * 4)
            memory = region
            pixels = region.mapReadWrite()
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        }
        val tile = requireNotNull(bitmap)
        val buffer = requireNotNull(pixels)
        require(tile.width == width && tile.height == height && tile.byteCount == buffer.capacity())
        // N-up may already have populated a different cell in this strip.
        if (data.getBoolean("preserve")) {
            buffer.rewind()
            tile.copyPixelsFromBuffer(buffer)
        } else tile.eraseColor(Color.WHITE)
        requireNotNull(page).render(tile, clip, transform, if (data.getBoolean("print"))
            PdfRenderer.Page.RENDER_MODE_FOR_PRINT else PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
        buffer.rewind()
        tile.copyPixelsToBuffer(buffer)
    }

    override fun onBind(intent: Intent): IBinder = endpoint.binder

    override fun onDestroy() {
        // Each instance has its own isolated UID and process. Never wait here for native
        // rendering, even if a decoder has stalled or the owner has gone away.
        super.onDestroy()
        if (Process.isIsolated()) Process.killProcess(Process.myPid())
    }
}

/**
 * Single-reader handle. Only a read-only private PDF fd and a single bounded ARGB tile cross
 * Binder. The client owns the output size, placement, monochrome conversion and cancellation.
 * An interrupted, timed-out or dead renderer aborts this operation. There is no local fallback.
 */
internal class IsolatedPdf private constructor(
    private val context: Context, private val cancelled: () -> Boolean
) : Closeable {
    companion object {
        private lateinit var app: Context
        private val serial = AtomicLong()
        private val callbacks by lazy { HandlerThread("pdf-replies").apply { start() } }

        fun install(context: Context) { app = context.applicationContext }

        fun open(file: File, service: Class<out PdfRenderService> = PdfRenderService::class.java,
                 cancelled: () -> Boolean = { false }): IsolatedPdf {
            if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException()
            val handle = IsolatedPdf(app, cancelled)
            try {
                handle.connect(file, service)
                return handle
            } catch (error: Throwable) {
                handle.close()
                throw error
            }
        }
    }

    private val ready = ArrayBlockingQueue<Messenger>(1)
    private data class Answer(val code: Int, val first: Int, val second: Int)
    private val answers = ArrayBlockingQueue<Answer>(1)
    private val reply = Messenger(Handler(callbacks.looper) {
        answers.offer(Answer(it.what, it.arg1, it.arg2))
        true
    })
    @Volatile private var dead = false
    private var bound = false
    private val binding = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (!ready.offer(Messenger(binder))) dead = true
        }
        override fun onServiceDisconnected(name: ComponentName) { dead = true }
        override fun onBindingDied(name: ComponentName) { dead = true }
        override fun onNullBinding(name: ComponentName) { dead = true }
    }
    private lateinit var renderer: Messenger
    private var memory: SharedMemory? = null
    private var pixels: ByteBuffer? = null
    var pageCount = 0
        private set

    private fun connect(file: File, service: Class<out PdfRenderService>) {
        val instance = "pdf" + Process.myPid() + "x" + serial.incrementAndGet()
        bound = context.bindIsolatedService(Intent(context, service),
            Context.BIND_AUTO_CREATE, instance, Executor { it.run() }, binding)
        if (!bound) throw IOException("PDF_BIND_FAILED")
        renderer = receive(ready)
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            pageCount = request(PdfWire.OPEN, data = Bundle().apply { putParcelable("pdf", fd) }).first
            require(pageCount in 1..1000)
        }
    }

    private fun <T> receive(queue: ArrayBlockingQueue<T>): T {
        val until = SystemClock.elapsedRealtime() + PdfWire.TIMEOUT_MS
        try {
            while (SystemClock.elapsedRealtime() < until) {
                if (dead || (::renderer.isInitialized && !renderer.binder.isBinderAlive))
                    throw IOException("PDF_WORKER_DIED")
                queue.poll(100, TimeUnit.MILLISECONDS)?.let { return it }
                if (cancelled()) throw CancellationException()
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException()
        }
        throw IOException("PDF_WORKER_TIMEOUT")
    }

    private fun request(code: Int, first: Int = 0, second: Int = 0, data: Bundle? = null): Answer {
        check(!dead)
        renderer.send(Message.obtain(null, code, first, second).also {
            it.replyTo = reply
            if (data != null) it.data = data
        })
        val response = receive(answers)
        if (response.code != code) throw IOException("PDF_WORKER_FAILED")
        return response
    }

    fun openPage(index: Int): Page {
        require(index in 0 until pageCount)
        val size = request(PdfWire.PAGE, index)
        require(size.first in 1..50_000 && size.second in 1..50_000)
        return Page(size.first, size.second)
    }

    inner class Page(val width: Int, val height: Int) : Closeable {
        fun render(bitmap: Bitmap, clip: Rect, matrix: Matrix, print: Boolean,
                   preserve: Boolean = false, observeRss: ((Long) -> Unit)? = null) {
            require(bitmap.config == Bitmap.Config.ARGB_8888 && bitmap.byteCount in 1..PdfWire.MAX_PIXELS * 4)
            val args = Bundle().apply {
                putParcelable("clip", clip)
                putFloatArray("matrix", FloatArray(9).also(matrix::getValues))
                putBoolean("print", print)
                putBoolean("preserve", preserve)
                putBoolean("sample", observeRss != null)
            }
            if (memory == null) {
                val region = SharedMemory.create("pdf-tile", bitmap.byteCount)
                memory = region
                pixels = region.mapReadWrite()
                args.putParcelable("tile", region)
            }
            val buffer = requireNotNull(pixels)
            require(buffer.capacity() == bitmap.byteCount)
            if (preserve) {
                buffer.rewind()
                bitmap.copyPixelsToBuffer(buffer)
            }
            val answer = request(PdfWire.TILE, bitmap.width, bitmap.height, args)
            if (observeRss != null) {
                require(answer.first > 0)
                observeRss(answer.first * 1024L)
            }
            buffer.rewind()
            bitmap.copyPixelsFromBuffer(buffer)
        }

        // Opening a new page closes the previous native page. Closing the owner unbinds
        // this instance even when the last renderer call threw or was interrupted.
        override fun close() = Unit
    }

    override fun close() {
        dead = true
        try {
            if (bound) {
                bound = false
                context.unbindService(binding)
            }
        } finally {
            pixels?.let { SharedMemory.unmap(it) }
            pixels = null
            memory?.close()
            memory = null
        }
    }
}
