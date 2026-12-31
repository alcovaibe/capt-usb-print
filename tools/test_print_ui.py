"""Static contracts for native print controls. Does not emulate Android rendering."""
import unittest
from pathlib import Path
from xml.etree import ElementTree as ET


ROOT = Path(__file__).resolve().parents[1] / "app/src/main"
APP = ROOT / "java/com/cryonum/captusbprint"


def source(name):
    return (APP / (name + ".kt")).read_text(encoding="utf-8")


class PrintUiTests(unittest.TestCase):
    def test_back_navigation(self):
        for screen in ("MainActivity", "DocumentActivity", "queue/PrintQueueActivity"):
            code = source(screen)
            self.assertIn(": ComponentActivity()", code)
            self.assertIn("PageBack(this)", code)
            self.assertNotIn("override fun onBackPressed(", code)
        back = source("PageBack")
        self.assertIn("onBackPressedDispatcher.addCallback(owner, callback)", back)
        self.assertIn("callback.isEnabled = show", back)

    def test_theme_and_icons(self):
        for folder, expected in [
            ("values", ["#FAFAFC", "#FFFFFF", "#171B22", "#555D68", "#155AB5", "#FFFFFF"]),
            ("values-night", ["#15181D", "#20252C", "#E7EBF0", "#B9C1CB", "#A9C7FA", "#15181D"]),
        ]:
            colors = {node.get("name"): node.text for node in ET.parse(ROOT / "res" / folder / "colors.xml").getroot()}
            keys = ("background", "surface", "ink", "muted", "primary", "on_primary")
            self.assertEqual([colors["ui_" + key] for key in keys], expected)
        for icon in (ROOT / "res/drawable").glob("ui_ic_*.xml"):
            vector = ET.parse(icon).getroot()
            for dim in ("width", "height"):
                self.assertEqual(vector.get("{http://schemas.android.com/apk/res/android}" + dim), "24dp", icon)

    def test_settings_displays_build_version(self):
        main = source("MainActivity")
        self.assertIn("R.string.rd_version_value, getString(R.string.app_name)", main)
        self.assertIn("BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE", main)
        strings = ET.parse(ROOT / "res/values/strings.xml").getroot()
        self.assertEqual(strings.find("./string[@name='rd_version_value']").text,
                         "%1$s %2$s(%3$d)")

    def test_main_admission_is_empty_and_never_starts_service(self):
        main = source("MainActivity")
        self.assertIn("live == 0 && ready", main)
        self.assertIn("QueuePhase.OUTCOME_UNKNOWN && !it.outcomeReviewed", main)
        self.assertIn("resumeAfterInspection(false, usb.deviceName, epoch, emptySet(), emptySet())", main)
        self.assertNotIn("PrintQueueService", main)
        self.assertNotIn("clearPrinter(", main)

    def test_apply_and_navigation_are_not_print_commands(self):
        document = source("DocumentActivity")
        self.assertIn("R.string.rd_apply, true) { settingsPage(false) }", document)
        navigation = document.split("private fun settingsPage(", 1)[1].split("private fun showMenu(", 1)[0]
        refresh = document.split("private val refreshFirst = Runnable {", 1)[1].split("\n    }", 1)[0]
        preview = document.split("private fun requestPreview(", 1)[1].split("\n    }", 1)[0]
        self.assertIn("refreshFirst.run()", navigation)
        self.assertIn("requested?.let(::firstOutput)", refresh)
        self.assertIn("requestPreview(first)", refresh)
        self.assertIn("source.renderLayoutPreview(", preview)
        for stage in (navigation, refresh, preview):
            for forbidden in ("confirmPrint(", "confirmTestPrint(", "activate(", "enqueue(",
                              "enqueueChecked(", "startService(", "startForegroundService(", "performClick("):
                self.assertNotIn(forbidden, stage)
        self.assertIn("print.isEnabled = previewReady && !copying && !editing", document)

    def test_import_never_persists_provider_permissions(self):
        for screen in ("DocumentActivity", "SelectedDocument", "office/OfficePreviewPreparation"):
            code = source(screen)
            self.assertNotIn("takePersistableUriPermission(", code)
            self.assertNotIn("releasePersistableUriPermission(", code)

    def test_pdf_renderer_only_runs_in_a_private_isolated_service(self):
        android = "{http://schemas.android.com/apk/res/android}"
        services = ET.parse(ROOT / "AndroidManifest.xml").findall("./application/service")
        service, = [s for s in services if s.get(android + "name") == ".document.PdfRenderService"]
        self.assertEqual(service.get(android + "isolatedProcess"), "true")
        self.assertEqual(service.get(android + "exported"), "false")
        self.assertIn("check(Process.isIsolated())", source("document/PdfRenderService"))
        for path in APP.rglob("*.kt"):
            if path.name != "PdfRenderService.kt":
                self.assertNotRegex(path.read_text(encoding="utf-8"), r"\bPdfRenderer\s*\(", str(path))

    def test_paper_turn_and_unknown_outcome(self):
        queue = source("queue/PrintQueueActivity")
        self.assertIn("isEnabled = available && !turn", queue)
        self.assertLess(queue.index("turn && check?.isChecked != true"), queue.index("resumeAfterInspection("))
        self.assertIn("isSaveEnabled = false", queue)
        inspection = queue.split("private fun showInterruption(", 1)[1].split("private fun turnover(", 1)[0]
        self.assertIn("connection()", inspection)
        self.assertNotIn("PrintQueueService", inspection)
        self.assertNotIn("resumeAfterInspection", inspection)
        self.assertIn("R.string.rd_cancel_hint", queue)

    def test_office_acknowledgement_is_required(self):
        office = source("office/OfficePreviewActivity")
        self.assertIn("print.isEnabled = allowQueue && visible && review == OfficeReview.READY", office)
        self.assertIn("acknowledge.isChecked = false", office)
        self.assertIn("if (officeKind.spreadsheet) body.addView(options", office)

    def test_keyboard_and_scroll(self):
        manifest = ET.parse(ROOT / "AndroidManifest.xml")
        android = "{http://schemas.android.com/apk/res/android}"
        by_name = {a.get(android + "name"): a for a in manifest.findall("./application/activity")}
        for name in (".DocumentActivity", ".office.OfficeDocumentActivity"):
            self.assertEqual(by_name[name].get(android + "windowSoftInputMode"), "adjustResize")
        for activity in ("DocumentActivity", "office/OfficePreviewActivity"):
            self.assertIn("WindowInsetsCompat.Type.ime()", source(activity))
            self.assertIn("ScrollView(this)", source(activity))
