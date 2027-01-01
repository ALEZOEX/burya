"""Direct a VoxCPM2 chapter, cache individual takes and find corrections by playback time."""

import argparse
import hashlib
import json
import math
import re
import subprocess
import tempfile
import wave
from dataclasses import dataclass
from pathlib import Path

import numpy as np

from direction import chunks, number, words
from render import RATE, TOOLS, trim

LAB = TOOLS / "voice-lab"
CACHE = TOOLS / "vox"
MODEL = LAB / "weights/VoxCPM2-Q8_0.gguf"
PROJECTOR = LAB / "weights/mmproj-VoxCPM2-BF16.gguf"
NARRATOR = "Russian audiobook, calm warm male narrator, natural pace"
MAX_TOKENS = 245


def sha(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def voice_id(reference):
    # The same line in another voice or a different model requires a fresh take.
    return [sha(p) for p in (MODEL, PROJECTOR, reference)]


def encode(data):
    return json.dumps(data, ensure_ascii=False, indent=2) + "\n"


@dataclass(frozen=True)
class Line:
    id: str
    text: str
    prompt: str
    seed: int
    temp: float
    gain_db: float
    pause_ms: int

    def cached(self, voice, cache=CACHE):
        params = ["vox-1", voice, self.prompt, self.seed, self.temp, MAX_TOKENS]
        return cache / (hashlib.sha256(encode(params).encode()).hexdigest() + ".wav")


def make_plan(text):
    entries = []
    for n, paragraph in enumerate(filter(str.strip, text.splitlines()), 1):
        parts = list(chunks(paragraph.strip().lstrip("— "), 194))
        for i, part in enumerate(parts, 1):
            entries.append(
                {
                    "id": f"{n:03}-{i:02}",
                    "text": part,
                    "style": NARRATOR,
                    "pause_ms": 340 if i == len(parts) else 170,
                }
            )
    if not entries:
        raise ValueError("Пустой текст")
    return entries


def parse(text, entries):
    if not isinstance(entries, list) or not entries:
        raise ValueError("Нужен непустой список фраз")
    allowed = {"id", "style", "text", "spoken", "pause_ms", "gain_db", "seed", "temp"}
    ids, result = set(), []
    for i, row in enumerate(entries, 1):
        if not isinstance(row, dict) or row.keys() - allowed:
            raise ValueError(f"Проверьте параметры фразы {i}")
        tag, line = row.get("id"), row.get("text")
        if not isinstance(tag, str) or not re.fullmatch(r"[\w-]{1,80}", tag) or tag in ids:
            raise ValueError(f"Нужен уникальный id фразы {i}")
        ids.add(tag)
        style, spoken = row.get("style", NARRATOR), row.get("spoken", line)
        if not all(isinstance(v, str) and v.strip() for v in (line, spoken, style)):
            raise ValueError(f"{tag} — нет текста или описания подачи")
        if any(c in style for c in "()\n") or len(style) > 300 or len(spoken) > 260:
            raise ValueError(f"{tag} — сократите пометку или разделите фразу")
        if not words(line) or words(line) != words(spoken):
            raise ValueError(f"{tag} — подсказка произношения меняет слова")
        result.append(
            Line(
                tag,
                line,
                f"({style}){spoken}",
                number(row, "seed", 19, 0, 2**31 - 1, True),
                float(number(row, "temp", 0.9, 0.1, 1.5)),
                number(row, "gain_db", 0, -12, 6),
                number(row, "pause_ms", 320, 0, 10000, True),
            )
        )
    if words(" ".join(r.text for r in result)) != words(text):
        raise ValueError("Слова или порядок фраз в плане не совпадают с главой")
    return result


def check_take(path):
    with wave.open(str(path), "rb") as audio:
        if audio.getparams()[:3] != (1, 2, 48000) or not 0 < audio.getnframes() < 48000 * 60:
            raise ValueError(f"Нужен короткий моно WAV PCM 16 бит 48 кГц — {path}")
        audio.setpos(audio.getnframes() - 1)
        if len(audio.readframes(1)) != 2:
            raise ValueError(f"Неполная запись {path}")


def generate(line, path, reference, threads):
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=path.parent) as temp:
        wav = Path(temp) / "take.wav"
        args = [
            str(LAB / "bin/llama-tts"),
            "--offline",
            "-m",
            str(MODEL),
            "-mm",
            str(PROJECTOR),
            "-t",
            str(threads),
            "-tb",
            str(threads),
            "-ngl",
            "0",
            "--no-mmproj-offload",
            "-s",
            str(line.seed),
            "-n",
            str(MAX_TOKENS),
            "-c",
            "2048",
            "--temp",
            str(line.temp),
            "--poll",
            "20",
            "-p",
            line.prompt,
            "--output",
            str(wav),
            "--tts-speaker-file",
            str(reference.resolve()),
        ]
        result = subprocess.run(args, capture_output=True, timeout=900)
        if result.returncode:
            raise RuntimeError(
                f"{line.id} — llama-tts: " + result.stderr.decode(errors="replace")[-800:]
            )
        check_take(wav)
        wav.replace(path)


