"""Проверка и публикация R8 APK всех ABI с постоянной подписью и совместимым universal."""
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys

from release_inventory import write_inventory, verify_inventory
from release_apks import (ABIS, VARIANTS, MAX_APK_BYTES, asset_name, built_apks, verify_native_layout,
                          configured_version, release_identity, release_tag, recognized_release, is_legacy, next_version_code)

ROOT = Path.cwd()
OUTPUT = ROOT / "release-output"
APPID = "com.cryonum.captusbprint"


def call(*args):
    return subprocess.run([str(x) for x in args], check=True, text=True, capture_output=True).stdout


def fingerprint(path):
    tools = Path(os.environ["ANDROID_HOME"]) / "build-tools/36.0.0"
    output = call(tools / "apksigner", "verify", "--verbose", "--print-certs", path)
    signers = re.findall(r"Signer #\d+ certificate SHA-256 digest:\s*([0-9a-fA-F]+)", output)
    if len(signers) != 1:
        raise RuntimeError("Expected exactly one APK signer")
    return signers[0].lower()


def badging(path):
    tools = Path(os.environ["ANDROID_HOME"]) / "build-tools/36.0.0"
    output = call(tools / "aapt", "dump", "badging", path)
    match = re.search(r"package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", output)
    if (not match or match[1] != APPID or "application-debuggable" in output or "sdkVersion:'29'" not in output):
        raise RuntimeError("Invalid release APK identity")
    return int(match[2]), match[3]


