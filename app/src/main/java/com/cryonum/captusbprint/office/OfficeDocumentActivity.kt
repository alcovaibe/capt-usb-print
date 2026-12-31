package com.cryonum.captusbprint.office

import android.os.Bundle
import com.cryonum.captusbprint.R
import java.io.File
import java.util.UUID

/** Owns a private intake snapshot across configuration recreation, without retaining a URI grant. */
internal class OfficeDocumentActivity : OfficePreviewActivity() {
    private lateinit var snapshotDirectory: File
    private lateinit var kind: OfficeKind
    private var valid = false
    override val sourceAvailable get() = valid
    override val officeKind get() = kind
    override val allowQueue get() = true
    override val sourceDescription get() = R.string.office_local_document
    override val documentName get() = com.cryonum.captusbprint.queue.safeDocumentName(intent.getStringExtra("document-name"))
    override fun openSource() = File(snapshotDirectory, "source.bin").inputStream()

    override fun onCreate(savedInstanceState: Bundle?) {
        // A restored Intent may refer to a dead process's snapshot while the
        // old worker is still exiting. Do not adopt it before startup admission.
        val accepted = OfficeWorkerClient.startupReady && runCatching {
            val id = requireNotNull(intent.getStringExtra("office-source"))
            require(UUID.fromString(id).toString() == id)
            kind = OfficeKind.valueOf(requireNotNull(intent.getStringExtra("office-kind")))
            snapshotDirectory = File(noBackupFilesDir, "office-ui/intake-$id")
            require(!java.nio.file.Files.isSymbolicLink(snapshotDirectory.toPath()))
            require(File(snapshotDirectory, "source.bin").isFile)
        }.isSuccess
        // Startup cleanup deliberately expires snapshots after a process restart.
        valid = accepted
        super.onCreate(savedInstanceState)
    }
    override fun onDestroy() {
        super.onDestroy()
        if (valid && !isChangingConfigurations) {
            val owned = snapshotDirectory
            Thread { OfficePrivateFiles.deleteTree(owned) }.start()
        }
    }
}
