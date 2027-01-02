"""Exercise the chapter pipeline on short noise clips without model weights or a network."""

import json
import shutil
import tempfile
import unittest
import wave
from dataclasses import replace
from pathlib import Path
from unittest.mock import patch

import numpy as np

import vox


class VoxTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.root = Path(folder.name)
        self.source = self.root / "001.txt"
        self.text = "За лесом показалась вода.\n\n— Тише!\n"
        self.source.write_text(self.text, encoding="utf-8")
        self.entries = vox.make_plan(self.text)
        self.voice = ["test-model", "test-projector", "test-speaker"]
        self.lines = vox.parse(self.text, self.entries)

    def noise(self, path, silent=False):
        samples = np.random.default_rng(21).integers(-3000, 3001, 48000, dtype="<i2")
        if silent:
            samples.fill(0)
        with wave.open(str(path), "wb") as w:
            w.setparams((1, 2, 48000, 0, "NONE", "not compressed"))
            w.writeframes(samples.tobytes())

    def test_plan_preserves_words_and_order(self):
        self.assertEqual([line.id for line in self.lines], ["001-01", "002-01"])
        self.assertEqual(self.lines[1].text, "Тише!")
        long_text = self.text * 3 + "Остался " + "туман. " * 80
        plan = vox.make_plan(long_text)
        self.assertTrue(all(len(row["text"]) <= 194 for row in plan))
        vox.parse(long_text, plan)
        second = self.entries[1]
        for bad in (
            [],
            self.entries[:-1],
            self.entries[::-1],
            [*self.entries, second],
            [self.entries[0], {**second, "id": "001-01"}],
        ):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                vox.parse(self.text, bad)

    def test_spoken_stress_is_only_for_synthesis(self):
        line = self.entries[1]
        line["spoken"] = "ТИше!"
        parsed = vox.parse(self.text, self.entries)
        self.assertTrue(parsed[1].prompt.endswith("ТИше!"))
        self.assertEqual(parsed[1].text, "Тише!")
        self.assertEqual(self.source.read_text(encoding="utf-8"), self.text)
        for bad in (
            {"spoken": "Другие слова!"},
            {"spoken": " "},
            {"tempo": 0.79},
            {"tempo": 1.21},
            {"tempo": True},
            {"tempo": float("nan")},
            {"recording_sha256": None},
            {"recording_sha256": "../test"},
            {"recording_sha256": "g" * 64},
            {"unknown": 1},
            {"seed": True},
            {"style": "break)prompt"},
            {"id": "../01"},
            {"pause_ms": -20},
            {"temp": float("nan")},
            {"gain_db": 20},
        ):
            with self.subTest(bad=bad), self.assertRaises(ValueError):
                vox.parse(self.text, [self.entries[0], {**line, **bad}])

    def test_cache_tracks_only_synthesis_inputs(self):
        one = self.lines[0]
        path = one.cached(self.voice)
        self.assertEqual(replace(one, gain_db=2, pause_ms=850, id="new").cached(self.voice), path)
        for changed in (
            replace(one, prompt=one.prompt + "!"),
            replace(one, seed=44),
            replace(one, temp=0.8),
        ):
            self.assertNotEqual(changed.cached(self.voice), path)
        self.assertNotEqual(one.cached([*self.voice[:2], "another-speaker"]), path)

    def test_tempo_cannot_move_a_marked_pause(self):
        hold = {"at_ms": 100, "extra_ms": 150, "sha256": "a" * 64}
        self.entries[1].update(tempo=0.9, hold=hold)
        with self.assertRaisesRegex(ValueError, "hold"):
            vox.parse(self.text, self.entries)

    @unittest.skipUnless(shutil.which("ffmpeg"), "requires ffmpeg")
    def test_tempo_only_changes_the_selected_take_at_mix_time(self):
        for line in self.lines:
            self.noise(line.cached(self.voice, self.root))
        baseline = vox.assemble(self.source, self.lines, self.voice, self.root)
        self.entries[-1].update(tempo=0.85, pause_ms=1600)
        rows = vox.parse(self.text, self.entries)
        mixed = vox.assemble(self.source, rows, self.voice, self.root, smooth=True)
        old, new = baseline["clips"][-1], mixed["clips"][-1]
        self.assertEqual(new["audioSha256"], old["audioSha256"])
        self.assertEqual(new["startMs"], old["startMs"])
        self.assertEqual(new["mix"]["tempo"], 0.85)
        self.assertAlmostEqual(new["endMs"] - new["startMs"], 1000 / 0.85, delta=50)
        self.assertEqual(mixed["durationMs"] - new["endMs"], 1600)

    def test_failed_render_never_installs_partial_take(self):
        path = self.root / "test.wav"
        with patch("vox.subprocess.run") as runner:
            runner.return_value.returncode = 1
            runner.return_value.stderr = b"model failure"
            with self.assertRaisesRegex(RuntimeError, "model failure"):
                vox.generate(self.lines[0], path, self.root / "ref.wav", 2)
        self.assertFalse(path.exists())
        self.assertIn("--offline", runner.call_args.args[0])

    @unittest.skipUnless(shutil.which("ffmpeg"), "requires ffmpeg")
    def test_recorded_dialogue_is_pinned_and_never_synthesized(self):
        self.noise(self.lines[0].cached(self.voice, self.root))
        track = self.root / "dialogue.wav"
        self.noise(track)
        digest = vox.sha(track)
        self.entries[1]["recording_sha256"] = digest
        lines = vox.parse(self.text, self.entries)
        target = lines[1].cached(self.voice, self.root)
        self.assertEqual(target.name, digest + ".wav")
        with patch("vox.subprocess.run") as runner:
            with self.assertRaisesRegex(ValueError, "готовый дубль"):
                vox.generate(lines[1], target, track, 1)
            runner.assert_not_called()
        track.rename(target)
        mixed = vox.assemble(self.source, lines, self.voice, self.root)
        self.assertEqual(mixed["clips"][1]["audioSha256"], digest)
        self.noise(target, silent=True)
        with self.assertRaisesRegex(ValueError, "подменён"):
            vox.assemble(self.source, lines, self.voice, self.root)
        self.assertEqual(vox.sha(self.source.with_suffix(".wav")), mixed["wavSha256"])

    def test_truncated_input_is_rejected(self):
        path = self.root / "clip.wav"
        self.noise(path)
        path.write_bytes(path.read_bytes()[:-64])
        with self.assertRaisesRegex(ValueError, "Неполная"):
            vox.check_take(path)

    def test_modified_source_blocks_mix(self):
        self.source.write_text("Новая версия", encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "Текст главы изменился"):
            vox.assemble(self.source, self.lines, self.voice, self.root)
        self.assertFalse(self.source.with_suffix(".wav").exists())

    @unittest.skipUnless(shutil.which("ffmpeg"), "requires ffmpeg")
    def test_mix_timeline_and_repair(self):
        for line in self.lines:
            self.noise(line.cached(self.voice, self.root))
        data = vox.assemble(self.source, self.lines, self.voice, self.root)
        path = self.source.with_suffix(".wav")
        index = self.source.with_suffix(".timeline.json")
        self.assertEqual(json.loads(index.read_text()), data)
        self.assertEqual(vox.sha(path), data["wavSha256"])
        with wave.open(str(path), "rb") as w:
            self.assertEqual(w.getparams()[:3], (1, 2, 24000))
            self.assertEqual(round(w.getnframes() * 1000 / 24000), data["durationMs"])
            pcm = np.frombuffer(w.readframes(w.getnframes()), dtype="<i2")
            self.assertFalse(pcm[:3600].any())
            self.assertGreater(abs(pcm).max(), 100)
            self.assertLess(abs(pcm).max(), 32767)
        first, second = data["clips"]
        self.assertEqual(first["startMs"], 150)
        self.assertEqual(second["startMs"] - first["endMs"], 340)
        self.assertEqual(vox.locate(data, "0"), first)
        self.assertEqual(vox.locate(data, "00:01.23"), first)
        self.assertEqual(vox.locate(data, "1.48"), second)
        self.assertEqual(vox.locate(data, "2"), second)
        for stamp in ("00:80", "-1", "3", "1:2", "x", "nan"):
            with self.subTest(stamp=stamp), self.assertRaises(ValueError):
                vox.locate(data, stamp)
        self.noise(self.lines[1].cached(self.voice, self.root), silent=True)
        with self.assertRaises(ValueError):
            vox.assemble(self.source, self.lines, self.voice, self.root)
        self.assertEqual(vox.sha(path), data["wavSha256"])
        self.assertEqual(json.loads(index.read_text()), data)


if __name__ == "__main__":
    unittest.main()
