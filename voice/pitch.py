"""Estimate pitch differences between the same speaker's lines for manual review."""

import math
import wave
from statistics import median

import numpy as np


def estimate(samples):
    """Median pitch of voiced frames. Input is mono float audio at 8 kHz."""
    size = 384  # 48 ms, with a 20 ms stride
    if len(samples) < size:
        return None
    frames = np.lib.stride_tricks.sliding_window_view(samples, size)[::160]
    frames = frames - frames.mean(axis=1, keepdims=True)
    frames = frames[(frames**2).mean(axis=1) > 1e-4]
    if not len(frames):
        return None
    # Normalize the correlation using the energy of both overlapping windows.
    # Restrict the search to speech and prefer earlier peaks of similar strength.
    lag = np.arange(20, 124)
    spectrum = np.fft.rfft(frames, 1024)
    corr = np.fft.irfft(np.abs(spectrum) ** 2, 1024)[:, lag]
    energy = np.cumsum(frames**2, axis=1)
    total = energy[:, size - lag - 1] + energy[:, -1:] - energy[:, lag - 1]
    score = 2 * corr / (total + 1e-12)
    peaks = np.argmax(score - 0.0014 * lag, axis=1)
    good = (peaks > 0) & (peaks < len(lag) - 1) & (score[np.arange(len(peaks)), peaks] > 0.53)
    if good.sum() < 8:
        return None
    return float(median(8000 / lag[peaks[good]]))


def compare(clips, pitches):
    previous = {}
    changes = []
    unknown = []
    for i, (clip, pitch) in enumerate(zip(clips, pitches, strict=True)):
        speaker = clip.get("speaker", "narrator")
        if pitch is None:
            unknown.append(clip["id"])
            previous.pop(speaker, None)
            continue
        if speaker in previous:
            j, label, base = previous[speaker]
            changes.append(
                {
                    "left": label,
                    "right": clip["id"],
                    "speaker": speaker,
                    "startMs": clip["startMs"],
                    "interveningTakes": i - j - 1,
                    "leftHz": round(base, 1),
                    "rightHz": round(pitch, 1),
                    "semitones": round(12 * math.log2(pitch / base), 2),
                }
            )
        previous[speaker] = i, clip["id"], pitch
    return {
        "transitions": sorted(changes, key=lambda x: -abs(x["semitones"])),
        "unmeasured": unknown,
    }


def review(wav, clips):
    """Use the verified source WAV, independent of the selected export codec."""
    with wave.open(str(wav), "rb") as audio:
        if audio.getparams()[:3] != (1, 2, 24000):
            raise ValueError("Для оценки высоты голоса нужен моно WAV PCM 16 бит 24 кГц")
        pitches = []
        for clip in clips:
            # Ignore an incomplete millisecond at the very end of a rounded clip.
            start = clip["startMs"] * 24
            end = clip["endMs"] * 24
            if end - start > 24000 * 70 or end > audio.getnframes() + 24:
                raise ValueError("Проверьте длину фразы в карте")
            audio.setpos(start)
            raw = np.frombuffer(audio.readframes(end - start), dtype="<i2")
            samples = raw[: len(raw) // 3 * 3].reshape(-1, 3).mean(axis=1) / 32768
            pitches.append(estimate(samples))
    return compare(clips, pitches)
