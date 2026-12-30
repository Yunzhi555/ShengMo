#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
声墨（ShengMo）Python 对照脚本 —— 只在电脑上跑，不会打进 APK。

用途
----
用与 App 相同的模型、相同的参数（Silero VAD threshold=0.5 / min_silence=0.25s / min_speech=0.25s，
SenseVoice int8 use_itn=True，LID=Whisper tiny int8）跑一遍「解码后 16k 单声道 WAV」，
输出参考分段 JSON、SRT、TXT，方便与真机上「声墨」的转写结果逐条对照、定位问题。

说明
----
* 本脚本依赖 sherpa-onnx 官方 Python 包（与 App 内 AAR 同源，但版本/封装略有差异），
  因此输出只用于「内容与时间轴是否合理」的对照，不要求与 App 输出逐字节一致。
* 输入要求：16kHz、单声道、PCM16 WAV（App 在转写前会把音频解码并重采样成这个格式）。
  其他格式请先用 ffmpeg 转换：ffmpeg -i input.mp3 -ar 16000 -ac 1 -c:a pcm_s16le input16k.wav
* 字幕切分逻辑（标点优先、按字数线性分时）与 App 的 SubtitleBuilder 保持一致，便于直接比对 SRT。

用法
----
    pip install -r tools/requirements.txt
    python3 tools/reference_pipeline.py --wav sample16k.wav --lang auto --out-dir tools/out

