"""Gentle timing and level edits on a pair of neighbouring takes at a time."""

import math
import re
from dataclasses import dataclass
from statistics import median

import numpy as np

from direction import number
from render import RATE

MS = RATE // 1000


@dataclass(frozen=True)
class Hold:
    at_ms: int
    extra_ms: int
    sha256: str

    @classmethod
    def parse(cls, entry):
        if not isinstance(entry, dict) or set(entry) != {"at_ms", "extra_ms", "sha256"}:
            raise ValueError("Для hold нужны at_ms, extra_ms и sha256 исходного дубля")
        sha = entry["sha256"]
        if not isinstance(sha, str) or not re.fullmatch("[a-f0-9]{64}", sha):
            raise ValueError("В hold нужна контрольная сумма дубля")
        return cls(
            number(entry, "at_ms", None, 1, 60000, True),
            number(entry, "extra_ms", None, 1, 5000, True),
            sha,
        )

    def insert(self, pcm, sha):
        if sha != self.sha256:
            raise ValueError("Пауза размечена для другого дубля")
        pos, fade = self.at_ms * MS, 5 * MS
        if not fade < pos < len(pcm) - fade:
            raise ValueError("Пауза за пределами дубля")
        if np.max(np.abs(pcm[pos - fade : pos + fade])) > 0.024:
            raise ValueError("Пауза попала на речь")
        out = np.insert(pcm, pos, np.zeros(self.extra_ms * MS))
        ramp = np.linspace(0, 1, fade)
        out[pos - fade : pos] *= ramp[::-1]
        start = pos + self.extra_ms * MS
        out[start : start + fade] *= ramp
        return out


def soften_pauses(pcm):
    """Lower diffuse noise in sustained pauses, retaining the edges of adjacent words."""
    step = 10 * MS
    blocks = pcm[: len(pcm) // step * step].reshape(-1, step)
    if len(blocks) < 36:
        return pcm
    power = np.mean(np.square(blocks), axis=1)
    # Occasional 10 ms fluctuations can be louder than the noise floor. Require
    # a low 150 ms average and preserve every distinct transient above the ceiling.
    mean = np.convolve(power, np.full(15, 1 / 15), mode="same")
    quiet = (mean < 10 ** (-45 / 10)) & (power < 10 ** (-39 / 10))
    edges = np.flatnonzero(np.diff(quiet.astype(int), prepend=0, append=0))
    result = pcm
    ramp = 0.625 + 0.375 * np.cos(np.linspace(0, np.pi, 7 * step))
    for a, b in edges.reshape(-1, 2):
        if a == 0 or b == len(blocks) or b - a < 36:
            continue
        if result is pcm:
            result = pcm.copy()
        part = result[(a + 4) * step : (b - 4) * step]
        part[: len(ramp)] *= ramp
        part[len(ramp) : -len(ramp)] *= 0.25
        part[-len(ramp) :] *= ramp[::-1]
    return result


def shorten_gaps(pcm):
    """Remove only the middle of long quiet intervals. Never shorten a breath or word."""
    step = 10 * MS
    blocks = pcm[: len(pcm) // step * step].reshape(-1, step)
    quiet = np.mean(np.square(blocks), axis=1) < 10 ** (-47 / 10)
    edges = np.flatnonzero(np.diff(quiet.astype(int), prepend=0, append=0))
    pieces = []
    pos = 0
    for left, right in edges.reshape(-1, 2):
        if left == 0 or right == len(blocks) or right - left < 66:
            continue
        # Retain a little of the original timing, with a short crossfade in the quiet.
        keep = min(54, 40 + (right - left) // 10)
        begin = (left + keep // 2) * step
        end = begin + (right - left - keep) * step
        ramp = np.linspace(0, 1, step)
        pieces.extend(
            [pcm[pos:begin], pcm[begin : begin + step] * (1 - ramp) + pcm[end : end + step] * ramp]
        )
        pos = end + step
    if not pieces:
        return pcm
    return np.concatenate([*pieces, pcm[pos:]])


def edge_levels(log, gain, duration, fallback):
    # Each ebur128 M value covers the 400 ms ending at t. Ignore silence.
    points = [
        (float(t), float(m) + gain)
        for t, m in re.findall(r"\bt:\s*([\d.]+).*?\bM:\s*(-?[\d.]+)", log)
        if float(m) + gain > -45
    ]
    start = [x for t, x in points if t <= 1.501]
    end = [x for t, x in points if t >= duration - 1.101]
    return median(start or [fallback]), median(end or [fallback])


def margins(pcm, global_margin):
    # A loud syllable in the middle should not prevent lifting a very quiet ending.
    # For the local sample peak leave an additional 0.9 dB for inter-sample peaks.
    n = min(len(pcm) // 2, 1850 * MS)
    if not n:
        return 0.0, 0.0

    def space(edge):
        peak = max(1e-6, float(np.max(np.abs(edge))))
        return max(global_margin, -2.4 - 20 * math.log10(peak))

    return space(pcm[:n]), space(pcm[-n:])


@dataclass
class Clip:
    pcm: np.ndarray
    head: float
    tail: float
    headroom: float
    tailroom: float | None = None
    before_db: float = 0
    after_db: float = 0
    removed_ms: int = 0

    def join(self, following, *, same_speaker=True):
        # Preserve dynamics within each take. Split the correction between the two sides.
        delta = following.head - self.tail
        # A change of character can legitimately have a larger contrast.
        tolerance, limit = (0.55, 2.4) if same_speaker else (2.2, 1.45)
        offset = math.copysign(min(max(abs(delta) - tolerance, 0) * 0.44, limit), delta)
        self.after_db = min(offset, self.headroom if self.tailroom is None else self.tailroom)
        following.before_db = min(-offset, following.headroom)

    def pcm16(self):
        pcm = self.pcm.copy()
        n = min(len(pcm) // 2, 1850 * MS)
        if n and (self.before_db or self.after_db):
            theta = np.linspace(-1, 1, n).clip(min=0) * math.pi
            envelope = (1 + np.cos(theta)) / 2
            pcm[:n] *= 10 ** (envelope * self.before_db / 20)
            pcm[-n:] *= 10 ** (envelope[::-1] * self.after_db / 20)
        if not np.isfinite(pcm).all() or np.max(np.abs(pcm)) >= 1:
            raise ValueError("Перегрузка или повреждённая запись")
        return np.rint(pcm * 32767).astype("<i2").tobytes()

    def changes(self):
        return {
            "headDb": round(self.before_db, 2),
            "tailDb": round(self.after_db, 2),
            "removedMs": int(self.removed_ms),
        }
