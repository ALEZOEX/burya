"""Fast offline checks. No model download, inference, network or microphone required."""

import hashlib
import io
import json
import tempfile
import unittest
import wave
from contextlib import redirect_stdout
from dataclasses import replace
from pathlib import Path
from unittest.mock import patch
from zipfile import ZIP_STORED, ZipFile

import numpy as np

import book
import render
from direction import chunks, plan_for


class VoiceTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.source = self.root / "source"
        self.source.mkdir()
        self.one = self.source / "001.txt"
        self.two = self.source / "002.txt"
        self.one.write_text("Ли Фэн обернулся.\n\n— Справа! Держись!\n")
        self.two.write_text("Всё стихло.\n")
        self.script = self.one.with_suffix(".json")
        self.dest = self.root / "book"
        self.enterContext(patch.object(render, "TOOLS", self.root / "tools"))
        self.enterContext(redirect_stdout(io.StringIO()))

    def plan(self, settings):
        self.script.write_text(json.dumps(settings))
        return plan_for(self.one, self.script)

    def assemble(self, silent=()):
        book.compile_book(self.source, self.dest, "aidar", set(silent))
        return json.loads((self.dest / "book.json").read_text())

    def wav(self, text, frames=2400, rate=24000):
        with wave.open(str(text.with_suffix(".wav")), "wb") as audio:
            audio.setparams((1, 2, rate, 0, "NONE", "not compressed"))
            audio.writeframes(b"\x28\x00" * frames)

    def test_independent_commands_and_unchanged_reading_copy(self):
        original = self.one.read_bytes()
        intro, warning, reply = self.plan(
            {
                "2": {
                    "parts": [
                        {"text": "*Спр+ава*!", "pitch": 39, "rate": 105},
                        {"text": "Держ+ись!", "pause_ms": 0, "gain_db": 3},
                    ]
                }
            }
        )
        self.assertEqual((warning.paragraph, reply.part), (2, 2))
        self.assertIn("Л+и-Ф+эн", intro.line)
        self.assertTrue(warning.ssml)
        self.assertIn('pitch="+39%" rate="105%"', warning.line)
        self.assertEqual((reply.pause_ms, reply.gain_db), (0, 3))
        self.assertEqual(original, self.one.read_bytes())

    def test_lexicon_matches_whole_names_and_does_not_chain(self):
        self.one.write_text("У Ли Фэна. Ли Фэн. Ли Фэннинг. Мака.")
        (take,) = self.plan({"words": {"Ли Фэн": "Мака"}})
        self.assertEqual(take.line, "У Л+и-Ф+эна. Мака. Ли Фэннинг. М+ака.")

    def test_stale_script_or_dropped_words_are_rejected(self):
        for settings in [
            {"3": {}},
            {"1": {"text": "Это другой текст."}},
            {"2": {"parts": [{"text": "Справа!"}]}},
        ]:
            with self.subTest(settings=settings), self.assertRaises(ValueError):
                self.plan(settings)

    def test_bad_settings_fail_before_synthesis(self):
        for spec in [
            {"pause_ms": -1},
            {"pitch": 120},
            {"rate": True},
            {"parts": []},
            {"text": "<voice>Ли Фэн обернулся.</voice>"},
            {"text": '<prosody pitch="20%">Ли Фэн обернулся.</prosody>'},
            {"text": "Ли Фэн **обернулся**.", "pitch": 20},
            {"text": "Ли Фэн обернулся.", "volume": 2},
        ]:
            with self.subTest(spec=spec), self.assertRaises(ValueError):
                self.plan({"1": spec})

    def test_long_text_splits_without_lost_words(self):
        text = "Он успел. Было тихо, почти спокойно, а потом раздался выстрел."
        lines = list(chunks(text, 20))
        self.assertEqual(" ".join(lines), text)
        self.assertEqual(lines[0], "Он успел.")
        self.assertTrue(all(0 < len(s) <= 20 for s in lines))
        with self.assertRaises(ValueError):
            list(chunks("А" * 100, 10))

    def test_cache_ignores_pauses_but_not_pitch_or_voice(self):
        a = self.plan({"1": {"pitch": 5}})[0]
        b = self.plan({"1": {"pitch": 14}})[0]
        old = render.cached_file(self.root, "aidar", a)
        same = replace(a, pause_ms=667, gain_db=4)
        self.assertEqual(old, render.cached_file(self.root, "aidar", same))
        self.assertNotEqual(old, render.cached_file(self.root, "aidar", b))
        self.assertNotEqual(old, render.cached_file(self.root, "eugene", a))

    def test_change_of_pause_reuses_sound_and_changes_wav_length(self):
        signal = np.full(2400, 0.25, dtype=np.float32)
        out = self.root / "one.wav"
        with patch.object(render, "synthesize", return_value=signal) as synth:
            self.plan({"2": {"pause_ms": 100}})
            render.render(self.one, out, script=self.script, model=object())
            first = book.duration_ms(out)
            self.plan({"2": {"pause_ms": 380}})
            with patch.object(
                render, "load_model", side_effect=AssertionError("Unexpected inference")
            ):
                render.render(self.one, out, script=self.script)
            self.assertEqual(synth.call_count, 2)
            self.assertEqual(book.duration_ms(out) - first, 280)
        with wave.open(str(out)) as wav:
            samples = np.frombuffer(wav.readframes(wav.getnframes()), "<i2")
            self.assertEqual(samples.max(), 29000)

    def test_silence_damage_and_unknown_model_rejected(self):
        for samples in ([], [np.nan], np.zeros(500)):
            with self.assertRaises(ValueError):
                render.trim(samples)
        with self.assertRaises(ValueError):
            render.check_silero(self.one)

    def test_audio_replacement_keeps_text_anchor(self):
        self.wav(self.one)
        first = self.assemble([2])
        self.assertEqual(first["voice"], "Локальная запись")
        self.assertEqual(first["chapters"][0]["durationMs"], 100)
        self.assertEqual(first["chapters"][1]["durationMs"], 0)
        self.wav(self.one, frames=3600)
        newer = self.assemble([2])
        old, new = first["chapters"][0], newer["chapters"][0]
        self.assertEqual(old["textKey"], new["textKey"])
        self.assertNotEqual(old["audioKey"], new["audioKey"])
        silent = self.assemble([1, 2])
        self.assertEqual(silent["voice"], "Только текст")
        self.assertFalse(list(self.dest.glob("*.wav")))
        self.assertEqual((self.dest / self.one.name).read_text(), self.one.read_text())

    def test_catalogue_has_checksums_for_independent_downloads(self):
        self.wav(self.one)
        first, second = self.assemble([2])["chapters"]
        for item in (first, second):
            for kind, suffix in (("text", "txt"), ("audio", "wav")):
                path = self.dest / f"{item['number']:03}.{suffix}"
                raw = path.read_bytes() if path.exists() else b""
                digest = hashlib.sha256(raw).hexdigest() if raw else ""
                self.assertEqual(item[kind + "Key"], digest[:16])
                self.assertEqual(item[kind + "Bytes"], len(raw))
                self.assertEqual(item[kind + "Sha256"], digest)
        self.assertEqual(second["audioBytes"], 0)
        self.assertNotEqual(first["audioBytes"], 0)

    def test_growing_and_shortening_a_serial_keeps_only_listed_files(self):
        index = self.source / "book.json"
        index.write_text(json.dumps({"titles": ["Начало"]}))
        self.assertEqual(len(self.assemble([1])["chapters"]), 1)
        (self.source / "003.txt").write_text("Завтра.\n")
        index.write_text(json.dumps({"titles": ["Начало", "Вторая", "Третья"]}))
        self.assertEqual(len(self.assemble([1, 2, 3])["chapters"]), 3)
        self.assertTrue((self.dest / "003.txt").exists())
        index.write_text(json.dumps({"titles": ["Начало"]}))
        self.assemble([1])
        self.assertEqual({f.name for f in self.dest.iterdir()}, {"book.json", "001.txt"})
        with self.assertRaises(ValueError):
            self.assemble([1, 2])

    def test_unlisted_chapter_is_never_treated_as_stale_output(self):
        self.assemble([1, 2])
        extra = self.dest / "003.txt"
        extra.write_text("Это другой черновик")
        with self.assertRaises(ValueError):
            self.assemble([1, 2])
        self.assertEqual(extra.read_text(), "Это другой черновик")

    def test_vox_plan_never_falls_back_to_another_voice_or_a_stale_mix(self):
        plan = self.one.with_suffix(".vox.json")
        plan.write_text("[]")
        with patch("book.render") as synth, self.assertRaisesRegex(ValueError, "vox.py"):
            self.assemble([2])
        synth.assert_not_called()
        self.wav(self.one)
        wav = self.one.with_suffix(".wav")
        files = {"sourceSha256": self.one, "planSha256": plan, "wavSha256": wav}
        timeline = self.one.with_suffix(".timeline.json")
        timeline.write_text(json.dumps({k: book.digest_for(v) for k, v in files.items()}))
        self.assertEqual(self.assemble([2])["chapters"][0]["durationMs"], 100)
        for file in files.values():
            old = file.read_bytes()
            file.write_bytes(old + b" ")
            with self.subTest(file=file), self.assertRaisesRegex(ValueError, "vox.py"):
                self.assemble([2])
            file.write_bytes(old)
        wav.unlink()
        self.assertEqual(self.assemble([1, 2])["chapters"][0]["durationMs"], 0)

    def test_zip_starts_with_catalogue_and_only_lists_public_assets(self):
        self.wav(self.one)
        self.assemble([2])
        (self.dest / "notes.json").write_text("правки редактора")
        package = self.root / "offline.zip"
        book.package_book(self.dest, package)
        with ZipFile(package) as archive:
            self.assertEqual(archive.namelist(), ["book.json", "001.txt", "001.wav", "002.txt"])
            self.assertTrue(all(f.compress_type == ZIP_STORED for f in archive.infolist()))
            for name in archive.namelist():
                self.assertEqual(archive.read(name), (self.dest / name).read_bytes())
        before = package.read_bytes()
        text = self.dest / "001.txt"
        text.write_bytes(b"x" * text.stat().st_size)
        with self.assertRaises(ValueError):
            book.package_book(self.dest, package)
        self.assertEqual(package.read_bytes(), before)
        with self.assertRaises(ValueError):
            book.package_book(self.dest, self.dest / "hidden.zip")

    def test_bad_second_audio_does_not_publish_partial_chapter(self):
        self.wav(self.one)
        self.wav(self.two)
        self.assemble()
        previous = {p.name: p.read_bytes() for p in self.dest.iterdir()}
        self.one.write_text("Новый текст.\n")
        self.wav(self.two, rate=16_000)
        with self.assertRaises(ValueError):
            self.assemble()
        self.wav(self.two)
        wav = self.two.with_suffix(".wav")
        wav.write_bytes(wav.read_bytes()[:-2])
        with self.assertRaises(ValueError):
            self.assemble()
        self.assertEqual(previous, {p.name: p.read_bytes() for p in self.dest.iterdir()})

    def test_unrelated_output_and_input_directory_are_protected(self):
        self.dest.mkdir()
        unrelated = self.dest / "other.txt"
        unrelated.write_text("оставить")
        for path in (self.source, self.dest):
            with self.assertRaises(ValueError):
                book.compile_book(self.source, path, "aidar", {1, 2})
        self.assertEqual(unrelated.read_text(), "оставить")

    def test_demo_scripts_match_their_text(self):
        samples = render.ROOT / "samples"
        for text, notes in (("voice", "aidar-diction"), ("battle", "battle-aidar-rise")):
            takes = plan_for(samples / (text + ".txt"), samples / (notes + ".json"))
            self.assertTrue(any(t.ssml for t in takes))
        book.compile_demo(self.dest, "aidar", {1, 2})
        self.assertEqual(len(list(self.dest.glob("*.txt"))), 2)
        self.assertEqual(json.loads((self.dest / "book.json").read_text())["edition"], "Проба голоса")


if __name__ == "__main__":
    unittest.main()
