"""Build the Android chapter catalogue and local assets from a private source folder."""

import argparse
import hashlib
import json
import shutil
import tempfile
import wave
from pathlib import Path
from zipfile import ZIP_STORED, ZipFile

import cast
from render import RATE, ROOT, SPEAKERS, render

DEFAULT_TITLES = ["Путь «Солнца»", "Мечты и реальность"]
MAX_CHAPTERS = 999
MIB = 1024 * 1024


def verify_destination(source: Path, dest: Path):
    if dest.is_symlink() or source.resolve() == dest.resolve():
        raise ValueError("Выберите отдельный каталог для файлов APK")
    if not dest.exists() or (dest.is_dir() and not any(dest.iterdir())):
        return
    index = dest / "book.json"
    if not index.is_file() or index.is_symlink():
        raise ValueError(f"В {dest} уже есть файлы. Выберите другой каталог.")
    previous = json.loads(index.read_text())
    if not isinstance(previous, dict) or previous.get("format") != "burya-1":
        raise ValueError(f"В {dest} нет подготовленной книги")
    chapters = previous.get("chapters", [])
    if not isinstance(chapters, list) or not 1 <= len(chapters) <= MAX_CHAPTERS:
        raise ValueError("Не удалось проверить старое оглавление")
    expected = {"book.json"}
    for n, chapter in enumerate(chapters, 1):
        expected.add(f"{n:03}.txt")
        if chapter.get("durationMs", 0) > 0:
            expected.add(f"{n:03}.wav")
    if any(f.name not in expected or f.is_symlink() or not f.is_file() for f in dest.iterdir()):
        raise ValueError(f"В {dest} есть посторонние файлы")
    return expected


def read_config(source: Path):
    meta = source / "book.json"
    config = json.loads(meta.read_text(encoding="utf-8-sig")) if meta.exists() else {}
    if not isinstance(config, dict) or "chapters" in config:
        raise ValueError("Нужен исходный каталог книги, а не подготовленные файлы APK")
    titles = config.get("titles", DEFAULT_TITLES)
    if (
        not isinstance(titles, list)
        or not 1 <= len(titles) <= MAX_CHAPTERS
        or not all(isinstance(title, str) and 1 <= len(title.strip()) <= 200 for title in titles)
    ):
        raise ValueError(f"В book.json нужен список из 1–{MAX_CHAPTERS} заголовков")
    for key in ("edition", "description", "voice"):
        if key in config and (not isinstance(config[key], str) or not config[key].strip()):
            raise ValueError(f"В поле {key} ожидается непустая строка")
    sources = config.get("sources", [])
    if not isinstance(sources, list) or not all(isinstance(url, str) for url in sources):
        raise ValueError("В поле sources ожидается список ссылок")
    return config


def digest_for(path: Path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def check_vox(source: Path, audio: Path):
    """Never silently export a different voice or an older edit of a directed chapter."""
    plan = source.with_suffix(".vox.json")
    if not plan.exists():
        return
    timeline = source.with_suffix(".timeline.json")
    message = f"Соберите актуальную озвучку через voice/vox.py для {source.name}"
    if not timeline.is_file() or not audio.is_file():
        raise ValueError(message)
    info = json.loads(timeline.read_bytes())
    expected = {"sourceSha256": source, "planSha256": plan, "wavSha256": audio}
    if not isinstance(info, dict) or any(info.get(k) != digest_for(v) for k, v in expected.items()):
        raise ValueError(message)
    if not cast.check_inputs(source, info):
        raise ValueError(message)


def package_book(folder: Path, output: Path):
    """Export only the files named by the catalogue. Never zip the whole working directory."""
    if (
        output.suffix.lower() != ".zip"
        or output.is_symlink()
        or folder.resolve() in output.resolve().parents
    ):
        raise ValueError("Для книги нужен отдельный файл .zip вне каталога глав")
    index = folder / "book.json"
    if index.is_symlink() or index.stat().st_size > 512 * 1024:
        raise ValueError("Некорректный файл book.json")
    data = index.read_bytes()
    meta = json.loads(data)
    chapters = meta.get("chapters", [])
    if meta.get("format") != "burya-1" or not 1 <= len(chapters) <= MAX_CHAPTERS:
        raise ValueError("Сначала подготовьте каталог глав")
    output.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=output.parent) as work:
        tmp = Path(work) / "export.zip"
        with ZipFile(tmp, "w", compression=ZIP_STORED) as archive:
            archive.writestr("book.json", data)
            for n, chapter in enumerate(chapters, 1):
                if chapter.get("number") != n:
                    raise ValueError("Нарушена нумерация глав")
                for field, ext in (("text", "txt"), ("audio", "wav")):
                    if field == "audio" and chapter["durationMs"] == 0:
                        continue
                    path = folder / f"{n:03}.{ext}"
                    if path.is_symlink() or path.stat().st_size != chapter[field + "Bytes"]:
                        raise ValueError(f"Проверьте файл {path.name}")
                    digest = hashlib.sha256()
                    with path.open("rb") as source, archive.open(path.name, "w") as asset:
                        while chunk := source.read(1024 * 1024):
                            digest.update(chunk)
                            asset.write(chunk)
                    if digest.hexdigest() != chapter[field + "Sha256"]:
                        raise ValueError(f"После сборки изменился {path.name}")
        tmp.replace(output)
    print(output, "—", output.stat().st_size, "байт")


