import importlib.util
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

TOOLS = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("signed_release", TOOLS / "signed-release.py")
signed_release = importlib.util.module_from_spec(spec)
spec.loader.exec_module(signed_release)


class EmulatorCiTest(unittest.TestCase):
    def test_notes_are_versioned_and_do_not_claim_unverified_results(self):
        root = TOOLS.parent
        version = (root / "config/release-version.txt").read_text().strip()
        self.assertIn(f"{version} · Сборка 999", signed_release.release_notes(root, version, 999))
        with tempfile.TemporaryDirectory() as td:
            notes = Path(td) / "docs" / "releases"
            notes.mkdir(parents=True)
            file = notes / "0.1.4.md"
            with self.assertRaises(FileNotFoundError):
                signed_release.release_notes(Path(td), "0.1.4", 371)
            file.write_text("# 0.1.3\nOld notes")
            with self.assertRaises(ValueError):
                signed_release.release_notes(Path(td), "0.1.4", 371)
            file.write_text("# 0.1.4\nChange A")
            self.assertIn("Change A", signed_release.release_notes(Path(td), "0.1.4", 371))
            (notes / "0.1.4+build.371.md").write_text("# 0.1.4\nChange B")
            self.assertIn("Change B", signed_release.release_notes(Path(td), "0.1.4", 371))

    def check_sdk(self, expected, actual, full):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            adb = root / "adb"
            adb.write_text('#!/bin/bash\ncase "$3" in\nro.build.version.sdk) echo "$ACTUAL_API";;\nro.build.version.sdk_full) echo "$ACTUAL_FULL";;\n*) exit 1;;\nesac\n')
            adb.chmod(0o755)
            report = root / "sdk.txt"
            report.write_text("stale\n")
            env = dict(os.environ, PATH=td + os.pathsep + os.environ["PATH"],
                       ACTUAL_API=actual, ACTUAL_FULL=full)
            result = subprocess.run(["bash", str(TOOLS / "check-emulator-sdk.sh"), expected, str(report)],
                                    env=env, capture_output=True, text=True)
            return result.returncode, report.read_text().strip() if report.exists() else None

    def test_api_29_and_36_still_work(self):
        for api in ("29", "36"):
            self.assertEqual(self.check_sdk(api, api, ""), (0, api))

    def test_api_37_2_requires_exact_minor(self):
        self.assertEqual(self.check_sdk("37.2", "37", "37.2"), (0, "37.2"))
        for full in ("", "37", "37.0", "37.1", "37.3"):
            with self.subTest(full=full):
                self.assertEqual(self.check_sdk("37.2", "37", full), (2, None))
        self.assertEqual(self.check_sdk("37.2", "36", "37.2"), (2, None))

    def test_release_requires_both_independent_upgrade_reports(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            (root / "emulator-sdk-36.txt").write_text("36\n")
            (root / "upgrade-check-api-36.txt").write_text("PASS: API 36 fixture\n")
            with self.assertRaisesRegex(RuntimeError, "37.2"):
                signed_release.require_emulator_upgrades(root)
            (root / "emulator-sdk-37.2.txt").write_text("37.0\n")
            (root / "upgrade-check-api-37.2.txt").write_text("PASS: API 37.2 fixture\n")
            with self.assertRaisesRegex(RuntimeError, "37.2"):
                signed_release.require_emulator_upgrades(root)
            (root / "emulator-sdk-37.2.txt").write_text("37.2\n")
            (root / "upgrade-check-api-37.2.txt").write_text("PASS: API 36 fixture\n")
            with self.assertRaisesRegex(RuntimeError, "37.2"):
                signed_release.require_emulator_upgrades(root)
            self.assertFalse((root / "upgrade-check.txt").exists())
            (root / "upgrade-check-api-37.2.txt").write_text("PASS: API 37.2 fixture\n")
            signed_release.require_emulator_upgrades(root)
            self.assertIn("verified Android API 36 and 37.2", (root / "upgrade-check.txt").read_text())

    def test_failed_upgrade_never_writes_pass(self):
        with tempfile.TemporaryDirectory() as td:
            root = Path(td)
            (root / "tools").mkdir()
            (root / "release-output").mkdir()
            (root / "tools/check-emulator-sdk.sh").write_text("echo 37.2 > \"$2\"\n")
            output = root / "release-output"
            (output / "emulator-release-name.txt").write_text("app.apk\n")
            (output / "app.apk").write_bytes(b"fixture")
            (output / "upgrade-check-api-37.2.txt").write_text("PASS: API 37.2 stale\n")
            (output / "upgrade-check.txt").write_text("PASS: stale\n")
            adb = root / "adb"
            adb.write_text("#!/bin/bash\nexit 1\n")
            adb.chmod(0o755)
            env = dict(os.environ, PATH=td + os.pathsep + os.environ["PATH"])
            result = subprocess.run(["bash", str(TOOLS / "emulator-upgrade-check.sh"), "37.2"],
                                    cwd=root, env=env, capture_output=True, text=True)
            self.assertNotEqual(result.returncode, 0)
            self.assertFalse((output / "upgrade-check-api-37.2.txt").exists())
            self.assertFalse((output / "upgrade-check.txt").exists())
