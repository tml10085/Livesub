#!/usr/bin/env python3
"""Offline comparison of on-device ASR models on recorded test audio.

Runs each model group over every item in a manifest and writes one CSV row per
(group, item): error rate against the reference (raw and normalised), term hit
rate, speed, and enough metadata (model hash, parameter hash) to reproduce it.

Audio, references and hotword lists are livestream content: keep them in
data/ (git-ignored), never in the repository. See README.md.

usage:
  run_eval.py --manifest data/manifest.json --models MODELS_DIR [--groups a,b]
"""
import argparse
import csv
import hashlib
import json
import os
import re
import sys
import time
import unicodedata
import wave
from datetime import datetime

import numpy as np
import sherpa_onnx

SR = 16000
CHUNK = SR // 10  # the app works in 100 ms chunks

# ---------------------------------------------------------------- metrics

PUNCT = re.compile(r"[\s]+")


def norm_raw(s):
    """Raw: only collapse whitespace and lower-case Latin letters."""
    return PUNCT.sub(" ", unicodedata.normalize("NFKC", s)).strip().lower()


def norm_strict(s):
    """Normalised: also drop every space, punctuation mark and symbol, so that
    models are not penalised for spacing or punctuation habits."""
    s = unicodedata.normalize("NFKC", s).lower()
    return "".join(c for c in s if not (c.isspace() or unicodedata.category(c)[0] in "PS"))


def edit_distance(a, b):
    if len(a) < len(b):
        a, b = b, a
    prev = list(range(len(b) + 1))
    for i, ca in enumerate(a, 1):
        cur = [i] + [0] * len(b)
        for j, cb in enumerate(b, 1):
            cur[j] = min(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (ca != cb))
        prev = cur
    return prev[-1]


def cer(ref, hyp):
    return edit_distance(ref, hyp) / max(1, len(ref))


def term_hits(ref, hyp, terms):
    """For each term: occurrences in hyp capped by occurrences in ref.
    Returns (hit, expected)."""
    r, h = norm_strict(ref), norm_strict(hyp)
    hit = exp = 0
    for t in terms:
        k = norm_strict(t)
        if not k:
            continue
        n = r.count(k)
        exp += n
        hit += min(n, h.count(k))
    return hit, exp


# ---------------------------------------------------------------- audio


def read_wav(path):
    with wave.open(path) as w:
        if w.getframerate() != SR or w.getnchannels() != 1 or w.getsampwidth() != 2:
            sys.exit(f"{path}: need 16 kHz mono 16-bit PCM")
        return np.frombuffer(w.readframes(w.getnframes()), dtype=np.int16)


class AutoGain:
    """Same as app/AutoGain.kt, per 100 ms chunk."""

    TARGET, MAX = 0.3, 30.0

    def __init__(self):
        self.env = 0.05

    def __call__(self, pcm):
        x = pcm.astype(np.float32) / 32768.0
        peak = float(np.abs(x).max()) if len(x) else 0.0
        self.env = max(peak, self.env * 0.9945, self.TARGET / self.MAX)
        g = min(max(self.TARGET / self.env, 1.0), self.MAX)
        return np.clip(x * g, -1, 1) if g > 1.05 else x


def chunks_of(pcm):
    gain = AutoGain()
    for i in range(0, len(pcm), CHUNK):
        yield gain(pcm[i:i + CHUNK])


# ---------------------------------------------------------------- pipelines


def segment_like_app(pcm, vad_model):
    """Reproduce SenseVoiceAsrClient's segmentation: Silero VAD on the gained
    stream, 0.4 s pre-roll, finish on VAD end, and force a cut at 12 s at the
    quietest chunk of the last 3 s. Yields float32 segments."""
    cfg = sherpa_onnx.VadModelConfig()
    cfg.silero_vad.model = vad_model
    cfg.silero_vad.threshold = 0.5
    cfg.silero_vad.min_silence_duration = 0.8
    cfg.silero_vad.min_speech_duration = 0.25
    cfg.silero_vad.max_speech_duration = 30
    cfg.silero_vad.window_size = 512
    cfg.sample_rate = SR
    cfg.num_threads = 1
    vad = sherpa_onnx.VoiceActivityDetector(cfg, buffer_size_in_seconds=60)

    buf, levels, window = [], [], np.zeros(0, np.float32)
    started = False
    for x in chunks_of(pcm):
        window = np.concatenate([window, x])
        while len(window) >= 512:
            vad.accept_waveform(window[:512])
            window = window[512:]
        buf.append(x)
        levels.append(float(np.sqrt(np.mean(x * x))) if len(x) else 0.0)
        if not started:
            if vad.is_speech_detected():
                started = True
            else:
                del buf[:-4], levels[:-4]
        if started:
            ended = not vad.empty()
            while not vad.empty():
                vad.pop()
            if ended:
                yield np.concatenate(buf)
                del buf[:-4], levels[:-4]
                started = False
            elif len(buf) >= 120:
                frm = len(buf) - 30
                cut = min(range(frm, len(buf) - 1), key=lambda k: levels[k])
                yield np.concatenate(buf[:cut + 1])
                del buf[:cut + 1], levels[:cut + 1]
    if started and buf:
        yield np.concatenate(buf)