模型目录默认指向仓库内的 app/src/main/assets/models（SenseVoice / Silero VAD / LID）。
"""

import argparse
import json
import math
import os
import sys
import time
import wave

import numpy as np

try:
    import sherpa_onnx
except ImportError:
    print("缺少 sherpa-onnx，请先执行：pip install -r tools/requirements.txt", file=sys.stderr)
    sys.exit(1)

STRONG_PUNCT = "。！？!?；;."
WEAK_PUNCT = "，,、：:"
SAMPLE_RATE = 16000


# --------------------------------------------------------------------------- 音频

def read_wav_16k_mono(path):
    """读取 16k 单声道 PCM16 WAV，返回 [-1, 1] 的 float32 数组。"""
    with wave.open(path, "rb") as w:
        rate = w.getframerate()
        channels = w.getnchannels()
        width = w.getsampwidth()
        frames = w.getnframes()
        raw = w.readframes(frames)
    if width != 2:
        raise SystemExit(f"仅支持 16bit PCM WAV，当前 sampwidth={width}")
    if rate != SAMPLE_RATE or channels != 1:
        raise SystemExit(
            f"需要 16kHz 单声道 WAV，当前 {rate}Hz/{channels}ch；"
            f"请先转换：ffmpeg -i 输入文件 -ar 16000 -ac 1 -c:a pcm_s16le out.wav"
        )
    samples = np.frombuffer(raw, dtype="<i2").astype(np.float32) / 32768.0
    return samples


# --------------------------------------------------------------------------- VAD

def run_vad(model_path, samples, threshold=0.5, min_silence=0.25, min_speech=0.25,
            max_speech=30.0, num_threads=1):
    """流式喂 Silero VAD，返回 [(start_sample, end_sample), ...]（采样点偏移）。"""
    config = sherpa_onnx.VadModelConfig()
    config.silero_vad.model = model_path
    config.silero_vad.threshold = threshold
    config.silero_vad.min_silence_duration = min_silence
    config.silero_vad.min_speech_duration = min_speech
    config.silero_vad.max_speech_duration = max_speech
    config.silero_vad.window_size = 512
    config.sample_rate = SAMPLE_RATE
    config.num_threads = num_threads
    config.provider = "cpu"
    vad = sherpa_onnx.VoiceActivityDetector(config, buffer_size_in_seconds=60)

    segments = []
    window = 512
    for i in range(0, len(samples), window):
        chunk = samples[i:i + window]
        if len(chunk) < window:
            break
        vad.accept_waveform(chunk)
        while not vad.empty():
            seg = vad.front
            segments.append((int(seg.start), int(seg.start) + len(seg.samples)))
            vad.pop()
    vad.flush()
    while not vad.empty():
        seg = vad.front
        segments.append((int(seg.start), int(seg.start) + len(seg.samples)))
        vad.pop()
    segments.sort()
    return segments


# --------------------------------------------------------------------------- LID

def detect_language(lid_dir, samples, segments, num_threads=1, max_seconds=20):
    """取前几段语音拼接（最多 20s）做语种识别，返回如 'zh-CN'/'en'。"""
    enc = os.path.join(lid_dir, "encoder.int8.onnx")
    dec = os.path.join(lid_dir, "decoder.int8.onnx")
    if not (os.path.exists(enc) and os.path.exists(dec)):
        return None
    config = sherpa_onnx.SpokenLanguageIdentificationConfig(
        whisper=sherpa_onnx.SpokenLanguageIdentificationWhisperConfig(
            encoder=enc, decoder=dec, tail_paddings=1000
        ),
        num_threads=num_threads,
        debug=False,
        provider="cpu",
    )
    sli = sherpa_onnx.SpokenLanguageIdentification(config)
    max_samples = max_seconds * SAMPLE_RATE
    picked = sorted(sorted(segments, key=lambda s: s[1] - s[0], reverse=True)[:4])
    buf = []
    total = 0
    for start, end in picked:
        clip = samples[start:end]
        if total + len(clip) > max_samples:
            clip = clip[: max_samples - total]
        buf.append(clip)
        total += len(clip)
        if total >= max_samples:
            break
    if total < SAMPLE_RATE // 2:
        return None
    audio = np.concatenate(buf)
    stream = sli.create_stream()
    stream.accept_waveform(SAMPLE_RATE, audio)
    return sli.compute(stream)


def map_lang(code):
    if not code:
        return "zh"
    c = code.lower()
    if c.startswith("zh"):
        return "zh"
    if c.startswith("en"):
        return "en"
    if c.startswith("ja"):
        return "ja"
    return "zh"


# --------------------------------------------------------------------------- ASR

def create_recognizer(engine, models_dir, lang, num_threads=3):
    if engine == "sensevoice":
        d = os.path.join(models_dir, "sensevoice")
        return sherpa_onnx.OfflineRecognizer.from_sense_voice(
            model=os.path.join(d, "model.int8.onnx"),
            tokens=os.path.join(d, "tokens.txt"),
            language=lang,          # zh / en / ja；空串=自动
            use_itn=True,
            num_threads=num_threads,
            provider="cpu",
            debug=False,
        )
    d = os.path.join(models_dir, "whisper-small")
    if not os.path.exists(os.path.join(d, "encoder.int8.onnx")):
        raise SystemExit(
            "Whisper 模型不在仓库内（可选模型，需在 App 内下载）。"
            "请把 encoder.int8.onnx / decoder.int8.onnx / tokens.txt 放到 --models 目录下的 whisper-small/。"
        )
    return sherpa_onnx.OfflineRecognizer.from_whisper(
        encoder=os.path.join(d, "encoder.int8.onnx"),
        decoder=os.path.join(d, "decoder.int8.onnx"),
        tokens=os.path.join(d, "tokens.txt"),
        language=lang if lang else "auto",
        task="transcribe",
        tail_paddings=1000,
        num_threads=num_threads,
        provider="cpu",
        debug=False,
    )


# --------------------------------------------------------------------------- 字幕整理

def split_text(text, max_chars):
    """与 App 的 SubtitleBuilder.splitText 同规则：强标点 > 弱标点 > 空格 > 硬切。"""
    src = text.strip()
    if len(src) <= max_chars:
        return [src]
    out = []
    offset = 0
    n = len(src)
    while offset < n:
        remaining = n - offset
        if remaining <= max_chars:
            tail = src[offset:].strip()
            if tail:
                out.append(tail)
            break
        window_end = offset + max_chars
        cut = -1
        for i in range(window_end - 1, offset, -1):
            if src[i] in STRONG_PUNCT and i + 1 < n and src[i + 1] not in (" ", "\t"):
                cut = i + 1
                break
        if cut < 0:
            for i in range(window_end - 1, offset, -1):
                if src[i] in WEAK_PUNCT:
                    cut = i + 1
                    break
        if cut < 0:
            for i in range(window_end, offset, -1):
                if src[i - 1] == " ":
                    cut = i
                    break
        if cut < 0 or cut <= offset:
            cut = min(window_end, n)
        piece = src[offset:cut].strip()
        if piece:
            out.append(piece)
        offset = cut
        while offset < n and src[offset] == " ":
            offset += 1
    return out


def build_cues(raw_segments, max_chars, audio_duration_ms):
    """raw_segments: [(start_ms, end_ms, text, source)] → 最终字幕条目（线性分时）。"""
    cues = []
    for start, end, text, source in sorted(raw_segments, key=lambda x: x[0]):
        text = " ".join(text.split()).strip()
        if not text:
            continue
        start = max(0, min(start, audio_duration_ms))
        end = max(start, min(end, audio_duration_ms))
        if end <= start:
            end = min(audio_duration_ms, start + 1)
        if end <= start:
            continue
        if len(text) <= max_chars:
            cues.append((start, end, text, source))
            continue
        pieces = split_text(text, max_chars)
        if len(pieces) <= 1:
            cues.append((start, end, text, source))
            continue
        total_chars = max(1, sum(len(p) for p in pieces))
        cum = 0
        prev_end = start
        for i, piece in enumerate(pieces):
            cum += len(piece)
            if i == len(pieces) - 1:
                boundary = end
            else:
                boundary = start + round((end - start) * cum / total_chars)
            s = prev_end
            e = max(s + 1, min(boundary, end))
            cues.append((s, e, piece, "SPLIT"))
            prev_end = e
    # 收尾：单调、不重叠、不超时长
    out = []
    prev_end = 0
    for i, (s, e, t, src) in enumerate(cues):
        s = max(s, prev_end)
        e = max(e, s + 1)
        next_start = cues[i + 1][0] if i + 1 < len(cues) else None
        if next_start is not None and e > next_start > s:
            e = next_start
        if s >= audio_duration_ms:
            continue
        e = min(e, audio_duration_ms)
        if e <= s:
            continue
        out.append((s, e, t, src))
        prev_end = e
    return out


def ts(ms):
    ms = max(0, int(ms))
    h = ms // 3600000
    m = (ms % 3600000) // 60000
    s = (ms % 60000) // 1000
    milli = ms % 1000
    return f"{h:02d}:{m:02d}:{s:02d},{milli:03d}"


def to_srt(cues):
    lines = []
    for i, (s, e, t, _) in enumerate(cues, 1):
        lines.append(str(i))
        lines.append(f"{ts(s)} --> {ts(e)}")
        lines.append(t)
        lines.append("")
    return "\n".join(lines).rstrip("\n") + "\n"


def to_txt(cues):
    return "".join(t.strip() + "\n" for _, _, t, _ in cues if t.strip())


# --------------------------------------------------------------------------- 主流程

def main():
    here = os.path.dirname(os.path.abspath(__file__))
    default_models = os.path.normpath(os.path.join(here, "..", "app", "src", "main", "assets", "models"))
    ap = argparse.ArgumentParser(description="声墨离线转写 Python 对照脚本")
    ap.add_argument("--wav", required=True, help="16kHz 单声道 PCM16 WAV")
    ap.add_argument("--models", default=default_models, help="模型根目录（默认仓库 assets/models）")
    ap.add_argument("--engine", default="sensevoice", choices=["sensevoice", "whisper"])
    ap.add_argument("--lang", default="auto", choices=["auto", "zh", "en", "ja"])
    ap.add_argument("--max-chars", type=int, default=30, help="SRT 每句最大字数（对应 App 的 25/30/35）")
    ap.add_argument("--threads", type=int, default=3)
    ap.add_argument("--out-dir", default=os.path.join(here, "out"))
    args = ap.parse_args()

    os.makedirs(args.out_dir, exist_ok=True)
    base = os.path.splitext(os.path.basename(args.wav))[0]

    t0 = time.time()
    samples = read_wav_16k_mono(args.wav)
    duration_ms = len(samples) * 1000 // SAMPLE_RATE
    print(f"[1/4] 读取音频：{len(samples)} 采样，{duration_ms} ms")

    vad_model = os.path.join(args.models, "vad", "silero_vad.onnx")
    segs = run_vad(vad_model, samples)
    print(f"[2/4] VAD 检出 {len(segs)} 段：{[(s, e) for s, e in segs]}")

    lang = args.lang
    lid_code = None
    if lang == "auto":
        lid_code = detect_language(os.path.join(args.models, "lid"), samples, segs)
        lang = map_lang(lid_code)
        print(f"      LID 结果：{lid_code} → 使用语言 {lang}")
    sv_lang = "" if args.lang == "auto" and args.engine == "sensevoice" and lid_code is None else lang

    recognizer = create_recognizer(args.engine, args.models, sv_lang if args.engine == "sensevoice" else lang, args.threads)
    raw = []
    for i, (start, end) in enumerate(segs):
        clip = samples[start:end]
        stream = recognizer.create_stream()
        stream.accept_waveform(SAMPLE_RATE, clip)
        recognizer.decode_stream(stream)
        text = stream.result.text.strip()
        start_ms = start * 1000 // SAMPLE_RATE
        end_ms = end * 1000 // SAMPLE_RATE
        print(f"[3/4] 段 {i + 1}/{len(segs)} [{start_ms}~{end_ms}ms] {text}")
        if text:
            raw.append((start_ms, end_ms, text, "VAD"))

    cues = build_cues(raw, args.max_chars, duration_ms)
    print(f"[4/4] 整理字幕：{len(raw)} 条 → {len(cues)} 条，耗时 {time.time() - t0:.2f}s")

    srt_path = os.path.join(args.out_dir, base + ".reference.srt")
    txt_path = os.path.join(args.out_dir, base + ".reference.txt")
    json_path = os.path.join(args.out_dir, base + ".reference.json")
    with open(srt_path, "w", encoding="utf-8") as f:
        f.write(to_srt(cues))
    with open(txt_path, "w", encoding="utf-8") as f:
        f.write(to_txt(cues))
    with open(json_path, "w", encoding="utf-8") as f:
        json.dump(
            {
                "wav": args.wav,
                "engine": args.engine,
                "langRequested": args.lang,
                "lidCode": lid_code,
                "langEffective": lang,
                "durationMs": duration_ms,
                "vadSegments": [{"startSample": s, "endSample": e, "startMs": s * 1000 // SAMPLE_RATE,
                                 "endMs": e * 1000 // SAMPLE_RATE} for s, e in segs],
                "rawSegments": [{"startMs": s, "endMs": e, "text": t, "source": src} for s, e, t, src in raw],
                "cues": [{"startMs": s, "endMs": e, "text": t, "source": src} for s, e, t, src in cues],
            },
            f,
            ensure_ascii=False,
            indent=2,
        )
    print(f"已写出：\n  {srt_path}\n  {txt_path}\n  {json_path}")


if __name__ == "__main__":
    main()
