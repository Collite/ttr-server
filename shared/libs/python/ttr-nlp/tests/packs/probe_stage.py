# SPDX-License-Identifier: Apache-2.0
"""A test provider for stage discovery, reference checking and source loading."""

from dataclasses import dataclass
from importlib.metadata import EntryPoint
from types import MappingProxyType

from ttrnlp.packs.diag import NLS_PACK_001, NLS_PACK_004, error
from ttrnlp.stages import GROUP, StageTrace, installed_stages


@dataclass(frozen=True)
class Phase:
    phase: str


@dataclass(frozen=True)
class Entry:
    phases: tuple[Phase, ...] = (Phase("p"),)


class ProbeStage:
    # The legacy config spelling names this stage. Its fixture format is invented.
    name = "rules"
    source_suffixes = (".sample.yaml",)

    def load(self, files):
        entries, origins, diagnostics = {}, {}, []
        for file in files:
            value = file.text.strip()
            if not value.isidentifier():
                diagnostics.append(
                    error(
                        NLS_PACK_001,
                        f"invalid entry {value!r}",
                        source=file.path,
                        pack="broken",
                    )
                )
            elif value in entries:
                diagnostics.append(
                    error(
                        NLS_PACK_001,
                        f"duplicate pack id {value!r}; first in {origins[value]}",
                        source=file.path,
                        pack=value,
                    )
                )
            else:
                entries[value] = Entry()
                origins[value] = file.path
        return MappingProxyType(entries), diagnostics

    def check_refs(self, state, refs):
        diagnostics = []
        for ref in refs:
            pack, phase = ref.get("pack"), ref.get("phase")
            if pack not in state:
                diagnostics.append(
                    error(NLS_PACK_004, f"no pack {pack!r}; loaded: {sorted(state)}")
                )
            elif phase != "p":
                diagnostics.append(
                    error(NLS_PACK_004, f"has no phase {phase!r}", pack=pack)
                )
        return diagnostics

    def status(self, state):
        return {"packs_loaded": len(state)}

    def run(self, doc, state, ref):
        return StageTrace(ref["phase"], 0, 0)


def entry(name, value=f"{__name__}:ProbeStage"):
    return EntryPoint(name=name, value=value, group=GROUP)


def probe_stages():
    return installed_stages([entry("rules")])
