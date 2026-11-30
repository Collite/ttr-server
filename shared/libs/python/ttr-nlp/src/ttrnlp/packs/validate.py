# SPDX-License-Identifier: Apache-2.0
"""Validate lists and installed stage sources via the service loader."""

from __future__ import annotations

from collections.abc import Iterable, Mapping
from typing import TYPE_CHECKING, Any

from ttrnlp.packs.diag import Diagnostic
from ttrnlp.packs.loader import check_pipelines, gather_sources

if TYPE_CHECKING:
    from ttrnlp.stages import Stage


def validate_sources(
    sources: Iterable[str],
    *,
    pipelines: Mapping[str, Any] | None = None,
    stages: Mapping[str, Stage] | None = None,
) -> list[Diagnostic]:
    """Validate sources and return every diagnostic, raising nothing.

    Goes through the installed stages exactly as ``load_sources`` does (OL-C10).

    Args:
        sources: Directories, single files, or ``http(s)`` URLs — exactly what
            ``load_sources`` takes.
        pipelines: A pipeline table to check references against (§7).
        stages: The stages to validate through; defaults to the installed ones.

    Returns:
        Every diagnostic found, in source order. Empty means the sources would
        load.
    """
    gathered = gather_sources(sources, stages=stages)
    diagnostics = list(gathered.diagnostics)
    diagnostics.extend(check_pipelines(gathered, pipelines))
    diagnostics.extend(gathered.availability_diagnostics)
    return diagnostics


__all__ = ["validate_sources"]
