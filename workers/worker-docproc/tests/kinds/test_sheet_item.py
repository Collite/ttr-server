# SPDX-License-Identifier: Apache-2.0
"""mini-rag's item steps over the two product sheets: from split's sections to one item on every section.

The language service's answers are recordings of the real one. No step asks the lex-matcher or the store.
"""

from __future__ import annotations

import json
from dataclasses import replace

import pytest

from docproc.kinds.classify import Classify
from docproc.kinds.nlp_pipeline import NlpPipeline
from docproc.kinds.rule import Rule
from docproc.runtime.predicate import Predicate
from docproc.runtime.registry import RunContext
from docproc.sdk.models import Annotation, Unit, UnitKind
from tests.extraction import registry
from tests.fakes import PACK, FakeWarehouse
from tests.fakes_nlp import recorded_nlp
from tests.pack import DOCS, assert_golden, context, expected, units_of

SHEETS = [d for d in DOCS if d.startswith("sheet")]


def numbered(annotations: list[Annotation], start: int) -> list[Annotation]:
    """The ids the warehouse gives at load."""
    for n, a in enumerate(annotations):
        a.id = start + n
    return annotations


def kinds(doc: str) -> list[Annotation]:
    return numbered(Classify().run(context(doc, "classify-sheet")).annotations, 100)


def mentions(doc: str) -> list[Annotation]:
    with recorded_nlp() as nlp:
        result = NlpPipeline(nlp).run(context(doc, "sheet-mentions"))
    # cz-mentions' note on a date the language service gives no value; no date is read from a sheet
    assert {v.payload()["rule"] for v in result.verdicts} <= {"nlp/date-no-value"}
    return numbered([a for a in result.annotations if a.type == "Mention"], 200)


def sheet_items(doc: str, annotations: list[Annotation]) -> tuple[RunContext, list[Annotation]]:
    units = units_of(doc)
    ctx = replace(context(doc, "sheet-item"), units={u.id: u for u in units}, annotations=annotations)
    result = Rule(FakeWarehouse(units), registry(), str(PACK)).run(ctx)
    assert not result.verdicts
    return ctx, result.annotations


def section_ids(doc: str) -> dict[int, str]:
    return {u.id: s["id"] for u, s in zip(units_of(doc)[1:], expected(doc)["sections"], strict=True)}


@pytest.mark.parametrize("doc", SHEETS)
def test_each_section_has_its_kind(doc: str) -> None:
    labels = kinds(doc)
    assert [a.payload()["kind"] for a in labels] == [s["sectionKind"] for s in expected(doc)["sections"]]
    when = Predicate(context(doc, "sheet-mentions").manifest["graph"]["when"])
    assert all(when.evaluate([a]) for a in labels)
    assert_golden("classify-sheet", doc, labels, {u.id: u for u in units_of(doc)})


@pytest.mark.parametrize("doc", SHEETS)
def test_the_sections_that_name_the_item_are_found(doc: str) -> None:
    ids = section_ids(doc)
    found = mentions(doc)
    assert [(ids[a.unit_id], a.spans[0].start, a.spans[0].end, a.payload()["surface"]) for a in found] == [
        (m["section"], m["span"]["start"], m["span"]["end"], m["surface"]) for m in expected(doc)["mentions"]
    ]
    for a in found:
        assert a.payload()["concept"] == "cn.Item"
        assert a.payload()["linkMethod"] == "gazetteer"
        assert "member" not in a.payload()


@pytest.mark.parametrize("doc", SHEETS)
def test_every_section_gets_the_sheets_item(doc: str) -> None:
    """Also the sections that do not name it, such as the weight in sheet-002's table (q07); once for each mention."""
    named = mentions(doc)
    ctx, items = sheet_items(doc, kinds(doc) + named)
    ids = section_ids(doc)
    assert sorted((ids[a.unit_id], a.payload()["concept"], a.payload()["surface"]) for a in items) == sorted(
        (s["section"], s["concept"], s["surface"]) for s in expected(doc)["sheetItems"]
    )
    assert {a.unit_id for a in items} == set(ids)
    assert len({m["section"] for m in expected(doc)["mentions"]}) < len(ids)
    assert len(items) == len(ids) * len(named)
    for a in items:
        assert a.type == "Mention" and a.payload()["kind"] == "sheet_item" and a.spans == []
        assert a.payload()["linkMethod"] == "inherited"
        assert "member" not in a.payload()
        assert len(a.derived_from) == 2
    assert_golden("sheet-item", doc, items, ctx.units)


@pytest.mark.parametrize("doc", SHEETS)
def test_the_store_knows_the_type_of_every_answer(doc: str) -> None:
    """The store takes a type only by its registry key. A selector such as Mention[sheet_item] is not one."""
    named = mentions(doc)
    answers = kinds(doc) + named + sheet_items(doc, kinds(doc) + named)[1]
    assert {a.type for a in answers} <= set(registry().entries)


@pytest.mark.parametrize("doc", SHEETS)
def test_a_sheet_that_names_no_item_passes_nothing_on(doc: str) -> None:
    assert sheet_items(doc, kinds(doc))[1] == []


def named_by_hand(doc: str, surface: str, unit_id: int) -> Annotation:
    """A gazetteer mention with another wording, as the language service would give it."""
    payload = mentions(doc)[0].payload() | {"surface": surface}
    return mentions(doc)[0].model_copy(update={"id": 900, "unit_id": unit_id, "payload_json": json.dumps(payload)})


def test_a_stray_name_links_the_whole_sheet() -> None:
    """The documented limit: "a gentle breeze" is enough, because the name list holds the plain word and ignores case.

    Harmless while mini-rag holds product sheets only. The mention is written by hand: neither sheet has the word.
    """
    doc = "sheet-001.en.html"
    names = [line.split("\t")[-1] for line in (PACK / "gazetteers/items.tsv").read_text(encoding="utf-8").splitlines()]
    assert "Breeze" in names
    last = max(section_ids(doc))
    _, items = sheet_items(doc, kinds(doc) + [named_by_hand(doc, "breeze", last)])
    assert {a.unit_id for a in items} == set(section_ids(doc))
    assert {a.payload()["surface"] for a in items} == {"breeze"}


def test_two_items_in_a_sheet_are_both_on_every_section() -> None:
    """The documented limit: the rule language has no "only one"."""
    doc = "sheet-001.en.html"
    named = mentions(doc)
    _, items = sheet_items(doc, kinds(doc) + named + [named_by_hand(doc, "Breeze Tower Fan", named[0].unit_id)])
    per_section: dict[int, set[str]] = {}
    for a in items:
        per_section.setdefault(a.unit_id, set()).add(a.payload()["surface"])
    assert per_section == {uid: {"Aurora Desk Lamp", "Breeze Tower Fan"} for uid in section_ids(doc)}


def test_an_item_does_not_reach_another_document() -> None:
    doc = "sheet-001.en.html"
    stranger = Unit(id=77, source_id=7, kind=UnitKind.SECTION, content_text="x")
    label = kinds(doc)[0].model_copy(update={"id": 901, "unit_id": 77})
    units = units_of(doc)
    ctx = replace(
        context(doc, "sheet-item"),
        units={u.id: u for u in [*units, stranger]},
        annotations=kinds(doc) + mentions(doc) + [label],
    )
    result = Rule(FakeWarehouse(units), registry(), str(PACK)).run(ctx)
    assert 77 not in {a.unit_id for a in result.annotations}
