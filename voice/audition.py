"""Map a listening pass to a specific mix and check the editor's coverage record."""

import argparse
import json
import subprocess
from pathlib import Path

import cast
import review


def windows(duration, width=24_000, overlap=2_000):
    if duration <= 0 or not 0 < overlap < width:
        raise ValueError("Проверьте длительность записи и перекрытие")
    start = 0
    while start < duration:
        end = min(start + width, duration)
        yield [start, end]
        if end == duration:
            return
        start = end - overlap


def plan(source, audio):
    timeline, _ = review.inputs(source)
    ms = timeline["durationMs"]
    review.levels(audio, ms)
    return {
        "audioSha256": cast.digest(audio),
        "wavSha256": timeline["wavSha256"],
        "timelineSha256": cast.digest(source.with_suffix(".timeline.json")),
        "durationMs": ms,
        "clips": len(timeline["clips"]),
        "windowsMs": list(windows(ms)),
    }, timeline["clips"]


def validate(plan, clips, report, previous=None):
    """A report can establish file identity and declared coverage, not perception."""
    if not isinstance(report, dict):
        raise ValueError("Нужен отчёт о прослушивании")
    for key in ("audioSha256", "wavSha256", "timelineSha256", "durationMs"):
        if report.get(key) != plan[key]:
            raise ValueError(f"Отчёт не совпадает со сборкой по полю {key}")
    coverage = report.get("coverage")
    if (
        not isinstance(coverage, dict)
        or any(
            type(coverage.get(field)) is not int
            for field in ("clips", "transitions", "startMs", "endMs")
        )
        or type(coverage.get("speed")) not in (int, float)
        or coverage.get("clips") != len(clips)
        or coverage.get("transitions") != len(clips) - 1
        or coverage.get("startMs") != 0
        or coverage.get("endMs") != plan["durationMs"]
        or coverage.get("speed") != 1
        or not isinstance(coverage.get("windowsMs"), list)
    ):
        raise ValueError("Не указано полное прослушивание в обычном темпе")
    start, end = -1, 0
    for part in coverage["windowsMs"]:
        if (
            not isinstance(part, list)
            or len(part) != 2
            or any(type(x) is not int for x in part)
            or not 0 <= part[0] <= end < part[1] <= plan["durationMs"]
            or part[0] <= start
            or (end and part[0] == end)
        ):
            raise ValueError("Проверьте пропуски, порядок и перекрытие отрывков")
        start, end = part
    if end != plan["durationMs"]:
        raise ValueError("Не отмечено прослушивание конца главы")
    by_id = {c["id"]: c for c in clips}
    for field in ("issues", "rechecks"):
        items = report.get(field, [] if field == "rechecks" else None)
        if not isinstance(items, list):
            raise ValueError(f"Нужен список {field}")
        for item in items:
            c = by_id.get(item.get("id")) if isinstance(item, dict) else None
            if (
                not c
                or not isinstance(item.get("heard"), str)
                or not item["heard"].strip()
                or (
                    field == "rechecks"
                    and (not isinstance(item.get("status"), str) or not item["status"].strip())
                )
                or type(item.get("startMs")) is not int
                or type(item.get("endMs")) is not int
                or not 0 <= item["startMs"] < item["endMs"] <= plan["durationMs"]
                or item["endMs"] <= c["startMs"]
                or item["startMs"] >= c["endMs"]
            ):
                raise ValueError(f"Проверьте реплику и время в {field}")
    if previous is not None:
        if (
            not isinstance(previous, dict)
            or not previous.get("audioSha256")
            or not isinstance(previous.get("issues"), list)
            or (report.get("previousAudioSha256") != previous["audioSha256"])
        ):
            raise ValueError("Нужна ссылка на предыдущую запись")
        rechecked = {x["id"] for x in report.get("rechecks", [])}
        if any(x["id"] not in rechecked for x in previous["issues"]):
            raise ValueError("Не все прежние замечания проверены повторно")


def main():
    cli = argparse.ArgumentParser(description="Составить маршрут прослушивания или сверить отчёт")
    cli.add_argument("source", type=Path, help="Текст главы с планом и картой времени")
    cli.add_argument("audio", type=Path, help="Собранный MP3")
    cli.add_argument("--report", type=Path)
    cli.add_argument("--previous", type=Path)
    args = cli.parse_args()
    if args.previous and not args.report:
        cli.error("Для сравнения нужен --report")
    try:
        target, clips = plan(args.source, args.audio)
        if not args.report:
            print(json.dumps(target, ensure_ascii=False))
            return
        result = json.loads(args.report.read_bytes())
        prior = json.loads(args.previous.read_bytes()) if args.previous else None
        validate(target, clips, result, prior)
        print(
            f"Отчёт соответствует версии файла. В нём осталось замечаний — {len(result['issues'])}."
        )
    except (ValueError, KeyError, TypeError, OSError, subprocess.CalledProcessError) as error:
        cli.error(str(error))


if __name__ == "__main__":
    main()
