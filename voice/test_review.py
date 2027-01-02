import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import cast
import review


class ReviewTests(unittest.TestCase):
    def setUp(self):
        self.clips = [
            {"id": "a", "startMs": 100, "endMs": 1100, "text": "Сорок два."},
            {
                "id": "b",
                "startMs": 1300,
                "endMs": 2100,
                "text": "ABC, всё в порядке.",
                "speaker": "pilot",
            },
            {"id": "c", "startMs": 2500, "endMs": 4200, "text": "Закончим."},
        ]
        self.entries = [
            {"id": "a", "text": "Сорок два."},
            {"id": "b", "text": "ABC, всё в порядке.", "speaker": "pilot", "spell": ["ABC"]},
            {"id": "c", "text": "Закончим."},
        ]

    def test_word_comparison_ignores_orthography_and_uses_spelling(self):
        said = "Со́рок два! Эй би си, все в порядке. Закончим"
        self.assertEqual(review.differences(self.clips, self.entries, said), [])
        diff = review.differences(self.clips, self.entries, said.replace(" в порядке", " хорошо"))
        self.assertEqual(len(diff), 1)
        self.assertEqual(diff[0], {"id": "b", "startMs": 1300, "text": "в порядке", "asr": "хорошо"})
        added = review.differences(self.clips, self.entries, said + " Завтра.")
        self.assertEqual(added[0]["id"], "c")
        self.assertEqual(added[0]["asr"], "завтра")
        self.assertTrue(review.differences(self.clips, self.entries, ""))

    def test_groups_do_not_drop_oversized_or_last_take(self):
        for duration, batches in [
            (5000, [(0, 3)]),
            (2000, [(0, 2), (2, 3)]),
            (500, [(0, 1), (1, 2), (2, 3)]),
        ]:
            self.assertEqual(list(review.groups(self.clips, duration)), batches)
        self.assertEqual(list(review.groups([])), [])

    def test_transitions_skip_silence_and_boundaries(self):
        points = [
            (200, -9),
            (500, -24),
            (600, -24),
            (1200, -16),
            (1400, -15),
            (1700, -20),
            (1800, -22),
            (2100, -80),
        ]
        edges, missing = review.transitions(self.clips, points)
        self.assertEqual(
            edges, [{"left": "a", "right": "b", "startMs": 1300, "sameSpeaker": False, "deltaLU": 3}]
        )
        self.assertEqual(missing, ["c"])
        edges, missing = review.transitions(self.clips, [(500, -21), (3000, -21)])
        self.assertEqual(edges, [])
        self.assertEqual(missing, ["b"])

    def test_audio_must_match_timeline_duration(self):
        log = "frame:28 pts_time:4.1\nlavfi.r128.M=-22.8\n"
        with patch.object(review.sp, "check_output", return_value=log):
            self.assertEqual(review.levels("sample.mp3", 4200), [(4200, -22.8)])
            with self.assertRaises(ValueError):
                review.levels("sample.mp3", 5900)

    def test_local_model_only(self):
        with tempfile.TemporaryDirectory() as d, self.assertRaisesRegex(ValueError, "model.bin"):
            review.recognize(None, None, None, Path(d), 1)

    def test_review_rejects_mismatched_takes(self):
        with tempfile.TemporaryDirectory() as d:
            src = Path(d) / "001.txt"
            src.write_text("Сорок два.")
            wav = src.with_suffix(".wav")
            wav.write_bytes(b"test")
            plan = src.with_suffix(".vox.json")
            plan.write_text(json.dumps(self.entries[:1]))
            timeline = src.with_suffix(".timeline.json")
            data = {
                "durationMs": 1300,
                "sourceSha256": cast.digest(src),
                "planSha256": cast.digest(plan),
                "wavSha256": cast.digest(wav),
                "clips": self.clips[:1],
            }
            timeline.write_text(json.dumps(data))
            self.assertEqual(review.inputs(src), (data, self.entries[:1]))
            for key, value in (
                ("id", "b"),
                ("endMs", 1320),
                ("startMs", -1),
                ("startMs", 10.5),
                ("endMs", None),
                ("text", "На месте."),
            ):
                modified = {**data, "clips": [{**self.clips[0], key: value}]}
                timeline.write_text(json.dumps(modified))
                with self.assertRaises(ValueError):
                    review.inputs(src)
            for key in ("durationMs", "clips"):
                timeline.write_text(json.dumps({k: v for k, v in data.items() if k != key}))
                with self.assertRaises(ValueError):
                    review.inputs(src)
            timeline.write_text(json.dumps(data))
            wav.write_bytes(b"stale")
            with self.assertRaises(ValueError):
                review.inputs(src)


if __name__ == "__main__":
    unittest.main()
