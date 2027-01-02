"""Build a streamable directory or one MP3 from a verified local PCM edition."""

import argparse
import json
import shutil
import subprocess
import tempfile
from pathlib import Path

from book import MAX_CHAPTERS, MIB, book_labels, digest_for, duration_ms

INDEX_LIMIT = 512 * 1024
BITRATES = (64, 128)


def catalogue(folder: Path) -> dict:
    path = folder / "book.json"
    if path.is_symlink() or not path.is_file() or not 0 < path.stat().st_size <= INDEX_LIMIT:
        raise ValueError("Нужна папка готовой книги с book.json")
    data = json.loads(path.read_bytes())
    if not isinstance(data, dict) or data.get("format") != "burya-1":
        raise ValueError("Сначала подготовьте книгу через book.py")
    chapters = data.get("chapters")
    if not isinstance(chapters, list) or not 1 <= len(chapters) <= MAX_CHAPTERS:
        raise ValueError("Некорректное число глав")
    for n, chapter in enumerate(chapters, 1):
        if (
            not isinstance(chapter, dict)
            or type(chapter.get("number")) is not int
            or chapter["number"] != n
        ):
            raise ValueError("Нарушена нумерация глав")
        title = chapter.get("title")
        ms = chapter.get("durationMs")
        if not isinstance(title, str) or not 1 <= len(title.strip()) <= 200:
            raise ValueError(f"Укажите название главы {n}")
        if type(ms) is not int or ms < 0:
            raise ValueError(f"Проверьте длительность главы {n}")
    return data


def verified(folder: Path, chapter: dict, *, audio: bool) -> Path:
    field, ext, limit = ("audio", "wav", 512 * MIB) if audio else ("text", "txt", 4 * MIB)
    path = folder / f"{chapter['number']:03}.{ext}"
    if (
        path.is_symlink()
        or not path.is_file()
        or not 0 < path.stat().st_size <= limit
        or type(chapter.get(field + "Bytes")) is not int
        or path.stat().st_size != chapter[field + "Bytes"]
        or digest_for(path) != chapter.get(field + "Sha256")
        or chapter.get(field + "Key") != chapter[field + "Sha256"][:16]
        or (audio and duration_ms(path) != chapter["durationMs"])
    ):
        raise ValueError(f"{path.name} не соответствует оглавлению")
    return path


def encode(wav, output, chapter, album, author, bitrate):
    if bitrate not in BITRATES:
        raise ValueError("Допустимы 64 или 128 кбит/с")
    tags = {
        "title": f"Глава {chapter['number']}. {chapter['title']}",
        "track": str(chapter["number"]),
        "artist": author,
        "album": album,
        "genre": "Audiobook",
    }
    # MPEG-1 Layer III has 24 ms frames at 48 kHz. Preserve encoder delay/padding
    # in the Info frame, including for the smaller, constant-bitrate phone copy.
    args = [
        "ffmpeg",
        "-nostdin",
        "-v",
        "error",
        "-xerror",
        "-n",
        "-f",
        "wav",
        "-i",
        str(wav),
        "-map",
        "0:a:0",
        "-map_metadata",
        "-1",
        "-codec:a",
        "libmp3lame",
        "-b:a",
        f"{bitrate}k",
        "-compression_level",
        "0",
        "-ac",
        "1",
        "-ar",
        "48000",
        "-id3v2_version",
        "3",
        "-write_xing",
        "1",
    ]
    for key, value in tags.items():
        if value:
            args.extend(("-metadata", f"{key}={value}"))
    subprocess.run([*args, str(output)], check=True)
    if digest_for(wav) != chapter["audioSha256"]:
        raise ValueError(f"Во время кодирования изменился {wav.name}")
    if not output.is_file() or not 0 < output.stat().st_size <= 512 * MIB:
        raise ValueError(f"Проверьте результат кодирования {output.name}")


def export_mp3(book, number, output, *, album=None, author=None, bitrate=64):
    if output.suffix.lower() != ".mp3" or output.is_symlink():
        raise ValueError("Укажите отдельный файл .mp3")
    data = catalogue(book)
    chapters = data["chapters"]
    if type(number) is not int or not 1 <= number <= len(chapters):
        raise ValueError("Проверьте номер главы")
    chapter = chapters[number - 1]
    if not chapter["durationMs"]:
        raise ValueError(f"В главе {number} нет аудио")
    wav = verified(book, chapter, audio=True)
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output.parent) as work:
        tmp = Path(work) / "track.mp3"
        encode(wav, tmp, chapter, album or data.get("title"), author or data.get("author"), bitrate)
        tmp.replace(output)


