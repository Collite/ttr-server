# SPDX-License-Identifier: Apache-2.0
"""Batched lemmas to the full-text plane, with S-1 identity on every write."""

from __future__ import annotations

import hashlib
from collections import defaultdict
from itertools import chain
from typing import Any
from unicodedata import is_normalized

from docproc._generated.org.tatrman.nlp.v1 import nlp_pb2 as pb
from docproc.kinds.common import meta, processing_units
from docproc.runtime.registry import KindResult, RunContext
from docproc.sdk.models import RunVisibility, Unit
from docproc.sdk.nlp import Nlp, identities
from docproc.sdk.store import StoreError, Warehouse


def _word_character(char: str) -> bool:
    return char.isalpha() or char.isdecimal()


def _alignment_payload(unit: Unit, alignment: pb.WordLemmaAlignment) -> dict[str, Any] | None:
    text = unit.content_text
    if alignment.version != 1 or not is_normalized("NFC", text):
        return None
    content_hash = "sha256:" + hashlib.sha256(text.encode()).hexdigest()
    if alignment.content_hash != content_hash or (unit.content_hash and unit.content_hash != content_hash):
        return None

    # Match every maximal word in order, using the same NFC code-point bounds as the wire.
    bounds = []
    start = None
    for index, char in enumerate(chain(text, " ")):
        if _word_character(char):
            if start is None:
                start = index
        elif start is not None:
            bounds.append((start, index))
            start = None
    if len(bounds) != len(alignment.slots):
        return None

    slots = []
    for slot, (start, end) in zip(alignment.slots, bounds, strict=True):
        if (slot.start, slot.end) != (start, end):
            return None
        lemma = slot.lemma if slot.HasField("lemma") else None
        if lemma is not None and (
            not lemma or not is_normalized("NFC", lemma) or not all(_word_character(char) for char in lemma)
        ):
            return None
        slots.append({"start": start, "end": end, "lemma": lemma})
    return {"version": 1, "contentHash": content_hash, "slots": slots}


class Lemmatize:
    def __init__(self, nlp: Nlp, warehouse: Warehouse) -> None:
        self.nlp, self.warehouse = nlp, warehouse

    def _load_lemmas(self, run_id: str, rows: list[dict[str, Any]]) -> None:
        try:
            self.warehouse.load_lemmas(run_id, rows)
        except StoreError as error:
            if (
                error.status != 422
                or error.code != "lemmas/alignment"
                or not any("wordLemmaAlignment" in row for row in rows)
            ):
                raise
            # This rejection is atomic. Retry the same run's raw-only write when
            # the Store cannot use the companion (for example, Unicode version skew).
            raw_rows = [{key: value for key, value in row.items() if key != "wordLemmaAlignment"} for row in rows]
            self.warehouse.load_lemmas(run_id, raw_rows)

    def run(self, ctx: RunContext) -> KindResult:
        batch = int(ctx.manifest["engine"].get("batch", 64))
        if batch < 1:
            raise ValueError("lemmatize/invalid-batch")
        groups: dict[str, list[Unit]] = defaultdict(list)
        for unit in processing_units(ctx):
            groups[meta(unit, "lang")].append(unit)
        result = KindResult()
        lemmas: list[dict[str, Any]] = []
        used = []
        active = ctx.item.visibility == RunVisibility.ACTIVE
        for lang, units in groups.items():
            for start in range(0, len(units), batch):
                chunk = units[start : start + batch]
                response = self.nlp.lemmatize(
                    [u.content_text for u in chunk],
                    lang,
                    include_word_alignment=active,
                )
                models = identities(response.used)
                identity = next((ev for ev in models if ev["op"] == "LEMMATIZE"), None)
                if identity is None:
                    raise ValueError("nlp/no-model-identity")
                if len(response.results) != len(chunk):
                    raise ValueError("nlp/lemma-cardinality")
                used.extend(models)
                result.usage.nlp_calls += 1
                lemmatizer = f"{identity['engine']}:{identity['model']}@{identity['modelVersion']}"
                aligned_batch = active and len(response.word_alignments) == len(chunk)
                for index, (unit, legacy) in enumerate(zip(chunk, response.results, strict=True)):
                    row: dict[str, Any] = {
                        "unitId": unit.id,
                        "contentLemmas": " ".join(legacy.lemmas),
                        "lang": lang,
                        "lemmatizer": lemmatizer,
                    }
                    if aligned_batch:
                        alignment = _alignment_payload(unit, response.word_alignments[index])
                        if alignment is not None:
                            row["wordLemmaAlignment"] = alignment
                    lemmas.append(row)
        if lemmas and active:
            self._load_lemmas(ctx.item.run_id, lemmas)
        elif lemmas:
            result.sections["outputs"] = {
                "lemmas": [
                    {
                        "unitId": row["unitId"],
                        "lang": row["lang"],
                        "lemmatizer": row["lemmatizer"],
                        "lemmasSha256": "sha256:" + hashlib.sha256(row["contentLemmas"].encode()).hexdigest(),
                    }
                    for row in lemmas
                ]
            }
        result.sections["nlp-calls"] = {"calls": result.usage.nlp_calls, "used": used}
        return result
