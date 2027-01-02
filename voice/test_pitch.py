import tempfile
import unittest
import wave
from pathlib import Path

import numpy as np

import pitch


def tone(hz, rate=8000):
    return 0.15 * np.sin(2 * np.pi * hz * np.arange(rate) / rate)


class PitchTests(unittest.TestCase):
    def test_estimate_harmonic_speech(self):
        for hz in (85, 125, 175, 250, 313):
            with self.subTest(hz=hz):
                estimate = pitch.estimate(tone(hz) + 0.4 * tone(2 * hz))
                self.assertAlmostEqual(estimate, hz, delta=hz * 0.025)

    def test_short_signal_noise_and_silence(self):
        for data in (
            np.zeros(0),
            np.ones(9000),
            tone(140)[:500],
            np.random.default_rng(5).normal(size=8000),
        ):
            self.assertIsNone(pitch.estimate(data))

    def test_compare_only_same_role_and_skip_unmeasured(self):
        clips = [
            {"id": str(i), "speaker": name, "startMs": 1000 * i}
            for i, name in enumerate(("x", "y", "x", "y", "x", "x"))
        ]
        result = pitch.compare(clips, [120, 150, 130, 75, None, 170])
        self.assertEqual(result["unmeasured"], ["4"])
        first, second = result["transitions"]
        self.assertEqual(first["speaker"], "y")
        self.assertEqual(first["semitones"], -12.0)
        self.assertEqual(first["interveningTakes"], 1)
        self.assertEqual((second["left"], second["right"]), ("0", "2"))
        self.assertGreater(second["semitones"], 0)

    def test_source_wav(self):
        with tempfile.TemporaryDirectory() as d:
            path = Path(d) / "book.wav"
            audio = np.concatenate([tone(150, 24000), tone(225, 24000)])
            with wave.open(str(path), "wb") as stream:
                stream.setparams((1, 2, 24000, 0, "NONE", "not compressed"))
                stream.writeframes(np.rint(audio * 32767).astype("<i2").tobytes())
            cues = [
                {"id": "a", "startMs": 0, "endMs": 1000},
                {"id": "b", "startMs": 1000, "endMs": 2000},
            ]
            result = pitch.review(path, cues)
            self.assertEqual(result["unmeasured"], [])
            self.assertAlmostEqual(result["transitions"][0]["semitones"], 7, delta=0.35)
            cues[-1]["endMs"] = 3000
            with self.assertRaises(ValueError):
                pitch.review(path, cues)


if __name__ == "__main__":
    unittest.main()
