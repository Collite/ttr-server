# SPDX-License-Identifier: Apache-2.0
"""mini-rag's item steps over the two product sheets: from split's sections to one item on every section.

The language service's answers are recordings of the real one; the lex-matcher's are authored (`px-authored.json`).
"""

from __future__ import annotations

import json
from collections.abc import Callable
from dataclasses import replace
from typing import Any

import pytest

from docproc.kinds.classify import Classify
from docproc.kinds.link import Link
from docproc.kinds.nlp_pipeline import NlpPipeline
from docproc.kinds.rule import Rule
from docproc.runtime.predicate import Predicate
from docproc.runtime.registry import RunContext
from docproc.sdk.models import Annotation, Unit, UnitKind
from tests.extraction import registry
from tests.fakes import PACK, FakeWarehouse
from tests.fakes_lexmatcher import recorded_lexmatcher
from tests.fakes_nlp import recorded_nlp
from tests.pack import DOCS, assert_golden, context, expected, units_of

SHEETS = [d for d in DOCS if d.startswith("sheet")]


class NoKnn(FakeWarehouse):
    """A store that refuses `/findSimilar`: it embeds the text it is asked about, which is paid."""

    def find_similar(self, *args: Any, **kwargs: Any) -> Any:
        raise AssertionError("link-sheet asked for a kNN")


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


def linked(doc: str) -> list[Annotation]:
    ctx = replace(context(doc, "link-sheet"), annotations=mentions(doc))
    with recorded_lexmatcher() as lex:
        return numbered(Link(lex, NoKnn(units_of(doc))).run(ctx).annotations, 300)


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
def test_the_sections_that_name_the_item_are_linked_without_a_knn(doc: str) -> None:
    ids = section_ids(doc)
    found = [
        (ids[a.unit_id], a.spans[0].start, a.spans[0].end, a.payload()["surface"], a.payload()["member"]["id"])
        for a in linked(doc)
        if a.type == "Mention"
    ]
    assert found == [
        (m["section"], m["span"]["start"], m["span"]["end"], m["surface"], m["member"]["id"])
        for m in expected(doc)["mentions"]
    ]


@pytest.mark.parametrize("doc", SHEETS)
def test_every_section_gets_the_sheets_item(doc: str) -> None:
    """Also the sections that do not name it, such as the weight in sheet-002's table (q07)."""
    ctx, items = sheet_items(doc, kinds(doc) + mentions(doc) + linked(doc))
    ids = section_ids(doc)
    assert [
        (ids[a.unit_id], a.payload()["concept"], a.payload()["member"]["id"], a.payload()["surface"]) for a in items
    ] == [(s["section"], s["concept"], s["member"]["id"], s["surface"]) for s in expected(doc)["sheetItems"]]
    assert {a.unit_id for a in items} == set(ids)
    assert len({m["section"] for m in expected(doc)["mentions"]}) < len(ids)
    for a in items:
        assert a.type == "Mention[sheet_item]" and a.spans == []
        assert a.payload()["linkMethod"] == "inherited"
        assert len(a.derived_from) == 2
    assert_golden("sheet-item", doc, items, ctx.units)


def raw_only(annotations: list[Annotation]) -> list[Annotation]:
    """The link abstained with no candidate: a Decision, and the gazetteer's mention stays unrefined."""
    return [a for a in annotations if not (a.type == "Mention" and a.derived_from)]


def abstained(annotations: list[Annotation]) -> list[Annotation]:
    """The link abstained and kept its candidates (`linkMethod: abstain`, no concept, no member)."""
    out = []
    for a in annotations:
        if a.type == "Mention" and a.derived_from:
            p = {k: v for k, v in a.payload().items() if k not in ("concept", "member")}
            a = a.model_copy(update={"payload_json": json.dumps(p | {"linkMethod": "abstain"})})
        out.append(a)
    return out


@pytest.mark.parametrize("fault", [raw_only, abstained])
@pytest.mark.parametrize("doc", SHEETS)
def test_an_abstaining_link_passes_nothing_on(doc: str, fault: Callable[[list[Annotation]], list[Annotation]]) -> None:
    chain = mentions(doc) + linked(doc)
    assert sheet_items(doc, kinds(doc) + fault(chain))[1] == []
    # one section that links is enough for all of them
    first = min(a.unit_id for a in chain if a.type == "Mention" and a.derived_from)
    mixed = [a for a in chain if a.unit_id == first] + fault([a for a in chain if a.unit_id != first])
    assert {a.unit_id for a in sheet_items(doc, kinds(doc) + mixed)[1]} == set(section_ids(doc))


def test_two_items_in_a_sheet_are_both_on_every_section() -> None:
    """The documented limit: the rule language has no "only one"."""
    doc = "sheet-001.en.html"
    chain = linked(doc)
    other = next(a for a in chain if a.type == "Mention")
    payload = other.payload() | {"member": {**other.payload()["member"], "id": "HL-9999"}}
    second = other.model_copy(update={"id": 900, "payload_json": json.dumps(payload)})
    _, items = sheet_items(doc, kinds(doc) + chain + [second])
    per_section: dict[int, set[str]] = {}
    for a in items:
        per_section.setdefault(a.unit_id, set()).add(a.payload()["member"]["id"])
    assert per_section == {uid: {"HL-1001", "HL-9999"} for uid in section_ids(doc)}


def test_an_item_does_not_reach_another_document() -> None:
    doc = "sheet-001.en.html"
    stranger = Unit(id=77, source_id=7, kind=UnitKind.SECTION, content_text="x")
    label = kinds(doc)[0].model_copy(update={"id": 901, "unit_id": 77})
    units = units_of(doc)
    ctx = replace(
        context(doc, "sheet-item"),
        units={u.id: u for u in [*units, stranger]},
        annotations=kinds(doc) + linked(doc) + [label],
    )
    result = Rule(FakeWarehouse(units), registry(), str(PACK)).run(ctx)
    assert 77 not in {a.unit_id for a in result.annotations}
