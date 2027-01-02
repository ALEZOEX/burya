"""Find transitions and possible misreadings that deserve a listen on the finished recording."""

import argparse
import json
import re
import subprocess as sp
import sys
import tempfile
from bisect import bisect_left, bisect_right
from difflib import SequenceMatcher
from pathlib import Path
from statistics import median

import cast
from direction import words


def inputs(source):
    plan = source.with_suffix(".vox.json")
    data = json.loads(source.with_suffix(".timeline.json").read_bytes())
    entries = json.loads(plan.read_bytes())
    if not cast.check_inputs(source, data) or any(
        cast.digest(p) != data.get(key)
        for p, key in [
            (source, "sourceSha256"),
            (plan, "planSha256"),
            (source.with_suffix(".wav"), "wavSha256"),
        ]
    ):
        raise ValueError("Для проверки нужна актуальная сборка главы")
    clips = data.get("clips")
    duration = data.get("durationMs")
    if (
        not clips
        or not isinstance(entries, list)
        or len(entries) != len(clips)
        or type(duration) is not int
    ):
        raise ValueError("Карта не совпадает с планом")
    previous = 0
    for clip, entry in zip(clips, entries, strict=True):
        if (
            not isinstance(entry, dict)
            or not clip.get("id")
            or clip["id"] != entry.get("id")
            or type(clip.get("startMs")) is not int
            or type(clip.get("endMs")) is not int
            or not previous <= clip["startMs"] < clip["endMs"] <= duration
            or clip.get("speaker", cast.NARRATOR_ID) != entry.get("speaker", cast.NARRATOR_ID)
            or not clip.get("text")
            or clip["text"] != entry.get("text")
        ):
            raise ValueError("Проверьте порядок и время фраз в карте")
        previous = clip["endMs"]
    return data, entries


def levels(audio, duration):
    log = sp.check_output(
        [
            "ffmpeg",
            "-v",
            "error",
            "-nostdin",
            "-xerror",
            "-i",
            str(audio),
            "-af",
            "ebur128=metadata=1,ametadata=print:key=lavfi.r128.M:file=-",
            "-f",
            "null",
            "-",
        ],
        text=True,
    )
    samples = [
        (round(float(t) * 1000) + 100, float(m))
        for t, m in re.findall(r"pts_time:(\S+)\s+lavfi.r128.M=(\S+)", log)
    ]
    if not samples or abs(samples[-1][0] - duration) > 150:
        raise ValueError("Длительность файла не совпадает с картой главы")
    return samples


def transitions(clips, samples):
    # Momentary loudness is measured over the preceding 400 ms. Stay inside each take.
    times = [t for t, _ in samples]
    edges = []
    missing = []
    last = None
    for clip in clips:
        start, end = clip["startMs"], clip["endMs"]
        span = samples[bisect_left(times, start + 400) : bisect_right(times, end)]
        active = [(t, value) for t, value in span if value > -45]
        if not active:
            missing.append(clip["id"])
            last = None
            continue
        body = [x for _, x in active]
        first = median([x for t, x in active if t <= start + 1500] or body)
        tail = median([x for t, x in active if t >= end - 1100] or body)
        speaker = clip.get("speaker", cast.NARRATOR_ID)
        if last:
            edges.append(
                {
                    "left": last[0],
                    "right": clip["id"],
                    "startMs": start,
                    "sameSpeaker": speaker == last[1],
                    "deltaLU": round(first - last[2], 2),
                }
            )
        last = clip["id"], speaker, tail
    return edges, missing


def groups(clips, limit_ms=23500):
    """Select boundaries in the planned pauses instead of cutting through a sentence."""
    left = 0
    for i, clip in enumerate(clips):
        if i > left and clip["endMs"] - clips[left]["startMs"] > limit_ms:
            yield left, i
            left = i
    if clips:
        yield left, len(clips)


