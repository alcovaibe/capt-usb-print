"""Офлайн-проверки канала; не создают релизы и не обращаются к GitHub."""
import base64
import contextlib
import io
import json
import os
import zipfile
import hashlib
import copy
import importlib.util
from pathlib import Path
import unittest
from unittest.mock import patch
from types import SimpleNamespace
from release_apks import ABIS, VARIANTS, asset_name

spec = importlib.util.spec_from_file_location("feed", Path(__file__).with_name("update-feed.py"))
feed = importlib.util.module_from_spec(spec)
spec.loader.exec_module(feed)


class FeedTests(unittest.TestCase):
    def release(self, build=150):
        tag = f"v0.1.0-a2-signed.build.{build}"
        return {"tag_name": tag, "draft": False, "prerelease": True,
                "html_url": f"https://github.com/{feed.REPO}/releases/tag/{tag}"}

    def badging(self, build=150):
        return (f"package: name='{feed.APPID}' versionCode='{1000+build}' versionName='0.1.0-a2.{build}'\n"
                "sdkVersion:'29'\n")

    def candidate(self, build=150):
        return feed.manifest_from_apk(self.release(build), self.badging(build), "a"*64, "a"*64)

    def trusted_run(self, build=150, **overrides):
        run = {"id": 123, "run_attempt": 1, "path": feed.RELEASE_WORKFLOW,
               "repository": {"full_name": feed.REPO}, "head_repository": {"full_name": feed.REPO},
               "head_sha": "a" * 40, "head_branch": "main", "run_number": build,
               "event": "push", "status": "completed", "conclusion": "success"}
        return dict(run, **overrides)

    def workflow_steps(self):
        # Use the actual workflow so a rename cannot silently break publication again.
        workflow = (feed.ROOT / ".github/workflows/android.yml").read_text()
        signed = workflow.split("    name: " + feed.SIGNED_JOB + "\n", 1)[1]
        return [line.strip()[8:] for line in signed.splitlines() if line.startswith("      - name: ")]

    def test_release_contract_from_workflow(self):
        steps = self.workflow_steps()
        expected = ["Verify APK signature, stable package, prior release and versionCode",
                    "Verify initial install or in-place upgrade on Android 16",
                    "Verify initial install or in-place upgrade on Android 17 QPR2",
                    "Publish verified signed APK only after both emulator checks succeed"]
        self.assertEqual(sorted(expected, key=steps.index), expected)
        with patch.object(feed, "api", return_value=self.signed_jobs()):
            self.assertTrue(feed.signed_job_succeeded(self.trusted_run(), 150))
        for required in expected:
            for status in ("skipped", "failure"):
                evidence = self.signed_jobs()
                evidence["jobs"][0]["steps"][steps.index(required)]["conclusion"] = status
                with self.subTest(required=required, status=status), patch.object(feed, "api", return_value=evidence):
                    self.assertFalse(feed.signed_job_succeeded(self.trusted_run(), 150))

    def test_split_permissions_require_both_jobs_in_one_attempt_and_exact_build(self):
        workflow = (feed.ROOT / ".github/workflows/android.yml").read_text()
        signing, publishing = workflow.split("\n  publish:\n")
        self.assertIn("name: Publish verified build ${{ needs.signed-release.outputs.build }}", publishing)
        self.assertNotIn("contents: write", signing)
        self.assertNotIn("ANDROID_SIGNING", publishing)
        jobs = self.signed_jobs()["jobs"]
        step = next(s for s in jobs[0]["steps"] if s["name"] == feed.PUBLICATION)
        jobs[0]["steps"].remove(step)
        publication = dict(jobs[0], name="Publish verified build 389", steps=[step])
        run = self.trusted_run(412)
        self.assertTrue(feed.trusted_release_run(run, "a" * 40, 389))
        with patch.object(feed, "api", return_value={"jobs": jobs + [publication]}):
            self.assertTrue(feed.signed_job_succeeded(run, 389))
            self.assertFalse(feed.signed_job_succeeded(run, 390))
        for bad in (jobs, [publication], jobs + [dict(publication, conclusion="skipped")],
                    jobs + [dict(publication, run_id=456)], jobs + [dict(publication, steps=[])]):
            with patch.object(feed, "api", return_value={"jobs": bad}):
                self.assertFalse(feed.signed_job_succeeded(run, 389))

    def signed_jobs(self, **overrides):
        job = {"name": feed.SIGNED_JOB, "run_id": 123, "status": "completed",
               "conclusion": "success", "steps": [
                   {"name": name, "status": "completed", "conclusion": "success"}
                   for name in self.workflow_steps()]}
        return {"jobs": [dict(job, **overrides)]}

    def test_trigger_run_id_bypasses_eventually_consistent_search(self):
        def api(endpoint):
            if endpoint == "actions/runs/123": return self.trusted_run()
            if endpoint == "actions/runs/123/attempts/1/jobs?per_page=100": return self.signed_jobs()
            raise AssertionError(endpoint)
        with patch.dict(os.environ, {"RELEASE_RUN_ID": "123"}), patch.object(feed, "api", side_effect=api):
            feed.verify_release_provenance("a" * 40, 150)

    def test_manual_search_retries_until_run_is_indexed(self):
        queries = []
        def api(endpoint):
            if endpoint.startswith("actions/workflows/"):
                self.assertNotIn("status=", endpoint)
                queries.append(endpoint)
                return {"workflow_runs": [] if len(queries) == 1 else [self.trusted_run()]}
            if endpoint == "actions/runs/123": return self.trusted_run()
            if endpoint == "actions/runs/123/attempts/1/jobs?per_page=100": return self.signed_jobs()
            raise AssertionError(endpoint)
        with patch.dict(os.environ, {"RELEASE_RUN_ID": ""}), patch.object(feed, "api", side_effect=api), \
                patch.object(feed, "RETRY_DELAYS", (0, 5)), patch.object(feed.time, "sleep") as sleep:
            feed.verify_release_provenance("a" * 40, 150)
            self.assertEqual(2, len(queries))
            sleep.assert_called_once_with(5)

    def test_wrong_run_identity_or_skipped_publication_never_authorizes(self):
        for overrides in ({"head_sha": "b" * 40}, {"run_number": 151}, {"head_branch": "other"},
                          {"event": "pull_request"}, {"path": ".github/workflows/other.yml"},
                          {"repository": {"full_name": "other/repo"}},
                          {"head_repository": {"full_name": "other/repo"}},
                          {"conclusion": "failure"}, {"status": "in_progress"}):
            self.assertFalse(feed.trusted_release_run(self.trusted_run(**overrides), "a" * 40, 150))
        for jobs in (self.signed_jobs(conclusion="skipped"), self.signed_jobs(steps=[]),
                     self.signed_jobs(run_id=999)):
            def api(endpoint):
                if endpoint == "actions/runs/123": return self.trusted_run()
                if endpoint.startswith("actions/workflows/"): return {"workflow_runs": [self.trusted_run()]}
                if endpoint.startswith("actions/runs/123/attempts/"): return jobs
                raise AssertionError(endpoint)
            with patch.dict(os.environ, {"RELEASE_RUN_ID": "123"}), patch.object(feed, "api", side_effect=api), \
                    patch.object(feed, "RETRY_DELAYS", (0,)):
                with self.assertRaises(RuntimeError):
                    feed.verify_release_provenance("a" * 40, 150)

    def test_content_write_uses_put_and_ref_creation_uses_post(self):
        with patch.object(feed.subprocess, "run", return_value=SimpleNamespace(stdout="{}")) as run:
            feed.api("contents/updates/android.json", {"content": "e30="}, method="PUT")
            self.assertEqual(["--method", "PUT", "--input", "-"], run.call_args.args[0][-4:])
            feed.api("git/refs", {"ref": "refs/heads/updates", "sha": "a"*40})
            self.assertEqual(["--method", "POST", "--input", "-"], run.call_args.args[0][-4:])

    def test_download_counter_does_not_change_release_identity(self):
        release = dict(self.release(), assets=[{"id": 1, "name": "app.apk", "state": "uploaded", "size": 10000,
                                              "digest": "sha256:abc", "download_count": 0}])
        downloaded = copy.deepcopy(release); downloaded["assets"][0]["download_count"] = 1
        self.assertEqual(feed.release_snapshot(release), feed.release_snapshot(downloaded))
        for key, value in [("id", 2), ("name", "replaced.apk"), ("size", 11000), ("digest", "sha256:def"), ("state", "new")]:
            replaced = copy.deepcopy(downloaded); replaced["assets"][0][key] = value
            self.assertNotEqual(feed.release_snapshot(release), feed.release_snapshot(replaced))

    def test_metadata_comes_from_verified_actual_apk(self):
        result = self.candidate()["release"]
        self.assertEqual(1150, result["versionCode"])
        self.assertEqual("0.1.0-a2.150", result["versionName"])
        self.assertEqual(29, result["minSdk"])

    def test_semantic_release_and_verified_asset_sizes(self):
        release = self.release(282)
        release["tag_name"] = "v0.1.2+build.282"
        release["html_url"] = f"https://github.com/{feed.REPO}/releases/tag/{release['tag_name']}"
        candidate = feed.manifest_from_apk(release, self.badging(282).replace("0.1.0-a2.282", "0.1.2"), "a"*64, "a"*64)
        self.assertEqual(1282, candidate["release"]["versionCode"])
        self.assertEqual(2, candidate["schemaVersion"])
        sizes = {variant: {"size": 20000} for variant in VARIANTS}
        modern = feed.modern_feed(candidate, sizes)
        self.assertEqual(20000, modern["release"]["assetSizes"]["arm64-v8a"])
        self.assertEqual(modern, feed.merge_feed(modern, modern))
        with self.assertRaises(ValueError):
            feed.modern_feed(candidate, {"universal": {"size": 20000}})

    def test_wrong_signature_package_debug_sdk_or_version_never_publishes(self):
        bad = self.badging()
        for text in [bad.replace(feed.APPID, feed.APPID+".debug"), bad+"application-debuggable\n",
                     bad.replace("1150", "1149"), bad.replace("a2.150", "a2.151"), bad.replace("'29'", "'30'")]:
            with self.assertRaises(ValueError):
                feed.manifest_from_apk(self.release(), text, "a"*64, "a"*64)
        with self.assertRaises(ValueError):
            feed.manifest_from_apk(self.release(), bad, "b"*64, "a"*64)

    def test_regular_release_is_accepted(self):
        release = self.release(); release["prerelease"] = False
        result = feed.manifest_from_apk(release, self.badging(), "a"*64, "a"*64)
        self.assertEqual(1150, result["release"]["versionCode"])

    def test_unpublished_or_unexpected_channel_is_rejected(self):
        for key, value in [("draft", True), ("tag_name", "v1.0.0"), ("html_url", "https://evil.example")]:
            release = self.release(); release[key] = value
            with self.assertRaises(ValueError):
                feed.manifest_from_apk(release, self.badging(), "a"*64, "a"*64)

    def test_feed_never_downgrades_and_rejects_same_code_conflict(self):
        old, new = self.candidate(150), self.candidate(151)
        self.assertEqual(new, feed.merge_feed(old, new))
        self.assertEqual(new, feed.merge_feed(new, old))
        self.assertEqual(new, feed.merge_feed(new, new))
        empty = dict(old, release=None)
        self.assertEqual(old, feed.merge_feed(empty, old))
        conflict = copy.deepcopy(old); conflict["release"]["notes"]["ru"] = "other"
        with self.assertRaises(ValueError): feed.merge_feed(old, conflict)

    def test_publication_verifies_every_variant_and_rejects_one_bad_apk(self):
        expected = (feed.ROOT / "config/release-certificate.sha256").read_text().strip()
        environment = {"GITHUB_REPOSITORY": feed.REPO, "GITHUB_REF": "refs/heads/main", "ANDROID_HOME": "/sdk",
                       "RELEASE_RUN_ID": "123"}
        for mode in ("legacy", "split", "digest", "signature", "layout", "version"):
            with self.subTest(mode=mode):
                variants = ["universal"] if mode == "legacy" else VARIANTS
                payloads = {}
                for variant in variants:
                    stream = io.BytesIO()
                    with zipfile.ZipFile(stream, "w") as archive:
                        for abi in ABIS if variant == "universal" else [variant]:
                            for library in ("liblo-native-code.so", "libcapt_hiscoa.so", "libcapt_office_limits.so", "libcapt_office_sandbox.so"):
                                archive.writestr(f"lib/{abi}/{library}", b"fixture")
                        archive.writestr("assets/padding", b"x" * 10000)
                        if mode == "layout" and variant == "armeabi-v7a":
                            archive.writestr("lib/x86_64/unexpected.so", b"bad")
                    payloads[asset_name(150, variant)] = stream.getvalue()
                release = dict(self.release(), id=1, assets=[
                    {"name": name, "state": "uploaded", "size": len(data),
                     "digest": "sha256:" + hashlib.sha256(data).hexdigest()} for name, data in payloads.items()])
                if mode == "digest": release["assets"][2]["digest"] = "sha256:" + "0" * 64
                verified = []
                def call(*args):
                    if args[:2] == ("gh", "api"): return json.dumps([[release]])
                    if args[:3] == ("gh", "release", "download"):
                        for name, data in payloads.items(): (Path(args[-1]) / name).write_bytes(data)
                        return ""
                    name = Path(args[-1]).name
                    if Path(args[0]).name == "apksigner":
                        verified.append(name)
                        signer = "0" * 64 if mode == "signature" and name.endswith("-armeabi-v7a.apk") else expected
                        return "Signer #1 certificate SHA-256 digest: " + signer
                    if Path(args[0]).name == "aapt":
                        return self.badging(151 if mode == "version" and name.endswith("-x86_64.apk") else 150)
                    raise AssertionError(args)
                def api(endpoint, *args, **kwargs):
                    if endpoint.startswith("commits/"): return {"sha": "a" * 40}
                    if endpoint == "actions/runs/123": return self.trusted_run()
                    if endpoint == "actions/runs/123/attempts/1/jobs?per_page=100": return self.signed_jobs()
                    if endpoint == "releases/1": return release
                    raise AssertionError("Unexpected publication: " + endpoint)
                previous = {"content": base64.b64encode(json.dumps(self.candidate()).encode()).decode()}
                by_variant = {variant: {"size": len(payloads[asset_name(150, variant)])} for variant in variants}
                modern_previous = {"content": base64.b64encode(json.dumps(feed.modern_feed(self.candidate(), by_variant)).encode()).decode()}
                def read_optional(endpoint):
                    return modern_previous if "android-v2.json" in endpoint else previous
                with patch.dict(os.environ, environment), patch.object(feed, "call", side_effect=call), \
                        patch.object(feed, "api", side_effect=api), patch.object(feed, "read_optional", side_effect=read_optional), \
                        contextlib.redirect_stdout(io.StringIO()):
                    if mode in ("legacy", "split"):
                        feed.publish()
                        self.assertEqual(set(payloads), set(verified))
                    else:
                        with self.assertRaises((ValueError, RuntimeError)): feed.publish()

    def test_malformed_previous_feed_cannot_be_treated_as_empty(self):
        for key, value in [("applicationId", "other.app"), ("schemaVersion", 2), ("channel", "stable"), ("release", {})]:
            old = self.candidate(); old[key] = value
            with self.assertRaises(ValueError): feed.merge_feed(old, self.candidate(151))
        old = self.candidate(); old["release"]["releaseUrl"] = "https://evil.example"
        with self.assertRaises(ValueError): feed.merge_feed(old, self.candidate(151))


if __name__ == "__main__": unittest.main()
