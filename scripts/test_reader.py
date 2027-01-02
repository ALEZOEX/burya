import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from zipfile import ZipFile

import reader


class ReaderTests(unittest.TestCase):
    def setUp(self):
        temporary = TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name)
        self.source = self.root / "source"
        self.source.mkdir()
        self.meta = dict(title="Книга", author="Автор", titles=["Начало", "Конец"])
        (self.source / "book.json").write_text(json.dumps(self.meta), "utf-8")
        (self.source / "001.txt").write_text("Первый текст\n", "utf-8")
        (self.source / "002.txt").write_text("Второй текст\n", "utf-8")
        self.edition = self.root / "reader"
        self.book = reader.build(self.source, self.edition, 1, None)

    def test_revision_reuses_only_unchanged_files(self):
        (self.source / "002.txt").write_text("Другой текст\n", "utf-8")
        second = reader.build(self.source, self.root / "new", 2, self.edition / "reader.json")
        self.assertEqual(["001.txt", "002-r2.txt"], [c["file"] for c in second["chapters"]])
        self.assertEqual(self.book, reader.verify(self.edition))
        self.assertEqual(second, reader.verify(self.root / "new"))
        with self.assertRaises(ValueError):
            reader.build(self.source, self.root / "old", 1, self.edition / "reader.json")

    def test_incomplete_edition_or_wrong_destination(self):
        with self.assertRaises(ValueError):
            reader.build(self.source, self.edition, 1, None)
        self.meta["titles"].pop()
        (self.source / "book.json").write_text(json.dumps(self.meta), "utf-8")
        with self.assertRaises(ValueError):
            reader.build(self.source, self.root / "missing", 2, self.edition / "reader.json")

    def test_unrelated_files_symlinks_and_corruption_are_refused(self):
        extra = self.edition / "notes.md"
        extra.write_text("Черновик", "utf-8")
        with self.assertRaises(ValueError):
            reader.verify(self.edition)
        extra.unlink()
        chapter = self.edition / "001.txt"
        chapter.unlink()
        chapter.symlink_to(self.source / chapter.name)
        with self.assertRaises(ValueError):
            reader.verify(self.edition)
        chapter.unlink()
        chapter.write_text("Другой текст\n", "utf-8")
        with self.assertRaises(ValueError):
            reader.verify(self.edition)

    def test_only_explicit_verified_edition_can_be_signed(self):
        apk = self.root / "test.apk"
        with ZipFile(apk, "w") as archive:
            archive.writestr("classes.dex", "sample")
            archive.writestr("assets/dexopt/baseline.prof", "test")
            for file in self.edition.iterdir():
                archive.write(file, "assets/" + file.name)
        reader.check_apk(apk, self.edition)
        with self.assertRaises(ValueError):
            reader.check_apk(apk, None)
        with ZipFile(apk, "a") as archive:
            archive.writestr("assets/debug.json", "test")
        with self.assertRaises(ValueError):
            reader.check_apk(apk, self.edition)

    def test_missing_text_and_unexpected_metadata(self):
        apk = self.root / "test.apk"
        with ZipFile(apk, "w") as archive:
            archive.writestr("classes.dex", "sample")
        reader.check_apk(apk, None)
        with self.assertRaises(ValueError):
            reader.check_apk(apk, self.edition)
        self.book["chapters"][0]["comment"] = "test"
        (self.edition / "reader.json").write_text(json.dumps(self.book), "utf-8")
        with self.assertRaises(ValueError):
            reader.verify(self.edition)


if __name__ == "__main__":
    unittest.main()