def differences(clips, entries, spoken):
    expected = []
    for clip, entry in zip(clips, entries, strict=True):
        text = cast.spell(entry.get("spoken", entry["text"]), entry.get("spell", []))
        expected.extend((word, clip) for word in words(text))
    if not expected:
        raise ValueError("Пустой текст для сверки")
    reference = [w for w, _ in expected]
    heard = words(spoken)
    found = []
    for op, i, j, x, y in SequenceMatcher(None, reference, heard, autojunk=False).get_opcodes():
        if op == "equal":
            continue
        item = expected[min(i, len(expected) - 1)][1]
        found.append(
            {
                "id": item["id"],
                "startMs": item["startMs"],
                "text": " ".join(reference[i:j]),
                "asr": " ".join(heard[x:y]),
            }
        )
    return found


def recognize(audio, data, entries, model_dir, threads):
    """Optional local CTranslate2 model. Limit decoded audio in RAM to one group."""
    if (
        not model_dir.is_dir()
        or not (model_dir / "model.bin").is_file()
        or not (model_dir / "tokenizer.json").is_file()
    ):
        raise ValueError("Укажите локальную папку модели с model.bin и tokenizer.json")
    import numpy as np
    from faster_whisper import WhisperModel

    model = WhisperModel(
        str(model_dir.resolve()),
        device="cpu",
        compute_type="int8",
        cpu_threads=threads,
        local_files_only=True,
    )
    clips = data["clips"]
    result = []
    with tempfile.TemporaryDirectory() as temp:
        raw = Path(temp) / "audio.s16"
        sp.run(
            [
                "ffmpeg",
                "-v",
                "error",
                "-nostdin",
                "-xerror",
                "-i",
                str(audio),
                "-ar",
                "16000",
                "-ac",
                "1",
                "-f",
                "s16le",
                str(raw),
            ],
            check=True,
        )
        if abs(raw.stat().st_size - data["durationMs"] * 32) > 32 * 150:
            raise ValueError("Неожиданная длина декодированной записи")
        with raw.open("rb") as f:
            for start, stop in groups(clips):
                opening, ending = clips[start]["startMs"], clips[stop - 1]["endMs"]
                f.seek(opening * 32)
                pcm = (
                    np.frombuffer(f.read((ending - opening) * 32), dtype="<i2").astype(np.float32)
                    / 32768
                )
                samples = np.pad(pcm, (3200, 4000))
                segments, _ = model.transcribe(
                    samples,
                    language="ru",
                    beam_size=3,
                    condition_on_previous_text=False,
                    temperature=0,
                )
                spoken = " ".join(s.text for s in segments)
                result.extend(differences(clips[start:stop], entries[start:stop], spoken))
                print(f"Сверено {stop} из {len(clips)} фрагментов", file=sys.stderr, flush=True)
    return result


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument("source", type=Path)
    cli.add_argument("--audio", type=Path, help="Проверить копию той же записи, например MP3")
    cli.add_argument(
        "--pitch",
        action="store_true",
        help="Сравнить высоту голоса в репликах каждой роли по исходному WAV",
    )
    cli.add_argument(
        "--model", type=Path, help="Дополнительно сверить речь через локальную модель faster-whisper"
    )
    cli.add_argument("--threads", type=int, choices=range(1, 65), default=2, metavar="N")
    args = cli.parse_args()
    data, entries = inputs(args.source)
    audio = args.audio or args.source.with_suffix(".wav")
    signature = cast.digest(audio)
    edges, missing = transitions(data["clips"], levels(audio, data["durationMs"]))
    mismatches = recognize(audio, data, entries, args.model, args.threads) if args.model else None
    pitch_report = None
    if args.pitch:
        import pitch

        pitch_report = pitch.review(args.source.with_suffix(".wav"), data["clips"])
    if (
        cast.digest(audio) != signature
        or cast.digest(args.source.with_suffix(".wav")) != data["wavSha256"]
    ):
        cli.error("Запись изменилась во время проверки")
    report = {
        "audioSha256": signature,
        "wavSha256": data["wavSha256"],
        "planSha256": data["planSha256"],
        "transitions": sorted(edges, key=lambda e: -abs(e["deltaLU"])),
        "unmeasured": missing,
        "medianAbsLU": round(median(abs(e["deltaLU"]) for e in edges), 2) if edges else None,
        "speechDifferences": mismatches,
        "pitch": pitch_report,
    }
    print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
