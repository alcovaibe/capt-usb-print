"""Cross-check release inputs and packaged bytes, including AGP's symbol stripping."""
import hashlib
import json
import os
from pathlib import Path
import re
import xml.etree.ElementTree as ET
import zipfile

from release_apks import ABIS, VARIANTS, verify_native_layout

CAPT_LIBRARIES = {"libcapt_hiscoa.so", "libcapt_office_limits.so", "libcapt_office_sandbox.so"}


def sha(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def entry_sha(apk, name):
    with apk.open(name) as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def dependency_licenses(path, cache):
    # For example, listenablefuture declares its license in guava-parent.
    # Gradle resolved the parent already. Do not fetch a different POM over the network.
    inherited = []
    for _ in range(8):
        pom = ET.parse(path)
        licenses = [item.text.strip() for item in pom.findall("./{*}licenses/{*}license/{*}name")
                    if item.text and item.text.strip()]
        if licenses:
            return licenses, inherited
        parts = [pom.findtext("./{*}parent/{*}" + key, "").strip()
                 for key in ("groupId", "artifactId", "version")]
        if not all(re.fullmatch(r"[A-Za-z0-9_][A-Za-z0-9._+-]*", part) for part in parts):
            break
        matches = list(cache.joinpath(*parts).glob(f"*/{parts[1]}-{parts[2]}.pom"))
        if len(matches) != 1:
            break
        path = matches[0]
        inherited.append({"module": ":".join(parts), "sha256": sha(path)})
    raise ValueError(f"Review missing or ambiguous license in POM for {path.name}")


def release_inputs(directory, cache=None):
    if cache is None:
        home = Path(os.getenv("GRADLE_USER_HOME") or Path.home() / ".gradle")
        cache = home / "caches/modules-2/files-2.1"
    result = []
    for row in (directory / "index.tsv").read_text().splitlines():
        module, file, digest, metadata = row.split("\t")
        if (not re.fullmatch(r"[A-Za-z0-9._+-]+:[A-Za-z0-9._+-]+:[A-Za-z0-9._+-]+", module)
                or not re.fullmatch("[0-9a-f]{64}", digest) or metadata != module.replace(":", "_") + ".pom"):
            raise ValueError(f"Invalid release dependency {module}")
        licenses, parents = dependency_licenses(directory / metadata, cache)
        result.append({"module": module, "file": file, "sha256": digest, "licenses": licenses,
                       "pomSha256": sha(directory / metadata), "licenseParents": parents})
    if not result:
        raise ValueError("Missing release classpath")
    return result


def apk_inventory(apk, variant, lock, fonts, version, root=None):
    """Match the signed file to the reviewed lock and, during build, the native inputs."""
    verify_native_layout(apk, variant)
    abis = list(ABIS) if variant == "universal" else [variant]
    result = {"file": apk.name, "sha256": sha(apk), "abis": abis, "native": []}
    with zipfile.ZipFile(apk) as archive:
        names = archive.namelist()
        if len(set(names)) != len(names):
            raise ValueError("Duplicate APK entries")
        for abi in abis:
            notices = f"assets/office-licenses/{abi}/"
            if json.loads(archive.read(notices + "source-lock.json")) != lock:
                raise ValueError(f"Wrong Office revision for {abi}")
            sources = json.loads(archive.read(notices + "source-inputs.json"))
            if (sources.get("upstream") != lock or not sources.get("externalArchives")
                    or not sources.get("unpackedComponents")):
                raise ValueError(f"Wrong Office source inputs for {abi}")
            if root:
                for name in ("source-inputs.json", "LICENSE", "CAPT-COPYING", "ndk/NOTICE.toolchain"):
                    source = root / "office-engine" / notices / name
                    if not source.stat().st_size or sha(source) != entry_sha(archive, notices + name):
                        raise ValueError(f"Packaged Office notice differs from input: {abi}/{name}")
            runtime = json.loads(archive.read(notices + "native-runtime.json"))
            if runtime["abi"] != abi or runtime["ndkVersion"] != lock["ndk"]:
                raise ValueError(f"Wrong native metadata for {abi}")
            libraries = {lib["file"]: lib["preStripSha256"] for lib in runtime["libraries"]}
            if (not {"liblo-native-code.so", "libc++_shared.so"} <= libraries.keys()
                    or set(libraries) & CAPT_LIBRARIES or len(libraries) != len(runtime["libraries"])):
                raise ValueError(f"Invalid Office libraries for {abi}")
            expected = set(libraries) | CAPT_LIBRARIES
            if {n for n in names if n.startswith(f"lib/{abi}/") and n.endswith(".so")} != {
                    f"lib/{abi}/{name}" for name in expected}:
                raise ValueError(f"Unexpected native contents for {abi}")
            for name in sorted(expected):
                if Path(name).name != name or not name.endswith(".so"):
                    raise ValueError("Invalid native entry")
                path = f"lib/{abi}/{name}"
                packaged = entry_sha(archive, path)
                if root:
                    # A post-strip digest cannot be compared to an unstripped input.
                    directory = root / "app/build/intermediates/stripped_native_libs/release"
                    files = list(directory.glob("*/out/" + path))
                    if len(files) != 1 or sha(files[0]) != packaged:
                        raise ValueError(f"Packaged library differs from AGP output: {path}")
                    if name in libraries and sha(root / "office-engine/jniLibs" / abi / name) != libraries[name]:
                        raise ValueError(f"Pre-strip input changed: {path}")
                if name in CAPT_LIBRARIES:
                    component, license_file = version, "CAPT-COPYING"
                elif name == "libc++_shared.so":
                    component, license_file = lock["ndk"], "ndk/NOTICE.toolchain"
                else:
                    component, license_file = lock["tag"], "LICENSE"
                record = {"path": path, "sha256": packaged, "version": component,
                          "license": notices + license_file,
                          "licenseSha256": entry_sha(archive, notices + license_file)}
                if name in libraries:
                    record["preStripSha256"] = libraries[name]
                result["native"].append(record)
        prefix = "assets/unpack/user/fonts/"
        if {n for n in names if n.startswith(prefix) and not n.endswith("/")} != {
                prefix + font["file"] for font in fonts}:
            raise ValueError("Font set differs from reviewed configuration")
        for font in fonts:
            if entry_sha(archive, prefix + font["file"]) != font["sha256"]:
                raise ValueError(f"Wrong packaged font: {font['file']}")
    return result


def inventory(root, apks, version, code, inputs, sources=None, check_build=True):
    lock = json.loads((root / "config/office/libreoffice.json").read_text())
    font_lock = json.loads((root / "config/office-fonts.json").read_text())
    if (lock["status"] != "required-android-runtime" or set(lock["abis"]) != set(ABIS)
            or font_lock["upstream"] != lock["commit"] or set(apks) != set(VARIANTS)):
        raise ValueError("Expected the pinned Office runtime for all supported ABIs")
    fonts = [{k: row[k] for k in ("file", "version", "license", "sha256")} for row in font_lock["fontFiles"]]
    result = {"schema": 1, "versionName": version, "versionCode": code, "office": lock, "fonts": fonts,
              "preR8RuntimeInputs": inputs, "apks": {}}
    if sources:
        result["officeSources"] = {"file": sources.name, "sha256": sha(sources)}
    for variant, path in apks.items():
        result["apks"][variant] = apk_inventory(path, variant, lock, fonts, version, root if check_build else None)
    all_libs = result["apks"]["universal"]["native"]
    for abi in ABIS:
        if result["apks"][abi]["native"] != [n for n in all_libs if n["path"].startswith(f"lib/{abi}/")]:
            raise ValueError(f"Universal and {abi} native libraries differ")
    return result


def write_inventory(root, target, apks, version, code, sources=None):
    inputs = release_inputs(root / "app/build/release-inputs")
    data = inventory(root, apks, version, code, inputs, sources)
    target.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n")


def verify_inventory(root, target, expected, apks, version, code, sources):
    if sha(target) != expected:
        raise ValueError("Inventory changed after signing")
    saved = json.loads(target.read_text())
    if saved != inventory(root, apks, version, code, saved["preR8RuntimeInputs"], sources, check_build=False):
        raise ValueError("Release no longer matches the signed-build inventory")
