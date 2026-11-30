# SPDX-License-Identifier: Apache-2.0
"""The open tree and its installed distribution use the generic stage protocol."""

from __future__ import annotations

import ast
import importlib.util
import subprocess
from pathlib import Path

import pytest

from ttrnlp.cli import main
from ttrnlp.stages import installed_stages

SRC = Path(__file__).resolve().parents[1] / "src" / "ttrnlp"
REPO = SRC.parents[5]
FORBIDDEN = ("ttrnlp.rules", "ttrnlp_rules", "ttr_licence")


def forbidden_imports(text: str):
    for node in ast.walk(ast.parse(text)):
        if isinstance(node, ast.Import):
            names = [alias.name for alias in node.names]
        elif isinstance(node, ast.ImportFrom) and node.level == 0 and node.module:
            names = [f"{node.module}.{alias.name}" for alias in node.names]
        else:
            continue
        for name in names:
            if any(
                name == prefix or name.startswith(prefix + ".") for prefix in FORBIDDEN
            ):
                yield node.lineno, name


def test_open_sources_do_not_import_the_paid_packages():
    tracked = subprocess.check_output(
        ["git", "ls-files", "-z", "--", "*.py"], cwd=REPO, text=True
    )
    offenders = [
        f"{rel}:{line} imports {name}"
        for rel in tracked.rstrip("\0").split("\0")
        for line, name in forbidden_imports((REPO / rel).read_text(encoding="utf-8"))
    ]
    assert not offenders, "\n".join(offenders)


def test_fence_detects_direct_and_from_imports():
    planted = (
        "from ttrnlp import rules\n"
        "import ttrnlp_rules.stage\n"
        "from ttr_licence import Licence\n"
    )
    assert list(forbidden_imports(planted)) == [
        (1, "ttrnlp.rules"),
        (2, "ttrnlp_rules.stage"),
        (3, "ttr_licence.Licence"),
    ]


def test_open_package_has_no_rules_module_or_provider():
    assert not (SRC / "rules").exists()
    assert importlib.util.find_spec("ttrnlp.rules") is None
    assert "rules" not in installed_stages()


def test_open_validator_refuses_the_paid_model_option(capsys):
    with pytest.raises(SystemExit) as raised:
        main(["validate", "lists/", "--model", "model/"])
    assert raised.value.code == 2
    assert "--model" in capsys.readouterr().err