def sha(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def expected_certificate():
    value = (ROOT / "config/release-certificate.sha256").read_text().strip().lower()
    if not re.fullmatch("[0-9a-f]{64}", value):
        raise RuntimeError("Invalid pinned certificate")
    return value


def require_published_bridge(previous_build, previous_version):
    """Do not strand A2 clients by switching before both feeds contain the bridge."""
    expected_code = 1000 + previous_build
    for filename, schema in (("android.json", 1), ("android-v2.json", 2)):
        entry = json.loads(call("gh", "api",
            f"repos/alcovaibe/capt-usb-print/contents/updates/{filename}?ref=updates"))
        manifest = json.loads(base64.b64decode(entry["content"]))
        release = manifest.get("release") or {}
        if (manifest.get("schemaVersion") != schema or manifest.get("applicationId") != APPID
                or release.get("versionCode") != expected_code
                or release.get("versionName") != previous_version
                or (schema == 2 and set(release.get("assetSizes", {})) != set(VARIANTS))):
            raise RuntimeError("Publish and verify the legacy bridge in both feeds before switching to SemVer")


def release_tags():
    pages = json.loads(call("gh", "api", "--paginate", "--slurp",
                            "repos/alcovaibe/capt-usb-print/releases?per_page=100"))
    return [release["tag_name"] for page in pages for release in page if not release["draft"]]


def allocate():
    code = next_version_code(ROOT, release_tags())
    with open(os.environ["GITHUB_ENV"], "a") as env:
        print(f"APP_VERSION_CODE={code}", file=env)
    with open(os.environ["GITHUB_OUTPUT"], "a") as outputs:
        print(f"code={code}", file=outputs)
        print(f"build={code - 1000}", file=outputs)


def verify():
    OUTPUT.mkdir(exist_ok=True)
    code = int(os.environ["APP_VERSION_CODE"])
    build = code - 1000
    version = configured_version(ROOT, build)
    expected = expected_certificate()
    apks = built_apks(ROOT / "app/build/outputs/apk/release", signed=True)
    checksums = []
    for variant, apk in apks.items():
        if not 10000 <= apk.stat().st_size <= MAX_APK_BYTES or fingerprint(apk) != expected:
            raise RuntimeError(f"Invalid size or signer: {variant}")
        if badging(apk) != (code, version):
            raise RuntimeError(f"Unexpected release version: {variant}")
        verify_native_layout(apk, variant)
        target = OUTPUT / asset_name(build, variant, version)
        shutil.copyfile(apk, target)
        checksums.append(f"{sha(target)}  {target.name}\n")
    mapping = ROOT / "app/build/outputs/mapping/release/mapping.txt"
    if not mapping.is_file() or mapping.stat().st_size == 0:
        raise RuntimeError("R8 mapping is missing")
    shutil.copyfile(mapping, OUTPUT / "mapping.txt")
    prior = [(release_identity(tag)[0], tag) for tag in release_tags() if recognized_release(tag)]
    if prior:
        previous_build, previous_tag = max(prior)
        _, previous_version = release_identity(previous_tag)
        if not is_legacy(previous_version) and (is_legacy(version) or
                tuple(map(int, version.split("."))) < tuple(map(int, previous_version.split(".")))):
            raise RuntimeError("Refusing to revert semantic release version")
        if is_legacy(previous_version) and not is_legacy(version):
            require_published_bridge(previous_build, previous_version)
        # Select one compatible prior asset, never the first file in a directory.
        metadata = json.loads(call("gh", "release", "view", previous_tag, "--json", "assets"))
        names = {a["name"] for a in metadata["assets"]}
        name = asset_name(previous_build, "x86_64", previous_version)
        if name not in names:
            name = asset_name(previous_build, version=previous_version)
        if name not in names:
            raise RuntimeError("Previous release has no compatible emulator APK")
        directory = ROOT / "upgrade-input"
        directory.mkdir(exist_ok=True)
        call("gh", "release", "download", previous_tag, "--pattern", name, "--dir", directory)
        old_apk = directory / name
        if fingerprint(old_apk) != expected or badging(old_apk)[0] >= code:
            raise RuntimeError("Prior signer/version prevents an in-place upgrade")
        shutil.copyfile(old_apk, directory / "previous.apk")
    sources = ROOT / "release-office-sources/office-corresponding-sources.tar.gz"
    checksum = sources.with_suffix(sources.suffix + ".sha256")
    if not sources.is_file() or not checksum.is_file() or sha(sources) != checksum.read_text().split()[0]:
        raise RuntimeError("Verified corresponding Office source bundle required")
    shutil.copyfile(sources, OUTPUT / sources.name)
    shutil.copyfile(checksum, OUTPUT / checksum.name)
    write_inventory(ROOT, OUTPUT / "dependencies.json",
                    {v: OUTPUT / asset_name(build, v, version) for v in VARIANTS},
                    version, code, OUTPUT / sources.name)
    (OUTPUT / "release-name.txt").write_text(asset_name(build, version=version) + "\n")
    (OUTPUT / "emulator-release-name.txt").write_text(asset_name(build, "x86_64", version) + "\n")
    (OUTPUT / "SHA256SUMS.txt").write_text("".join(checksums))
    print("Verified signed R8 APKs:", ", ".join(VARIANTS))


def require_emulator_upgrades(output):
    """Do not publish if either Android runtime or its upgrade evidence is missing."""
    reports = []
    for api in ("36", "37.2"):
        sdk = output / f"emulator-sdk-{api}.txt"
        report = output / f"upgrade-check-api-{api}.txt"
        if not sdk.is_file() or sdk.read_text().strip() != api:
            raise RuntimeError(f"Exact emulator SDK {api} not verified")
        if not report.is_file() or not report.read_text().startswith(f"PASS: API {api} "):
            raise RuntimeError(f"Emulator upgrade check missing for API {api}")
        reports.append(report.read_text())
    (output / "upgrade-check.txt").write_text("PASS: verified Android API 36 and 37.2.\n" + "".join(reports))


def release_notes(root, version, build):
    """Render the reviewed changelog for this version, including build-specific additions."""
    release_tag(build, version)
    notes_dir = root / "docs" / "releases"
    specific = notes_dir / f"{version}+build.{build}.md"
    source = specific if specific.is_file() else notes_dir / f"{version}.md"
    body = source.read_text(encoding="utf-8").strip()
    if not body.startswith(f"# {version}\n") or not body.partition("\n")[2].strip():
        raise ValueError(f"Missing or mismatched release notes for {version}")
    return (f"CAPT USB Print {version} · Сборка {build}\n\n" + body.partition("\n")[2].strip() +
            "\n\nДля обновления установите APK поверх подписанной версии без удаления данных. "
            "Android 10 и новее. Доступны arm64-v8a, armeabi-v7a, x86_64 и универсальный APK. "
            "Исходники движка Office приложены к выпуску.\n")


def publish():
    code = int(os.environ["APP_VERSION_CODE"])
    build = code - 1000
    if next_version_code(ROOT, release_tags()) != code:
        raise RuntimeError("Published builds changed during signing")
    version = configured_version(ROOT, build)
    tag = release_tag(build, version)
    require_emulator_upgrades(OUTPUT)
    expected = expected_certificate()
    sums = dict(line.split("  ", 1)[::-1] for line in (OUTPUT / "SHA256SUMS.txt").read_text().splitlines())
    apks = [OUTPUT / asset_name(build, variant, version) for variant in VARIANTS]
    if set(sums) != {apk.name for apk in apks}:
        raise RuntimeError("Incomplete APK checksums")
    for variant, apk in zip(VARIANTS, apks):
        if sha(apk) != sums[apk.name] or fingerprint(apk) != expected or badging(apk) != (code, version):
            raise RuntimeError("APK changed since verification")
        verify_native_layout(apk, variant)
    if subprocess.run(["gh", "release", "view", tag], capture_output=True).returncode == 0:
        raise RuntimeError("Signed tag already exists; refusing to overwrite assets")
    sources = OUTPUT / "office-corresponding-sources.tar.gz"
    checksum = sources.with_suffix(sources.suffix + ".sha256")
    if sha(sources) != checksum.read_text().split()[0]:
        raise RuntimeError("Source bundle changed")
    manifest = OUTPUT / "dependencies.json"
    verify_inventory(ROOT, manifest, os.environ["INVENTORY_SHA256"],
                     dict(zip(VARIANTS, apks)), version, code, sources)
    notes = release_notes(ROOT, version, build)
    note_path = OUTPUT / "notes.md"
    note_path.write_text(notes)
    call("gh", "release", "create", tag, *apks, sources, checksum, manifest, OUTPUT / "SHA256SUMS.txt",
         "--target", os.environ["GITHUB_SHA"], "--title", f"CAPT USB Print {version} · build {build}",
         "--notes-file", note_path, "--latest=true")
    print("PUBLISHED:", call("gh", "release", "view", tag, "--json", "url", "--jq", ".url").strip())


if __name__ == "__main__":
    commands = {"allocate": allocate, "verify": verify, "publish": publish}
    if len(sys.argv) != 2 or sys.argv[1] not in commands:
        raise SystemExit("Usage: python3 tools/signed-release.py allocate|verify|publish")
    commands[sys.argv[1]]()
