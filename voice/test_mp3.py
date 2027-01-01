"""Build a listening copy without downloading a model or using a real book."""

import io
import json
import shutil
import subprocess
import tempfile
import unittest
import wave
from contextlib import redirect_stdout
from pathlib import Path
from unittest.mock import patch
from zipfile import ZipFile

import book
import mp3


class Mp3Tests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        source = self.root / "source"
        source.mkdir()
        (source / "book.json").write_text(json.dumps({"titles": ["Лес", "Дорога домой"]}))
        (source / "001.txt").write_text("Рассвело.")
        (source / "002.txt").write_text("Вдалеке показались огни.")
        self.frames = book.RATE * 2 + 17
        with wave.open(str(source / "002.wav"), "wb") as wav:
            wav.setparams((1, 2, book.RATE, 0, "NONE", "not compressed"))
            wav.writeframes(bytes(self.frames * 2))
        self.archive = self.root / "book.zip"
        self.out = self.root / "chapter.mp3"
        self.folder = self.root / "built"
        with redirect_stdout(io.StringIO()):
            book.compile_book(source, self.folder, "aidar", {1})
            book.package_book(self.folder, self.archive)

    @unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "requires FFmpeg")
    def test_decoded_length_and_tags(self):
        mp3.export_mp3(self.archive, 2, self.out, album="Путешествие", author="Автор")
        probe = subprocess.check_output(
            ["ffprobe", "-v", "error", "-of", "json", "-show_format", "-show_streams", self.out]
        )
        info = json.loads(probe)
        tags = info["format"]["tags"]
        self.assertEqual(tags["title"], "Глава 2. Дорога домой")
        self.assertEqual(tags["album"], "Путешествие")
        self.assertEqual(tags["artist"], "Автор")
        self.assertEqual(tags["track"], "2")
        self.assertEqual(info["streams"][0]["codec_name"], "mp3")
        pcm = subprocess.check_output(
            [
                "ffmpeg",
                "-nostdin",
                "-v",
                "error",
                "-xerror",
                "-i",
                self.out,
                "-ar",
                str(book.RATE),
                "-f",
                "s16le",
                "pipe:1",
            ]
        )
        self.assertEqual(len(pcm), self.frames * 2)

    def test_chapter_and_output_checks(self):
        for n in (0, 1, 3):
            with self.subTest(number=n), self.assertRaises(ValueError):
                mp3.export_mp3(self.archive, n, self.out)
        with self.assertRaisesRegex(ValueError, "mp3"):
            mp3.export_mp3(self.archive, 2, self.archive)
        self.assertFalse(self.out.exists())
        self.out.symlink_to(self.archive)
        with self.assertRaisesRegex(ValueError, "mp3"):
            mp3.export_mp3(self.archive, 2, self.out)

    def test_changed_audio_rejected_before_encoding(self):
        damaged = self.root / "damaged.zip"
        with ZipFile(self.archive) as original, ZipFile(damaged, "w") as modified:
            for name in original.namelist():
                data = original.read(name)
                if name == "002.wav":
                    data = data[:-1] + b"X"
                modified.writestr(name, data)
        with patch("mp3.subprocess.run") as run, self.assertRaisesRegex(ValueError, "оглавлению"):
            mp3.export_mp3(damaged, 2, self.out)
        run.assert_not_called()
        self.assertFalse(self.out.exists())

    def test_encoder_failure_preserves_previous_file(self):
        self.out.write_bytes(b"previous")
        with (
            patch("mp3.subprocess.run", side_effect=subprocess.CalledProcessError(1, "ffmpeg")),
            self.assertRaises(subprocess.CalledProcessError),
        ):
            mp3.export_mp3(self.archive, 2, self.out)
        self.assertEqual(self.out.read_bytes(), b"previous")
