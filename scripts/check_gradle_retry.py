#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Does the Gradle of this repository still do what the download retries rely on?

Both halves can stop working without a word when Gradle is updated:
- gradle.properties raises the number of tries with two internal settings. A library here is refused
  three times (503) and then served. Gradle's own default gives up after the third.
- scripts/ci_download_retry.py knows a failed download by the words of Gradle's report. A library and a
  plugin that do not exist must still be recognised, and another failure must not.

Runs the wrapper and the gradle.properties of the repository on a throwaway project, against a server on
this machine. Nothing is asked of the internet, except the Gradle distribution if it is not there yet.
"""

from __future__ import annotations

import collections
import http.server
import io
import shutil
import subprocess
import sys
import tempfile
import threading
import uuid
import zipfile
from pathlib import Path

from ci_download_retry import only_downloads_failed

ROOT = Path(__file__).resolve().parents[1]
REFUSALS = 3  # one more than Gradle survives on its own
SETTINGS = """
pluginManagement { repositories { maven { url = uri("%(server)s"); isAllowInsecureProtocol = true } } }
dependencyResolutionManagement { repositories { maven { url = uri("%(server)s"); isAllowInsecureProtocol = true } } }
"""
RESOLVE = """
val wanted by configurations.creating
dependencies { wanted("%s") }
tasks.register("resolve") { val files = wanted.incoming.files; doLast { check(files.files.size == 1) } }
"""


class Registry(http.server.BaseHTTPRequestHandler):
    """Serves the group `served` after REFUSALS refusals of each file, and knows nothing else."""

    asked: collections.Counter = collections.Counter()

    def do_GET(self) -> None:
        self.asked[self.path] += 1
        if not self.path.startswith("/served/") or not self.path.endswith((".pom", ".jar")):
            status, body = 404, b""
        elif self.path.endswith(".pom") and self.asked[self.path] <= REFUSALS:
            status, body = 503, b""
        elif self.path.endswith(".pom"):
            version = self.path.split("/")[-2]
            status, body = 200, (
                "<project><modelVersion>4.0.0</modelVersion><groupId>served</groupId>"
                f"<artifactId>library</artifactId><version>{version}</version></project>"
            ).encode()
        else:
            jar = io.BytesIO()
            zipfile.ZipFile(jar, "w").close()
            status, body = 200, jar.getvalue()
        self.send_response(status)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        if self.command == "GET":
            self.wfile.write(body)

    do_HEAD = do_GET

    def log_message(self, *args: object) -> None:
        pass


def main() -> int:
    server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Registry)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    version = uuid.uuid4().hex  # Gradle remembers what it resolved: never the same library twice
    # One Gradle process for the five builds, shared with nobody (its arguments are its own); it ends by itself.
    own_daemon = ["--daemon", f"-Dorg.gradle.jvmargs=-Xmx512m -Dretry.check={version}",
                  "-Dorg.gradle.daemon.idletimeout=5000"]
    failures = []
    with tempfile.TemporaryDirectory() as folder:
        project = Path(folder)
        shutil.copy(ROOT / "gradlew", project)
        shutil.copy(ROOT / "gradle.properties", project)
        shutil.copytree(ROOT / "gradle" / "wrapper", project / "gradle" / "wrapper")
        (project / "settings.gradle.kts").write_text(SETTINGS % {"server": f"http://127.0.0.1:{server.server_port}/"})

        def gradle(build: str, *arguments: str) -> tuple[int, str]:
            (project / "build.gradle.kts").write_text(build)
            run = subprocess.run(
                ["./gradlew", *own_daemon, "--console=plain", *arguments], cwd=project, text=True,
                stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
            )
            return run.returncode, run.stdout

        def expect(what: str, holds: bool, output: str) -> None:
            print(("ok   " if holds else "FAIL ") + what, flush=True)
            if not holds:
                failures.append(what)
                print(output)

        code, output = gradle(RESOLVE % f"served:library:{version}", "resolve")
        asked = Registry.asked[f"/served/library/{version}/library-{version}.pom"]
        expect(f"a library refused {REFUSALS} times is served in one run (asked {asked} times)",
               code == 0 and asked == REFUSALS + 1, output)
        code, output = gradle(RESOLVE % f"missing:library:{version}", "resolve")
        expect("a missing library is recognised as a failed download", code != 0 and only_downloads_failed(output), output)
        code, output = gradle(RESOLVE % f"served:offline:{version}", "resolve", "--offline")
        expect("a library that is not there offline is not", code != 0 and "available for offline mode" in output
               and not only_downloads_failed(output), output)
        code, output = gradle(f'plugins {{ id("missing.plugin") version "{version}" }}', "help")
        expect("a missing plugin is recognised as a failed download", code != 0 and only_downloads_failed(output), output)
        code, output = gradle(
            'tasks.register("fails") { doLast { println("> Could not resolve a:b:1."); error("broken") } }', "fails")
        expect("a failure of our own that prints the same words is not", code != 0 and not only_downloads_failed(output), output)
    if failures:
        print("::error::Gradle no longer does what the download retries rely on: see gradle.properties and"
              " scripts/ci_download_retry.py")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
