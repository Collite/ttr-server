# SPDX-License-Identifier: Apache-2.0
"""Check the built distribution for the open/paid separation."""

from configparser import ConfigParser
from pathlib import Path
from sys import argv
from zipfile import ZipFile


def check(wheel: Path) -> None:
    with ZipFile(wheel) as archive:
        names = archive.namelist()
        if any(name.startswith("ttrnlp/rules/") for name in names):
            raise SystemExit(f"{wheel}: bundled rule engine")
        for name in names:
            if name.endswith(".dist-info/entry_points.txt"):
                entries = ConfigParser()
                entries.read_string(archive.read(name).decode("utf-8"))
                if entries.has_option("ttrnlp.stages", "rules"):
                    raise SystemExit(f"{wheel}: bundled rules registration")


if __name__ == "__main__":
    if len(argv) != 2:
        raise SystemExit("usage: check_open_wheel.py WHEEL")
    check(Path(argv[1]))
