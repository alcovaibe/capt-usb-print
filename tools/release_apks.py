"""Имена и состав автономных APK: три ABI и универсальный файл для старых загрузчиков."""
from pathlib import Path
import re
import zipfile

ABIS = ("arm64-v8a", "armeabi-v7a", "x86_64")
VARIANTS = ("universal", *ABIS)
MAX_APK_BYTES = 1024 * 1024 * 1024


LEGACY_TAG = r"v0\.1\.0-a2-signed\.build\.([1-9][0-9]{0,8})"
SEMVER = r"(?:0|[1-9][0-9]{0,8})\.(?:0|[1-9][0-9]{0,8})\.(?:0|[1-9][0-9]{0,8})"
SEMVER_TAG = rf"v({SEMVER})\+build\.([1-9][0-9]{{0,8}})"


def release_identity(tag):
    """Return (build number, APK versionName); reject unrecognized tag formats."""
    legacy = re.fullmatch(LEGACY_TAG, tag)
    if legacy:
        return int(legacy[1]), f"0.1.0-a2.{legacy[1]}"
    modern = re.fullmatch(SEMVER_TAG, tag)
    if modern:
        return int(modern[2]), modern[1]
    raise ValueError("Unrecognized release tag")


def is_legacy(name):
    return re.fullmatch(r"0\.1\.0-a2\.[1-9][0-9]{0,8}", name) is not None


def release_tag(build, name):
    if is_legacy(name) and name == f"0.1.0-a2.{build}":
        return f"v0.1.0-a2-signed.build.{build}"
    if re.fullmatch(SEMVER, name) and 1 <= int(build) <= 999999999:
        return f"v{name}+build.{build}"
    raise ValueError("Invalid release version")


def next_version_code(root, tags):
    """Use the declared code once, then advance for subsequent signed rebuilds."""
    floor = int((Path(root) / "config/release-code.txt").read_text().strip())
    previous = max((release_identity(tag)[0] for tag in tags if recognized_release(tag)), default=0)
    code = max(floor, 1001 + previous)
    if not 1001 <= floor <= code <= 1000 + 999999999:
        raise ValueError("Invalid versionCode for release tags")
    return code


def configured_version(root, build):
    name = (Path(root) / "config/release-version.txt").read_text().strip()
    if name == "legacy":
        return f"0.1.0-a2.{build}"
    if not re.fullmatch(SEMVER, name):
        raise ValueError("Expected legacy or a stable MAJOR.MINOR.PATCH")
    return name


def recognized_release(tag):
    try:
        release_identity(tag)
        return True
    except ValueError:
        return False


def asset_name(build, variant="universal", version=None):
    if variant not in VARIANTS or not str(build).isdigit() or int(build) < 1:
        raise ValueError("Invalid APK variant or build")
    suffix = "" if variant == "universal" else "-" + variant
    name = version or f"0.1.0-a2.{build}"
    release_tag(build, name)
    prefix = "0.1.0-a2" if is_legacy(name) else name
    return f"CAPT-USB-Print-{prefix}-build-{build}{suffix}.apk"


def built_apks(directory, signed):
    suffix = "" if signed else "-unsigned"
    result = {variant: Path(directory) / f"app-{variant}-release{suffix}.apk" for variant in VARIANTS}
    if set(Path(directory).glob("*.apk")) != set(result.values()):
        raise ValueError("Expected universal and all three ABI release APKs")
    return result


def release_assets(release):
    """До перехода разрешён один универсальный APK; после перехода обязательны все четыре."""
    build, version = release_identity(release["tag_name"])
    assets = [a for a in release["assets"] if a["name"].endswith(".apk")]
    by_name = {a["name"]: a for a in assets}
    wanted = {asset_name(build, variant, version): variant for variant in VARIANTS}
    allowed = [set(wanted)]
    if is_legacy(version):
        allowed.append({asset_name(build, version=version)})
    if len(assets) != len(by_name) or set(by_name) not in allowed:
        raise ValueError("Incomplete or unexpected release APK set")
    if any(a["state"] != "uploaded" for a in assets):
        raise ValueError("APK upload is incomplete")
    return {wanted[name]: asset for name, asset in by_name.items()}


def verify_native_layout(apk, variant):
    expected = set(ABIS) if variant == "universal" else {variant}
    if variant not in VARIANTS:
        raise ValueError("Unknown APK variant")
    with zipfile.ZipFile(apk) as archive:
        names = set(archive.namelist())
        actual = {name.split("/")[1] for name in names if name.startswith("lib/") and name.endswith(".so")}
        if actual != expected:
            raise ValueError(f"Wrong native ABIs in {apk}: {actual}, expected {expected}")
        for abi in expected:
            for library in ("liblo-native-code.so", "libcapt_hiscoa.so", "libcapt_office_limits.so", "libcapt_office_sandbox.so"):
                if f"lib/{abi}/{library}" not in names:
                    raise ValueError(f"Missing {library} for {abi}")
