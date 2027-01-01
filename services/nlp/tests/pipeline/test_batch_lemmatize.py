# SPDX-License-Identifier: Apache-2.0
"""RG-P1.S3.T1 — BatchLemmatize holds at both hops (test-first).

`Orchestrator.batch_lemmatize` fans a batched request to the MorphoDiTa backend
in ONE call (front → backend), not a per-string HTTP loop (the pilot's
`nlp.enabled=false` cause). Returns positional `results[]` + the S-1 `used[]`
echo. Sized to the Q-10.T5 curve (≤100k short strings → one raised-limit call).
"""

from __future__ import annotations

import pytest
from ttrnlp.client.backends import BackendError

from nlp_service.config import (
    AppConfig,
    BackendConfig,
    EnginesConfig,
    LangidEngineConfig,
)
from nlp_service.contract import is_s1_clean
from nlp_service.engines import EngineRegistry
from nlp_service.pipeline.orchestrator import EngineFailedError, Orchestrator


def _config() -> AppConfig:
    return AppConfig(
        engines=EnginesConfig(
            morphodita=BackendConfig(
                url="http://morphodita:8080/tag",
                model="czech-morfflex2.0-pdtc1.0-220710",
                model_version="czech-morfflex2.0-pdtc1.0-220710",
            ),
            langid=LangidEngineConfig(model_version="lingua-2.0"),
        ),
        op_routing={"LEMMATIZE.cs": "morphodita", "DETECT_LANGUAGE": "langid"},
        default_language="cs",
    )


def test_batch_is_positional_and_single_backend_call(monkeypatch):
    registry = EngineRegistry(_config())
    calls = {"n": 0, "sizes": []}

    def fake_batch(texts, lang):
        calls["n"] += 1
        calls["sizes"].append(len(texts))
        # positional: one lemma list per input.
        return [[t.lower().rstrip("aeiy")] for t in texts]

    monkeypatch.setattr(registry.get_engine("morphodita"), "batch_lemmatize", fake_batch)
    orch = Orchestrator(_config(), registry)

    texts = ["Octavie", "pobočkách", "tržby"]
    result = orch.batch_lemmatize(texts, "cs")

    # BOTH HOPS: exactly ONE backend call for all N texts (not per-string).
    assert calls["n"] == 1
    assert calls["sizes"] == [3]
    assert len(result.results) == len(texts)  # positional
    # S-1: used[] names the engine+model, no blank.
    assert result.used and result.used[0].engine == "morphodita"
    assert is_s1_clean(result.used)


def test_batch_scales_to_q10_curve(monkeypatch):
    """A 10k-string batch is still ONE backend call (Q-10 §4 batched path)."""
    registry = EngineRegistry(_config())
    calls = {"n": 0}

    def fake_batch(texts, lang):
        calls["n"] += 1
        return [[t] for t in texts]

    monkeypatch.setattr(registry.get_engine("morphodita"), "batch_lemmatize", fake_batch)
    orch = Orchestrator(_config(), registry)

    result = orch.batch_lemmatize([f"slovo{i}" for i in range(10_000)], "cs")
    assert calls["n"] == 1
    assert len(result.results) == 10_000


def test_empty_batch_is_noop(monkeypatch):
    registry = EngineRegistry(_config())
    orch = Orchestrator(_config(), registry)
    result = orch.batch_lemmatize([], "cs")
    assert result.results == []


def test_alignment_reuses_existing_vertical_batch_split_fallback(monkeypatch):
    registry = EngineRegistry(_config())
    orch = Orchestrator(_config(), registry)
    break_token = "ttrnlpbatchbreak"
    texts = ["Mývali", break_token, "Lasice"]
    grouped = f"Mývali\n\n{break_token}\n\nLasice"
    calls = []

    def result_text(form):
        text = form["data"]
        calls.append(text)
        return {
            grouped: "Mývali\tmýval",  # a missing break triggers the existing retry path
            "Mývali": "Mývali\tmýval",
            "Lasice": "Lasice\tlasice",
            break_token: f"{break_token}\t{break_token}",
        }[text]

    monkeypatch.setattr(registry.get_engine("morphodita")._client, "result_text", result_text)
    legacy = orch.batch_lemmatize(texts, "cs")
    aligned = orch.batch_lemmatize(texts, "cs", include_word_alignment=True)

    expected_calls = [grouped, "Mývali", "Lasice", break_token]
    assert calls == expected_calls * 2
    assert legacy.results == aligned.results == [["mýval"], [break_token], ["lasice"]]
    assert legacy.used == aligned.used
    assert [alignment.slots[0].lemma for alignment in aligned.word_alignments] == [
        "mýval", break_token, "lasice",
    ]


