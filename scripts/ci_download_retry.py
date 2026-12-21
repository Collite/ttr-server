#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Run a CI step again when a download failed, and only then.

    python3 scripts/ci_download_retry.py just test-kt

A registry that is away for a minute fails a Gradle build before anything of ours ran. Gradle asks
again by itself for an error status (see gradle.properties), but never for a "not found", and a plugin
it could not fetch is reported as "not found" whatever the registry said.

The step runs again, at most twice, only if EVERY failure Gradle reports is a download. Read is the
"What went wrong" part of Gradle's own report, not the rest of the output: a test may print "Could not
resolve" as well, and a failed test must stay red after one run. Not run again either: refused
credentials (401, 403), two versions of a library in conflict, which Gradle words as "could not resolve" too,
a library that Gradle, running offline, has no copy of, and a missing jar of a library whose description was
found, because Gradle remembers that answer.
"""

from __future__ import annotations

import os
import re
import subprocess
import sys
import time

WAITS = (60, 300)  # seconds before the second and the third run; a plugin was once refused for over 4.5 minutes

_REPORT = re.compile(r"^\* What went wrong:\n(.*?)(?=^\* (?:Try|Where|Exception is):|^=+$|\Z)", re.M | re.S)
_DOWNLOAD = re.compile(
    r"Could not (?:GET|HEAD) '"
    r"|Could not download "
    r"|Could not resolve [\w.-]+:[\w.-]+:"
    r"|Could not find (?:any matches for )?[\w.-]+:[\w.-]+:"
    r"|^Plugin \[id: .*was not found in any of the following sources",
    re.M,
)
_LASTING = re.compile(r"Received status code 40[13] |> Conflict found |available for offline mode")
_ANSI = re.compile(r"\x1b\[[0-9;]*[A-Za-z]")


def only_downloads_failed(output: str) -> bool:
    reports = _REPORT.findall(_ANSI.sub("", output).replace("\r\n", "\n"))
    return bool(reports) and all(_DOWNLOAD.search(r) and not _LASTING.search(r) for r in reports)


def _run(command: list[str]) -> tuple[int, str]:
    lines = []
    with subprocess.Popen(
        command, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace"
    ) as process:
        for line in process.stdout:
            sys.stdout.write(line)
            sys.stdout.flush()
            lines.append(line)
    return process.returncode, "".join(lines)


def main(command: list[str], waits: tuple[int, ...] = WAITS) -> int:
    if not command:
        print("usage: ci_download_retry.py <command> [argument ...]", file=sys.stderr)
        return 2
    for run, wait in enumerate((*waits, None), start=1):
        code, output = _run(command)
        if code == 0 or wait is None or not only_downloads_failed(output):
            return code
        at = time.strftime("%H:%M:%S", time.gmtime(time.time() + wait))
        print(
            f"::warning::a download failed (Gradle says 'not found' for a refused one too);"
            f" run {run + 1} of {len(waits) + 1} starts in {wait} s, at {at} UTC",
            flush=True,
        )
        time.sleep(wait)
    raise AssertionError("unreachable")


if __name__ == "__main__":
    waits = tuple(int(w) for w in os.environ["CI_RETRY_WAITS"].split()) if "CI_RETRY_WAITS" in os.environ else WAITS
    sys.exit(main(sys.argv[1:], waits))
