#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Refuse a public release whose org.tatrman dependencies are not on Maven Central.

Every build of ours takes org.tatrman from GitHub Packages, so a library can depend on a version that only exists
there, and the release still goes green. Someone outside has Maven Central only and cannot resolve it.

Give it the POMs the run is about to publish. It walks every org.tatrman dependency of theirs that the run does not
itself publish, and the dependencies of those, and fails naming each one Central does not serve.

  check_central_deps.py [--repository URL]... POM...

--repository replaces the default (Maven Central) and may be repeated; it is for tests and for trying a repair.

Exit 0: all there. 1: something is missing or has no plain version. 2: the question could not be asked.
"""

import argparse
import sys
import time
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET

GROUP = "org.tatrman"
CENTRAL = "https://repo1.maven.org/maven2"
NS = {"m": "http://maven.apache.org/POM/4.0.0"}


class Unreachable(Exception):
    pass


def text(element, path):
    found = element.find(path, NS)
    return found.text.strip() if found is not None and found.text else ""


def parse(pom):
    """Return the POM's own coordinate (artifact, version) and its org.tatrman dependencies."""
    root = ET.fromstring(pom)
    own = (text(root, "m:artifactId"), text(root, "m:version") or text(root, "m:parent/m:version"))
    managed = {}
    dependencies = []
    for dependency in root.findall("m:dependencyManagement/m:dependencies/m:dependency", NS):
        if text(dependency, "m:groupId") != GROUP:
            continue
        coordinate = (text(dependency, "m:artifactId"), text(dependency, "m:version"))
        managed[coordinate[0]] = coordinate[1]
        if text(dependency, "m:scope") == "import":
            dependencies.append(coordinate)
    for dependency in root.findall("m:dependencies/m:dependency", NS):
        if text(dependency, "m:groupId") != GROUP:
            continue
        # What a consumer's build does not pull, it cannot fail on.
        if text(dependency, "m:scope") in ("test", "provided") or text(dependency, "m:optional") == "true":
            continue
        artifact = text(dependency, "m:artifactId")
        dependencies.append((artifact, text(dependency, "m:version") or managed.get(artifact, "")))
    return own, dependencies


def fetch(url, attempts=3):
    """The bytes at url, or None when the repository says there is no such file."""
    for attempt in range(1, attempts + 1):
        try:
            with urllib.request.urlopen(url, timeout=30) as response:
                return response.read()
        except urllib.error.HTTPError as error:
            if error.code == 404:
                return None
            failure = f"HTTP {error.code}"
        except urllib.error.URLError as error:
            if isinstance(error.reason, FileNotFoundError):
                return None
            failure = str(error.reason)
        except OSError as error:
            failure = str(error)
        if attempt < attempts:
            time.sleep(2 * attempt)
    raise Unreachable(f"{url}: {failure}")


def check(poms, repositories):
    """Return (problems, number of dependencies looked up). A problem maps a description to who requires it."""
    parsed = [parse(pom) for pom in poms]
    published = {own for own, _ in parsed}
    queue = [(dependency, own) for own, dependencies in parsed for dependency in dependencies]
    required_by = {}
    problems = {}
    asked = set()
    while queue:
        (artifact, version), requirer = queue.pop(0)
        if (artifact, version) in published:
            continue
        name = f"{GROUP}:{artifact}:{version}"
        required_by.setdefault(name, set()).add(f"{GROUP}:{requirer[0]}:{requirer[1]}")
        if name in asked:
            continue
        asked.add(name)
        if not version or any(mark in version for mark in "$[](),+"):
            problems[name] = "no plain version"
            continue
        path = f"{GROUP.replace('.', '/')}/{artifact}/{version}/{artifact}-{version}.pom"
        for repository in repositories:
            pom = fetch(f"{repository.rstrip('/')}/{path}")
            if pom is not None:
                _, dependencies = parse(pom)
                queue.extend((dependency, (artifact, version)) for dependency in dependencies)
                break
        else:
            problems[name] = "not on Maven Central"
    return {name: (why, sorted(required_by[name])) for name, why in problems.items()}, len(asked)


def main(argv):
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--repository", action="append", help=f"default: {CENTRAL}")
    parser.add_argument("poms", nargs="*", metavar="POM")
    args = parser.parse_args(argv)
    if not args.poms:
        print("::error::no POM given, so nothing was checked")
        return 2
    contents = []
    for path in args.poms:
        with open(path, "rb") as handle:
            contents.append(handle.read())
    try:
        problems, asked = check(contents, args.repository or [CENTRAL])
    except Unreachable as error:
        print(f"::error::could not ask the repository, so nothing is known: {error}")
        return 2
    for name, (why, requirers) in sorted(problems.items()):
        print(f"::error::{why}: {name} (required by {', '.join(requirers)})")
    if problems:
        print(
            "Nothing from this run may go public: someone with Maven Central only could not resolve it. "
            "Release the named artifacts to Central first, or depend on versions that are there."
        )
        return 1
    print(f"{len(args.poms)} POMs checked; other {GROUP} dependencies looked up: {asked}; all on Maven Central")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
