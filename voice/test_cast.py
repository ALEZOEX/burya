import json
import tempfile
import unittest
from pathlib import Path

import book
import cast
import vox


class CastTests(unittest.TestCase):
    def setUp(self):
        d = tempfile.TemporaryDirectory()
        self.addCleanup(d.cleanup)
        self.root = Path(d.name)
        self.src = self.root / "001.txt"
        self.src.write_text("Он улыбнулся.\n\n— Верю!")
        self.intro = self.src.with_suffix(".intro.txt")
        self.intro.write_text("Глава первая.")
        self.actor = self.root / "guest.wav"
        self.actor.write_bytes(b"actor")
        self.host = self.root / "host.wav"
        self.host.write_bytes(b"host")
        self.roster = {
            "narrator": {"reference": self.host.name, "sha256": cast.digest(self.host)},
            "guest": {"reference": self.actor.name, "sha256": cast.digest(self.actor)},
        }
        self.config = self.root / "cast.json"
        self.config.write_text(json.dumps(self.roster))
        self.plan = vox.make_plan(cast.script(self.src))
        self.plan[-1]["speaker"] = "guest"
        self.lines = vox.parse(cast.script(self.src), self.plan)

    def test_intro_separate_from_page(self):
        self.assertEqual(len(self.lines), 3)
        self.assertEqual(self.lines[0].text, "Глава первая.")
        self.assertNotIn("Глава", self.src.read_text())
        with self.assertRaises(ValueError):
            vox.parse(self.src.read_text(), self.plan)
        self.intro.write_text("  ")
        with self.assertRaises(ValueError):
            cast.script(self.src)

    def test_roles_do_not_leak_even_on_identical_words(self):
        a = dict(self.plan[-1])
        b = dict(a, speaker="narrator", id="same")
        left, right = vox.parse("Верю! Верю!", [a, b])
        voices = {"guest": ["m", "p", "a"], "narrator": ["m", "p", "b"]}
        self.assertEqual(left.cached(voices), left.cached(voices["guest"]))
        self.assertNotEqual(left.cached(voices), right.cached(voices))
        self.assertIn("guest", cast.cast_for(self.src, {"guest"}))
        for key in ("guest1", "unknown"):
            with self.assertRaises(ValueError):
                cast.cast_for(self.src, {key})
        self.config.unlink()
        with self.assertRaises(ValueError):
            cast.cast_for(self.src, {"guest"})

    def test_book_does_not_silently_reuse_an_old_take(self):
        self.src.with_suffix(".vox.json").write_text(json.dumps(self.plan))
        wav = self.src.with_suffix(".wav")
        wav.write_bytes(b"test audio")
        clips = [{"speaker": line.speaker} for line in self.lines]
        data = {
            "sourceSha256": cast.digest(self.src),
            "planSha256": cast.digest(self.src.with_suffix(".vox.json")),
            "wavSha256": cast.digest(wav),
            "clips": clips,
            **cast.inputs(self.src, {"narrator", "guest"}),
        }
        self.src.with_suffix(".timeline.json").write_text(json.dumps(data))
        book.check_vox(self.src, wav)
        self.config.write_text(json.dumps({**self.roster, "unused": {}}))
        book.check_vox(self.src, wav)
        self.intro.unlink()
        with self.assertRaises(ValueError):
            book.check_vox(self.src, wav)
        self.intro.write_text("Глава первая.")
        self.actor.write_bytes(b"unexpected change")
        with self.assertRaisesRegex(ValueError, "guest"):
            book.check_vox(self.src, wav)
        self.roster["guest"]["sha256"] = cast.digest(self.actor)
        self.config.write_text(json.dumps(self.roster))
        with self.assertRaises(ValueError):
            book.check_vox(self.src, wav)

    def test_cannot_select_files_outside_cast(self):
        for ref in (str(self.host), "../host.wav", "001.txt"):
            self.roster["guest"]["reference"] = ref
            self.config.write_text(json.dumps(self.roster))
            with self.assertRaises(ValueError):
                cast.cast_for(self.src, {"guest"})

    def test_broken_timeline_does_not_drop_cast_validation(self):
        for broken in (
            None,
            {},
            {"clips": None},
            {"clips": ["guest"]},
            {"clips": [{"speaker": ["guest"]}]},
        ):
            with self.subTest(broken=broken):
                self.assertFalse(cast.check_inputs(self.src, broken))

    def test_context_lexicon_rejects_invalid_accents_and_ambiguous_keys(self):
        for bad in ([], {"нет": "н́ет"}, {"два": "два", "Два": "двА"}, {"кем": "кЕ́́м"}):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                vox.make_plan("Нет. Два. Кем?", bad)
        self.assertEqual(cast.pronunciations("Река", {"река": "река́"}), "Река́")

    def test_matched_context_only_and_initialisms(self):
        line = "Души не чаял. Души предков. Здесь ООН и ABC."
        hint = {"души не чаял": "душИ не чАял"}
        entry = vox.make_plan(line, hint)[0]
        self.assertTrue(entry["spoken"].startswith("ДушИ не чАял. Души предков."))
        entry["spell"] = ["ABC"]
        parsed = vox.parse(line, [entry])[0]
        self.assertEqual(parsed.text, line)
        self.assertIn("эй-би-си", parsed.prompt)
        for key, val in (
            ("speaker", "../person"),
            ("spell", ["OO"]),
            ("spell", "ABC"),
            ("spoken", line.replace("чаял", "ч+аял")),
        ):
            with self.subTest(key=key), self.assertRaises(ValueError):
                vox.parse(line, [{**entry, key: val}])
        for bad in ({"а": "б"}, {"два": "дв+а"}, {"два": "два!"}):
            with self.assertRaises(ValueError):
                cast.pronunciations("Два", bad)


if __name__ == "__main__":
    unittest.main()