def test_features_say_what_a_lemma_has_lost(monkeypatch):
    registry = EngineRegistry(_config())
    orch = Orchestrator(_config(), registry)
    vertical = (
        "Nedoručená\tdoručený\tAAFS1----1N----\n\n"
        "ttrnlpbatchbreak\tttrnlpbatchbreak\tX@-------------\n\n"
        "nejvyšší\tvysoký\tAAFS1----3A----\n\n"
        "ttrnlpbatchbreak\tttrnlpbatchbreak\tX@-------------\n\n"
        "stanice\tstanice\tNNFS1-----A----"
    )
    calls = []
    monkeypatch.setattr(
        registry.get_engine("morphodita")._client, "result_text", lambda form: calls.append(1) or vertical,
    )
    texts = ["Nedoručená", "nejvyšší", "stanice"]

    plain = orch.batch_lemmatize(texts, "cs")
    told = orch.batch_lemmatize(texts, "cs", include_features=True)

    assert plain.results == told.results == [["doručený"], ["vysoký"], ["stanice"]]
    assert told.features == [[("Neg", "Pos")], [("Pos", "Sup")], [("", "")]]
    assert plain.features == [] and told.word_alignments == []
    assert len(calls) == 2  # one request a batch, as without them


# ── a failed engine is a failed call ─────────────────────────────────────────


def _stanza_config() -> AppConfig:
    config = _config()
    config.engines.stanza = BackendConfig(url="http://stanza:8090", model="stanza-cs-en", model_version="1.10.0")
    config.op_routing["LEMMATIZE.cs"] = "stanza"
    return config


def _stanza(monkeypatch, *, failing):
    """An orchestrator whose Stanza refuses the texts `failing` names and lemmatizes the rest."""
    config = _stanza_config()
    registry = EngineRegistry(config)
    calls = []

    def post_json(*, path, json):
        calls.append(json["text"])
        if failing(json["text"]):
            raise BackendError("stanza request failed: HTTP 500")
        words = json["text"].split()
        return {"tokens": [
            {"text": w, "charStart": i, "charEnd": i + len(w), "lemma": w.lower()} for i, w in enumerate(words)
        ]}

    monkeypatch.setattr(registry.get_engine("stanza")._client, "post_json", post_json)
    return Orchestrator(config, registry), calls


@pytest.mark.parametrize("aligned", [False, True])
def test_per_text_engine_failure_is_raised_not_returned_as_no_lemmas(monkeypatch, aligned):
    orch, _ = _stanza(monkeypatch, failing=lambda text: True)
    with pytest.raises(EngineFailedError, match="^stanza failed: stanza request failed: HTTP 500$"):
        orch.batch_lemmatize(["faktury", "dodavatele"], "cs", include_word_alignment=aligned)


def test_one_failed_text_fails_the_batch_and_stops_asking(monkeypatch):
    orch, calls = _stanza(monkeypatch, failing=lambda text: text == "druhy")
    with pytest.raises(EngineFailedError):
        orch.batch_lemmatize(["prvni", "druhy", "treti"], "cs")
    assert calls == ["prvni", "druhy"]


def test_a_text_without_words_is_still_an_answer(monkeypatch):
    orch, _ = _stanza(monkeypatch, failing=lambda text: False)
    result = orch.batch_lemmatize(["", "Faktura"], "cs")
    assert result.results == [[], ["faktura"]]
    assert [u.engine for u in result.used] == ["stanza"]


def test_a_language_only_the_floor_serves_is_not_a_failure():
    """No engine lemmatizes it, by design: `used` says `floor`, as before."""
    result = Orchestrator(_config(), EngineRegistry(_config())).batch_lemmatize(["Rechnung"], "de")
    assert result.results == [[]]
    assert [u.engine for u in result.used] == ["floor"]


@pytest.mark.parametrize("aligned", [False, True])
def test_batching_engine_failure_is_the_same_error(monkeypatch, aligned):
    registry = EngineRegistry(_config())

    def result_text(form):
        raise BackendError("morphodita request failed: HTTP 503")

    monkeypatch.setattr(registry.get_engine("morphodita")._client, "result_text", result_text)
    with pytest.raises(EngineFailedError, match="^morphodita failed: morphodita request failed: HTTP 503$"):
        Orchestrator(_config(), registry).batch_lemmatize(["faktury"], "cs", include_word_alignment=aligned)