def check_destination(folder, dest):
    src, out = folder.resolve(), dest.resolve()
    if dest.is_symlink() or src == out or src in out.parents or out in src.parents:
        raise ValueError("Выберите отдельную папку для сетевого каталога")
    if not dest.exists() or (dest.is_dir() and not any(dest.iterdir())):
        return
    previous = catalogue(dest)
    expected = {}
    for row in previous["chapters"]:
        expected[f"{row['number']:03}.txt"] = row.get("textSha256")
        if row["durationMs"]:
            if row.get("audioFormat") != "mp3":
                raise ValueError("В этой папке лежит другая книга")
            expected[f"{row['number']:03}.mp3"] = row.get("audioSha256")
    for file in dest.iterdir():
        if file.name == "book.json":
            continue
        if file.name not in expected or file.is_symlink() or not file.is_file():
            raise ValueError(f"В {dest} есть посторонние файлы")
        if digest_for(file) != expected[file.name]:
            raise ValueError(f"Сохраните изменённый файл {file} перед заменой каталога")


def export_catalogue(folder, dest, *, album=None, author=None, bitrate=64):
    """Stage only the named assets. Never publish notes, WAVs or casting metadata."""
    data = catalogue(folder)
    check_destination(folder, dest)
    result = {"format": "burya-1", **book_labels(data), "chapters": []}
    album = album or result.get("title")
    author = author or result.get("author")
    for key in ("edition", "description", "voice"):
        value = data.get(key)
        if not isinstance(value, str) or not value.strip():
            raise ValueError(f"Проверьте поле {key} в book.json")
        result[key] = value
    dest.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=dest.parent) as temp:
        work = Path(temp) / "catalogue"
        work.mkdir()
        for row in data["chapters"]:
            text = verified(folder, row, audio=False)
            copy = work / text.name
            shutil.copyfile(text, copy)
            if digest_for(copy) != row["textSha256"]:
                raise ValueError(f"При копировании изменился {text.name}")
            item = {
                key: row[key]
                for key in (
                    "number",
                    "title",
                    "durationMs",
                    "textKey",
                    "textBytes",
                    "textSha256",
                )
            }
            item.update(audioKey="", audioBytes=0, audioSha256="")
            if row["durationMs"]:
                wav = verified(folder, row, audio=True)
                mp3 = copy.with_suffix(".mp3")
                encode(wav, mp3, row, album, author, bitrate)
                digest = digest_for(mp3)
                item.update(
                    audioFormat="mp3",
                    audioKey=digest[:16],
                    audioSha256=digest,
                    audioBytes=mp3.stat().st_size,
                )
            result["chapters"].append(item)
        index = json.dumps(result, ensure_ascii=False, separators=(",", ":")) + "\n"
        if len(index.encode()) > INDEX_LIMIT:
            raise ValueError("Оглавление больше 512 КиБ")
        (work / "book.json").write_text(index, encoding="utf-8")
        check_destination(folder, dest)
        backup = Path(temp) / "previous"
        if dest.exists():
            dest.rename(backup)
        try:
            work.rename(dest)
        except OSError:
            if backup.exists():
                backup.rename(dest)
            raise
    return result


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description="Подготовить каталог для телефона или отдельный MP3")
    cli.add_argument("book", type=Path, help="Папка с готовой книгой в формате book.py")
    cli.add_argument("output", type=Path, help="Папка каталога или файл MP3 с --chapter")
    cli.add_argument("--chapter", type=int, help="Сохранить только указанную главу, начиная с 1")
    cli.add_argument("--album", help="Название книги")
    cli.add_argument("--author", help="Автор книги")
    cli.add_argument("--bitrate", type=int, choices=BITRATES, default=64, help="кбит/с")
    args = cli.parse_args()
    options = {"album": args.album, "author": args.author, "bitrate": args.bitrate}
    try:
        if args.chapter is None:
            export_catalogue(args.book, args.output, **options)
        else:
            export_mp3(args.book, args.chapter, args.output, **options)
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        cli.error(str(error))
    print(args.output)
