package com.cryonum.captusbprint

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import com.cryonum.captusbprint.core.Orientation
import com.cryonum.captusbprint.document.DocumentInspector
import com.cryonum.captusbprint.document.DocumentSession
import com.cryonum.captusbprint.document.ImportHandoff
import com.cryonum.captusbprint.office.OfficeKind
import com.cryonum.captusbprint.office.OfficePrivateFiles
import com.cryonum.captusbprint.office.OfficeWorkerClient
import com.cryonum.captusbprint.queue.documentNameHint
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.Executors

/** The same serial executor owns readers before and after a configuration change.
 * No URI or file path is put in saved state, and process death expires this owner. */
internal class SelectedDocument : ViewModel() {
    val worker = Executors.newSingleThreadExecutor()

    sealed interface Imported : Closeable
    data class Snapshot(val source: DocumentSession, val uri: Uri, val orientations: List<Orientation>,
                        val name: String?) : Imported {
        override fun close() = source.close()
    }
    class Office(val directory: File, val kind: OfficeKind, val name: String?) : Imported {
        override fun close() { OfficePrivateFiles.deleteTree(directory) }
    }
    class Pending(val uri: Uri, val attempt: String) {
        val handoff = ImportHandoff<Result<Imported>> { result ->
            // May arrive after this ViewModel's executor was already shut down.
            result.getOrNull()?.let { owned -> Thread({ owned.close() }, "discard-import").start() }
        }
    }

    var retained: Snapshot? = null
    var pending: Pending? = null
        private set

    fun start(context: Context, uri: Uri, attempt: String) {
        cancel()
        val task = Pending(uri, attempt)
        pending = task
        val old = retained
        retained = null
        val app = context.applicationContext
        worker.execute {
            val result = runCatching {
                old?.close()
                readSelection(app, uri) { task.handoff.cancelled }
            }
            app.mainExecutor.execute { task.handoff.complete(result) }
        }
    }

    fun observe(consume: (String, Result<Imported>) -> Unit) {
        val task = pending ?: return
        task.handoff.attach { result ->
            pending = null
            consume(task.attempt, result)
        }
    }

    fun cancel() {
        pending?.handoff?.cancel()
        pending = null
    }

    override fun onCleared() {
        cancel()
        val old = retained
        retained = null
        worker.execute { old?.close() }
        worker.shutdown()
    }

    private fun readSelection(context: Context, uri: Uri, cancelled: () -> Boolean): Imported {
        val name = documentNameHint(uri.lastPathSegment)
        var officeDirectory: File? = null
        var standard: DocumentSession? = null
        try {
            return OfficeWorkerClient.importSource(context, uri, cancelled = cancelled, allowStandard = true)
                .use { imported ->
                    val kind = imported.importedKind
                    if (kind != null) {
                        val directory = File(context.noBackupFilesDir, "office-ui/intake-${UUID.randomUUID()}")
                        check(directory.mkdirs())
                        officeDirectory = directory
                        Files.move(imported.file.toPath(), File(directory, "source.bin").toPath())
                        Office(directory, kind, name)
                    } else {
                        val directory = File(context.cacheDir, "stage-c-inspection").apply {
                            check(isDirectory || mkdirs() || isDirectory)
                        }
                        val target = File(directory, "${UUID.randomUUID()}.bin")
                        Files.move(imported.file.toPath(), target.toPath())
                        val source = DocumentInspector.openCopiedSession(context, target, cancelled)
                        standard = source
                        Snapshot(source, uri, source.readPageOrientations(cancelled), name)
                    }
                }
        } catch (failure: Throwable) {
            standard?.close()
            officeDirectory?.let { OfficePrivateFiles.deleteTree(it) }
            throw failure
        }
    }
}