def text_from_tokens(result_tokens, text):
    """Like LocalAsrClient.textOf: keep the spaces sherpa-onnx drops for Korean."""
    if not result_tokens:
        return text.strip()
    return re.sub(r"\s+", " ", "".join(result_tokens).replace("▁", " ")).strip()


def run_offline(rec, pcm, vad_model):
    out = []
    for seg in segment_like_app(pcm, vad_model):
        s = rec.create_stream()
        s.accept_waveform(SR, seg)
        rec.decode_stream(s)
        r = s.result
        t = text_from_tokens(getattr(r, "tokens", []), r.text) if not getattr(r, "lang", "") else r.text.strip()
        if t:
            out.append(t)
    return " ".join(out)


def run_online(rec, pcm):
    s = rec.create_stream()
    out = []

    def take(final=False):
        r = rec.get_result_all(s)
        t = text_from_tokens(r.tokens, r.text)
        if t:
            out.append(t)

    for x in chunks_of(pcm):
        s.accept_waveform(SR, x)
        while rec.is_ready(s):
            rec.decode_stream(s)
        if rec.is_endpoint(s):
            take()
            rec.reset(s)
    s.accept_waveform(SR, np.zeros(SR, np.float32))
    s.input_finished()
    while rec.is_ready(s):
        rec.decode_stream(s)
    take()
    return " ".join(out)


# ---------------------------------------------------------------- groups


def p(d, *names):
    return os.path.join(d, *names)


def bpe_vocab_from_spm(model_dir, work):
    """sherpa-onnx wants the sentencepiece vocab as 'piece<TAB>score' lines."""
    out = p(work, os.path.basename(model_dir) + ".vocab")
    if not os.path.exists(out):
        import sentencepiece as spm
        sp = spm.SentencePieceProcessor(model_file=p(model_dir, "bpe.model"))
        with open(out, "w", encoding="utf-8") as f:
            for i in range(sp.get_piece_size()):
                f.write(f"{sp.id_to_piece(i)}\t{sp.get_score(i)}\n")
    return out


def bpe_vocab_from_tokens(model_dir, work):
    """No bpe.model shipped (Nemotron): build a vocab from tokens.txt with equal
    scores, i.e. segment hotwords into as few pieces as possible."""
    out = p(work, os.path.basename(model_dir) + ".vocab")
    if not os.path.exists(out):
        with open(p(model_dir, "tokens.txt"), encoding="utf-8") as f, open(out, "w", encoding="utf-8") as g:
            for line in f:
                piece = line.rsplit(" ", 1)[0]
                if piece and not piece.startswith("<"):
                    g.write(f"{piece}\t-1\n")
    return out


def hotword_kwargs(hotwords, vocab, score):
    if not hotwords:
        return {}
    return dict(decoding_method="modified_beam_search", hotwords_file=hotwords,
                hotwords_score=score, modeling_unit="bpe", bpe_vocab=vocab)


def make_groups(models, work, lang, hotwords, hw_score):
    zo, zs, nm = p(models, "zipko-off"), p(models, "zipko-str"), p(models, "nemotron")
    vad = p(models, "silero_vad.onnx")
    endpoint = dict(enable_endpoint_detection=True, rule1_min_trailing_silence=2.0,
                    rule2_min_trailing_silence=1.2, rule3_min_utterance_length=15.0)

    def sensevoice():
        rec = sherpa_onnx.OfflineRecognizer.from_sense_voice(
            model=p(models, "sensevoice", "model.int8.onnx"), tokens=p(models, "sensevoice", "tokens.txt"),
            num_threads=2, use_itn=True, language=lang or "auto")
        return lambda pcm: run_offline(rec, pcm, vad)

    def zip_offline(hw=False):
        kw = hotword_kwargs(hotwords, bpe_vocab_from_spm(zo, work), hw_score) if hw else {}
        rec = sherpa_onnx.OfflineRecognizer.from_transducer(
            encoder=p(zo, "encoder-epoch-99-avg-1.int8.onnx"), decoder=p(zo, "decoder-epoch-99-avg-1.onnx"),
            joiner=p(zo, "joiner-epoch-99-avg-1.int8.onnx"), tokens=p(zo, "tokens.txt"), num_threads=2, **kw)
        return lambda pcm: run_offline(rec, pcm, vad)

    def zip_stream(hw=False):
        kw = hotword_kwargs(hotwords, bpe_vocab_from_spm(zs, work), hw_score) if hw else {}
        rec = sherpa_onnx.OnlineRecognizer.from_transducer(
            encoder=p(zs, "encoder-epoch-99-avg-1.int8.onnx"), decoder=p(zs, "decoder-epoch-99-avg-1.onnx"),
            joiner=p(zs, "joiner-epoch-99-avg-1.int8.onnx"), tokens=p(zs, "tokens.txt"), num_threads=2,
            **endpoint, **kw)
        return lambda pcm: run_online(rec, pcm)

    def nemotron(hw=False):
        kw = hotword_kwargs(hotwords, bpe_vocab_from_tokens(nm, work), hw_score) if hw else {}
        rec = sherpa_onnx.OnlineRecognizer.from_transducer(
            encoder=p(nm, "encoder.int8.onnx"), decoder=p(nm, "decoder.int8.onnx"),
            joiner=p(nm, "joiner.int8.onnx"), tokens=p(nm, "tokens.txt"), num_threads=2, **endpoint, **kw)
        return lambda pcm: run_online(rec, pcm)

    # name -> (factory, main model file for the hash, params recorded in the CSV)
    return {
        "sensevoice": (sensevoice, p(models, "sensevoice", "model.int8.onnx"), {"seg": "app-vad"}),
        "zipko-off": (zip_offline, p(zo, "encoder-epoch-99-avg-1.int8.onnx"), {"seg": "app-vad"}),
        "zipko-off+hw": (lambda: zip_offline(True), p(zo, "encoder-epoch-99-avg-1.int8.onnx"),
                         {"seg": "app-vad", "hw": hw_score}),
        "zipko-str": (zip_stream, p(zs, "encoder-epoch-99-avg-1.int8.onnx"), endpoint),
        "zipko-str+hw": (lambda: zip_stream(True), p(zs, "encoder-epoch-99-avg-1.int8.onnx"),
                         {**endpoint, "hw": hw_score}),
        "nemotron": (nemotron, p(nm, "encoder.int8.onnx"), endpoint),
        "nemotron+hw": (lambda: nemotron(True), p(nm, "encoder.int8.onnx"), {**endpoint, "hw": hw_score}),
    }


