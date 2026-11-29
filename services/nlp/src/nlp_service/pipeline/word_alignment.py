# SPDX-License-Identifier: Apache-2.0
"""Exact companion word slots over NFC text for the BatchLemmatize RPC."""

from __future__ import annotations

from collections.abc import Sequence
from dataclasses import dataclass
from hashlib import sha256
from itertools import accumulate, chain
from unicodedata import normalize

from ttrnlp.client.backends import MorphoditaLemmaRow

from nlp_service.engines.base import Token


@dataclass(frozen=True)
class WordLemmaSlot:
    start: int
    end: int
    lemma: str | None


@dataclass(frozen=True)
class WordLemmaAlignment:
    content_hash: str
    slots: list[WordLemmaSlot]
    version: int = 1


def align_morphodita_forms(text: str, rows: Sequence[MorphoditaLemmaRow]) -> WordLemmaAlignment:
    nfc_text = normalize("NFC", text)
    return _word_alignment(nfc_text, _vertical_lemmas(nfc_text, rows))


def align_positioned_tokens(text: str, tokens: Sequence[Token]) -> WordLemmaAlignment:
    nfc_text = normalize("NFC", text)
    return _word_alignment(nfc_text, _positioned_lemmas(text, nfc_text, tokens))


def _word_character(char: str) -> bool:
    return char.isalpha() or char.isdecimal()


def _word_alignment(nfc_text: str, lemmas: dict[tuple[int, int], str]) -> WordLemmaAlignment:
    slots: list[WordLemmaSlot] = []
    start = None
    for index, char in enumerate(chain(nfc_text, " ")):
        if _word_character(char):
            if start is None:
                start = index
        elif start is not None:
            slots.append(WordLemmaSlot(start, index, lemmas.get((start, index))))
            start = None
    return WordLemmaAlignment(f"sha256:{sha256(nfc_text.encode('utf-8')).hexdigest()}", slots)


def _word_lemma(lemma: str | None) -> str | None:
    if not isinstance(lemma, str):
        return None
    nfc = normalize("NFC", lemma)
    return nfc if nfc and all(_word_character(char) for char in nfc) else None


def _vertical_lemmas(
    text: str, rows: Sequence[MorphoditaLemmaRow],
) -> dict[tuple[int, int], str]:
    # Vertical rows only attest their ordered forms. A form has a unique span
    # only if its leftmost and rightmost ordered placements are the same.
    forms = [normalize("NFC", row.form) for row in rows]
    earliest: list[int] = []
    cursor = 0
    for form in forms:
        start = text.find(form, cursor)
        if not form or start == -1:
            return {}
        earliest.append(start)
        cursor = start + len(form)

    lemmas: dict[tuple[int, int], str] = {}
    cursor = len(text)
    for form, row, leftmost in zip(reversed(forms), reversed(rows), reversed(earliest), strict=True):
        start = text.rfind(form, 0, cursor)
        if start == leftmost and row.has_lemma:
            lemma = _word_lemma(row.legacy_lemma)
            if lemma is not None:
                lemmas[start, start + len(form)] = lemma
        cursor = start
    return lemmas


def _decomposed_offsets(text: str) -> list[int]:
    # Canonically equivalent prefixes can be located by their lengths in NFD.
    # The slice comparison below also checks the actual canonical spelling.
    return list(accumulate((len(normalize("NFD", char)) for char in text), initial=0))


def _positioned_lemmas(text: str, nfc_text: str, tokens: Sequence[Token]) -> dict[tuple[int, int], str]:
    if not tokens:
        return {}
    original_offsets = _decomposed_offsets(text) if text != nfc_text else None
    nfc_indices = (
        {offset: index for index, offset in enumerate(_decomposed_offsets(nfc_text))}
        if original_offsets is not None else {}
    )
    spans: set[tuple[int, int, str | None]] = set()
    for token in tokens:
        start, end = token.char_start, token.char_end
        if not 0 <= start < end <= len(text) or not isinstance(token.text, str):
            continue
        surface = normalize("NFC", token.text)
        if normalize("NFC", text[start:end]) != surface:
            continue
        if original_offsets is not None:
            start = nfc_indices.get(original_offsets[start], -1)
            end = nfc_indices.get(original_offsets[end], -1)
            if not 0 <= start < end or nfc_text[start:end] != surface:
                continue
        spans.add((start, end, _word_lemma(token.lemma)))

    # Conflicting or overlapping evidence cannot establish either word's span.
    ordered = sorted(spans, key=lambda span: (span[0], span[1]))
    previous_end = 0
    lemmas: dict[tuple[int, int], str] = {}
    for index, (start, end, lemma) in enumerate(ordered):
        overlaps = start < previous_end or (index + 1 < len(ordered) and ordered[index + 1][0] < end)
        previous_end = max(previous_end, end)
        if not overlaps and lemma is not None:
            lemmas[start, end] = lemma
    return lemmas
