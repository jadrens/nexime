import gzip
import hashlib
import io
import sqlite3
import tempfile
import unittest
from contextlib import closing, redirect_stdout
from pathlib import Path
from unittest.mock import patch

import enrich_places_and_hotwords as enrich


SOURCE = """---
name: fixture
...
西安	xi an	900
西安	xia n	700
先安	xi an	800
先安	xi an	90
早餐	zao can	500
上海	shang hai	500
早	zao	100
""".encode()


def make_bundle(path: Path) -> None:
    db_path = path.with_suffix("")
    with closing(sqlite3.connect(db_path)) as conn, conn:
        conn.executescript("""
            CREATE TABLE base_words (
                py TEXT NOT NULL, rank INTEGER NOT NULL, word TEXT NOT NULL,
                weight INTEGER NOT NULL, syls TEXT NOT NULL, PRIMARY KEY (py, rank)
            ) WITHOUT ROWID;
            INSERT INTO base_words VALUES ('xian', 2, '西安', 120, 'xi an');
            INSERT INTO base_words VALUES ('shanghai', 33, '伤害', 400, 'shang hai');
            CREATE TABLE next_words (prev TEXT, word TEXT);
            INSERT INTO next_words VALUES ('吃', '早餐');
        """)
    path.write_bytes(gzip.compress(db_path.read_bytes()))


class EnrichBundleTest(unittest.TestCase):
    def test_appends_missing_pronunciations_without_replacing_existing_rows(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            input_path = root / "input.sqlite.gz"
            output_path = root / "output.sqlite.gz"
            make_bundle(input_path)
            original = input_path.read_bytes()

            def run(input_bundle, output_bundle):
                stdout = io.StringIO()
                with (
                    patch.object(enrich, "PINYIN_SIMP_SHA256", hashlib.sha256(SOURCE).hexdigest()),
                    patch.object(enrich.urllib.request, "urlopen", return_value=io.BytesIO(SOURCE)),
                    redirect_stdout(stdout),
                ):
                    enrich.main(["--input", str(input_bundle), "--output", str(output_bundle)])
                return stdout.getvalue()

            summary = run(input_path, output_path)
            self.assertIn("Rime Pinyin Simp (Apache-2.0): +3 entries", summary)
            self.assertIn("base_words: 2 -> 5 entries", summary)
            self.assertEqual(input_path.read_bytes(), original)

            db_path = root / "result.sqlite"
            db_path.write_bytes(gzip.decompress(output_path.read_bytes()))
            with closing(sqlite3.connect(db_path)) as conn:
                self.assertEqual(conn.execute("PRAGMA integrity_check").fetchall(), [("ok",)])
                self.assertEqual(
                    conn.execute("SELECT * FROM base_words ORDER BY py, rank").fetchall(),
                    [
                        ("shanghai", 33, "伤害", 400, "shang hai"),
                        ("xian", 2, "西安", 120, "xi an"),
                        ("xian", 3, "先安", 120, "xi an"),
                        ("xian", 4, "西安", 120, "xia n"),
                        ("zaocan", 0, "早餐", 500, "zao can"),
                    ],
                )
                self.assertEqual(conn.execute("SELECT * FROM next_words").fetchall(), [("吃", "早餐")])

            repeated = root / "repeated.sqlite.gz"
            self.assertIn("+0 entries", run(output_path, repeated))
            self.assertEqual(gzip.decompress(repeated.read_bytes()), db_path.read_bytes())

    def test_checksum_failure_preserves_output(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            input_path = root / "input.sqlite.gz"
            output_path = root / "output.sqlite.gz"
            make_bundle(input_path)
            output_path.write_bytes(b"existing output")
            with patch.object(enrich.urllib.request, "urlopen", return_value=io.BytesIO(SOURCE)):
                with self.assertRaisesRegex(ValueError, "SHA-256 mismatch"):
                    enrich.enrich_bundle(input_path, output_path)
            self.assertEqual(output_path.read_bytes(), b"existing output")
