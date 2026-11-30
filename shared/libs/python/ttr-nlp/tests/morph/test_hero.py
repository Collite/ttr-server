# SPDX-License-Identifier: Apache-2.0
"""Morphology and gazetteer controls for the original hero spellings."""

from __future__ import annotations

from pathlib import Path

import pytest

from ttrnlp.gazetteer import load_list
from ttrnlp.morph.annotate import FEATURE_PROVENANCE, annotate_morph, build_document
from ttrnlp.morph.gazetteer import build_morph_gazetteer
from ttrnlp.morph.helpers import feats_has, lemma_any, upos_any
from ttrnlp.morph.records import (
    MATCHED_EXACT,
    PROVENANCE_LEXICON,
    PROVENANCE_STATISTICAL,
)
from ttrnlp.morph.snapshot import load_morph

FIXTURES = Path(__file__).resolve().parents[1] / "fixtures" / "morph"
SNAPSHOT = FIXTURES / "cs-test.morph.snap"

HERO = "Porovnej tržby Kauflandu za loňský rok s letošním"
HERO_FOLDED = "porovnej trzby kauflandu za lonsky rok s letosnim"


@pytest.fixture(scope="module")
def state():
    return load_morph([SNAPSHOT])


@pytest.fixture(scope="module")
def gazetteer():
    return build_morph_gazetteer([load_list(FIXTURES / "lm-hero.list.yaml")])


def run(text: str, state, gazetteer):
    events: list[tuple[str, str, str]] = []
    doc = build_document(text)
    annotate_morph(doc, state, miss_sink=lambda *e: events.append(e), world="lm-test")
    gazetteer.annotate(doc)
    return doc, events


@pytest.mark.parametrize("text", [HERO, HERO_FOLDED])
def test_the_unknown_entity_is_reported_and_marked(text, state, gazetteer):
    """One miss, and it is the word the query is about."""
    doc, events = run(text, state, gazetteer)
    assert [e[1] for e in events] == [text.split()[2]]
    assert events[0][0] == "lm-test"
    token = next(
        t
        for t in doc.annset("").with_type("Token")
        if t.features["text"].lower().startswith("kaufland")
    )
    assert token.features[FEATURE_PROVENANCE] == PROVENANCE_STATISTICAL
    assert token.features["lemma"] in ("Kaufland", "kaufland")


def test_the_folded_variant_resolves_through_the_index(state):
    """…and every other word comes back as curated vocabulary."""
    doc = build_document(HERO_FOLDED)
    annotate_morph(doc, state)
    provenances = {
        t.features["text"]: t.features[FEATURE_PROVENANCE]
        for t in doc.annset("").with_type("Token")
    }
    assert provenances["trzby"] == PROVENANCE_LEXICON
    assert provenances["lonsky"] == PROVENANCE_LEXICON
    assert provenances["letosnim"] == PROVENANCE_LEXICON
    assert provenances["kauflandu"] == PROVENANCE_STATISTICAL


def test_exact_beats_folded_in_the_ranking(state):
    """B-F3, on the pair the fixture was built around.

    *byt* is a flat and *být* is "to be". Asking for the unaccented form gets
    both, and the one that matched AS WRITTEN leads — this is the ordering the
    hero's folded twin depends on for every one of its words.
    """
    result = state.lookup("byt")
    assert result.matched_via == MATCHED_EXACT
    assert [a.lemma for a in result.analyses] == ["byt", "být"]


# ── T5: the PAMPAC helpers, on the hero document ─────────────────────────────


@pytest.fixture
def hero_doc(state):
    doc = build_document(HERO)
    annotate_morph(doc, state)
    return doc


def _token(doc, text: str):
    tokens = doc.annset("").with_type("Token")
    return next(t for t in tokens if t.features["text"] == text)


def test_lemma_any_fires_on_the_hero(hero_doc):
    matcher = lemma_any("tržba", "obrat")
    assert matcher(_token(hero_doc, "tržby").features["lemmas"])
    assert not matcher(_token(hero_doc, "rok").features["lemmas"])


def test_lemma_any_reads_a_single_engine_lemma_too(hero_doc):
    assert lemma_any("tržba")(_token(hero_doc, "tržby").features["lemma"])


def test_upos_any_reads_the_analyses(hero_doc):
    analyses = _token(hero_doc, "tržby").features["analyses"]
    assert upos_any("NOUN", "PROPN")(analyses)
    assert not upos_any("VERB")(analyses)


def test_feats_has_splits_atoms_rather_than_substring_matching(hero_doc):
    analyses = _token(hero_doc, "tržby").features["analyses"]
    assert feats_has("Case=Gen")(analyses)
    assert not feats_has("Case=Gen2")(analyses)
    assert not feats_has("Case")(analyses)
