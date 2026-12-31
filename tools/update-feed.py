#!/usr/bin/env python3
"""Публикация статического канала только из настоящего подписанного APK после CI."""
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import time
from urllib.parse import quote

from release_apks import (MAX_APK_BYTES, release_assets, verify_native_layout, release_identity,
                          recognized_release, release_tag, is_legacy, VARIANTS)

REPO = "alcovaibe/capt-usb-print"
APPID = "com.cryonum.captusbprint"
BRANCH = "updates"
PATH = "updates/android.json"
V2_PATH = "updates/android-v2.json"
ROOT = Path(__file__).resolve().parent.parent


def call(*args):
    return subprocess.run([str(a) for a in args], check=True, capture_output=True, text=True).stdout


def api(endpoint, data=None, method=None):
    args = ["gh", "api", f"repos/{REPO}/{endpoint}"]
    if data is not None:
        result = subprocess.run(args + ["--method", method or "POST", "--input", "-"], input=json.dumps(data), text=True,
                                capture_output=True, check=True)
        return json.loads(result.stdout)
    return json.loads(call(*args))


def manifest_from_apk(release, badging, certificate, expected):
    if release["draft"]:
        raise ValueError("Expected published signed release")
    build, name = release_identity(release["tag_name"])
    metadata = re.search(r"package: name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", badging)
    if (not metadata or metadata[1] != APPID or int(metadata[2]) != 1000 + build
            or metadata[3] != name or "application-debuggable" in badging
            or "sdkVersion:'29'" not in badging or certificate != expected):
        raise ValueError("APK identity, signature or version differs")
    url = f"https://github.com/{REPO}/releases/tag/{release['tag_name']}"
    if release["html_url"] not in (url, url.replace("+", "%2B")):
        raise ValueError("Wrong release URL")
    return {"schemaVersion": 1 if is_legacy(name) else 2, "platform": "android", "channel": "experimental", "applicationId": APPID,
            "release": {"versionCode": int(metadata[2]), "versionName": name, "minSdk": 29,
                        "releaseUrl": url,
                        "notes": {"ru": "Новая подписанная сборка CAPT USB Print.",
                                  "en": "New signed CAPT USB Print build."}}}


def merge_feed(previous, candidate):
    # Validate identity and metadata even when preserving an already newer release.
    if set(previous) != set(candidate) or any(previous.get(k) != candidate[k] for k in candidate if k != "release"):
        raise ValueError("Invalid previous channel")
    old = previous["release"]
    if old is not None:
        if (not isinstance(old, dict) or set(old) != set(candidate["release"])
                or type(old.get("versionCode")) is not int or not 1 <= old["versionCode"] <= 2100000000
                or old.get("minSdk") != 29 or not isinstance(old.get("notes"), dict)
                or set(old["notes"]) != {"ru", "en"}
                or any(not isinstance(s, str) or not s.strip() or len(s) > 1500 for s in old["notes"].values())):
            raise ValueError("Invalid previous release")
        build = old["versionCode"] - 1000
        name = old.get("versionName")
        if not isinstance(name, str) or build < 1:
            raise ValueError("Invalid previous release identity")
        tag = release_tag(build, name)
        if old["releaseUrl"] != f"https://github.com/{REPO}/releases/tag/{tag}":
            raise ValueError("Invalid previous release identity")
        if candidate["schemaVersion"] == 1 and not is_legacy(name):
            raise ValueError("Legacy feed cannot contain semantic versions")
        if candidate["schemaVersion"] == 2:
            validate_sizes(old.get("assetSizes"), name)
        if old["versionCode"] >= candidate["release"]["versionCode"]:
            if old["versionCode"] == candidate["release"]["versionCode"] and old != candidate["release"]:
                raise ValueError("Conflicting release for same versionCode")
            return previous
    return candidate


def validate_sizes(sizes, version):
    if (not isinstance(sizes, dict)
            or (set(sizes) != set(VARIANTS) and not (is_legacy(version) and set(sizes) == {"universal"}))
            or any(type(n) is not int or not 10000 <= n <= MAX_APK_BYTES for n in sizes.values())):
        raise ValueError("Invalid verified asset sizes")


def modern_feed(candidate, assets):
    sizes = {variant: asset["size"] for variant, asset in assets.items()}
    validate_sizes(sizes, candidate["release"]["versionName"])
    return {**candidate, "schemaVersion": 2,
            "release": {**candidate["release"], "assetSizes": sizes}}