def levelled(path, gain_db):
    """Use one gain per phrase. Leave its internal dynamics and breath breaks intact."""
    check_take(path)
    result = subprocess.run(
        [
            "ffmpeg",
            "-nostdin",
            "-hide_banner",
            "-nostats",
            "-threads",
            "1",
            "-i",
            str(path),
            "-af",
            "ebur128=peak=true",
            "-ar",
            str(RATE),
            "-ac",
            "1",
            "-f",
            "f32le",
            "pipe:1",
        ],
        capture_output=True,
        check=True,
        timeout=60,
    )
    summary = result.stderr.decode(errors="replace").split("Summary:")[-1]
    loud = re.search(r"I:\s+(-?[.0-9]+) LUFS", summary)
    peak = re.search(r"Peak:\s+(-?[.0-9]+) dB", summary)
    if not loud or not peak or float(loud[1]) < -55:
        raise ValueError(f"Проверьте громкость записи {path}")
    gain = min(-21.5 + gain_db - float(loud[1]), -1.5 - float(peak[1]))
    pcm = trim(np.frombuffer(result.stdout, dtype="<f4")).astype(np.float64)
    scaled = pcm * 10 ** (gain / 20)
    if np.max(np.abs(scaled)) >= 1:
        raise ValueError(f"Перегрузка записи {path}")
    return np.rint(scaled * 32767).astype("<i2").tobytes()


