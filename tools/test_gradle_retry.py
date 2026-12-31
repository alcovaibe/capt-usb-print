"""Exercise the CI retry boundary without contacting Maven or waiting."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

WRAPPER = Path(__file__).with_name("gradle-with-retry.sh").resolve()
LIMIT = "Could not GET 'https://repo.maven.apache.org/maven2/junit/junit/4.13.2/junit-4.13.2.jar'. Received status code 429 from server: Too Many Requests"
GRADLE = """
echo attempt >> calls
n=$(wc -l < calls)
echo "$1" | sed -n "$n p" >&2
test "$n" -gt "$2" || exit 42
"""


class GradleRetryTests(unittest.TestCase):
    def invoke(self, failures, expected_status, attempts):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            sleep = root / "sleep"
            sleep.write_text('#!/bin/sh\necho "$1" >> delays\n')
            sleep.chmod(0o755)
            result = subprocess.run(
                ["bash", str(WRAPPER), "bash", "-c", GRADLE, "gradle", "\n".join(failures), str(len(failures))],
                env={**os.environ, "PATH": tmp + os.pathsep + os.environ["PATH"]},
                cwd=root, text=True, capture_output=True, timeout=5,
            )
            self.assertEqual(result.returncode, expected_status, result.stdout + result.stderr)
            self.assertEqual(len((root / "calls").read_text().splitlines()), attempts)
            delays = root / "delays"
            pauses = list(map(int, delays.read_text().splitlines())) if delays.exists() else []
            self.assertEqual(len(pauses), attempts - 1)
            for i, pause in enumerate(pauses, 1):
                self.assertIn(pause, range(i * 15, i * 15 + 10))

    def test_success(self):
        self.invoke([], 0, 1)

    def test_transient_limit(self):
        self.invoke([LIMIT], 0, 2)

    def test_persistent_limit(self):
        self.invoke([LIMIT] * 3, 42, 3)

    def test_new_failure_stops_retry(self):
        self.invoke([LIMIT, "Lint found 3 errors"], 42, 2)

    def test_unrelated_errors(self):
        for error in ("Lint found 3 errors", LIMIT.replace("429", "403"),
                      LIMIT.replace("repo.maven.apache.org", "example.org")):
            with self.subTest(error=error):
                self.invoke([error], 42, 1)