def release_snapshot(release):
    # Download counters change when we inspect the asset; compare publication identity only.
    asset_fields = ("id", "name", "state", "size", "content_type", "created_at", "updated_at",
                    "digest", "browser_download_url")
    return {**{k: release.get(k) for k in ("draft", "prerelease", "tag_name", "html_url")},
            "assets": [{k: a.get(k) for k in asset_fields} for a in release["assets"]]}


def read_optional(endpoint):
    # Only a real 404 initializes a missing ref/file. Other failures stop publication.
    result = subprocess.run(["gh", "api", f"repos/{REPO}/{endpoint}"], text=True, capture_output=True)
    if result.returncode == 0:
        return json.loads(result.stdout)
    if "(HTTP 404)" in result.stderr:
        return None
    raise RuntimeError(result.stderr)


# A completed workflow_run can arrive before the list/search API is indexed.
# Use its exact run ID first; manual recovery can supply the same ID.
RELEASE_WORKFLOW = ".github/workflows/android.yml"
SIGNED_JOB = "Permanent-key signed APK and in-place upgrade"
FIRST_ALLOCATED_BUILD = 389
PUBLICATION = "Publish verified signed APK only after both emulator checks succeed"
REQUIRED_STEPS = {
    "Verify APK signature, stable package, prior release and versionCode",
    "Verify initial install or in-place upgrade on Android 16",
    "Verify initial install or in-place upgrade on Android 17 QPR2",
}
RETRY_DELAYS = (0, 5, 10, 20, 40, 60)


def trusted_release_run(run, commit, build):
    return (
        type(run.get("id")) is int and run["id"] > 0
        and type(run.get("run_attempt")) is int and run["run_attempt"] > 0
        and run.get("path") == RELEASE_WORKFLOW
        and (run.get("repository") or {}).get("full_name") == REPO
        and (run.get("head_repository") or {}).get("full_name") == REPO
        and run.get("head_sha") == commit
        and run.get("head_branch") == "main"
        and type(run.get("run_number")) is int and run["run_number"] > 0
        # The two-job workflow binds the build in its publication job name.
        and (build >= FIRST_ALLOCATED_BUILD or run["run_number"] == build)
        and run.get("event") in {"push", "workflow_dispatch"}
        and run.get("status") == "completed"
        and run.get("conclusion") == "success"
    )


def signed_job_succeeded(run, build):
    result = api(f"actions/runs/{run['id']}/attempts/{run['run_attempt']}/jobs?per_page=100")
    required = {SIGNED_JOB: REQUIRED_STEPS}
    if build < FIRST_ALLOCATED_BUILD:
        required[SIGNED_JOB] = REQUIRED_STEPS | {PUBLICATION}
    else:
        required[f"Publish verified build {build}"] = {PUBLICATION}
    for job in result["jobs"]:
        name = job.get("name")
        if (name in required and job.get("run_id") == run["id"]
                and job.get("status") == "completed" and job.get("conclusion") == "success"):
            successful = {step.get("name") for step in (job.get("steps") or [])
                          if step.get("status") == "completed" and step.get("conclusion") == "success"}
            if required[name] <= successful:
                del required[name]
    return not required


def verify_release_provenance(commit, build):
    if not re.fullmatch(r"[0-9a-f]{40}", commit) or not 1 <= build <= 999999999:
        raise RuntimeError("Invalid release commit or build")
    hint = os.environ.get("RELEASE_RUN_ID", "")
    if hint and not re.fullmatch(r"[1-9][0-9]{0,19}", hint):
        raise RuntimeError("Invalid release workflow run ID")
    for attempt, delay in enumerate(RETRY_DELAYS, 1):
        if delay:
            time.sleep(delay)
        try:
            candidates = []
            if hint:
                run = api(f"actions/runs/{hint}")
                if trusted_release_run(run, commit, build) and signed_job_succeeded(run, build):
                    print(f"Verified trusted signed release run {run['id']} (attempt {run['run_attempt']})")
                    return
            # The triggering run may be older than the newest published release.
            # Do not filter by status on GitHub: check it locally, using bounded retries.
            result = api(f"actions/workflows/android.yml/runs?head_sha={commit}&per_page=100")
            candidates = result["workflow_runs"]
            for row in candidates:
                if not trusted_release_run(row, commit, build):
                    continue
                run = api(f"actions/runs/{row['id']}")
                if trusted_release_run(run, commit, build) and signed_job_succeeded(run, build):
                    print(f"Verified trusted signed release run {run['id']} (attempt {run['run_attempt']})")
                    return
        except subprocess.CalledProcessError:
            # GitHub API may briefly return an error during indexing; never bypass the check.
            print(f"GitHub API unavailable while checking release provenance (attempt {attempt})")
        print(f"Trusted signed-release evidence not ready for build {build} (attempt {attempt}/{len(RETRY_DELAYS)})")
    raise RuntimeError("No successful trusted signed-release workflow and publication job for tag commit")


