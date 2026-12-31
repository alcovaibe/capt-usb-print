"""Offline release checks. The ZIP fixtures contain no executable code or credentials."""
import hashlib
import json
from pathlib import Path
import re
import tempfile
import unittest
import zipfile

import yaml

from release_apks import ABIS, VARIANTS, next_version_code
from release_inventory import (CAPT_LIBRARIES, release_inputs, sha, verify_inventory, write_inventory)

ROOT = Path(__file__).resolve().parents[1]


def verify_action_refs(node):
    if isinstance(node, dict):
        for key, value in node.items():
            if isinstance(key, str) and key.lower() == "uses":
                if not isinstance(value, str) or not re.fullmatch(
                    r"(?:\./[\w./-]+|[\w.-]+/[\w./-]+@[0-9a-f]{40})", value
                ) or ".." in value.split("/"):
                    raise ValueError(f"Pin external action to a full commit: {value}")
            verify_action_refs(value)
    elif isinstance(node, list):
        for value in node:
            verify_action_refs(value)


class SupplyTest(unittest.TestCase):
    def test_external_actions_are_pinned_in_every_workflow(self):
        for workflow in (ROOT / ".github/workflows").iterdir():
            if workflow.suffix in {".yml", ".yaml"}:
                with self.subTest(path=workflow.name):
                    verify_action_refs(yaml.safe_load(workflow.read_text()))
        for reference in ("actions/checkout@v4", "actions/cache/save@main", "vendor/action@123abc",
                          "org/project/.github/workflows/build.yml@latest", "./../untrusted"):
            with self.assertRaises(ValueError):
                verify_action_refs({"jobs": {"check": {"steps": [{"uses": reference}]}}})

    def test_release_floor_and_monotonic_rebuilds(self):
        previous = ["v0.1.4+build.379", "v0.1.0-a2-signed.build.121", "other"]
        self.assertEqual(next_version_code(ROOT, previous), 1389)
        self.assertEqual(next_version_code(ROOT, previous + ["v0.1.5+build.389"]), 1390)
        self.assertEqual(next_version_code(ROOT, previous + ["v0.1.5+build.400"]), 1401)
        with self.assertRaises(ValueError):
            next_version_code(ROOT, ["v0.1.5+build.999999999"])


class InventoryTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        config = self.root / "config"
        (config / "office").mkdir(parents=True)
        self.lock = {"commit": "a" * 40, "tag": "fixture", "ndk": "29", "abis": dict.fromkeys(ABIS),
                     "status": "required-android-runtime"}
        (config / "office/libreoffice.json").write_text(json.dumps(self.lock))
        self.font = {"file": "fixture.ttf", "version": "1", "license": "test",
                     "sha256": hashlib.sha256(b"font").hexdigest()}
        (config / "office-fonts.json").write_text(json.dumps(
            {"upstream": self.lock["commit"], "fontFiles": [self.font]}))
        self.inputs = self.root / "app/build/release-inputs"
        self.inputs.mkdir(parents=True)
        (self.inputs / "index.tsv").write_text("org:fixture:1\tx.jar\t" + "b" * 64 + "\torg_fixture_1.pom\n")
        (self.inputs / "org_fixture_1.pom").write_text(
            '<project xmlns="urn:maven"><licenses><license><name>Test</name></license></licenses></project>')
        self.target = self.root / "dependencies.json"
        self.sources = self.root / "source.tar.gz"
        self.sources.write_bytes(b"sources")
        self.apks = {name: self.root / (name + ".apk") for name in VARIANTS}
        self.stripped = self.root / "app/build/intermediates/stripped_native_libs/release/strip/out"
        for variant in VARIANTS:
            self.package(variant)

    def package(self, variant, lock=None, extra=False, font=b"font"):
        with zipfile.ZipFile(self.apks[variant], "w") as archive:
            archive.writestr("assets/unpack/user/fonts/fixture.ttf", font)
            for abi in ABIS if variant == "universal" else [variant]:
                prefix = "assets/office-licenses/" + abi + "/"
                for name in ("LICENSE", "CAPT-COPYING", "ndk/NOTICE.toolchain"):
                    archive.writestr(prefix + name, b"fixture")
                archive.writestr(prefix + "source-lock.json", json.dumps(lock or self.lock))
                libs = []
                for name in {"liblo-native-code.so", "libc++_shared.so"} | CAPT_LIBRARIES:
                    if name not in CAPT_LIBRARIES:
                        source = self.root / "office-engine/jniLibs" / abi / name
                        source.parent.mkdir(parents=True, exist_ok=True)
                        source.write_bytes(b"before strip")
                        libs.append({"file": name, "preStripSha256": sha(source)})
                    path = f"lib/{abi}/{name}"
                    output = self.stripped / path
                    output.parent.mkdir(parents=True, exist_ok=True)
                    output.write_bytes(b"after strip")
                    archive.writestr(path, output.read_bytes())
                archive.writestr(prefix + "native-runtime.json",
                                 json.dumps({"abi": abi, "ndkVersion": "29", "libraries": libs}))
                if extra:
                    archive.writestr(f"lib/{abi}/unexpected.so", b"unknown")

    def record(self):
        write_inventory(self.root, self.target, self.apks, "0.1.5", 1389, self.sources)

    def test_all_abis_and_handoff(self):
        self.record()
        data = json.loads(self.target.read_text())
        self.assertEqual(len(data["apks"]["universal"]["native"]), 15)
        self.assertEqual(data["preR8RuntimeInputs"][0]["licenses"], ["Test"])
        args = (self.root, self.target, sha(self.target), self.apks, "0.1.5", 1389, self.sources)
        verify_inventory(*args)
        self.sources.write_bytes(b"changed")
        with self.assertRaises(ValueError):
            verify_inventory(*args)
        self.target.write_text("{}")
        with self.assertRaisesRegex(ValueError, "Inventory changed"):
            verify_inventory(*args)

    def test_wrong_abi_inputs_or_unreviewed_libraries_stop_packaging(self):
        for case in (dict(lock=dict(self.lock, commit="b" * 40)), dict(extra=True), dict(font=b"modified")):
            with self.subTest(case=case):
                self.package("x86_64", **case)
                with self.assertRaises(ValueError):
                    self.record()

    def test_different_pre_or_post_strip_bytes_stop_packaging(self):
        for location in (self.stripped / "lib", self.root / "office-engine/jniLibs"):
            with self.subTest(location=location):
                path = location / ABIS[0] / "liblo-native-code.so"
                original = path.read_bytes()
                path.write_bytes(b"changed")
                with self.assertRaises(ValueError):
                    self.record()
                path.write_bytes(original)

    def test_missing_license_rejected(self):
        (self.inputs / "org_fixture_1.pom").write_text("<project/>")
        with self.assertRaisesRegex(ValueError, "license"):
            release_inputs(self.inputs)
