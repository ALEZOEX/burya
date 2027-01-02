import unittest

import audition


class CoverageTests(unittest.TestCase):
    def setUp(self):
        self.plan = {
            "audioSha256": "a",
            "wavSha256": "w",
            "timelineSha256": "map",
            "durationMs": 24500,
        }
        self.clips = [{"id": "s", "startMs": 100, "endMs": 24000}]
        self.prior = {"audioSha256": "p", "issues": [{"id": "s"}]}
        self.report = {
            **self.plan,
            "previousAudioSha256": "p",
            "issues": [],
            "coverage": {
                "startMs": 0,
                "endMs": 24500,
                "clips": 1,
                "transitions": 0,
                "speed": 1,
                "windowsMs": list(audition.windows(24500)),
            },
            "rechecks": [
                {
                    "id": "s",
                    "status": "исправлено",
                    "heard": "Слышно начало",
                    "startMs": 100,
                    "endMs": 600,
                }
            ],
        }

    def check(self):
        audition.validate(self.plan, self.clips, self.report, self.prior)

    def test_full_and_short(self):
        self.assertEqual(list(audition.windows(160)), [[0, 160]])
        self.assertEqual(list(audition.windows(24000)), [[0, 24000]])
        self.assertEqual(list(audition.windows(24500)), [[0, 24000], [22000, 24500]])
        self.check()

    def test_mismatched_build(self):
        self.report["audioSha256"] = "another"
        with self.assertRaisesRegex(ValueError, "сборкой"):
            self.check()

    def test_missing_end_gap_and_backtracking(self):
        for parts in (
            [],
            [[0, 24000]],
            [[0, 20000], [20050, 24500]],
            [[0, 20000], [18000, 18400], [18000, 24500]],
            [[0, 14000], [11000, 18000], [10000, 24500]],
            [[0, 14000], [14000, 24500]],
        ):
            self.report["coverage"]["windowsMs"] = parts
            with self.subTest(parts=parts), self.assertRaises(ValueError):
                self.check()

    def test_previous_issue_is_missing(self):
        self.report["rechecks"] = []
        with self.assertRaisesRegex(ValueError, "прежние"):
            self.check()

    def test_wrong_time(self):
        self.report["rechecks"][0].update(startMs=24001, endMs=24400)
        with self.assertRaisesRegex(ValueError, "реплику"):
            self.check()

    def test_wrong_previous_mix(self):
        self.report["previousAudioSha256"] = "other"
        with self.assertRaisesRegex(ValueError, "предыдущую"):
            self.check()

    def test_missing_editor_observation(self):
        for field in ("status", "heard"):
            item = self.report["rechecks"][0]
            original = item[field]
            item[field] = "   "
            with self.subTest(field=field), self.assertRaises(ValueError):
                self.check()
            item[field] = original

    def test_boolean_cannot_replace_clip_count_or_speed(self):
        for field in ("clips", "speed"):
            self.report["coverage"][field] = True
            with self.subTest(field=field), self.assertRaises(ValueError):
                self.check()
            self.report["coverage"][field] = 1
