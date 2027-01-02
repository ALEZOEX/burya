import unittest

import numpy as np

import mix
import vox
from render import RATE


class MixTests(unittest.TestCase):
    def test_soften_only_inside_sustained_pauses(self):
        word = np.full(RATE, 0.05)
        noise = np.full(RATE, 0.003)
        # Short fluctuations in a low background can frustrate the pause detector.
        noise[:: 10 * mix.MS] = 0.008
        noise.reshape(-1, 10 * mix.MS)[::5] = 0.007
        samples = np.concatenate([noise, word, noise, word, noise])
        original = samples.copy()
        reduced = mix.soften_pauses(samples)
        np.testing.assert_array_equal(samples, original)
        np.testing.assert_array_equal(samples[: 2 * RATE], reduced[: 2 * RATE])
        np.testing.assert_array_equal(samples[-2 * RATE :], reduced[-2 * RATE :])
        self.assertAlmostEqual(reduced[5 * RATE // 2], samples[5 * RATE // 2] / 4)
        self.assertEqual(len(mix.shorten_gaps(samples)), len(samples))
        self.assertLess(len(mix.shorten_gaps(reduced)), len(samples))
        self.assertTrue(np.all(np.abs(reduced) <= np.abs(samples)))

    def test_softening_leaves_short_pauses_louder_breaths_and_transients_intact(self):
        word = np.full(RATE, 0.09)
        gap = np.full(RATE, 0.001)
        for insert in (gap[: RATE // 3], np.full(RATE, 0.009), np.empty(0)):
            samples = np.concatenate([word, insert, word])
            np.testing.assert_array_equal(mix.soften_pauses(samples), samples)
        gap[RATE // 2 : RATE // 2 + 10 * mix.MS] = 0.014
        samples = np.concatenate([word, gap, word])
        protected = slice(RATE + RATE // 2 - mix.MS, RATE + RATE // 2 + 11 * mix.MS)
        np.testing.assert_array_equal(mix.soften_pauses(samples)[protected], samples[protected])
        self.assertEqual(mix.soften_pauses(np.empty(0)).size, 0)

    def test_only_quiet_internal_gaps_shorten(self):
        speech = np.full(RATE, 0.14)
        gap = np.zeros(RATE)
        samples = np.concatenate([gap, speech, gap, speech, gap, speech, gap])
        result = mix.shorten_gaps(samples)
        self.assertEqual(len(result), 6 * RATE)
        self.assertEqual(np.count_nonzero(result), 3 * RATE)
        self.assertFalse(result[:RATE].any())
        self.assertFalse(result[-RATE:].any())
        for keep in [gap[: RATE // 2], np.full(RATE, 0.009), np.empty(0)]:
            x = np.concatenate([speech, keep, speech])
            np.testing.assert_array_equal(x, mix.shorten_gaps(x))

    def test_hold_does_not_change_synthesis_key_and_is_bound_to_its_audio(self):
        sha = "b" * 64
        row = {"text": "Раз, два.", "id": "first"}
        hold = {"at_ms": 70, "extra_ms": 150, "sha256": sha}
        without = vox.parse(row["text"], [row])[0]
        line = vox.parse(row["text"], [dict(row, hold=hold)])[0]
        self.assertEqual(without.cached(["X"]), line.cached(["X"]))
        wave = np.full(RATE, 0.09)
        wave[50 * mix.MS : 100 * mix.MS] = 0
        result = line.hold.insert(wave, sha)
        self.assertEqual(len(result) - len(wave), 150 * mix.MS)
        np.testing.assert_array_equal(wave[100 * mix.MS :], result[250 * mix.MS :])
        with self.assertRaisesRegex(ValueError, "другого"):
            line.hold.insert(wave, "c" * 64)
        with self.assertRaisesRegex(ValueError, "речь"):
            line.hold.insert(np.full(RATE, 0.15), sha)
        with self.assertRaisesRegex(ValueError, "пределами"):
            line.hold.insert(np.zeros(31), sha)
        for bad in [
            None,
            {},
            dict(hold, at_ms=True),
            dict(hold, sha256="1"),
            dict(hold, extra_ms=-1),
        ]:
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                vox.parse(row["text"], [dict(row, hold=bad)])

    def test_joins_respect_headroom_and_middle_of_long_takes(self):
        pcm = np.full(RATE * 6, 0.12)
        first = mix.Clip(pcm, -20, -27, 1.25)
        second = mix.Clip(pcm, -19, -21, 4)
        first.join(second)
        self.assertEqual(first.after_db, 1.25)
        self.assertEqual(second.before_db, -2.4)
        a = np.frombuffer(first.pcm16(), dtype="<i2")
        b = np.frombuffer(second.pcm16(), dtype="<i2")
        self.assertGreater(a[-1], a[0])
        self.assertLess(b[0], b[-1])
        np.testing.assert_array_equal(a[2 * RATE : 4 * RATE], b[2 * RATE : 4 * RATE])
        self.assertEqual(first.pcm16(), first.pcm16())
        second.join(first)
        self.assertGreater(second.after_db, 0)
        self.assertLess(first.before_db, 0)
        with self.assertRaises(ValueError):
            mix.Clip(np.ones(RATE), -19, -19, 0).pcm16()

    def test_quiet_ending_has_independent_headroom(self):
        pcm = np.full(5 * RATE, 0.05)
        pcm[500] = 0.83
        head, tail = mix.margins(pcm, 0.02)
        self.assertEqual(head, 0.02)
        self.assertGreater(tail, 2.4)
        left = mix.Clip(pcm, -21, -27, head, tail)
        right = mix.Clip(pcm, -18, -21, head, tail)
        left.join(right)
        self.assertEqual(left.after_db, 2.4)
        self.assertEqual(np.frombuffer(left.pcm16(), dtype="<i2")[500], round(0.83 * 32767))
        left.join(right, same_speaker=False)
        self.assertLess(left.after_db, 1.5)
        right.head = left.tail + 2
        left.join(right, same_speaker=False)
        self.assertEqual((left.after_db, right.before_db), (0, 0))

    def test_measurement_skips_silence(self):
        log = "t: 0.1  M:-120.7\nt: 0.4 M: -22.2 S: -18.7\nt: 3.2 M:-21.0"
        self.assertEqual(mix.edge_levels(log, 1.0, 3.5, -21.5), (-21.2, -20))
        self.assertEqual(mix.edge_levels("", 1.0, 3.5, -21.5), (-21.5, -21.5))


if __name__ == "__main__":
    unittest.main()
