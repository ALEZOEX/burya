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
        self.mobile = self.root / "mobile"
        self.out = self.root / "chapter.mp3"
        self.folder = self.root / "built"
        with redirect_stdout(io.StringIO()):
            book.compile_book(source, self.folder, "aidar", {1})

    @unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "requires FFmpeg")
    def test_decoded_length_and_tags(self):
        mp3.export_mp3(self.folder, 2, self.out, album="Путешествие", author="Автор")
        probe = subprocess.check_output(
            ["ffprobe", "-v", "error", "-of", "json", "-show_format", "-show_streams", self.out]
        )
        info = json.loads(probe)
        tags = info["format"]["tags"]
        self.assertEqual(tags["title"], "Глава 2. Дорога домой")
        self.assertEqual(tags["album"], "Путешествие")
        self.assertEqual(tags["artist"], "Автор")
        self.assertEqual(tags["track"], "2")
        audio = info["streams"][0]
        self.assertEqual(audio["codec_name"], "mp3")
        self.assertEqual(audio["channels"], 1)
        self.assertEqual(audio["sample_rate"], "48000")
        self.assertEqual(audio["bit_rate"], "64000")
        self.assertIn(b"Info", self.out.read_bytes()[:1024])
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
        for n in (0, 1, 3, True, 2.0):
            with self.subTest(number=n), self.assertRaises(ValueError):
                mp3.export_mp3(self.folder, n, self.out)
        with self.assertRaisesRegex(ValueError, "mp3"):
            mp3.export_mp3(self.folder, 2, self.folder)
        self.assertFalse(self.out.exists())
        self.out.symlink_to(self.folder)
        with self.assertRaisesRegex(ValueError, "mp3"):
            mp3.export_mp3(self.folder, 2, self.out)

    def test_changed_audio_rejected_before_encoding(self):
        damaged = self.folder / "002.wav"
        damaged.write_bytes(damaged.read_bytes()[:-1] + b"X")
        with patch("mp3.subprocess.run") as run, self.assertRaisesRegex(ValueError, "оглавлению"):
            mp3.export_mp3(self.folder, 2, self.out)
        run.assert_not_called()
        self.assertFalse(self.out.exists())

    def test_encoder_failure_preserves_previous_file(self):
        self.out.write_bytes(b"previous")
        with (
            patch("mp3.subprocess.run", side_effect=subprocess.CalledProcessError(1, "ffmpeg")),
            self.assertRaises(subprocess.CalledProcessError),
        ):
            mp3.export_mp3(self.folder, 2, self.out)
        self.assertEqual(self.out.read_bytes(), b"previous")

    @unittest.skipUnless(shutil.which("ffmpeg"), "requires FFmpeg")
    def test_phone_directory_only_publishes_reviewed_files(self):
        source = self.folder / "book.json"
        raw = json.loads(source.read_text())
        raw["notes"] = "правки редактора"
        raw["chapters"][0]["hidden"] = "неизвестный персонаж"
        (self.folder / "private.json").write_text("private")
        source.write_text(json.dumps(raw))
        mp3.export_catalogue(self.folder, self.mobile, album="Путешествие", author="Автор")
        files = {p.name for p in self.mobile.iterdir()}
        self.assertEqual(files, {"book.json", "001.txt", "002.txt", "002.mp3"})
        self.assertEqual(json.loads(source.read_text()), raw)
        data = json.loads((self.mobile / "book.json").read_text())
        self.assertNotIn("notes", data)
        self.assertNotIn("hidden", data["chapters"][0])
        for kind in ("text", "audio"):
            for row in data["chapters"]:
                if kind == "audio" and row["number"] == 1:
                    self.assertNotIn("audioFormat", row)
                    self.assertEqual(row["audioBytes"], 0)
                    self.assertEqual(row["audioSha256"], "")
                    continue
                ext = "txt" if kind == "text" else row["audioFormat"]
                media = self.mobile / f"{row['number']:03}.{ext}"
                self.assertEqual(row[kind + "Bytes"], media.stat().st_size)
                self.assertEqual(row[kind + "Sha256"], book.digest_for(media))
                self.assertEqual(row[kind + "Key"], book.digest_for(media)[:16])
        self.assertEqual(data["chapters"][1]["audioFormat"], "mp3")
        self.assertEqual(data["chapters"][1]["durationMs"], raw["chapters"][1]["durationMs"])
        self.assertNotEqual(data["chapters"][1]["audioKey"], raw["chapters"][1]["audioKey"])
        before = {p.name: p.read_bytes() for p in self.mobile.iterdir()}
        with (
            patch("mp3.subprocess.run", side_effect=subprocess.CalledProcessError(1, "ffmpeg")),
            self.assertRaises(subprocess.CalledProcessError),
        ):
            mp3.export_catalogue(self.folder, self.mobile)
        self.assertEqual(before, {p.name: p.read_bytes() for p in self.mobile.iterdir()})
        damaged = self.folder / "001.txt"
        damaged.write_bytes(b"x" * damaged.stat().st_size)
        with self.assertRaisesRegex(ValueError, "оглавлению"):
            mp3.export_catalogue(self.folder, self.mobile)
        self.assertEqual(before, {p.name: p.read_bytes() for p in self.mobile.iterdir()})

    def test_unprepared_or_nested_destination_is_preserved(self):
        self.mobile.mkdir()
        notes = self.mobile / "notes.txt"
        notes.write_text("keep")
        for dest in (self.folder, self.root, self.folder / "catalogue", self.mobile):
            with self.subTest(dest=dest), self.assertRaises(ValueError):
                mp3.export_catalogue(self.folder, dest)
        self.assertEqual(notes.read_text(), "keep")

    def test_modified_catalogue_file_is_never_discarded(self):
        self.write_silent_source()
        mp3.export_catalogue(self.folder, self.mobile)
        changed = self.mobile / "002.txt"
        changed.write_text("Ручная правка.")
        with self.assertRaisesRegex(ValueError, "изменённый"):
            mp3.export_catalogue(self.folder, self.mobile)
        self.assertEqual(changed.read_text(), "Ручная правка.")

    def test_bool_is_not_a_chapter_number(self):
        self.write_silent_source()
        index = self.folder / "book.json"
        data = json.loads(index.read_bytes())
        data["chapters"][0]["number"] = True
        index.write_text(json.dumps(data))
        with self.assertRaisesRegex(ValueError, "нумерация"):
            mp3.export_catalogue(self.folder, self.mobile)

    def test_book_labels_reach_the_reader_without_private_fields(self):
        source = self.root / "source" / "book.json"
        data = json.loads(source.read_bytes())
        data.update(title="Путешествие", author="Автор", sources=["private"])
        source.write_text(json.dumps(data))
        self.write_silent_source()
        result = mp3.export_catalogue(self.folder, self.mobile)
        self.assertEqual(result["title"], "Путешествие")
        self.assertEqual(result["author"], "Автор")
        self.assertNotIn("sources", result)
        for value in ("", " ", "Строка\nСтрока", "я" * 201, 13, None):
            data["author"] = value
            source.write_text(json.dumps(data))
            with self.subTest(author=value), self.assertRaisesRegex(ValueError, "author"):
                self.write_silent_source()

    def test_reject_symlinked_asset_even_if_hash_matches(self):
        actual = self.folder / "001.txt"
        external = self.root / "external.txt"
        actual.rename(external)
        actual.symlink_to(external)
        with self.assertRaisesRegex(ValueError, "оглавлению"):
            mp3.export_catalogue(self.folder, self.mobile)
        self.assertFalse(self.mobile.exists())

    def test_text_only_chapters_and_stale_audio(self):
        self.write_silent_source()
        with patch("mp3.subprocess.run") as run:
            result = mp3.export_catalogue(self.folder, self.mobile)
            self.assertEqual(0, result["chapters"][1]["durationMs"])
            self.assertEqual(
                {p.name for p in self.mobile.iterdir()}, {"book.json", "001.txt", "002.txt"}
            )
            run.assert_not_called()
            (self.mobile / "003.txt").write_text("private")
            with self.assertRaisesRegex(ValueError, "посторонние"):
                mp3.export_catalogue(self.folder, self.mobile)

    def write_silent_source(self):
        with redirect_stdout(io.StringIO()):
            book.compile_book(self.root / "source", self.folder, "aidar", {1, 2})

    @unittest.skipUnless(shutil.which("ffmpeg"), "requires FFmpeg")
    def test_new_edition_drops_only_replaced_audio(self):
        mp3.export_catalogue(self.folder, self.mobile)
        self.assertTrue((self.mobile / "002.mp3").is_file())
        self.write_silent_source()
        mp3.export_catalogue(self.folder, self.mobile)
        self.assertFalse((self.mobile / "002.mp3").exists())
        self.assertEqual(
            (self.mobile / "002.txt").read_bytes(), (self.folder / "002.txt").read_bytes()
        )