def assemble(source, lines, voice, cache=CACHE):
    """Stream one clip at a time. A failed mix leaves the previous WAV in place."""
    output, timeline = source.with_suffix(".wav"), source.with_suffix(".timeline.json")
    data = {"sourceSha256": sha(source), "clips": []}
    plan = source.with_suffix(".vox.json")
    if plan.exists():
        raw = plan.read_bytes()
        if lines != parse(source.read_text(encoding="utf-8-sig"), json.loads(raw)):
            raise ValueError("План озвучки изменился")
        data["planSha256"] = hashlib.sha256(raw).hexdigest()
    if not lines or words(" ".join(line.text for line in lines)) != words(
        source.read_text(encoding="utf-8-sig")
    ):
        raise ValueError("Текст главы изменился. Проверьте план озвучки")
    with tempfile.TemporaryDirectory(dir=source.parent) as work:
        audio, index = Path(work) / "chapter.wav", Path(work) / "timeline.json"
        with wave.open(str(audio), "wb") as w:
            w.setparams((1, 2, RATE, 0, "NONE", "not compressed"))
            w.writeframesraw(bytes(2 * RATE * 150 // 1000))
            for line in lines:
                path = line.cached(voice, cache)
                start = round(w.getnframes() * 1000 / RATE)
                w.writeframesraw(levelled(path, line.gain_db))
                end = round(w.getnframes() * 1000 / RATE)
                data["clips"].append(
                    {
                        "id": line.id,
                        "startMs": start,
                        "endMs": end,
                        "text": line.text,
                        "take": path.stem,
                        "audioSha256": sha(path),
                    }
                )
                w.writeframesraw(bytes(2 * RATE * line.pause_ms // 1000))
            data["durationMs"] = round(w.getnframes() * 1000 / RATE)
        data["wavSha256"] = sha(audio)
        index.write_text(encode(data), encoding="utf-8")
        if sha(source) != data["sourceSha256"] or (
            "planSha256" in data and sha(plan) != data["planSha256"]
        ):
            raise ValueError("Глава или план изменились во время сборки")
        audio.replace(output)
        index.replace(timeline)
    return data


def locate(data, stamp):
    match = re.fullmatch(r"(?:(\d+):([0-5]\d(?:\.\d+)?)|(\d+(?:\.\d+)?))", stamp)
    if not match:
        raise ValueError("Время задаётся в секундах или ММ:СС")
    minute, second, seconds = match.groups()
    ms = (float(seconds) if seconds else int(minute) * 60 + float(second)) * 1000
    if not math.isfinite(ms) or not 0 <= ms < data["durationMs"]:
        raise ValueError("Время за пределами главы")
    return min(data["clips"], key=lambda c: max(0, c["startMs"] - ms, ms - c["endMs"]))


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("source", type=Path)
    mode = cli.add_mutually_exclusive_group()
    mode.add_argument("--init", action="store_true", help="создать план озвучки рядом с TXT")
    mode.add_argument("--mix-only", action="store_true", help="собрать из готовых дублей без синтеза")
    mode.add_argument("--find", metavar="ММ:СС", help="найти фразу по времени в записи")
    cli.add_argument("--reference", type=Path, default=LAB / "takes/ref.wav")
    cli.add_argument("--threads", type=int, choices=range(1, 65), default=5, metavar="N")
    args = cli.parse_args()
    source = args.source
    if source.suffix.lower() != ".txt":
        cli.error("Выберите исходную главу .txt")
    plan = source.with_suffix(".vox.json")
    text = source.read_text(encoding="utf-8-sig")
    if args.init:
        entries = make_plan(text)
        parse(text, entries)
        if plan.exists():
            cli.error(f"План {plan} уже существует")
        with plan.open("x", encoding="utf-8") as f:
            f.write(encode(entries))
        print(plan)
        return
    if args.find is not None:
        data = json.loads(source.with_suffix(".timeline.json").read_text(encoding="utf-8"))
        if data["sourceSha256"] != sha(source) or data["wavSha256"] != sha(
            source.with_suffix(".wav")
        ):
            cli.error("Карта относится к другой версии главы")
        clip = locate(data, args.find)
        print(clip["id"], clip["text"])
        return
    original = plan.read_bytes()
    lines = parse(text, json.loads(original))
    voice = voice_id(args.reference)
    missing = {line.cached(voice): line for line in lines if not line.cached(voice).is_file()}
    if args.mix_only and missing:
        cli.error("Нет записей для " + ", ".join(line.id for line in missing.values()))
    for i, (path, line) in enumerate(missing.items(), 1):
        print(f"[{i}/{len(missing)}] {line.id}", flush=True)
        generate(line, path, args.reference, args.threads)
    if plan.read_bytes() != original or source.read_text(encoding="utf-8-sig") != text:
        cli.error("План или глава изменились во время записи. Проверьте файлы и повторите сборку")
    mixed = assemble(source, lines, voice)
    print(
        f"{source.with_suffix('.wav')} — {mixed['durationMs'] / 1000:.2f} с, новых дублей {len(missing)}"
    )


if __name__ == "__main__":
    main()
