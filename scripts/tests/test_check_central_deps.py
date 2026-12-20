# SPDX-License-Identifier: Apache-2.0
"""Specs for check_central_deps.py against a repository made of files; no network leaves the machine."""

import contextlib
import http.server
import io
import sys
import tempfile
import threading
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import check_central_deps as checker  # noqa: E402


def pom(artifact, version, *dependencies):
    blocks = []
    for dependency in dependencies:
        group, name, wanted, *extra = dependency
        lines = [f"<groupId>{group}</groupId>", f"<artifactId>{name}</artifactId>"]
        if wanted:
            lines.append(f"<version>{wanted}</version>")
        lines.extend(extra)
        blocks.append(f"<dependency>{''.join(lines)}</dependency>")
    return (
        '<?xml version="1.0" encoding="UTF-8"?><project xmlns="http://maven.apache.org/POM/4.0.0">'
        f"<groupId>org.tatrman</groupId><artifactId>{artifact}</artifactId><version>{version}</version>"
        f"<dependencies>{''.join(blocks)}</dependencies></project>"
    )


def ttr(name, version, *extra):
    return ("org.tatrman", name, version, *extra)


class CheckCentralDeps(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)
        self.central = self.root / "central"
        self.central.mkdir()

    def on_central(self, artifact, version, *dependencies):
        folder = self.central / "org/tatrman" / artifact / version
        folder.mkdir(parents=True)
        (folder / f"{artifact}-{version}.pom").write_text(pom(artifact, version, *dependencies))

    def run_check(self, *releasing, repository=None):
        paths = []
        for index, content in enumerate(releasing):
            path = self.root / f"pom-{index}.xml"
            path.write_text(content)
            paths.append(str(path))
        output = io.StringIO()
        with contextlib.redirect_stdout(output):
            code = checker.main(["--repository", repository or self.central.as_uri(), *paths])
        return code, output.getvalue()

    def test_passes_when_every_dependency_is_served(self):
        self.on_central("plan-proto", "1.0.0")
        code, output = self.run_check(pom("server-proto", "2.0.0", ttr("plan-proto", "1.0.0")))
        self.assertEqual(0, code, output)

    def test_names_a_missing_dependency_and_who_requires_it(self):
        self.on_central("plan-proto", "1.0.0")
        code, output = self.run_check(pom("server-proto", "2.0.0", ttr("plan-proto", "1.0.1")))
        self.assertEqual(1, code, output)
        self.assertIn("org.tatrman:plan-proto:1.0.1 (required by org.tatrman:server-proto:2.0.0)", output)

    def test_follows_the_dependencies_of_a_dependency(self):
        self.on_central("translator", "1.0.0", ttr("plan-proto", "1.0.1"))
        code, output = self.run_check(pom("transfer", "2.0.0", ttr("translator", "1.0.0")))
        self.assertEqual(1, code, output)
        self.assertIn("org.tatrman:plan-proto:1.0.1 (required by org.tatrman:translator:1.0.0)", output)

    def test_does_not_ask_for_what_the_run_publishes(self):
        code, output = self.run_check(
            pom("server-proto", "2.0.0"), pom("meta-client", "2.0.0", ttr("server-proto", "2.0.0"))
        )
        self.assertEqual(0, code, output)

    def test_asks_for_an_older_version_of_something_the_run_publishes(self):
        code, output = self.run_check(
            pom("server-proto", "2.0.0"), pom("meta-client", "2.0.0", ttr("server-proto", "1.0.0"))
        )
        self.assertEqual(1, code, output)
        self.assertIn("org.tatrman:server-proto:1.0.0", output)

    def test_ignores_what_a_consumer_never_pulls(self):
        code, output = self.run_check(
            pom(
                "server-proto",
                "2.0.0",
                ttr("only-in-tests", "1.0.0", "<scope>test</scope>"),
                ttr("provided-by-the-host", "1.0.0", "<scope>provided</scope>"),
                ttr("optional", "1.0.0", "<optional>true</optional>"),
                ("com.google.guava", "guava", "33.0.0-jre"),
            )
        )
        self.assertEqual(0, code, output)

    def test_refuses_a_dependency_without_a_plain_version(self):
        for version in ("", "[1.0,2.0)", "${other.version}"):
            with self.subTest(version=version):
                code, output = self.run_check(pom("server-proto", "2.0.0", ttr("plan-proto", version)))
                self.assertEqual(1, code, output)
                self.assertIn("no plain version", output)

    def test_no_pom_is_not_a_pass(self):
        code, output = self.run_check()
        self.assertEqual(2, code, output)

    def test_a_repository_that_fails_is_not_a_pass(self):
        class Broken(http.server.BaseHTTPRequestHandler):
            def do_GET(self):
                self.send_response(503)
                self.end_headers()

            def log_message(self, *args):
                pass

        server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Broken)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        with mock.patch.object(checker.time, "sleep"):
            code, output = self.run_check(
                pom("server-proto", "2.0.0", ttr("plan-proto", "1.0.0")),
                repository=f"http://127.0.0.1:{server.server_address[1]}",
            )
        self.assertEqual(2, code, output)
        self.assertIn("HTTP 503", output)


if __name__ == "__main__":
    unittest.main()
