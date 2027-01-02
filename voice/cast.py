"""Resolve only the speakers used in a chapter. Never export the private cast list."""

import hashlib
import json
import re
from pathlib import Path

from direction import words

NARRATOR_ID = "narrator"
SPEAKER = re.compile(r"[a-zA-Z0-9_-]{1,64}")
LETTERS = [
    "эй",
    "би",
    "си",
    "ди",
    "и",
    "эф",
    "джи",
    "эйч",
    "ай",
    "джей",
    "кей",
    "эл",
    "эм",
    "эн",
    "оу",
    "пи",
    "кью",
    "ар",
    "эс",
    "ти",
    "ю",
    "ви",
    "дабл-ю",
    "экс",
    "уай",
    "зед",
]


def digest(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f, "sha256").hexdigest()


def script(source):
    body = source.read_text(encoding="utf-8-sig")
    intro = source.with_suffix(".intro.txt")
    if not intro.exists():
        return body
    heading = intro.read_text(encoding="utf-8-sig").strip()
    if not heading or not body.strip():
        raise ValueError("Нужны непустые вступление и текст главы")
    return f"{heading}\n\n{body}"


def cast_for(source, speakers):
    """The same character can have different delivery, but never an accidental fallback voice."""
    roster = source.with_name("cast.json")
    if not roster.exists():
        if speakers - {NARRATOR_ID}:
            raise ValueError("В cast.json не назначены голоса для диалога")
        return {}
    data = json.loads(roster.read_text(encoding="utf-8-sig"))
    if not isinstance(data, dict):
        raise ValueError("Ожидался словарь голосов в cast.json")
    refs = {}
    root = source.resolve().parent
    for name in sorted(speakers):
        item = data.get(name)
        if not isinstance(item, dict) or not isinstance(item.get("reference"), str):
            raise ValueError(f"В cast.json отсутствует голос {name}")
        rel = Path(item["reference"])
        path = (root / rel).resolve()
        if rel.is_absolute() or not path.is_relative_to(root) or path.suffix.lower() != ".wav":
            raise ValueError(f"Для {name} укажите локальный WAV в каталоге книги")
        if not path.is_file() or digest(path) != item.get("sha256"):
            raise ValueError(f"Нет проверенного образца голоса {name}")
        refs[name] = (path, item["sha256"])
    return refs


def inputs(source, speakers):
    intro = source.with_suffix(".intro.txt")
    refs = cast_for(source, speakers)
    return {
        "introSha256": digest(intro) if intro.exists() else None,
        "voices": {key: value[1] for key, value in refs.items()},
    }


def check_inputs(source, info):
    """Allow other roles to be added later without invalidating a finished chapter."""
    if not isinstance(info, dict):
        return False
    clips = info.get("clips", [])
    if not isinstance(clips, list) or any(not isinstance(c, dict) for c in clips):
        return False
    if not clips and (source.with_name("cast.json").exists() or info.get("voices")):
        return False
    names = [clip.get("speaker", NARRATOR_ID) for clip in clips]
    if any(not isinstance(name, str) or not SPEAKER.fullmatch(name) for name in names):
        return False
    speakers = set(names)
    expected = inputs(source, speakers)
    return (
        info.get("introSha256") == expected["introSha256"]
        and info.get("voices", {}) == expected["voices"]
    )


def spell(text, abbreviations):
    """Only spell out explicitly selected Latin initialisms, never ordinary words."""
    if not isinstance(abbreviations, list) or any(
        not isinstance(a, str) or not re.fullmatch("[A-Z]{2,10}", a) for a in abbreviations
    ):
        raise ValueError("Для spell нужны сокращения из 2–10 заглавных латинских букв")
    for code in abbreviations:
        spoken = "-".join(LETTERS[ord(c) - ord("A")] for c in code)
        text, n = re.subn(rf"(?<!\w){code}(?!\w)", spoken, text)
        if n == 0:
            raise ValueError(f"Сокращение {code} отсутствует во фразе")
    return text


def pronunciations(text, lexicon):
    """Match longest phrases, preserve case elsewhere and allow only pronunciation hints."""
    if not isinstance(lexicon, dict):
        raise ValueError("Нужен словарь произношения")
    if not lexicon:
        return text
    for k, v in lexicon.items():
        if (
            not isinstance(k, str)
            or not isinstance(v, str)
            or not re.fullmatch(r"[А-Яа-яЁё]+(?:[ -][А-Яа-яЁё]+)*", k)
            or re.search(r"(?<![аеиоуыэюяАЕИОУЫЭЮЯ])\u0301", v)
            or words(k) != words(v)
            or v.casefold().replace("ё", "е").replace("\u0301", "") != k.casefold().replace("ё", "е")
        ):
            raise ValueError(f"Недопустимая подсказка произношения для {k}")
    choices = "|".join(re.escape(k) for k in sorted(lexicon, key=len, reverse=True))
    lookup = {k.casefold(): v for k, v in lexicon.items()}
    if len(lookup) != len(lexicon):
        raise ValueError("В словаре есть разные записи для одного слова")

    def hint(match):
        replacement = lookup[match[0].casefold()]
        if match[0][0].isupper():
            return replacement[0].upper() + replacement[1:]
        return replacement

    return re.sub(
        rf"(?<!\w)(?:{choices})(?!\w)",
        hint,
        text,
        flags=re.I,
    )
