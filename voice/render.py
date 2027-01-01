"""Local narration. Original text stays intact, only the synthesis copy is marked up."""

from __future__ import annotations

import argparse
import hashlib
import json
import subprocess
import tempfile
import time
import wave
from pathlib import Path

import numpy as np

from direction import Take, plan_for

ROOT = Path(__file__).resolve().parents[1]
TOOLS = ROOT / ".tools"
MODELS = TOOLS / "models"
SILERO_URL = "https://models.silero.ai/models/tts/ru/v5_6_ru.pt"
SILERO_SHA = "04cc9b1d08ce38bcaa9d02c488d80d3e6806d17f7eaa7c95982f36a3cbf50b2e"
RATE = 24_000
SPEAKERS = ("aidar", "eugene", "baya", "kseniya", "xenia")


def silero_file() -> Path:
    path = MODELS / "v5_6_ru.pt"
    path.parent.mkdir(parents=True, exist_ok=True)
    if not path.is_file():
        with tempfile.NamedTemporaryFile(dir=MODELS, delete=False) as f:
            part = Path(f.name)
        try:
            subprocess.run(
                [
                    "curl",
                    "-fsSL",
                    "--retry",
                    "2",
                    "--max-time",
                    "600",
                    "--proto",
                    "=https",
                    SILERO_URL,
                    "-o",
                    str(part),
                ],
                check=True,
            )
            check_silero(part)
            part.replace(path)
        finally:
            part.unlink(missing_ok=True)
    else:
        check_silero(path)
    return path


def check_silero(path: Path):
    with path.open("rb") as f:
        if hashlib.file_digest(f, "sha256").hexdigest() != SILERO_SHA:
            raise ValueError(f"Silero weights failed verification: {path}")


def load_model(threads):
    import torch

    torch.set_num_threads(threads)
    return torch.package.PackageImporter(str(silero_file())).load_pickle("tts_models", "model")


def synthesize(model, speaker, take: Take):
    import torch

    torch.manual_seed(take.seed)
    arg = {"ssml_text" if take.ssml else "text": take.line}
    with torch.inference_mode():
        audio = model.apply_tts(**arg, speaker=speaker, sample_rate=RATE, intensity=take.intensity)
    return audio.detach().cpu().numpy()


def trim(pcm):
    pcm = np.asarray(pcm, dtype=np.float32).ravel()
    if not np.isfinite(pcm).all() or len(pcm) == 0 or abs(pcm).max() < 0.005:
        raise ValueError("Модель вернула тишину или повреждённый звук")
    active = np.flatnonzero(abs(pcm) > 0.001)
    signal = pcm[max(0, active[0] - 1200) : active[-1] + 2400].copy()
    n = min(96, len(signal) // 2)
    if n:
        ramp = np.linspace(0, 1, n)
        signal[:n] *= ramp
        signal[-n:] *= ramp[::-1]
    return signal


def change_tempo(pcm, tempo):
    if tempo == 1.0:
        return pcm
    audio = subprocess.run(
        [
            "ffmpeg",
            "-nostdin",
            "-loglevel",
            "error",
            "-f",
            "f32le",
            "-ar",
            str(RATE),
            "-ac",
            "1",
            "-i",
            "pipe:0",
            "-af",
            f"atempo={tempo}",
            "-f",
            "f32le",
            "pipe:1",
        ],
        input=pcm.astype("<f4").tobytes(),
        stdout=subprocess.PIPE,
        check=True,
    ).stdout
    return np.frombuffer(audio, dtype="<f4")


def cached_file(cache, speaker, take: Take):
    # Volume and gaps are mixed at assembly time. Editing them never runs TTS again.
    spec = [
        "v2",
        SILERO_SHA,
        RATE,
        speaker,
        take.seed,
        take.line,
        take.ssml,
        take.intensity,
        take.tempo,
    ]
    return cache / (hashlib.sha256(json.dumps(spec).encode()).hexdigest() + ".npy")


def mix(path, take):
    pcm = np.load(path, allow_pickle=False)
    if pcm.ndim != 1 or not len(pcm) or not np.isfinite(pcm).all() or not pcm.any():
        raise ValueError(f"Повреждён фрагмент {path}")
    # Smooth the loudest peaks of stressed syllables. Keep the gain difference between lines.
    return np.tanh(pcm.astype(np.float64) * (10 ** (take.gain_db / 20)) * 1.42)


def write_recording(out, clips):
    # Scan one take at a time. A long chapter need not fit in RAM.
    peak = max(float(abs(mix(path, take)).max()) for path, take in clips)
    with tempfile.NamedTemporaryFile(dir=out.parent, delete=False) as temp:
        name = Path(temp.name)
    try:
        with wave.open(str(name), "wb") as wav:
            wav.setparams((1, 2, RATE, 0, "NONE", "not compressed"))
            for path, take in clips:
                wav.writeframes(b"\x00\x00" * (take.pause_ms * RATE // 1000))
                pcm = mix(path, take)
                wav.writeframes(np.rint(pcm * (29000 / peak)).astype("<i2").tobytes())
            wav.writeframes(b"\x00\x00" * (RATE // 4))
            duration = wav.getnframes() / RATE
        name.replace(out)
    finally:
        name.unlink(missing_ok=True)
    return duration


def render(source: Path, out: Path, speaker="aidar", script=None, threads=4, model=None):
    if out.suffix.lower() != ".wav" or source.resolve() == out.resolve():
        raise ValueError("Выберите отдельный .wav для записи")
    takes = plan_for(source, script)
    out.parent.mkdir(parents=True, exist_ok=True)
    cache = TOOLS / "fragments"
    cache.mkdir(parents=True, exist_ok=True)
    start = time.monotonic()
    clips = []
    generated = 0
    for take in takes:
        path = cached_file(cache, speaker, take)
        if not path.exists():
            if model is None:
                model = load_model(threads)
            data = change_tempo(trim(synthesize(model, speaker, take)), take.tempo)
            with tempfile.NamedTemporaryFile(dir=cache, delete=False) as stream:
                np.save(stream, data, allow_pickle=False)
            Path(stream.name).replace(path)
            generated += 1
            print(
                f"{source.stem}/{speaker} {take.paragraph}.{take.part}  {len(data) / RATE:.2f} с",
                flush=True,
            )
        clips.append((path, take))
    duration = write_recording(out, clips)
    print(
        json.dumps(
            {
                "file": str(out),
                "voice": speaker,
                "duration": round(duration, 3),
                "elapsed": round(time.monotonic() - start, 3),
                "generated": generated,
                "fragments": len(clips),
            }
        )
    )
    return model


if __name__ == "__main__":
    args = argparse.ArgumentParser(
        description="Локальная озвучка русскоязычного текста голосом Silero"
    )
    args.add_argument("source", type=Path)
    args.add_argument("out", type=Path)
    args.add_argument("--speaker", choices=SPEAKERS, default="aidar")
    args.add_argument("--script", type=Path)
    args.add_argument("--threads", type=int, default=4, choices=range(1, 17))
    a = args.parse_args()
    render(a.source, a.out, a.speaker, a.script, a.threads)
