#!/usr/bin/env python3
"""Regression guard for manual, read-only sharing and durable USB markers."""
import re
from pathlib import Path

root = Path("app/src/main/java/com/cryonum/captusbprint")
main = (root / "MainActivity.kt").read_text()
screens = {
    "MainActivity.kt": "button(getString(R.string.support_report_share))",
    "DocumentActivity.kt": "setOnClickListener",
    "queue/PrintQueueActivity.kt": "setOnClickListener",
    "office/OfficePreviewActivity.kt": "setOnClickListener",
}
for path, button in screens.items():
    screen = (root / path).read_text()
    assert screen.count("R.string.support_report_share") == 1, path
    without_imports = re.sub(r"^import .*SupportReportExport$", "", screen, flags=re.MULTILINE)
    assert without_imports.count("SupportReportExport") == 1, path
    assert button + " { SupportReportExport.share(this@" + Path(path).stem + ") }" in screen, path
for path in root.rglob("*"):
    if path.suffix not in (".kt", ".java"):
        continue
    source = path.read_text()
    name = path.relative_to(root).as_posix()
    assert "MANUAL_SNAPSHOT" not in source, "Export must not mutate history"
    assert "org.telegram" not in source and "startActivity(telegram)" not in source
    if name not in screens and name != "SupportReportExport.kt":
        assert "SupportReportExport" not in source, path
    if name != "SupportReportExport.kt":
        assert "Intent.createChooser(" not in source and "QueueReportBundle.capture(" not in source, path
        assert not re.search(r"putExtra\s*\(\s*Intent.EXTRA_STREAM", source), path
        if name == "DocumentActivity.kt":  # An incoming document, never an outbound intent.
            incoming = "intent?.action == Intent.ACTION_SEND"
            assert incoming in source and "Intent.ACTION_SEND" not in source.replace(incoming, ""), path
        else:
            assert "Intent.ACTION_SEND" not in source, path

share = (root / "SupportReportExport.kt").read_text()
assert share.count("Intent(Intent.ACTION_SEND)") == share.count("Intent.createChooser(") == 1
assert share.count("QueueReportBundle.capture(") == 1
assert share.count("send(activity,") == 1
assert re.search(r"CaptUi.action\(c, R.string.support_report_send, true, R.drawable.ui_ic_share\) \{\s*dialog.dismiss\(\)\s*send\(activity, export.file\)\s*\}", share)
assert "dialog.setOnCancelListener { export.file.delete() }" in share
assert "setGravity(Gravity.BOTTOM)" in share
assert share.count("putExtra(Intent.EXTRA_STREAM, uri)") == 1
assert share.count("FLAG_GRANT_READ_URI_PERMISSION") == 1 and "FLAG_GRANT_WRITE_URI_PERMISSION" not in share
assert "FileProvider.getUriForFile(" in share and 'type = "application/json"' in share
assert "Intent.EXTRA_TEXT" not in share and "Intent.ACTION_SEND_MULTIPLE" not in share
assert "shareAfterScan" not in main and "shareOnComplete" not in main
assert "permissionSharePending" not in main
assert 'recordEvent("PrintTestPage"' in main
assert 'recordEvent("CancelTestPage", "requested"' in main
assert 'recordEvent("PrepareTestPage"' in main
assert 'R.string.printer_diagnostics' in main and 'PrinterDiagnostics.run(' in main
for old_button in ("probe_capt_status", "probe_capt_extended_status", "probe_capt_input_status", "probe_capt_printer_info"):
    assert f'R.string.{old_button}' not in main
session = Path("app/src/main/java/com/cryonum/captusbprint/core/CaptDiagnosticSession.kt").read_text()
for query in ("GetBasicStatus", "GetExtendedStatus", "GetInputStatus", "GetPrinterInfo"):
    assert query in session
assert 'recordEvent("PrinterDiagnostics"' in main
# Internal app navigation (e.g. to DocumentActivity) is intentionally allowed.
assert "saveDiagnosticSnapshot()" in main and "restoreDiagnosticEvents()" in main
assert 'File(filesDir, "capt-diagnostic-latest.json")' in main
print("Manual-only JSON export guard passed.")


attempt = (root / "FirstPdfPrintAttempt.kt").read_text()
assert "Intent.ACTION_SEND" not in attempt
assert "USB_ATTEMPT_STARTED" in attempt and "automaticRetry" in attempt
assert attempt.index('persist("USB_ATTEMPT_STARTED")') < attempt.index("CaptPdfPrintEngine.run(")
# Stage C batch report shares the SAME explicit button, with no implicit send.
batch = Path("app/src/main/java/com/cryonum/captusbprint/PdfBatchPrintAttempt.kt").read_text()
batch_engine = Path("app/src/main/java/com/cryonum/captusbprint/usb/CaptPdfBatchPrintEngine.kt").read_text()
assert "Intent.ACTION_SEND" not in batch and "Intent.createChooser(" not in batch
assert "USB_ATTEMPT_STARTED" in batch and "automaticRetry" in batch
assert batch.index('persist("USB_ATTEMPT_STARTED")') < batch.index("CaptPdfBatchPrintEngine.run(")
document_engine = Path("app/src/main/java/com/cryonum/captusbprint/usb/CaptDocumentPrintEngine.kt").read_text()
assert "OfflinePdfHiscoaPreparation.MAX_COMPRESSED_PAGE_BYTES" in document_engine
assert "if (number == 1 && totalPages > 1)" in document_engine
print("PDF batch explicit-sharing and USB-marker guards passed.")


queue = Path("app/src/main/java/com/cryonum/captusbprint/queue/PrintQueueRuntime.kt").read_text()
assert "Intent.ACTION_SEND" not in queue
assert queue.index('report("USB_ATTEMPT_STARTED")') < queue.index('result = CaptDocumentPrintEngine.run(')
assert 'START_NOT_STICKY' in Path("app/src/main/java/com/cryonum/captusbprint/queue/PrintQueueService.kt").read_text()
print("Queue durable-marker and no-automatic-replay guards passed.")


bundle = (root / "queue/QueueReportBundle.kt").read_text()
for private_source in ("source.bin", "page-$", "resume.json", "manual-recovery.json", "ZipOutputStream"):
    assert private_source not in bundle, private_source
assert "PrintQueueRuntime.reportFile(record.id)" in bundle
assert "QueueSessionJournal.files(context)" in bundle
assert "LocalCrashJournal.files(context)" in bundle
assert "SystemPrintDiagnostics.record(" not in bundle and "PrintAttempts.record(" not in bundle
assert "PrintAttempts.snapshot(context)" in bundle and "SystemPrintDiagnostics.file(context)" in bundle
assert 'put("documentDataIncluded", false)' in bundle and 'put("snapshotOnly", true)' in bundle
assert "ARCHIVE" in bundle and "currentAttempt" in bundle and "omittedReports" in bundle
print("One explicit-only JSON export on all screens. Snapshot reads diagnostic artifacts only.")

# System routing/intake never opens sharing or sends its source through PrintManager.
for path in Path("app/src/main/java/com/cryonum/captusbprint/printservice").glob("*.kt"):
    source = path.read_text()
    assert "Intent.ACTION_SEND" not in source and "Intent.createChooser(" not in source
    assert "PrintManager" not in source, "System input must not loop back into system printing"
print("System-print report sharing is explicit-only and intake cannot self-route.")