def publish():
    if os.environ.get("GITHUB_REPOSITORY") != REPO or os.environ.get("GITHUB_REF") != "refs/heads/main":
        raise RuntimeError("Publication requires trusted repository main")
    releases = json.loads(call("gh", "api", "--paginate", "--slurp", f"repos/{REPO}/releases?per_page=100"))
    candidates = [r for page in releases for r in page if recognized_release(r["tag_name"]) and not r["draft"]]
    if not candidates:
        print("No signed releases to advertise")
        return
    release = max(candidates, key=lambda r: release_identity(r["tag_name"])[0])
    tag = release["tag_name"]
    build, version = release_identity(tag)
    encoded_tag = quote(tag, safe="")
    commit = api(f"commits/{encoded_tag}")["sha"]
    verify_release_provenance(commit, build)
    assets = release_assets(release)
    tools = Path(os.environ["ANDROID_HOME"]) / "build-tools/36.0.0"
    expected = (ROOT / "config/release-certificate.sha256").read_text().strip().lower()
    if not re.fullmatch("[0-9a-f]{64}", expected):
        raise RuntimeError("Invalid pinned certificate")
    with tempfile.TemporaryDirectory() as tmp:
        call("gh", "release", "download", tag, "--repo", REPO, "--pattern", "*.apk", "--dir", tmp)
        candidate = None
        for variant, asset in assets.items():
            apk = Path(tmp) / asset["name"]
            if not 10000 <= apk.stat().st_size <= MAX_APK_BYTES or apk.stat().st_size != asset["size"]:
                raise RuntimeError("Invalid APK size")
            output = call(tools / "apksigner", "verify", "--verbose", "--print-certs", apk)
            signers = re.findall(r"Signer #\d+ certificate SHA-256 digest:\s*([0-9a-fA-F]+)", output)
            if len(signers) != 1:
                raise RuntimeError("Expected one APK signer")
            metadata = manifest_from_apk(release, call(tools / "aapt", "dump", "badging", apk), signers[0].lower(), expected)
            if candidate is not None and candidate != metadata:
                raise RuntimeError("APK variants advertise different identities")
            candidate = metadata
            if len(assets) > 1:
                verify_native_layout(apk, variant)
            with apk.open("rb") as stream:
                digest = "sha256:" + hashlib.file_digest(stream, "sha256").hexdigest()
            if asset.get("digest") not in (None, digest):
                raise RuntimeError("Asset digest mismatch")
    # Recheck the release/asset after inspecting the actual download.
    fresh = api(f"releases/{release['id']}")
    if release_snapshot(fresh) != release_snapshot(release):
        raise RuntimeError("Release changed during verification")
    if api(f"commits/{encoded_tag}")["sha"] != commit:
        raise RuntimeError("Tag changed during verification")
    ref = read_optional(f"git/ref/heads/{BRANCH}")
    if ref is None:
        # Separate metadata ref; never write main or create another signed release.
        api("git/refs", {"ref": f"refs/heads/{BRANCH}", "sha": os.environ["GITHUB_SHA"]})
    # Publish the new feed first. Existing A2 clients must keep receiving only A2.
    # Once semantic releases start, leave the last verified bridge in the v1 feed.
    publish_feed(V2_PATH, modern_feed(candidate, assets), build)
    if is_legacy(version):
        publish_feed(PATH, candidate, build)


def publish_feed(path, candidate, build):
    entry = read_optional(f"contents/{path}?ref={BRANCH}")
    if entry is not None:
        raw = base64.b64decode(entry["content"], validate=False)
        if len(raw) > 16384:
            raise RuntimeError("Oversized previous manifest")
        previous = json.loads(raw)
        if merge_feed(previous, candidate) == previous:
            print("Feed already advertises this or a newer verified build")
            return
    body = {"message": f"updates: announce verified signed build {build}", "branch": BRANCH,
            "content": base64.b64encode((json.dumps(candidate, ensure_ascii=False, indent=2) + "\n").encode()).decode()}
    if entry is not None:
        body["sha"] = entry["sha"]  # Contents API rejects concurrent replacement; never force.
    api(f"contents/{path}", body, method="PUT")
    actual = api(f"contents/{path}?ref={BRANCH}")
    if json.loads(base64.b64decode(actual["content"])) != candidate:
        raise RuntimeError("Published feed differs from verified candidate")
    print("Published verified update metadata:", candidate["release"]["versionName"])


if __name__ == "__main__":
    publish()
