#!/usr/bin/env python3
"""Проверить архитектуры всех release APK и сохранить фактические измерения размеров."""
from pathlib import Path
import subprocess
import sys
from release_apks import built_apks, verify_native_layout
from release_inventory import write_inventory

root = Path(__file__).resolve().parents[1]
apks = built_apks(root / "app/build/outputs/apk/release", signed=False)
write_inventory(root, root / "office-release-dependencies.json", apks,
                (root / "config/release-version.txt").read_text().strip(),
                int((root / "config/release-code.txt").read_text().strip()))
for variant, apk in apks.items():
    verify_native_layout(apk, variant)
    subprocess.run([sys.executable, str(root / "tools/measure-office-probe-apk.py"), str(apk),
                    f"office-release-{variant}-apk-size.json"], check=True)
mapping = root / "app/build/outputs/mapping/release/mapping.txt"
if not mapping.is_file() or mapping.stat().st_size == 0:
    raise RuntimeError("Release R8 mapping is missing")
print("CAPT_R8_ABI_RELEASE_LAYOUT_PASSED")
