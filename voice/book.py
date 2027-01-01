"""Prepare the two offline chapters consumed by the Android prototype."""

import argparse
import hashlib
import json
import shutil
import tempfile
import wave
from pathlib import Path

from render import RATE, ROOT, SPEAKERS, render

DEFAULT_TITLES = ["Путь «Солнца»", "Мечты и реальность"]


def verify_destination(source: Path, dest: Path):
    if dest.is_symlink() or source.resolve() == dest.resolve():
        raise ValueError("Выберите отдельный каталог для файлов APK")
    if not dest.exists() or (dest.is_dir() and not any(dest.iterdir())):
        return
    expected = {"book.json", "001.wav", "002.wav", "001.txt", "002.txt"}
    if not dest.is_dir() or any(
        f.name not in expected or f.is_symlink() or not f.is_file() for f in dest.iterdir()
    ):
        raise ValueError(f"В {dest} есть посторонние файлы")
    index = dest / "book.json"
    if not index.is_file() or json.loads(index.read_text()).get("format") != "burya-1":
        raise ValueError(f"В {dest} уже есть файлы. Выберите другой каталог.")


def read_config(source: Path):
    meta = source / "book.json"
    config = json.loads(meta.read_text(encoding="utf-8-sig")) if meta.exists() else {}
    if not isinstance(config, dict) or "chapters" in config:
        raise ValueError("Нужен исходный каталог книги, а не подготовленные файлы APK")
    titles = config.get("titles", DEFAULT_TITLES)
    if (
        not isinstance(titles, list)
        or len(titles) != 2
        or not all(isinstance(title, str) and title.strip() for title in titles)
    ):
        raise ValueError("В book.json ожидаются два заголовка")
    for key in ("edition", "description", "voice"):
        if key in config and (not isinstance(config[key], str) or not config[key].strip()):
            raise ValueError(f"В поле {key} ожидается непустая строка")
    sources = config.get("sources", [])
    if not isinstance(sources, list) or not all(isinstance(url, str) for url in sources):
        raise ValueError("В поле sources ожидается список ссылок")
    return config


def key_for(path: Path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()[:16]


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
    verify_destination(source, dest)
    config = read_config(source)
    if not silent <= {1, 2} or speaker not in SPEAKERS:
        raise ValueError("Проверьте номера глав и голос")
    dest.parent.mkdir(exist_ok=True, parents=True)
    # Validate both chapters in staging before touching the current book.
    with tempfile.TemporaryDirectory(dir=dest.parent) as tmp:
        work = Path(tmp)
        model = None
        chapters = []
        voices = []
        for n, title in enumerate(config.get("titles", DEFAULT_TITLES), 1):
            original = source / f"{n:03}.txt"
            body = original.read_text(encoding="utf-8-sig").strip()
            if not body:
                raise ValueError(f"Пустой текст в {original}")
            text_path = work / original.name
            text_path.write_text(body + "\n", encoding="utf-8")
            audio = work / f"{n:03}.wav"
            ms = 0
            key = ""
            if n not in silent:
                existing = source / audio.name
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
                key = key_for(audio)
            chapters.append(
                {
                    "number": n,
                    "title": title,
                    "durationMs": ms,
                    "audioKey": key,
                    "textKey": key_for(text_path),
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
        (work / "book.json").write_text(
            json.dumps(index, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
        )
        dest.mkdir(exist_ok=True)
        for asset in work.iterdir():
            if asset.suffix != ".json":
                asset.replace(dest / asset.name)
        for n in silent:
            (dest / f"{n:03}.wav").unlink(missing_ok=True)
        (work / "book.json").replace(dest / "book.json")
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
    parser = argparse.ArgumentParser(description="Подготовить две главы для «Бури»")
    inputs = parser.add_mutually_exclusive_group(required=True)
    inputs.add_argument("source", type=Path, nargs="?", help="Каталог с 001.txt и 002.txt")
    inputs.add_argument("--demo", action="store_true", help="Две пробные сцены из samples")
    parser.add_argument("--dest", type=Path)
    parser.add_argument("--speaker", default="aidar", choices=SPEAKERS)
    parser.add_argument("--no-audio", type=int, action="append", choices=[1, 2], default=[])
    args = parser.parse_args()
    if args.demo:
        compile_demo(args.dest or ROOT / "local/demo", args.speaker, set(args.no_audio))
    else:
        compile_book(args.source, args.dest or ROOT / "local/book", args.speaker, set(args.no_audio))