def sha256_head(path, cache={}):
    if path not in cache:
        h = hashlib.sha256()
        with open(path, "rb") as f:
            for b in iter(lambda: f.read(1 << 20), b""):
                h.update(b)
        cache[path] = h.hexdigest()[:12]
    return cache[path]


# ---------------------------------------------------------------- main


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--manifest", required=True)
    ap.add_argument("--models", required=True, help="directory holding the model folders (see README)")
    ap.add_argument("--groups", default="sensevoice,zipko-off,zipko-str,nemotron,nemotron+hw")
    ap.add_argument("--hotwords-score", type=float, default=1.5)
    ap.add_argument("--out", default=os.path.join(os.path.dirname(__file__), "out"))
    a = ap.parse_args()

    with open(a.manifest, encoding="utf-8") as f:
        man = json.load(f)
    base = os.path.dirname(os.path.abspath(a.manifest))
    rel = lambda x: x if os.path.isabs(x) else os.path.join(base, x)
    terms, hotwords = [], ""
    if man.get("terms"):
        hotwords = rel(man["terms"])
        with open(hotwords, encoding="utf-8") as f:
            terms = [l.strip() for l in f if l.strip() and not l.startswith("#")]

    os.makedirs(a.out, exist_ok=True)
    run_id = datetime.now().strftime("%Y%m%d-%H%M%S")
    lang = man.get("lang", "")
    groups = make_groups(a.models, a.out, lang, hotwords, a.hotwords_score)
    rows = []
    for g in a.groups.split(","):
        factory, main_file, params = groups[g]
        t0 = time.time()
        decode = factory()
        load_s = time.time() - t0
        for item in man["items"]:
            pcm = read_wav(rel(item["audio"]))
            with open(rel(item["ref"]), encoding="utf-8") as f:
                ref = f.read()
            t0 = time.time()
            hyp = decode(pcm)
            took = time.time() - t0
            audio_s = len(pcm) / SR
            with open(os.path.join(a.out, f"{run_id}-{g}-{item['id']}.txt"), "w", encoding="utf-8") as f:
                f.write(hyp + "\n")
            hit, exp = term_hits(ref, hyp, terms)
            row = {
                "run_id": run_id, "group": g, "item": item["id"],
                "cer_raw": round(cer(norm_raw(ref), norm_raw(hyp)), 4),
                "cer_norm": round(cer(norm_strict(ref), norm_strict(hyp)), 4),
                "terms": f"{hit}/{exp}" if exp else "",
                "rtf": round(took / audio_s, 3), "load_s": round(load_s, 1), "audio_s": round(audio_s, 1),
                "model_sha": sha256_head(main_file),
                "params": hashlib.sha256(json.dumps(params, sort_keys=True).encode()).hexdigest()[:8],
                "sherpa_onnx": sherpa_onnx.__version__,
            }
            rows.append(row)
            print(json.dumps(row, ensure_ascii=False), flush=True)
    path = os.path.join(a.out, f"{run_id}.csv")
    with open(path, "w", newline="", encoding="utf-8") as f:
        w = csv.DictWriter(f, fieldnames=list(rows[0]))
        w.writeheader()
        w.writerows(rows)
    print("wrote", path)


if __name__ == "__main__":
    main()
