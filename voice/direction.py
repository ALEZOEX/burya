"""Convert text and optional narration notes to individual takes, without changing the book."""

import json
import re
from dataclasses import dataclass
from pathlib import Path
from xml.etree import ElementTree as ET
from xml.sax.saxutils import escape

MAX_TEXT = 340
LEXICON = Path(__file__).with_name("pronunciation.json")


@dataclass(frozen=True)
class Take:
    paragraph: int
    part: int
    line: str
    ssml: bool
    intensity: int
    seed: int
    tempo: float
    gain_db: float
    pause_ms: int


def chunks(text: str, limit: int = MAX_TEXT):
    """Prefer complete sentences, otherwise punctuation or a word boundary."""
    text = " ".join(text.split())
    while len(text) > limit:
        part = text[: limit + 1]
        for pattern in (r"(?<=[.!?…])\s", r"(?<=[,:;—])\s", r"\s"):
            cuts = list(re.finditer(pattern, part))
            if cuts:
                break
        if not cuts:
            raise ValueError("Одно слово длиннее лимита модели")
        end = cuts[-1].start()
        yield text[:end]
        text = text[end:].lstrip()
    if text:
        yield text


def words(text):
    clean = text.casefold().replace("ё", "е").replace("+", "").replace("*", "").replace("\u0301", "")
    return re.findall(r"[^\W_]+", clean)


def number(settings, key, default, low, high, integer=False):
    value = settings.get(key, default)
    types = (int,) if integer else (int, float)
    if type(value) not in types or not low <= value <= high:
        raise ValueError(f"{key} должен быть в пределах {low}…{high}")
    return value


def validate_prosody(text: str) -> str:
    """Only inline prosody spans are needed. Reject ignored, invalid or nested tags."""
    if "<!" in text or "<?" in text:
        raise ValueError("Разрешены только теги prosody")
    try:
        root = ET.fromstring(f"<speak>{text}</speak>")
    except ET.ParseError as error:
        raise ValueError("Проверьте разметку интонации") from error
    for span in root:
        if span.tag != "prosody" or len(span) or not span.attrib or not (span.text or "").strip():
            raise ValueError("Допустимы отдельные непустые теги prosody")
        for key, value in span.attrib.items():
            if (
                key == "pitch"
                and re.fullmatch(r"[+-]\d{1,2}%", value)
                and -35 <= int(value[:-1]) <= 60
            ):
                continue
            if key == "rate" and re.fullmatch(r"\d{2,3}%", value) and 65 <= int(value[:-1]) <= 145:
                continue
            raise ValueError(f"Недопустимая настройка prosody {key}={value}")
    return "".join(root.itertext())


def replacement_rule(extra):
    names = json.loads(LEXICON.read_text(encoding="utf-8"))
    if not isinstance(extra, dict) or any(
        not key.strip() or not isinstance(value, str) or not value.strip() or "<" in value
        for key, value in extra.items()
    ):
        raise ValueError("В words нужны пары непустых слов или имён")
    names.update(extra)
    key = "|".join(map(re.escape, sorted(names, key=len, reverse=True)))
    pattern = re.compile(rf"(?<!\w)(?:{key})(?!\w)")
    return lambda text: pattern.sub(lambda match: names[match[0]], text)


def parts_for(paragraph, settings, index, replace):
    if not isinstance(settings, dict):
        raise TypeError("Нужен объект с настройками абзаца")
    if "parts" in settings and settings.keys() != {"parts"}:
        raise ValueError("При разбивке на parts задайте параметры в каждой части")
    parts = settings.get("parts", [settings])
    if not isinstance(parts, list) or not parts:
        raise ValueError("Нужен непустой список частей")
    spoken = []
    result = []
    for spec in parts:
        allowed = {"text", "pitch", "rate", "tempo", "intensity", "gain_db", "pause_ms", "seed"}
        if not isinstance(spec, dict) or spec.keys() - allowed:
            raise ValueError("Неизвестные настройки фразы")
        raw = spec.get("text", paragraph)
        if not isinstance(raw, str) or not raw.strip():
            raise ValueError("Пустой текст для озвучки")
        raw = raw.strip().lstrip("—– ")
        spans = "text" in spec and "<" in raw
        plain = validate_prosody(raw) if spans else raw
        spoken.extend(words(plain))
        pitch = number(spec, "pitch", 0, -35, 60, True)
        rate = number(spec, "rate", 100, 65, 145, True)
        wrap = pitch != 0 or rate != 100
        if spans and wrap:
            raise ValueError("Задайте высоту и темп либо для фразы, либо внутри неё")
        # Silero ignores some pitch settings for multi-sentence focus and **emphasis**.
        if (spans or wrap) and ("**" in plain or ("*" in plain and re.search(r"[.!?…]\s+\S", plain))):
            raise ValueError("Для смены тона разделите фразы и используйте одинарный акцент *слово*")
        # Substitute only spoken text, never XML attributes.
        if spans:
            line = "".join(
                t if t.startswith("<") else replace(t) for t in re.split(r"(<[^>]+>)", raw)
            )
            if len(validate_prosody(line)) > MAX_TEXT:
                raise ValueError("Разделите длинную реплику с разметкой на parts")
            fragments = [line]
        else:
            fragments = chunks(replace(raw))
        for split_index, fragment in enumerate(fragments):
            if wrap:
                fragment = f'<prosody pitch="{pitch:+d}%" rate="{rate}%">{escape(fragment)}</prosody>'
            if spans or wrap:
                fragment = f"<speak>{fragment}</speak>"
            pause = number(spec, "pause_ms", 340, 0, 10000, True)
            if split_index:
                pause = 175
            elif index == 1 and not result:
                pause = spec.get("pause_ms", 100)
            result.append(
                Take(
                    index,
                    len(result) + 1,
                    fragment,
                    spans or wrap,
                    number(spec, "intensity", 3, 1, 3, True),
                    number(spec, "seed", 19, 0, 2**31 - 1, True),
                    number(spec, "tempo", 1, 0.7, 1.5),
                    number(spec, "gain_db", 0, -18, 12),
                    pause,
                )
            )
    if spoken != words(paragraph):
        raise ValueError("Слова в разметке не совпадают с исходником. Проверьте номер абзаца и текст")
    return result


def plan_for(source: Path, script: Path | None = None) -> list[Take]:
    paragraphs = [s.strip() for s in source.read_text(encoding="utf-8-sig").splitlines() if s.strip()]
    if not paragraphs:
        raise ValueError("Пустой текст")
    plan = json.loads(script.read_text(encoding="utf-8-sig")) if script else {}
    if not isinstance(plan, dict) or plan.keys() - {
        "words",
        *map(str, range(1, len(paragraphs) + 1)),
    }:
        raise ValueError("Проверьте номера непустых строк в разметке")
    replace = replacement_rule(plan.get("words", {}))
    takes = []
    for index, paragraph in enumerate(paragraphs, 1):
        try:
            takes.extend(parts_for(paragraph, plan.get(str(index), {}), index, replace))
        except (TypeError, ValueError) as error:
            raise ValueError(f"{source.name}, абзац {index}. {error}") from error
    if not takes:
        raise ValueError("В тексте нет фраз для озвучки")
    return takes
