# SPDX-License-Identifier: Apache-2.0
from collections.abc import Callable
from dataclasses import replace

import pytest

from docproc.kinds.classify import Classify
from docproc.runtime.predicate import Predicate
from docproc.runtime.registry import KindRegistry, RunContext
from tests.pack import DOCS, assert_golden, context, expected, new_context, section_context

REVIEWS = [d for d in DOCS if d.startswith("review")]


def checked(ctx: RunContext) -> RunContext:
    registry = KindRegistry()
    registry.register("classify", Classify())
    assert ctx.processor
    assert registry.manifest(ctx.processor) == ctx.manifest
    return ctx


def gold(doc: str) -> list[str]:
    """What classify-sections answers. It is not in the sheets' feed, whose golden kinds are classify-sheet's."""
    if doc not in REVIEWS:
        return [
            "claim_body" if s["sectionKind"] == "sheet_body" else s["sectionKind"] for s in expected(doc)["sections"]
        ]
    return [
        s.get(
            "sectionKind",
            "spec_table"
            if s.get("title") in ("Specifications", "Elektrické parametry", "Rozměry a hmotnost")
            else "claim_body",
        )
        for s in expected(doc)["sections"]
    ]


def labels(ctx: RunContext) -> list[str]:
    return [a.payload()["kind"] for a in Classify().run(checked(ctx)).annotations]


@pytest.mark.parametrize("doc", DOCS)
def test_pack_sections(doc: str) -> None:
    ctx = section_context(doc)
    result = Classify().run(checked(ctx))
    assert [a.payload()["kind"] for a in result.annotations] == gold(doc)
    assert_golden("classify", doc, result.annotations, ctx.units)


@pytest.mark.parametrize("doc", DOCS)
def test_review_extract_runs_on_the_reviews_sections_only(doc: str) -> None:
    """The chain from split's output to the paid step: its `when` is true on every section of a review, on no other."""
    when = Predicate(context(doc, "review-extract").manifest["graph"]["when"])
    result = Classify().run(checked(section_context(doc)))
    assert [when.evaluate([a]) for a in result.annotations] == [doc in REVIEWS] * len(result.annotations)


def by_field(ctx: RunContext) -> RunContext:
    """A rule on a metadata key that split does not write."""
    rules = [{"when_field": "body", "kind": "review_body"}, *ctx.manifest["engine"]["rules"][1:]]
    return new_context(ctx, kind="classify", engine={**ctx.manifest["engine"], "rules": rules})


def without_facts(ctx: RunContext) -> RunContext:
    return replace(ctx, annotations=[])


def on_one_section(ctx: RunContext) -> RunContext:
    """Every fact on the first section."""
    first = min(ctx.units)
    return replace(ctx, annotations=[a.model_copy(update={"unit_id": first}) for a in ctx.annotations])


@pytest.mark.parametrize("fault", [by_field, without_facts, on_one_section])
@pytest.mark.parametrize("doc", REVIEWS)
def test_a_review_is_not_labelled_without_its_fact(doc: str, fault: Callable[[RunContext], RunContext]) -> None:
    assert labels(section_context(doc)) == gold(doc)
    assert labels(fault(section_context(doc))) != gold(doc)


@pytest.mark.parametrize("doc", [d for d in DOCS if d.startswith("claim")])
def test_a_claim_is_not_a_review_by_default(doc: str) -> None:
    ctx = section_context(doc)
    assert labels(ctx) == gold(doc)
    assert labels(
        new_context(ctx, kind="classify", engine={**ctx.manifest["engine"], "default": "review_body"})
    ) != gold(doc)


def test_rule_forms_order_gazetteer_and_unicode() -> None:
    from docproc.sdk.models import Unit, UnitKind
    from tests.fakes import PACK
    from tests.pack import metadata, new_context

    unit = Unit(
        id=9,
        kind=UnitKind.SECTION,
        content_text="🙂 ventilátoru Breeze",
        metadata=metadata(title="PŘEHLED", lang="cs", role="review"),
    )
    ctx = new_context(
        context("review-002.cs.json", "classify-sections"),
        kind="classify",
        engine={
            "rules": [
                {"kind": "wrong", "lang": "en"},
                {
                    "kind": "review_body",
                    "heading": "^přehled$",
                    "metadata": {"role": "review"},
                    "lang": "cs",
                    "contains_any": ["gazetteers/items.tsv"],
                },
                {"kind": "later", "name": "fallback"},
            ],
            "default": "other",
        },
    )
    from dataclasses import replace

    ctx = replace(ctx, units={unit.id: unit})
    assert Classify(str(PACK)).run(checked(ctx)).annotations[0].payload() == {"kind": "review_body", "rule": "rule:1"}
    ctx = new_context(
        ctx, kind="classify", engine={"rules": [{"heading": "missing", "kind": "no"}], "default": "other"}
    )
    assert Classify().run(checked(ctx)).annotations[0].payload()["kind"] == "other"


def test_where_uses_only_current_unit_annotations() -> None:
    from dataclasses import replace

    from docproc.kinds.common import annotation
    from tests.pack import new_context

    ctx = context("review-001.en.json", "classify-sections")
    units = list(ctx.units.values())
    ctx = new_context(
        ctx,
        kind="classify",
        engine={"rules": [{"kind": "selected", "where": "exists(Mention[item])"}], "default": "other"},
    )
    ctx = replace(ctx, annotations=[annotation(units[0], "Mention", {"kind": "item", "surface": "Aurora"})])
    assert [a.payload()["kind"] for a in Classify().run(checked(ctx)).annotations] == ["selected", "other"]


def test_dormant_invalid_where_refused() -> None:
    from tests.pack import new_context

    ctx = new_context(
        context("review-001.en.json", "classify-sections"),
        kind="classify",
        engine={"rules": [{"kind": "no", "heading": "never matches", "where": "Mention."}], "default": "other"},
    )
    with pytest.raises(ValueError, match="predicate/syntax"):
        Classify().run(checked(ctx))
