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

import cast
import mix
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
    speaker: str = cast.NARRATOR_ID
    hold: mix.Hold | None = None
    tempo: float = 1.0
    recording_sha256: str | None = None

    def cached(self, voice, cache=CACHE):
        if self.recording_sha256:
            return cache / f"{self.recording_sha256}.wav"
        if isinstance(voice, dict):
            voice = voice[self.speaker]
        params = ["vox-1", voice, self.prompt, self.seed, self.temp, MAX_TOKENS]
        return cache / (hashlib.sha256(encode(params).encode()).hexdigest() + ".wav")


def make_plan(text, lexicon=None):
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
            if lexicon is not None:
                spoken = cast.pronunciations(part, lexicon)
                if spoken != part:
                    entries[-1]["spoken"] = spoken
    if not entries:
        raise ValueError("Пустой текст")
    return entries


def parse(text, entries):
    if not isinstance(entries, list) or not entries:
        raise ValueError("Нужен непустой список фраз")
    allowed = {
        "id",
        "style",
        "text",
        "spoken",
        "pause_ms",
        "gain_db",
        "seed",
        "temp",
        "speaker",
        "spell",
        "hold",
        "tempo",
        "recording_sha256",
    }
    ids, result = set(), []
    for i, row in enumerate(entries, 1):
        if not isinstance(row, dict) or row.keys() - allowed:
            raise ValueError(f"Проверьте параметры фразы {i}")
        tag, line = row.get("id"), row.get("text")
        if not isinstance(tag, str) or not re.fullmatch(r"[\w-]{1,80}", tag) or tag in ids:
            raise ValueError(f"Нужен уникальный id фразы {i}")
        ids.add(tag)
        speaker = row.get("speaker", cast.NARRATOR_ID)
        if not isinstance(speaker, str) or not cast.SPEAKER.fullmatch(speaker):
            raise ValueError(f"{tag} — нужен идентификатор голоса")
        style, spoken = row.get("style", NARRATOR), row.get("spoken", line)
        if not all(isinstance(v, str) and v.strip() for v in (line, spoken, style)):
            raise ValueError(f"{tag} — нет текста или описания подачи")
        if any(c in style for c in "()\n") or len(style) > 300 or len(spoken) > 260:
            raise ValueError(f"{tag} — сократите пометку или разделите фразу")
        if not words(line) or words(line) != words(spoken):
            raise ValueError(f"{tag} — подсказка произношения меняет слова")
        if spoken.count("+") != line.count("+") or spoken.count("*") != line.count("*"):
            raise ValueError(f"{tag} — для VoxCPM2 используйте гласные, без + и *")
        spoken = cast.spell(spoken, row.get("spell", []))
        if len(spoken) > 260:
            raise ValueError(f"{tag} — разделите фразу после чтения сокращений")
        tempo = number(row, "tempo", 1.0, 0.8, 1.2)
        if "hold" in row and tempo != 1:
            raise ValueError(f"{tag} — изменение темпа смещает размеченную паузу hold")
        recording = row.get("recording_sha256")
        if "recording_sha256" in row and (
            not isinstance(recording, str) or not re.fullmatch("[0-9a-f]{64}", recording)
        ):
            raise ValueError(f"{tag} — нужна контрольная сумма готового дубля")
        result.append(
            Line(
                tag,
                line,
                f"({style}){spoken}",
                number(row, "seed", 19, 0, 2**31 - 1, True),
                float(number(row, "temp", 0.9, 0.1, 1.5)),
                number(row, "gain_db", 0, -12, 6),
                number(row, "pause_ms", 320, 0, 10000, True),
                speaker,
                mix.Hold.parse(row["hold"]) if "hold" in row else None,
                tempo,
                recording,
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
    if line.recording_sha256:
        raise ValueError(f"{line.id} — восстановите готовый дубль {path}")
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


def levelled(path, line, digest, smooth):
    """Measure after any timing edit so peak and edge levels match the rendered sound."""
    check_take(path)
    filters = "ebur128=peak=true"
    if line.tempo != 1:
        filters = f"atempo={line.tempo},{filters}"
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
            filters,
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
    log = result.stderr.decode(errors="replace")
    summary = log.split("Summary:")[-1]
    loud = re.search(r"I:\s+(-?[.0-9]+) LUFS", summary)
    peak = re.search(r"Peak:\s+(-?[.0-9]+) dB", summary)
    if not loud or not peak or float(loud[1]) < -55:
        raise ValueError(f"Проверьте громкость записи {path}")
    ceiling = -1.5 - float(peak[1])
    gain = min(-21.5 + line.gain_db - float(loud[1]), ceiling)
    raw = np.frombuffer(result.stdout, dtype="<f4")
    pcm = trim(raw).astype(np.float64)
    scaled = pcm * 10 ** (gain / 20)
    if np.max(np.abs(scaled)) >= 1:
        raise ValueError(f"Перегрузка записи {path}")
    head, tail = mix.edge_levels(log, gain, len(raw) / RATE, float(loud[1]) + gain)
    # A hold is measured on the trimmed take, so do not move its anchor or shorten it.
    removed_ms = 0
    if line.hold:
        scaled = line.hold.insert(scaled, digest)
    elif smooth:
        scaled = mix.shorten_gaps(mix.soften_pauses(scaled))
        removed_ms = round(1000 * (len(pcm) - len(scaled)) / RATE)
    return mix.Clip(scaled, head, tail, *mix.margins(scaled, ceiling - gain), removed_ms=removed_ms)


def mixed_clips(lines, voice, cache, smooth):
    previous = None
    for line in lines:
        path = line.cached(voice, cache)
        digest = sha(path)
        if line.recording_sha256 and digest != line.recording_sha256:
            raise ValueError(f"{line.id} — подменён готовый дубль {path}")
        current = levelled(path, line, digest, smooth)
        if previous:
            if smooth:
                previous[-1].join(current, same_speaker=previous[0].speaker == line.speaker)
            yield previous
        previous = (line, path, digest, current)
    if previous:
        yield previous


def assemble(source, lines, voice, cache=CACHE, *, smooth=False):
    """Stream adjacent takes. A failed mix leaves the previous WAV in place."""
    output, timeline = source.with_suffix(".wav"), source.with_suffix(".timeline.json")
    data = {"sourceSha256": sha(source), "smooth": smooth, "clips": []}
    speakers = {line.speaker for line in lines}
    data.update(cast.inputs(source, speakers))
    if data["voices"] and (
        not isinstance(voice, dict)
        or any(voice.get(k, [None])[-1] != v for k, v in data["voices"].items())
    ):
        raise ValueError("Голоса главы изменились")
    text = cast.script(source)
    plan = source.with_suffix(".vox.json")
    if plan.exists():
        raw = plan.read_bytes()
        if lines != parse(text, json.loads(raw)):
            raise ValueError("План озвучки изменился")
        data["planSha256"] = hashlib.sha256(raw).hexdigest()
    if not lines or words(" ".join(line.text for line in lines)) != words(text):
        raise ValueError("Текст главы изменился. Проверьте план озвучки")
    with tempfile.TemporaryDirectory(dir=source.parent) as work:
        audio, index = Path(work) / "chapter.wav", Path(work) / "timeline.json"
        with wave.open(str(audio), "wb") as w:
            w.setparams((1, 2, RATE, 0, "NONE", "not compressed"))
            w.writeframesraw(bytes(2 * RATE * 150 // 1000))
            for line, path, digest, clip in mixed_clips(lines, voice, cache, smooth):
                start = round(w.getnframes() * 1000 / RATE)
                w.writeframesraw(clip.pcm16())
                end = round(w.getnframes() * 1000 / RATE)
                data["clips"].append(
                    {
                        "id": line.id,
                        "speaker": line.speaker,
                        "startMs": start,
                        "endMs": end,
                        "text": line.text,
                        "take": path.stem,
                        "audioSha256": digest,
                        "mix": {**clip.changes(), "tempo": line.tempo},
                    }
                )
                w.writeframesraw(bytes(2 * RATE * line.pause_ms // 1000))
            data["durationMs"] = round(w.getnframes() * 1000 / RATE)
        data["wavSha256"] = sha(audio)
        index.write_text(encode(data), encoding="utf-8")
        if (
            not cast.check_inputs(source, data)
            or sha(source) != data["sourceSha256"]
            or ("planSha256" in data and sha(plan) != data["planSha256"])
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
    cli.add_argument("--lexicon", type=Path, help="Проверенные подсказки при создании плана")
    cli.add_argument("--smooth", action="store_true", help="сгладить стыки и сократить длинные паузы")
    cli.add_argument("--threads", type=int, choices=range(1, 65), default=5, metavar="N")
    args = cli.parse_args()
    source = args.source
    if source.suffix.lower() != ".txt":
        cli.error("Выберите исходную главу .txt")
    plan = source.with_suffix(".vox.json")
    text = cast.script(source)
    if args.lexicon and not args.init:
        cli.error("--lexicon применяется только при создании плана с --init")
    if args.smooth and (args.init or args.find is not None):
        cli.error("--smooth применяется при сборке главы")
    if args.init:
        hints = json.loads(args.lexicon.read_text(encoding="utf-8-sig")) if args.lexicon else {}
        entries = make_plan(text, hints)
        parse(text, entries)
        if plan.exists():
            cli.error(f"План {plan} уже существует")
        with plan.open("x", encoding="utf-8") as f:
            f.write(encode(entries))
        print(plan)
        return
    if args.find is not None:
        data = json.loads(source.with_suffix(".timeline.json").read_text(encoding="utf-8"))
        if (
            not cast.check_inputs(source, data)
            or data.get("sourceSha256") != sha(source)
            or data.get("wavSha256") != sha(source.with_suffix(".wav"))
            or ("planSha256" in data and (not plan.exists() or data["planSha256"] != sha(plan)))
        ):
            cli.error("Карта относится к другой версии главы")
        clip = locate(data, args.find)
        print(clip["id"], clip["text"])
        return
    original = plan.read_bytes()
    lines = parse(text, json.loads(original))
    refs = cast.cast_for(source, {line.speaker for line in lines})
    if refs:
        weights = [sha(MODEL), sha(PROJECTOR)]
        voice = {k: [*weights, v[1]] for k, v in refs.items()}
    else:
        voice = voice_id(args.reference)
    missing = {line.cached(voice): line for line in lines if not line.cached(voice).is_file()}
    for path, line in missing.items():
        if line.recording_sha256:
            cli.error(f"{line.id} — восстановите готовый дубль {path}")
    if args.mix_only and missing:
        cli.error("Нет записей для " + ", ".join(line.id for line in missing.values()))
    for i, (path, line) in enumerate(missing.items(), 1):
        print(f"[{i}/{len(missing)}] {line.id}", flush=True)
        ref = refs[line.speaker][0] if refs else args.reference
        generate(line, path, ref, args.threads)
    if plan.read_bytes() != original or cast.script(source) != text:
        cli.error("План или глава изменились во время записи. Проверьте файлы и повторите сборку")
    mixed = assemble(source, lines, voice, smooth=args.smooth)
    print(
        f"{source.with_suffix('.wav')} — {mixed['durationMs'] / 1000:.2f} с, новых дублей {len(missing)}"
    )


if __name__ == "__main__":
    main()
