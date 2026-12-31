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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Per-binding isolated worker. The request contains neither a path nor URI nor a queue identity. */
private object PdfWire {
    const val OPEN = 1
    const val PAGE = 2
    const val TILE = 3
    const val ERROR = 4
    const val TIMEOUT_MS = 20_000L
    const val CLOSE_PAGE = 5
}

/** Own a mapping and the local copy of its file descriptor as a single resource. */
private class MappedTile(val shape: PdfTileShape, val memory: SharedMemory) : Closeable {
    val pixels: ByteBuffer = try {
        require(memory.size == shape.byteCount)
        memory.mapReadWrite()
    } catch (failure: Throwable) {
        memory.close()
        throw failure
    }

    override fun close() {
        try { SharedMemory.unmap(pixels) } finally { memory.close() }
    }
}

internal open class PdfRenderService : Service() {
    private val worker = HandlerThread("pdf-render")
    private lateinit var endpoint: Messenger
    private var pdf: PdfRenderer? = null
    private var page: PdfRenderer.Page? = null
    private var bitmap: Bitmap? = null
    private var mapping: MappedTile? = null

    override fun onCreate() {
        super.onCreate()
        check(Process.isIsolated())
        worker.start()
        endpoint = Messenger(Handler(worker.looper) { request ->
            val response = Message.obtain().apply { what = request.what }
            try {
                when (PdfRequestSequence.command(request.what)) {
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
                        check(page == null)
                        page = requireNotNull(pdf).openPage(request.arg1)
                        response.arg1 = requireNotNull(page).width
                        response.arg2 = requireNotNull(page).height
                    }
                    PdfWire.CLOSE_PAGE -> {
                        val previous = page
                        page = null
                        previous?.close()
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
                releaseResources()
            }
            try { request.replyTo?.send(response) }
            catch (_: RemoteException) { releaseResources() }
            finally { response.recycle() }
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
        val shape = PdfTileShape(width, height)
        val data = request.data
        @Suppress("DEPRECATION")
        val clip = requireNotNull(data.getParcelable<Rect>("clip"))
        require(!clip.isEmpty && Rect(0, 0, width, height).contains(clip))
        val values = requireNotNull(data.getFloatArray("matrix"))
        require(values.size == 9 && values.all { it.isFinite() })
        val transform = Matrix().apply { setValues(values) }
        if (mapping?.shape != shape) {
            @Suppress("DEPRECATION")
            val region = requireNotNull(data.getParcelable<SharedMemory>("tile"))
            releaseTile()
            mapping = MappedTile(shape, region)
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        }
        val tile = requireNotNull(bitmap)
        val buffer = requireNotNull(mapping).pixels
        require(tile.byteCount == shape.byteCount)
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

    private fun releaseTile() {
        bitmap?.recycle()
        bitmap = null
        mapping?.close()
        mapping = null
    }

    private fun releaseResources() {
        runCatching { page?.close() }
        page = null
        runCatching { pdf?.close() }
        pdf = null
        runCatching { releaseTile() }
    }

    override fun onDestroy() {
        super.onDestroy()
        // Run native cleanup only on the owning worker. Retain the independent
        // main-looper cutoff in case the worker is stuck inside the renderer.
        if (!Process.isIsolated()) return
        val stop = Runnable { Process.killProcess(Process.myPid()) }
        Handler(Looper.getMainLooper()).postDelayed(stop, 500L)
        Handler(worker.looper).postAtFrontOfQueue {
            releaseResources()
            worker.quit()
            stop.run()
        }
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

    private val tickets = PdfRequestSequence()
    private var activePage: Page? = null
    private val ready = ArrayBlockingQueue<Messenger>(1)
    private data class Answer(val code: Int, val first: Int, val second: Int)
    private val answers = ArrayBlockingQueue<Answer>(1)
    private val reply = Messenger(Handler(callbacks.looper) {
        if (!dead && !answers.offer(Answer(it.what, it.arg1, it.arg2))) dead = true
        true
    })
    @Volatile private var dead = false
    private var bound = false
    private val binding = object : ServiceConnection {
        private val connected = AtomicBoolean()
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (!dead && (connected.getAndSet(true) || !ready.offer(Messenger(binder)))) dead = true
        }
        override fun onServiceDisconnected(name: ComponentName) { dead = true }
        override fun onBindingDied(name: ComponentName) { dead = true }
        override fun onNullBinding(name: ComponentName) { dead = true }
    }
    private lateinit var renderer: Messenger
    private var mapping: MappedTile? = null
    var pageCount = 0
        private set

    private fun connect(file: File, service: Class<out PdfRenderService>) {
        val instance = "pdf" + Process.myPid() + "x" + serial.incrementAndGet()
        // The framework can register a ServiceConnection even when the bind
        // returns false. Pair every attempted binding with exactly one unbind.
        bound = true
        val accepted = context.bindIsolatedService(Intent(context, service),
            Context.BIND_AUTO_CREATE, instance, Executor { it.run() }, binding)
        if (!accepted) throw IOException("PDF_BIND_FAILED")
        renderer = receive(ready)
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            pageCount = request(PdfWire.OPEN, data = Bundle().apply { putParcelable("pdf", fd) }).first
            require(pageCount in 1..1000)
        }
    }

    private fun checkActive() {
        if (dead || (::renderer.isInitialized && !renderer.binder.isBinderAlive))
            throw IOException("PDF_WORKER_DIED")
        if (cancelled() || Thread.currentThread().isInterrupted) throw CancellationException()
    }

    private fun <T> receive(queue: ArrayBlockingQueue<T>): T {
        val until = SystemClock.elapsedRealtime() + PdfWire.TIMEOUT_MS
        try {
            while (true) {
                checkActive()
                val remaining = until - SystemClock.elapsedRealtime()
                if (remaining <= 0) throw IOException("PDF_WORKER_TIMEOUT")
                val answer = queue.poll(minOf(100L, remaining), TimeUnit.MILLISECONDS) ?: continue
                checkActive()
                if (SystemClock.elapsedRealtime() >= until) throw IOException("PDF_WORKER_TIMEOUT")
                return answer
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException()
        }
    }

    private fun send(ticket: Int, first: Int, second: Int, data: Bundle?, expectReply: Boolean) {
        val message = Message.obtain(null, ticket, first, second)
        try {
            if (expectReply) message.replyTo = reply
            if (data != null) message.data = data
            renderer.send(message)
        } catch (error: RemoteException) {
            dead = true
            throw IOException("PDF_WORKER_DIED", error)
        } finally {
            // Always a remote binder, never a message enqueued on the local handler.
            message.recycle()
        }
    }

    private fun request(code: Int, first: Int = 0, second: Int = 0, data: Bundle? = null): Answer {
        try {
            checkActive()
            val ticket = tickets.next(code)
            send(ticket, first, second, data, true)
            val response = receive(answers)
            if (response.code != ticket) throw IOException("PDF_WORKER_FAILED")
            return response
        } catch (failure: Throwable) {
            dead = true
            throw failure
        }
    }

    fun openPage(index: Int): Page {
        require(index in 0 until pageCount)
        check(activePage == null) { "PDF_PAGE_ALREADY_OPEN" }
        val size = request(PdfWire.PAGE, index)
        require(size.first in 1..50_000 && size.second in 1..50_000)
        return Page(size.first, size.second).also { activePage = it }
    }

    inner class Page(val width: Int, val height: Int) : Closeable {
        fun render(bitmap: Bitmap, clip: Rect, matrix: Matrix, print: Boolean,
                   preserve: Boolean = false, observeRss: ((Long) -> Unit)? = null) {
            check(activePage === this) { "PDF_PAGE_CLOSED" }
            checkActive()
            val shape = PdfTileShape(bitmap.width, bitmap.height)
            require(bitmap.config == Bitmap.Config.ARGB_8888 && bitmap.byteCount == shape.byteCount)
            val args = Bundle().apply {
                putParcelable("clip", clip)
                putFloatArray("matrix", FloatArray(9).also(matrix::getValues))
                putBoolean("print", print)
                putBoolean("preserve", preserve)
                putBoolean("sample", observeRss != null)
            }
            if (mapping?.shape != shape) {
                releaseTile()
                val tile = MappedTile(shape, SharedMemory.create("pdf-tile", shape.byteCount))
                mapping = tile
                args.putParcelable("tile", tile.memory)
            }
            val buffer = requireNotNull(mapping).pixels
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

        override fun close() {
            if (activePage !== this) return
            activePage = null
            // One-way close is ordered before the next page on the same Binder.
            if (!dead) {
                try { send(tickets.next(PdfWire.CLOSE_PAGE), 0, 0, null, false) }
                catch (_: IOException) { dead = true }
            }
        }
    }

    private fun releaseTile() {
        val tile = mapping
        mapping = null
        tile?.close()
    }

    override fun close() {
        dead = true
        activePage = null
        try {
            if (bound) {
                bound = false
                try { context.unbindService(binding) }
                catch (_: IllegalArgumentException) { /* bind failed before registration */ }
            }
        } finally {
            ready.clear()
            answers.clear()
            releaseTile()
        }
    }
}
