#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""NLP evaluation harness.

Two modes, two questions.

**Default** — runs `eval/corpus/seed.jsonl` through `Analyze` and computes
per-engine token/lemma/POS/NER metrics over REST. That is the RG-P1 question:
which engine reads Czech better.

**`--emulation-quality`** (RV-P8.3.T4) — the second question: how good is
`LLM_EMULATED`, measured rather than assumed. Runs the same seed corpus in
COMPARE mode, which fans every op out to every engine that supports it, and
scores the emulated engine BOTH against the golden AND against the real engine
it stands in for. Agreement with the incumbent is the number that decides
whether an estate can turn emulation on; agreement with the golden is what says
whether either of them is any good.

**Emulated cases are excluded from the default lane, by name** (RV-6, T3). A
conformance or eval claim made from a hosted model is not the claim it looks
like, so a case whose asserted ops are routed at `llm_emulated` is reported as
SKIPPED with its reason rather than scored. Emulation off ⇒ zero exclusions and
a run identical to before this existed.
"""

from __future__ import annotations

import argparse
import json
import sys
from dataclasses import dataclass
from pathlib import Path
from typing import Any

import httpx

# The exclusion rule is `nlp_service.emulation`'s, not this script's. It was
# reimplemented here once — same idea, different key access and different op
# handling — which meant the module's tests guarded a predicate nothing shipped
# ran. This directory is a script dir run as `python eval/run_eval.py` and the
# service package is deliberately not installed (`package = false`), so its `src/`
# goes on the path rather than the rule going in two places.
sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "src"))

from nlp_service.emulation import emulated_routes, exclusions  # noqa: E402
from nlp_service.engines.llm_emulated_engine import EMULATED_ENGINE_NAME  # noqa: E402


@dataclass
class EvalEntry:
    """Single evaluation entry from corpus."""
    id: str
    question: str
    lang: str
    expected: dict


@dataclass
class EngineMetrics:
    """Metrics for a single engine."""
    name: str
    token_f1: float = 0.0
    lemma_accuracy: float = 0.0
    pos_f1: float = 0.0
    ner_f1: float = 0.0
    errors: int = 0
    total: int = 0


@dataclass
class SpanAlignResult:
    """Result of aligning tokens by character offsets."""
    aligned: int
    ambiguous: int
    unaligned: int


def load_corpus(path: Path) -> list[EvalEntry]:
    """Load evaluation corpus from JSONL file."""
    entries = []
    with path.open() as f:
        for line in f:
            data = json.loads(line)
            entries.append(EvalEntry(
                id=data["id"],
                question=data["question"],
                lang=data["lang"],
                expected=data["expected"],
            ))
    return entries


def analyze_text(
    base_url: str,
    text: str,
    language: str,
    ops: set[str],
    mode: str = "COMPARE",
    timeout: int = 60,
) -> dict[str, Any]:
    """Call NLP service and return response."""
    payload = {
        "text": text,
        "language": language,
        "ops": list(ops),
        "mode": mode,
        "engineHints": {},
    }

    try:
        with httpx.Client(timeout=timeout) as client:
            resp = client.post(f"{base_url}/v1/analyze", json=payload)
            if resp.status_code == 200:
                return resp.json()
            else:
                return {"error": f"HTTP {resp.status_code}"}
    except Exception as e:
        return {"error": str(e)}


def compute_token_metrics(
    expected_tokens: list[dict],
    actual_tokens: list[dict],
) -> tuple[float, float]:
    """Compute token F1 and lemma accuracy.

    Uses character-offset alignment when tokenization differs.
    Returns (token_f1, lemma_accuracy).
    """
    if not expected_tokens and not actual_tokens:
        return 1.0, 1.0
    if not expected_tokens or not actual_tokens:
        return 0.0, 0.0

    # Build expected token spans
    expected_spans = []
    for tok in expected_tokens:
        cs = tok.get("charStart", tok.get("char_start", -1))
        ce = tok.get("charEnd", tok.get("char_end", -1))
        if cs >= 0 and ce > cs:
            expected_spans.append({
                "text": tok["text"],
                "lemma": tok.get("lemma", ""),
                "upos": tok.get("upos", ""),
                "char_start": cs,
                "char_end": ce,
            })

    # Build actual token spans
    actual_spans = []
    for tok in actual_tokens:
        cs = tok.get("charStart", tok.get("char_start", -1))
        ce = tok.get("charEnd", tok.get("char_end", -1))
        if cs >= 0 and ce > cs:
            actual_spans.append({
                "text": tok["text"],
                "lemma": tok.get("lemma", ""),
                "upos": tok.get("upos", ""),
                "char_start": cs,
                "char_end": ce,
            })

    # Align by character offsets
    expected_aligned = []
    actual_aligned = []

    for es in expected_spans:
        matching = [a for a in actual_spans
                   if a["char_start"] == es["char_start"] and a["char_end"] == es["char_end"]]
        if matching:
            expected_aligned.append(es)
            actual_aligned.append(matching[0])
        else:
            # No exact span match - try best effort
            best_match = None
            best_overlap = 0
            for a in actual_spans:
                # Check if spans overlap
                overlap_start = max(es["char_start"], a["char_start"])
                overlap_end = min(es["char_end"], a["char_end"])
                if overlap_end > overlap_start:
                    overlap = overlap_end - overlap_start
                    if overlap > best_overlap:
                        best_overlap = overlap
                        best_match = a
            if best_match and best_overlap > 0:
                expected_aligned.append(es)
                actual_aligned.append(best_match)

    # Compute token F1
    tp = sum(1 for e, a in zip(expected_aligned, actual_aligned)
            if e["text"] == a["text"])
    fp = len(actual_aligned) - tp
    fn = len(expected_aligned) - tp
    precision = tp / (tp + fp) if (tp + fp) > 0 else 0.0
    recall = tp / (tp + fn) if (tp + fn) > 0 else 0.0
    f1 = 2 * precision * recall / (precision + recall) if (precision + recall) > 0 else 0.0

    # Compute lemma accuracy (exact match on aligned tokens)
    lemma_matches = sum(1 for e, a in zip(expected_aligned, actual_aligned)
                       if e["lemma"].lower() == a["lemma"].lower())
    lemma_accuracy = lemma_matches / len(expected_aligned) if expected_aligned else 0.0

    return f1, lemma_accuracy


def compute_pos_metrics(
    expected_tokens: list[dict],
    actual_tokens: list[dict],
) -> float:
    """Compute UD POS F1 using aligned tokens."""
    if not expected_tokens and not actual_tokens:
        return 1.0
    if not expected_tokens or not actual_tokens:
        return 0.0

    expected_spans = []
    for tok in expected_tokens:
        cs = tok.get("charStart", tok.get("char_start", -1))
        ce = tok.get("charEnd", tok.get("char_end", -1))
        if cs >= 0 and ce > cs:
            expected_spans.append({
                "upos": tok.get("upos", ""),
                "char_start": cs,
                "char_end": ce,
            })

    actual_spans = []
    for tok in actual_tokens:
        cs = tok.get("charStart", tok.get("char_start", -1))
        ce = tok.get("charEnd", tok.get("char_end", -1))
        if cs >= 0 and ce > cs:
            actual_spans.append({
                "upos": tok.get("upos", ""),
                "char_start": cs,
                "char_end": ce,
            })

    # Align by character offsets
    expected_aligned = []
    actual_aligned = []

    for es in expected_spans:
        matching = [a for a in actual_spans
                   if a["char_start"] == es["char_start"] and a["char_end"] == es["char_end"]]
        if matching:
            expected_aligned.append(es)
            actual_aligned.append(matching[0])
        else:
            best_match = None
            best_overlap = 0
            for a in actual_spans:
                overlap_start = max(es["char_start"], a["char_start"])
                overlap_end = min(es["char_end"], a["char_end"])
                if overlap_end > overlap_start:
                    overlap = overlap_end - overlap_start
                    if overlap > best_overlap:
                        best_overlap = overlap
                        best_match = a
            if best_match and best_overlap > 0:
                expected_aligned.append(es)
                actual_aligned.append(best_match)

    # Compute POS F1
    tp = sum(1 for e, a in zip(expected_aligned, actual_aligned)
            if e["upos"] == a["upos"])
    fp = len(actual_aligned) - tp
    fn = len(expected_aligned) - tp
    precision = tp / (tp + fp) if (tp + fp) > 0 else 0.0
    recall = tp / (tp + fn) if (tp + fn) > 0 else 0.0
    f1 = 2 * precision * recall / (precision + recall) if (precision + recall) > 0 else 0.0

    return f1


def compute_ner_metrics(
    expected_entities: list[dict],
    actual_entities: list[dict],
) -> float:
    """Compute NER span F1."""
    if not expected_entities and not actual_entities:
        return 1.0
    if not expected_entities or not actual_entities:
        return 0.0

    tp = 0
    fp = 0
    fn = 0

    matched_expected = set()
    matched_actual = set()

    for i, exp_ent in enumerate(expected_entities):
        exp_start = exp_ent.get("charStart", exp_ent.get("char_start", -1))
        exp_end = exp_ent.get("charEnd", exp_ent.get("char_end", -1))
        exp_label = exp_ent.get("label", "")

        for j, act_ent in enumerate(actual_entities):
            if j in matched_actual:
                continue
            act_start = act_ent.get("charStart", act_ent.get("char_start", -1))
            act_end = act_ent.get("charEnd", act_ent.get("char_end", -1))
            act_label = act_ent.get("label", "")

            if exp_start == act_start and exp_end == act_end and exp_label == act_label:
                tp += 1
                matched_expected.add(i)
                matched_actual.add(j)
                break

    fn = len(expected_entities) - len(matched_expected)
    fp = len(actual_entities) - len(matched_actual)

    precision = tp / (tp + fp) if (tp + fp) > 0 else 0.0
    recall = tp / (tp + fn) if (tp + fn) > 0 else 0.0
    f1 = 2 * precision * recall / (precision + recall) if (precision + recall) > 0 else 0.0

    return f1


#: The engine's own name for itself, not a second copy of the string — the
#: harness drops its output and reports on it, and a rename that missed here
#: would silently score emulated output into the table again.
EMULATED = EMULATED_ENGINE_NAME


def fetch_capabilities(base_url: str, timeout: int = 30) -> list[dict[str, Any]]:
    """The capability matrix from `GET /version` — the same rows GetStatus serves.

    Read over the protocol this lane already speaks. A front that cannot be
    reached returns nothing, and the caller must treat that as "unknown", never
    as "no emulation": a silent empty matrix would turn every exclusion off at
    exactly the moment the run is least trustworthy.
    """
    with httpx.Client(timeout=timeout) as client:
        resp = client.get(f"{base_url}/version")
        resp.raise_for_status()
        return resp.json().get("capabilities", [])


def asserted_ops(entry: EvalEntry) -> set[str]:
    """The ops a corpus case actually makes a claim about.

    Derived from what the case asserts rather than declared beside it, so a
    fixture that gains entities gains the NER assertion — and the exclusion —
    without anyone remembering to update a second field.
    """
    expected = entry.expected
    ops: set[str] = set()
    tokens = expected.get("tokens", [])
    if tokens:
        ops.add("TOKENIZE")
    if expected.get("lemmas") or any(t.get("lemma") for t in tokens):
        ops.add("LEMMATIZE")
    if any(t.get("upos") for t in tokens):
        ops.add("POS_TAG")
    if expected.get("entities"):
        ops.add("NER")
    return ops


def run_evaluation(
    base_url: str,
    corpus_path: Path,
    engines: list[str] | None = None,
    *,
    emulated: set[tuple[str, str]] | None = None,
) -> dict[str, Any]:
    """Run evaluation on corpus and return per-engine metrics."""
    entries = load_corpus(corpus_path)
    emulated = emulated or set()

    # Named, never silently passed: a green run containing an emulated assertion
    # is worse than a red one, because it reads as a determinism claim it is not.
    reasons = {
        case.case_id: case.reason
        for case in exclusions(
            cases=[(entry.id, entry.lang, asserted_ops(entry)) for entry in entries],
            emulated=emulated,
        )
    }
    excluded: list[dict[str, str]] = []
    #: Cases the emulated engine answered anyway — see below.
    fanned_out = 0

    # Track metrics per engine
    engine_metrics: dict[str, EngineMetrics] = {}
    all_engine_names: set[str] = set()

    for entry in entries:
        if (reason := reasons.get(entry.id)) is not None:
            print(f"SKIP {entry.id}: {reason}")
            excluded.append({"id": entry.id, "reason": reason})
            continue

        print(f"Evaluating {entry.id}: {entry.question[:50]}...")

        response = analyze_text(base_url, entry.question, entry.lang, {"NER"})

        if "error" in response:
            print(f"  Error: {response['error']}")
            continue

        # Every engine that returned results — except the emulated one.
        #
        # The exclusion above is keyed on ROUTING, and this lane runs in COMPARE
        # mode, which ignores routing entirely: every engine whose `supports()` is
        # true answers, routed or not. Enabling the engine and routing an op at it
        # are two decisions (`config.yaml` says so), so an estate that made only
        # the first produces no exclusions at all — and `llm_emulated` was then
        # scored into the per-engine table like a pinned engine, inside a report
        # advertising that emulated output is excluded. Dropped here so the table
        # cannot carry emulated output under ANY config, not only routed ones.
        #
        # Dropped rather than never requested, because COMPARE has no engine
        # filter: the call was made and the gateway billed for it. That cost is
        # reported (`emulated_fanout`) rather than absorbed silently.
        returned = response.get("byEngine", {})
        if EMULATED in returned:
            fanned_out += 1
        by_engine = {name: result for name, result in returned.items() if name != EMULATED}
        all_engine_names.update(by_engine.keys())

        # Initialize metrics for new engines
        for eng_name in by_engine.keys():
            if eng_name not in engine_metrics:
                engine_metrics[eng_name] = EngineMetrics(name=eng_name)

        # Evaluate each engine
        expected = entry.expected
        expected_tokens = expected.get("tokens", [])
        expected_entities = expected.get("entities", [])

        for eng_name, eng_result in by_engine.items():
            metrics = engine_metrics[eng_name]
            metrics.total += 1

            if eng_result.get("error"):
                metrics.errors += 1
                continue

            actual_tokens = eng_result.get("tokens", [])
            actual_entities = eng_result.get("entities", [])

            # Compute metrics
            token_f1, lemma_acc = compute_token_metrics(expected_tokens, actual_tokens)
            pos_f1 = compute_pos_metrics(expected_tokens, actual_tokens)
            ner_f1 = compute_ner_metrics(expected_entities, actual_entities)

            # Running average
            n = metrics.total - metrics.errors
            if n > 0:
                metrics.token_f1 = (metrics.token_f1 * (n - 1) + token_f1) / n
                metrics.lemma_accuracy = (metrics.lemma_accuracy * (n - 1) + lemma_acc) / n
                metrics.pos_f1 = (metrics.pos_f1 * (n - 1) + pos_f1) / n
                metrics.ner_f1 = (metrics.ner_f1 * (n - 1) + ner_f1) / n

    # Build result summary
    summary = {
        "corpus_size": len(entries),
        "excluded": excluded,
        "scored": len(entries) - len(excluded),
        "emulated_fanout": fanned_out,
        "engines": {},
    }

    for eng_name, metrics in sorted(engine_metrics.items()):
        n = metrics.total - metrics.errors
        summary["engines"][eng_name] = {
            "token_f1": round(metrics.token_f1, 4),
            "lemma_accuracy": round(metrics.lemma_accuracy, 4),
            "pos_f1": round(metrics.pos_f1, 4),
            "ner_f1": round(metrics.ner_f1, 4),
            "errors": metrics.errors,
            "total": metrics.total,
            "evaluated": n,
        }

    return summary


def generate_markdown_report(summary: dict[str, Any], output_path: Path | None = None) -> str:
    """Generate markdown summary report."""
    excluded = summary.get("excluded", [])
    lines = [
        "# NLP Engine Evaluation Report",
        "",
        f"**Corpus size:** {summary['corpus_size']} questions"
        + (f" — **{len(excluded)} excluded**, {summary.get('scored', '?')} scored" if excluded else ""),
        "",
    ]

    if excluded:
        # Printed BEFORE the metrics, deliberately. A reduced run's numbers mean
        # something different from a full run's, and the reader has to know that
        # before reading them rather than after.
        lines.extend([
            "## Excluded cases (RV-6)",
            "",
            "These assert an op the active config routes at `llm_emulated`. Emulated output",
            "cannot carry a determinism claim, so the case is **skipped and named** rather than",
            "scored — a green run containing one would read as a claim it is not.",
            "",
            "| Case | Reason |",
            "|------|--------|",
            *(f"| {e['id']} | {e['reason']} |" for e in excluded),
            "",
        ])

    if summary.get("emulated_fanout"):
        # The other half of the same honesty, and it survives a config with ZERO
        # exclusions: routing is what the section above reads, and COMPARE does
        # not obey routing.
        lines.extend([
            "## Emulated output reached this run (RV-6)",
            "",
            f"`llm_emulated` answered **{summary['emulated_fanout']}** of the scored cases. This lane",
            "runs in COMPARE mode, which fans every op out to every engine that supports it —",
            "routed or not — so an *enabled* emulated engine answers even where the routing table",
            "never sends it. Those answers are **discarded before scoring**: no number below is",
            "computed from emulated output.",
            "",
            "They were still paid for. COMPARE has no engine filter, so the calls were made and",
            "llm-gateway billed them. Turn the engine off for a scoring run that costs nothing.",
            "",
        ])

    lines.extend([
        "## Per-Engine Metrics",
        "",
        "| Engine | Token F1 | Lemma Acc | POS F1 | NER F1 | Errors | Total |",
        "|--------|---------|-----------|--------|--------|--------|-------|",
    ])

    for eng_name, metrics in summary["engines"].items():
        lines.append(
            f"| {eng_name} | {metrics['token_f1']:.4f} | {metrics['lemma_accuracy']:.4f} "
            f"| {metrics['pos_f1']:.4f} | {metrics['ner_f1']:.4f} | "
            f"{metrics['errors']} | {metrics['total']} |"
        )

    lines.extend([
        "",
        "## Metrics Explanation",
        "",
        "- **Token F1**: Tokenization accuracy using character-offset alignment",
        "- **Lemma Accuracy**: Exact lemma match rate on aligned tokens",
        "- **POS F1**: UD POS tag F1 on aligned tokens",
        "- **NER F1**: Named entity span F1",
    ])

    report = "\n".join(lines)

    if output_path:
        output_path.write_text(report)
        print(f"Report written to {output_path}")

    return report


# ── the emulation-quality lane (RV-P8.3.T4) ─────────────────────────────────


def run_emulation_quality(base_url: str, corpus_path: Path) -> dict[str, Any]:
    """Score `llm_emulated` against the golden AND against the incumbent engine.

    COMPARE mode is what makes this cheap: it already fans every op out to every
    engine that supports it and returns `byEngine`, so the emulated and the real
    analysis of the same sentence arrive in one response — same text, same
    request, no drift between two runs to explain away.

    Two numbers per op, and they answer different questions. **Agreement** with
    the incumbent is what an estate deciding whether to switch needs: it says
    what changes. **Precision** against the golden is what says whether either
    engine is any good, and it is the one that stops "they agree" from being
    read as "they are right" when both are wrong the same way.

    ⚠ Cost is NOT computed here. llm-gateway owns pricing, meters every call and
    keeps a prompt log; a second price table in this harness would be a second
    thing to drift. The snapshot reports latency (measured) and reads spend from
    the gateway's own accounting for the run window.
    """
    entries = load_corpus(corpus_path)
    per_engine: dict[str, EngineMetrics] = {}
    agreement: dict[str, list[float]] = {"LEMMATIZE": [], "POS_TAG": [], "NER": []}
    #: Which engine each op's agreement was measured against — see below.
    incumbent_by_op: dict[str, set[str]] = {"LEMMATIZE": set(), "POS_TAG": set(), "NER": set()}
    latencies: list[int] = []
    missing = 0

    for entry in entries:
        response = analyze_text(
            base_url, entry.question, entry.lang, {"TOKENIZE", "LEMMATIZE", "POS_TAG", "NER"}
        )
        if "error" in response:
            print(f"  {entry.id}: {response['error']}")
            continue
        latencies.append(int(response.get("elapsedMs", 0)))

        by_engine = response.get("byEngine", {})
        emulated = by_engine.get(EMULATED)
        if not emulated:
            missing += 1
            continue

        # The incumbents = every other engine that answered. Which one stands in
        # for which op is decided below, per op; when two produce the same op the
        # first is used rather than averaged into a number nobody can read, and
        # the report names the one that was used.
        incumbents = {k: v for k, v in by_engine.items() if k != EMULATED and not v.get("error")}
        for name, result in {**incumbents, EMULATED: emulated}.items():
            metrics = per_engine.setdefault(name, EngineMetrics(name=name))
            metrics.total += 1
            if result.get("error"):
                metrics.errors += 1
                continue
            token_f1, lemma_acc = compute_token_metrics(
                entry.expected.get("tokens", []), result.get("tokens", [])
            )
            pos_f1 = compute_pos_metrics(entry.expected.get("tokens", []), result.get("tokens", []))
            ner_f1 = compute_ner_metrics(
                entry.expected.get("entities", []), result.get("entities", [])
            )
            n = metrics.total - metrics.errors
            metrics.token_f1 = (metrics.token_f1 * (n - 1) + token_f1) / n
            metrics.lemma_accuracy = (metrics.lemma_accuracy * (n - 1) + lemma_acc) / n
            metrics.pos_f1 = (metrics.pos_f1 * (n - 1) + pos_f1) / n
            metrics.ner_f1 = (metrics.ner_f1 * (n - 1) + ner_f1) / n

        # The incumbent is chosen PER OP, not once per case. In the cs fan-out
        # there are two of them and they do not overlap — morphodita produces
        # tokens and no entities, nametag3 entities and no tokens — so taking the
        # first incumbent for all three ops left whichever family the other engine
        # owns permanently unmeasured, printed as `—`. That dash reads as "not
        # measured on this corpus", not "we asked the wrong engine", and one of
        # the two numbers the switch decision rests on was always the wrong one.
        emu_tokens = emulated.get("tokens", [])
        morph_name, morph_ref = _first_carrying(incumbents, "tokens")
        ner_name, ner_ref = _first_carrying(incumbents, "entities")

        if morph_ref and emu_tokens:
            ref_tokens = morph_ref["tokens"]
            _, lemma_agree = compute_token_metrics(ref_tokens, emu_tokens)
            agreement["LEMMATIZE"].append(lemma_agree)
            agreement["POS_TAG"].append(compute_pos_metrics(ref_tokens, emu_tokens))
            incumbent_by_op["LEMMATIZE"].add(morph_name)
            incumbent_by_op["POS_TAG"].add(morph_name)
        if ner_ref:
            agreement["NER"].append(
                compute_ner_metrics(ner_ref["entities"], emulated.get("entities", []))
            )
            incumbent_by_op["NER"].add(ner_name)

    return {
        "corpus_size": len(entries),
        "cases_without_emulated_output": missing,
        "engines": {
            name: {
                "token_f1": round(m.token_f1, 4),
                "lemma_accuracy": round(m.lemma_accuracy, 4),
                "pos_f1": round(m.pos_f1, 4),
                "ner_f1": round(m.ner_f1, 4),
                "errors": m.errors,
                "total": m.total,
            }
            for name, m in sorted(per_engine.items())
        },
        "agreement_with_incumbent": {
            op: (round(sum(v) / len(v), 4) if v else None) for op, v in agreement.items()
        },
        "incumbent_by_op": {op: sorted(names) for op, names in incumbent_by_op.items()},
        "latency_ms": {
            "n": len(latencies),
            "mean": round(sum(latencies) / len(latencies), 1) if latencies else None,
            "max": max(latencies) if latencies else None,
        },
    }


def _first_carrying(
    incumbents: dict[str, dict[str, Any]], field: str
) -> tuple[str, dict[str, Any] | None]:
    """The first incumbent whose result actually carries `field`.

    "First" is a real choice only when two engines produce the same field; when
    they divide the work between them — the cs case — it is the only choice that
    measures anything at all.
    """
    for name, result in incumbents.items():
        if result.get(field):
            return name, result
    return "", None


def generate_quality_report(summary: dict[str, Any], output_path: Path | None = None) -> str:
    lines = [
        "# LLM_EMULATED — emulation-quality snapshot",
        "",
        f"**Corpus:** {summary['corpus_size']} cases · "
        f"**no emulated output:** {summary['cases_without_emulated_output']}",
        "",
        "## Against the golden",
        "",
        "| Engine | Token F1 | Lemma Acc | POS F1 | NER F1 | Errors |",
        "|--------|----------|-----------|--------|--------|--------|",
    ]
    for name, m in summary["engines"].items():
        lines.append(
            f"| {name} | {m['token_f1']:.4f} | {m['lemma_accuracy']:.4f} | "
            f"{m['pos_f1']:.4f} | {m['ner_f1']:.4f} | {m['errors']} |"
        )
    lines.extend([
        "",
        "## Agreement with the incumbent engine",
        "",
        "What CHANGES if an estate switches. Read beside the table above: agreement is not",
        "correctness, and two engines wrong in the same way agree perfectly.",
        "",
        "The incumbent is named per op, because in cs there are two and they divide the work",
        "(morphodita tokens, nametag3 entities). A `—` means no incumbent produced that op on",
        "this corpus — nothing to compare against, not a zero.",
        "",
        "| Op | Agreement | Incumbent |",
        "|----|-----------|-----------|",
        *(
            f"| {op} | {'—' if v is None else f'{v:.4f}'} | "
            f"{', '.join(summary.get('incumbent_by_op', {}).get(op) or []) or '—'} |"
            for op, v in summary["agreement_with_incumbent"].items()
        ),
        "",
        "## Latency",
        "",
        f"n={summary['latency_ms']['n']} · mean={summary['latency_ms']['mean']} ms · "
        f"max={summary['latency_ms']['max']} ms (whole analysis, COMPARE fan-out —",
        "an upper bound on the emulated hop, not the hop itself)",
        "",
        "Spend for the run window comes from llm-gateway's own accounting; this harness",
        "does not price calls (one price table, in the service that owns it).",
    ])
    report = "\n".join(lines)
    if output_path:
        output_path.write_text(report)
        print(f"Report written to {output_path}")
    return report


def main():
    parser = argparse.ArgumentParser(description="Run NLP evaluation harness")
    parser.add_argument("--url", default="http://localhost:8080", help="NLP service base URL")
    parser.add_argument("--corpus", default="", help="Corpus file path")
    parser.add_argument("--output-json", help="Output JSON metrics to file")
    parser.add_argument("--output-md", help="Output markdown report to file")
    parser.add_argument(
        "--emulation-quality",
        action="store_true",
        help="score LLM_EMULATED against the golden AND the incumbent engine — "
        "RV-P8.3.T4. Needs a front with emulation ENABLED and a live gateway.",
    )
    args = parser.parse_args()

    corpus_path = Path(args.corpus or "eval/corpus/seed.jsonl")
    if not corpus_path.exists():
        print(f"Error: Corpus file not found: {corpus_path}")
        sys.exit(1)

    if args.emulation_quality:
        print(f"Emulation-quality run on {corpus_path} against {args.url}")
        quality = run_emulation_quality(args.url, corpus_path)
        print(json.dumps(quality, indent=2))
        if args.output_json:
            Path(args.output_json).write_text(json.dumps(quality, indent=2))
        report = generate_quality_report(
            quality, Path(args.output_md) if args.output_md else None
        )
        if not args.output_md:
            print("\n" + report)
        return None

    print(f"Running evaluation on {corpus_path} against {args.url}")
    # RV-6: read what the front says it is serving BEFORE scoring anything. An
    # unreachable front is "unknown", not "no emulation" — failing here is right,
    # because the alternative is a full-looking run whose exclusions were all
    # silently switched off.
    emulated = emulated_routes(fetch_capabilities(args.url))
    if emulated:
        print(f"Emulated routes in the active config: {sorted(emulated)}")
    summary = run_evaluation(args.url, corpus_path, emulated=emulated)

    # Output JSON
    print("\n=== Summary ===")
    print(json.dumps(summary, indent=2))

    if args.output_json:
        Path(args.output_json).write_text(json.dumps(summary, indent=2))
        print(f"JSON metrics written to {args.output_json}")

    # Generate markdown report
    if args.output_md:
        generate_markdown_report(summary, Path(args.output_md))
    else:
        print("\n" + generate_markdown_report(summary))


if __name__ == "__main__":
    main()