def duration_ms(path: Path):
    try:
        with wave.open(str(path), "rb") as wav:
            if wav.getparams()[:3] != (1, 2, RATE) or wav.getnframes() < RATE // 1000:
                raise ValueError(f"{path.name} должен быть непустым WAV 24 кГц, PCM 16 бит, моно")
            wav.setpos(wav.getnframes() - 1)
            if len(wav.readframes(1)) != 2:
                raise ValueError(f"Недописанный WAV {path.name}")
            return round(wav.getnframes() * 1000 / RATE)
    except (wave.Error, EOFError) as error:
        raise ValueError(f"Повреждён WAV {path.name}") from error


def compile_book(source: Path, dest: Path, speaker: str, silent: set[int]):
    old_files = verify_destination(source, dest) or set()
    config = read_config(source)
    titles = config.get("titles", DEFAULT_TITLES)
    if not silent <= set(range(1, len(titles) + 1)) or speaker not in SPEAKERS:
        raise ValueError("Проверьте номера глав и голос")
    dest.parent.mkdir(exist_ok=True, parents=True)
    # Validate both chapters in staging before touching the current book.
    with tempfile.TemporaryDirectory(dir=dest.parent) as tmp:
        work = Path(tmp)
        model = None
        chapters = []
        voices = []
        for n, title in enumerate(titles, 1):
            original = source / f"{n:03}.txt"
            if original.stat().st_size > 4 * MIB:
                raise ValueError(f"Текст {original.name} больше 4 МиБ")
            body = original.read_text(encoding="utf-8-sig").strip()
            if not body:
                raise ValueError(f"Пустой текст в {original}")
            text_path = work / original.name
            text_path.write_text(body + "\n", encoding="utf-8")
            if text_path.stat().st_size > 4 * MIB:
                raise ValueError(f"Текст {original.name} больше 4 МиБ")
            text_hash = digest_for(text_path)
            audio = work / f"{n:03}.wav"
            ms = 0
            audio_hash = ""
            if n not in silent:
                existing = source / audio.name
                check_vox(original, existing)
                if existing.is_file():
                    shutil.copyfile(existing, audio)
                    voices.append("Локальная запись")
                else:
                    script = original.with_suffix(".json")
                    model = render(
                        text_path, audio, speaker, script if script.is_file() else None, model=model
                    )
                    voices.append("Silero · " + speaker.capitalize())
                ms = duration_ms(audio)
                if audio.stat().st_size > 512 * MIB:
                    raise ValueError(f"Запись {audio.name} больше 512 МиБ")
                audio_hash = digest_for(audio)
            chapters.append(
                {
                    "number": n,
                    "title": title,
                    "durationMs": ms,
                    "audioKey": audio_hash[:16],
                    "textKey": text_hash[:16],
                    "audioBytes": audio.stat().st_size if audio_hash else 0,
                    "textBytes": text_path.stat().st_size,
                    "audioSha256": audio_hash,
                    "textSha256": text_hash,
                }
            )
        voice = config.get("voice", " / ".join(dict.fromkeys(voices))) if voices else "Только текст"
        index = {
            "format": "burya-1",
            "edition": config.get("edition", "Личная копия"),
            "description": config.get("description", "Локальное издание"),
            "voice": voice,
            "sources": config.get("sources", []),
            "chapters": chapters,
        }
        catalog = json.dumps(index, ensure_ascii=False, separators=(",", ":")) + "\n"
        if len(catalog.encode("utf-8")) > 512 * 1024:
            raise ValueError("Оглавление больше 512 КиБ")
        (work / "book.json").write_text(catalog, encoding="utf-8")
        dest.mkdir(exist_ok=True)
        obsolete = old_files - {f.name for f in work.iterdir()}
        for asset in work.iterdir():
            if asset.suffix != ".json":
                asset.replace(dest / asset.name)
        (work / "book.json").replace(dest / "book.json")
        for name in obsolete:
            (dest / name).unlink(missing_ok=True)
    print(dest, "—", index["edition"])


def compile_demo(dest: Path, speaker: str, silent: set[int]):
    """Build the reader with original test scenes, even in a fresh clone without a book."""
    with tempfile.TemporaryDirectory() as tmp:
        source = Path(tmp)
        samples = ROOT / "samples"
        for name, text, script in (
            ("001", "voice", "aidar-diction"),
            ("002", "battle", "battle-aidar-rise"),
        ):
            shutil.copyfile(samples / f"{text}.txt", source / f"{name}.txt")
            shutil.copyfile(samples / f"{script}.json", source / f"{name}.json")
        config = {
            "edition": "Проба голоса",
            "description": "Две авторские тестовые сцены для проверки дикции и интонации. Это не главы романа.",
            "titles": ["Стук в ангаре", "На краю обрыва"],
        }
        (source / "book.json").write_text(json.dumps(config), encoding="utf-8")
        compile_book(source, dest, speaker, silent)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Подготовить главы для «Бури»")
    inputs = parser.add_mutually_exclusive_group(required=True)
    inputs.add_argument("source", type=Path, nargs="?", help="Каталог с book.json, 001.txt и т. д.")
    inputs.add_argument("--demo", action="store_true", help="Две пробные сцены из samples")
    parser.add_argument("--dest", type=Path)
    parser.add_argument("--zip", type=Path, help="Один файл с главами для импорта на телефоне")
    parser.add_argument("--speaker", default="aidar", choices=SPEAKERS)
    parser.add_argument("--no-audio", type=int, action="append", default=[], metavar="N")
    args = parser.parse_args()
    dest = args.dest or ROOT / ("local/demo" if args.demo else "local/book")
    if args.demo:
        compile_demo(dest, args.speaker, set(args.no_audio))
    else:
        compile_book(args.source, dest, args.speaker, set(args.no_audio))
    if args.zip:
        package_book(dest, args.zip)
