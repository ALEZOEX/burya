"""Extract a listening copy from the very same ZIP that goes to the Android reader."""

import argparse
import json
import shutil
import subprocess
import tempfile
from pathlib import Path
from zipfile import ZIP_STORED, BadZipFile, ZipFile

from book import MAX_CHAPTERS, MIB, digest_for, duration_ms


def asset(archive, name, limit):
    files = [entry for entry in archive.infolist() if entry.filename == name]
    if len(files) != 1 or files[0].compress_type != ZIP_STORED or not 0 < files[0].file_size <= limit:
        raise ValueError(f"Проверьте {name} в архиве книги")
    return files[0]


def chapter_wav(archive, number, wav):
    data = json.loads(archive.read(asset(archive, "book.json", 512 * 1024)))
    chapters = data.get("chapters") if isinstance(data, dict) else None
    if (
        not isinstance(chapters, list)
        or data.get("format") != "burya-1"
        or not 1 <= number <= len(chapters) <= MAX_CHAPTERS
    ):
        raise ValueError("Проверьте формат книги и номер главы")
    chapter = chapters[number - 1]
    if not isinstance(chapter, dict) or chapter.get("number") != number:
        raise ValueError("Нарушена нумерация глав")
    title = chapter.get("title")
    if not isinstance(title, str) or not 1 <= len(title.strip()) <= 200:
        raise ValueError("Нужно название главы")
    if not chapter.get("durationMs"):
        raise ValueError(f"В главе {number} нет аудио")
    entry = asset(archive, f"{number:03}.wav", 512 * MIB)
    with archive.open(entry) as src, wav.open("xb") as dest:
        shutil.copyfileobj(src, dest)
    if (
        wav.stat().st_size != chapter.get("audioBytes")
        or digest_for(wav) != chapter.get("audioSha256")
        or duration_ms(wav) != chapter["durationMs"]
    ):
        raise ValueError("Аудио не соответствует оглавлению")
    return title


def export_mp3(book, number, output, *, album=None, author=None):
    if output.suffix.lower() != ".mp3" or output.is_symlink() or output.resolve() == book.resolve():
        raise ValueError("Укажите отдельный файл .mp3")
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output.parent.resolve()) as work:
        wav, mp3 = Path(work) / "source.wav", Path(work) / "track.mp3"
        with ZipFile(book) as archive:
            title = chapter_wav(archive, number, wav)
        tags = {
            "title": f"Глава {number}. {title}",
            "track": str(number),
            "artist": author,
            "album": album,
            "genre": "Audiobook",
        }
        # At 48 kHz the encoder records the delay and padding for gapless playback.
        args = [
            "ffmpeg",
            "-nostdin",
            "-v",
            "error",
            "-xerror",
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
            "128k",
            "-compression_level",
            "0",
            "-ac",
            "1",
            "-ar",
            "48000",
            "-id3v2_version",
            "3",
        ]
        for key, value in tags.items():
            if value:
                args.extend(("-metadata", f"{key}={value}"))
        subprocess.run([*args, str(mp3)], check=True)
        mp3.replace(output)


if __name__ == "__main__":
    cli = argparse.ArgumentParser(description="Сохранить главу из ZIP «Бури» отдельным MP3")
    cli.add_argument("book", type=Path, help="Готовый ZIP для приложения")
    cli.add_argument("number", type=int, help="Номер главы, начиная с 1")
    cli.add_argument("output", type=Path, help="Куда записать MP3")
    cli.add_argument("--album", help="Название книги")
    cli.add_argument("--author", help="Автор книги")
    args = cli.parse_args()
    try:
        export_mp3(args.book, args.number, args.output, album=args.album, author=args.author)
    except (BadZipFile, OSError, ValueError, subprocess.CalledProcessError) as error:
        cli.error(str(error))
    print(args.output)
