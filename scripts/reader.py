"""Build and validate a text-only edition for the reader, without media dependencies."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import sys
import zipfile


def require(condition, message):
    if not condition:
        raise ValueError(message)


def verify(directory: Path):
    index = directory / "reader.json"
    require(0 < index.stat().st_size <= 512 * 1024, "Некорректный размер оглавления")
    book = json.loads(index.read_text("utf-8"))
    require(set(book) == {"format", "revision", "title", "author", "chapters"}
            and book["format"] == "burya-reader-1", "Неизвестный формат")
    revision = book["revision"]
    require(type(revision) is int and 1 <= revision <= 2_147_483_647, "Некорректный номер редакции")

    def label(value):
        return isinstance(value, str) and 1 <= len(value.strip()) <= 200 and value.isprintable()

    require(label(book["author"]) and label(book["title"]), "Проверьте автора и название")
    chapters = book["chapters"]
    require(isinstance(chapters, list) and 1 <= len(chapters) <= 999, "Проверьте число глав")
    names = {index.name}
    total = 0
    for number, item in enumerate(chapters, 1):
        message = f"Проверьте главу {number}"
        require(set(item) == {"number", "title", "file", "textBytes", "textSha256"}
                and type(item["number"]) is int and item["number"] == number
                and label(item["title"]), message)
        name = item["file"]
        match = re.fullmatch(rf"{number:03d}(?:-r([1-9][0-9]{{0,9}}))?\.txt", name)
        require(match and int(match[1] or 1) <= revision, message)
        names.add(name)
        path = directory / name
        size = path.stat().st_size
        require(type(item["textBytes"]) is int and 0 < size == item["textBytes"] <= 4 * 1024**2,
                message)
        total += size
        require(total <= 24 * 1024**2, "Превышен размер книги")
        data = path.read_bytes()
        require(hashlib.sha256(data).hexdigest() == item["textSha256"], message)
        require(data.decode("utf-8").strip() and b"\x00" not in data, message)
    entries = list(directory.iterdir())
    require(not directory.is_symlink() and all(p.is_file() and not p.is_symlink() for p in entries)
            and {p.name for p in entries} == names, "В папке есть посторонние файлы или ссылки")
    return book


def build(source: Path, destination: Path, revision: int, previous: Path | None):
    """Reuse exact names of published chapters. A changed text gets a new immutable filename."""
    metadata = json.loads((source / "book.json").read_text("utf-8"))
    titles = metadata["titles"]
    require(isinstance(titles, list) and 1 <= len(titles) <= 999, "Проверьте список заголовков")
    earlier = {}
    if previous:
        old = json.loads(previous.read_text("utf-8"))
        require(old["format"] in ("burya-1", "burya-reader-1"), "Неизвестное оглавление")
        require(revision > old.get("revision", 0), "Увеличьте номер редакции")
        if old["format"] == "burya-reader-1":
            require(len(titles) >= len(old["chapters"]), "В выпуске пропали главы")
        earlier = {c["number"]: c for c in old["chapters"]}
    chapters = []
    book = dict(format="burya-reader-1", revision=revision, title=metadata["title"],
                author=metadata["author"], chapters=chapters)
    destination.mkdir(parents=True, exist_ok=True)
    require(not destination.is_symlink() and not any(destination.iterdir()),
            "Для выпуска нужна новая или пустая папка")
    for number, title in enumerate(titles, 1):
        name = f"{number:03d}.txt"
        data = (source / name).read_bytes()
        digest = hashlib.sha256(data).hexdigest()
        old = earlier.get(number)
        if old:
            if old["textSha256"] == digest:
                name = old.get("file", name)
            else:
                name = f"{number:03d}-r{revision}.txt"
        require(re.fullmatch(rf"{number:03d}(-r[1-9][0-9]{{0,9}})?\.txt", name), "Неверное имя")
        chapters.append(dict(number=number, title=title, file=name,
                             textBytes=len(data), textSha256=digest))
        (destination / name).write_bytes(data)
    (destination / "reader.json").write_text(json.dumps(book, ensure_ascii=False,
                                                      separators=(",", ":")) + "\n", "utf-8")
    return verify(destination)


def check_apk(apk: Path, directory: Path | None):
    """No unreviewed content or extra assets may be signed."""
    expected = {}
    if directory is not None:
        verify(directory)
        expected = {"assets/" + p.name: p for p in directory.iterdir()}
    with zipfile.ZipFile(apk) as archive:
        files = archive.namelist()
        require(len(files) == len(set(files)), "Повтор имён в APK")
        for name in files:
            require(not re.search(r"(^|/)book\.json$|\.(wav|ogg|mp3|m4a|flac|pem|jks|p12|key|gguf)$",
                                  name, re.I), "В APK обнаружены лишние материалы")
            if name in expected:
                require(archive.read(name) == expected.pop(name).read_bytes(), f"Не совпадает {name}")
            elif name.startswith("assets/"):
                require(re.fullmatch(r"assets/dexopt/baseline\.profm?", name), f"Лишний файл {name}")
            else:
                require(not re.search(r"(^|/)(reader\.json|[0-9]{3}(-r[0-9]+)?\.txt)$", name),
                        "Файл книги вне assets")
    require(not expected, "В APK не хватает файлов книги")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="action", required=True)
    make = commands.add_parser("build")
    make.add_argument("source", type=Path)
    make.add_argument("directory", type=Path)
    make.add_argument("--revision", type=int, required=True)
    make.add_argument("--previous", type=Path)
    commands.add_parser("verify").add_argument("directory", type=Path)
    apk = commands.add_parser("apk")
    apk.add_argument("apk", type=Path)
    apk.add_argument("directory", type=Path, nargs="?")
    args = parser.parse_args()
    if args.action == "apk":
        check_apk(args.apk, args.directory)
        return
    if args.action == "build":
        book = build(args.source, args.directory, args.revision, args.previous)
    else:
        book = verify(args.directory)
    print(f"Редакция {book['revision']}, проверено глав — {len(book['chapters'])}")


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, TypeError, KeyError, zipfile.BadZipFile) as error:
        sys.exit(f"Проверка книги прервана. {error}")
