# SPDX-License-Identifier: Apache-2.0
"""What scripts/ci_download_retry.py runs again, and what it leaves red after one run.

The reports are Gradle 9.3 output of CI runs, shortened.
"""

import contextlib
import io
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

import ci_download_retry as retry  # noqa: E402

TRY = "\n* Try:\n> Run with --stacktrace option to get the stack trace.\n\nBUILD FAILED in 16s\n"
NOT_FOUND = (
    "* What went wrong:\nExecution failed for task ':shared:proto:compileKotlin'.\n"
    "> Could not resolve all files for configuration ':shared:proto:compileClasspath'.\n"
    "   > Could not find org.jspecify:jspecify:1.0.0.\n     Searched in the following locations:\n"
) + TRY
TOO_MANY = (
    "* What went wrong:\nExecution failed for task ':infra:health:compileKotlin'.\n"
    "   > Could not resolve com.github.ben-manes.caffeine:caffeine:3.2.3.\n"
    "      > Could not GET 'https://repo.maven.apache.org/maven2/x.pom'. Received status code 429 from server: Too Many Requests\n"
) + TRY
PLUGIN = (
    "* Where:\nBuild file 'build.gradle.kts' line: 5\n\n"
    "* What went wrong:\nPlugin [id: 'com.vanniktech.maven.publish', version: '0.36.0', apply: false] was not found in any of"
    " the following sources:\n\n- Gradle Core Plugins (plugin is not in 'org.gradle' namespace)\n"
) + TRY
RANGE = (
    "* What went wrong:\nA problem occurred configuring project ':infra:health'.\n"
    "> Could not resolve all artifacts for configuration 'classpath'.\n"
    "   > Could not find any matches for org.apache.commons:commons-lang3:[3.18.0,) as no versions are available.\n"
) + TRY
COMPILE = (
    "* What went wrong:\nExecution failed for task ':shared:proto:compileKotlin'.\n"
    "> Compilation error. See log for more details\n"
) + TRY
TESTS = (
    "* What went wrong:\nExecution failed for task ':agents:golem:test'.\n> There were failing tests. See the report at: x\n"
) + TRY
JAR = (
    "* What went wrong:\nExecution failed for task ':shared:proto:compileKotlin'.\n"
    "   > Could not find jspecify-1.0.0.jar (org.jspecify:jspecify:1.0.0).\n"
) + TRY
CONFLICT = (
    "* What went wrong:\nExecution failed for task ':infra:health:compileKotlin'.\n"
    "> Could not resolve all files for configuration ':infra:health:compileClasspath'.\n"
    "   > Could not resolve org.slf4j:slf4j-api:1.7.36.\n"
    "      > Conflict found for module 'org.slf4j:slf4j-api': between versions 2.0.13 and 1.7.36\n"
) + TRY
OFFLINE = (
    "* What went wrong:\nExecution failed for task ':services:geo:compileComponentTestKotlin'.\n"
    "> Could not resolve all files for configuration ':services:geo:componentTestCompileClasspath'.\n"
    "   > Could not download junit-jupiter-5.13.4.jar (org.junit.jupiter:junit-jupiter:5.13.4):"
    " No cached version available for offline mode\n"
) + TRY
OFFLINE_POM = (
    "* What went wrong:\nExecution failed for task ':services:chrono:compileKotlin'.\n"
    "   > Could not resolve org.tatrman:ttr-translator:0.14.6.\n"
    "      > No cached version of org.tatrman:ttr-translator:0.14.6 available for offline mode.\n"
) + TRY
REFUSED = TOO_MANY.replace("429 from server: Too Many Requests", "401 from server: Unauthorized")


class Reports(unittest.TestCase):
    def test_a_failed_download_is_one(self):
        for name, text in {"not found": NOT_FOUND, "429": TOO_MANY, "plugin": PLUGIN, "range": RANGE}.items():
            with self.subTest(name):
                self.assertTrue(retry.only_downloads_failed(text))

    def test_anything_else_is_not(self):
        printed_by_a_test = "ResolverSpec > asks the registry\n    Could not resolve org.example:thing:1.0.\n"
        cases = {
            "a compile error": COMPILE,
            "a failed test": TESTS,
            "a failed test that prints the words": printed_by_a_test + TESTS,
            "a failed test beside a failed download": TOO_MANY + TESTS,
            "refused credentials": REFUSED,
            "two versions in conflict": CONFLICT,
            "a jar that is not there offline": OFFLINE,
            "a library that is not there offline": OFFLINE_POM,
            "a missing jar, which Gradle remembers": JAR,
            "a failure outside Gradle": "Could not resolve org.example:thing:1.0.\nnpm error code E404\n",
            "nothing": "",
        }
        for name, text in cases.items():
            with self.subTest(name):
                self.assertFalse(retry.only_downloads_failed(text))


class Runs(unittest.TestCase):
    def run_step(self, report: str, failures: int) -> tuple[int, int]:
        """The exit code of a step that fails `failures` times with `report`, and how often it ran."""
        with tempfile.TemporaryDirectory() as folder:
            runs, text = Path(folder, "runs"), Path(folder, "report")
            runs.write_text("")
            text.write_text(report)
            step = (
                "import pathlib, sys; runs, report, n = sys.argv[1:]; p = pathlib.Path(runs); p.write_text(p.read_text() + '.');"
                "sys.exit(0) if len(p.read_text()) > int(n) else (print(pathlib.Path(report).read_text()), sys.exit(7))"
            )
            with contextlib.redirect_stdout(io.StringIO()) as self.said:
                code = retry.main([sys.executable, "-c", step, str(runs), str(text), str(failures)], waits=(0, 0))
            return code, len(runs.read_text())

    def test_a_green_step_runs_once(self):
        self.assertEqual(self.run_step("", 0), (0, 1))

    def test_a_download_gets_two_more_runs(self):
        self.assertEqual(self.run_step(NOT_FOUND, 2), (0, 3))
        self.assertEqual(self.run_step(NOT_FOUND, 99), (7, 3))

    def test_every_wait_is_announced(self):
        self.run_step(PLUGIN, 99)
        for run in (2, 3):
            self.assertRegex(self.said.getvalue(), rf"run {run} of 3 starts in 0 s, at \d\d:\d\d:\d\d UTC")

    def test_a_failed_test_stays_red_after_one_run(self):
        self.assertEqual(self.run_step(TESTS, 1), (7, 1))


if __name__ == "__main__":
    unittest.main()
