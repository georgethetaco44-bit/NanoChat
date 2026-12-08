"""Unit and integration tests for the NanoChat offline Wikipedia builder pipeline."""

from __future__ import annotations

import bz2
import gzip
import json
import sqlite3
import sys
import tempfile
import unittest
import zlib
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

from build_from_hf import clean_hf_article, is_hf_disambiguation, build_from_hf
from build_wiki_db import build_wiki_db
from pageviews import aggregate_pageviews_to_tsv, load_pageviews
from query_wiki_db import inspect_info, read_article, search_db
from wikitext import (
    clean_wikitext,
    extract_internal_links,
    extract_redirect_target,
    is_disambiguation,
    is_excluded_list_title,
    is_stub,
    normalize_title,
)


def _long_body(topic_words: str, repeat: int = 40) -> str:
    para = (
        f"{topic_words} is an extensively studied topic in modern science and engineering. "
        "Researchers analyze its foundational principles, historical evolution, and practical "
        "applications across many disciplines."
    )
    return "\n\n".join([para] * repeat)


class WikiBuilderTests(unittest.TestCase):
    def test_wikitext_normalization_redirects_and_filters(self) -> None:
        self.assertEqual("albert einstein", normalize_title("  Albert_Einstein  "))
        self.assertEqual("Transistor", extract_redirect_target("#REDIRECT [[Transistor#History|transistor]]"))
        self.assertIsNone(extract_redirect_target("Normal article text."))

        self.assertTrue(is_disambiguation("Mercury (disambiguation)", "Mercury may refer to:"))
        self.assertTrue(is_disambiguation("Mercury", "{{disambiguation|geo}}"))
        self.assertFalse(is_disambiguation("Mercury (planet)", "Mercury is the closest planet."))

        self.assertTrue(is_stub("Short {{physics-stub}}", 50, min_words=250))
        self.assertTrue(is_stub("Longer {{bio-stub}}", 350, min_words=250))
        self.assertFalse(is_stub("Detailed text.", 350, min_words=250))

        self.assertTrue(is_excluded_list_title("List of minor planets: 1–1000"))
        self.assertFalse(is_excluded_list_title("List of Nobel laureates in Physics", exclude_all_lists=False))
        self.assertTrue(is_excluded_list_title("List of Nobel laureates in Physics", exclude_all_lists=True))

    def test_clean_wikitext_and_links(self) -> None:
        raw = """
{{Infobox scientist
| name = Ada Lovelace
| birth_date = {{birth date|1815|12|10}}
}}
<!-- comment should vanish -->
'''Ada Lovelace''' was an English mathematician.<ref name="bio">Some citation</ref>
She worked on [[Charles Babbage|Babbage's]] [[Analytical Engine]] for {{convert|10|years|months}} and
wrote {{nowrap|notes}} in {{lang|fr|français}}.
[[File:Ada.jpg|thumb|Portrait with [[nested link]]]]

{| class="wikitable"
| cell 1 || cell 2
|}

== Early life ==
She was educated in mathematics and [[logic]].

=== Education ===
She studied under [[Mary Somerville]].

== References ==
* Book 1
* Book 2
[[Category:English mathematicians]]
"""
        links = extract_internal_links(raw)
        self.assertIn("charles babbage", links)
        self.assertIn("analytical engine", links)
        self.assertIn("logic", links)
        self.assertNotIn("english mathematicians", links)

        clean, lead, sections, wc = clean_wikitext(raw)
        self.assertIn("Ada Lovelace was an English mathematician.", lead)
        self.assertIn("10 years", clean)
        self.assertIn("français", clean)
        self.assertNotIn("Infobox", clean)
        self.assertNotIn("wikitable", clean)
        self.assertNotIn("Some citation", clean)
        self.assertNotIn("Ada.jpg", clean)
        self.assertNotIn("Book 1", clean)
        self.assertEqual(["Early life", "Education"], sections)
        self.assertGreater(wc, 20)

    def test_pageviews_loader_formats(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp) / "pv.tsv.gz"
            raw_pv = Path(tmp) / "pageviews-raw.bz2"
            with bz2.open(raw_pv, "wt", encoding="utf-8") as fh:
                fh.write("en.wikipedia Albert_Einstein 736 desktop 120000 100\n")
                fh.write("en.wikipedia Albert_Einstein 736 mobile-web 80000 50\n")
                fh.write("en.wikipedia Special:Search 0 desktop 999999 10\n")
                fh.write("en Transistor 45000 1000\n")
                fh.write("fr.wikipedia Paris 50000 1000\n")

            loaded = load_pageviews(raw_pv)
            self.assertEqual(200_000, loaded["albert einstein"])
            self.assertEqual(45_000, loaded["transistor"])
            self.assertNotIn("paris", loaded)

            count = aggregate_pageviews_to_tsv(raw_pv, p)
            self.assertEqual(2, count)
            with gzip.open(p, "rt", encoding="utf-8") as fh:
                lines = fh.read().splitlines()
            self.assertEqual(["albert einstein\t200000", "transistor\t45000"], lines)
            self.assertEqual(200_000, load_pageviews(p)["albert einstein"])

    def test_end_to_end_single_stream_and_query(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            xml_path = root / "sample.xml"
            pv_path = root / "pv.tsv"
            db_path = root / "enwiki-nano.db"

            transistor_body = (
                "A '''transistor''' is a [[semiconductor]] device used to amplify or switch signals.\n\n"
                "== History ==\n"
                + _long_body("Bell Labs bipolar junction transistor MOSFET invention")
                + "\n\n== Operation ==\n"
                + _long_body("Base collector emitter voltage gain")
                + "\n\n== References ==\n* Ignore me"
            )
            einstein_body = (
                "'''Albert Einstein''' was a German-born theoretical physicist.\n\n"
                "== Relativity ==\n"
                + _long_body("General relativity photoelectric effect quantum mechanics")
            )
            stub_body = "Short article {{physics-stub}} with only a few words."
            dab_body = "Mercury may refer to:\n* [[Mercury (planet)]]\n{{disambiguation}}"

            xml_content = f"""<mediawiki xmlns="http://www.mediawiki.org/xml/export-0.10/">
  <page>
    <title>Talk:Transistor</title>
    <ns>1</ns>
    <id>999</id>
    <revision><text xml:space="preserve">Talk page should be ignored.</text></revision>
  </page>
  <page>
    <title>Transistor</title>
    <ns>0</ns>
    <id>101</id>
    <revision><text xml:space="preserve">{transistor_body}</text></revision>
  </page>
  <page>
    <title>BJT</title>
    <ns>0</ns>
    <id>102</id>
    <revision><text xml:space="preserve">#REDIRECT [[Transistors]]</text></revision>
  </page>
  <page>
    <title>Transistors</title>
    <ns>0</ns>
    <id>103</id>
    <revision><text xml:space="preserve">#REDIRECT [[Transistor]]</text></revision>
  </page>
  <page>
    <title>Albert Einstein</title>
    <ns>0</ns>
    <id>104</id>
    <revision><text xml:space="preserve">{einstein_body} See also [[BJT]] and [[Transistor]].</text></revision>
  </page>
  <page>
    <title>Tiny Stub</title>
    <ns>0</ns>
    <id>105</id>
    <revision><text xml:space="preserve">{stub_body}</text></revision>
  </page>
  <page>
    <title>Mercury</title>
    <ns>0</ns>
    <id>106</id>
    <revision><text xml:space="preserve">{dab_body}</text></revision>
  </page>
</mediawiki>"""
            xml_path.write_text(xml_content, encoding="utf-8")
            pv_path.write_text("transistor\t120000\nalbert einstein\t95000\n", encoding="utf-8")

            stats = build_wiki_db(
                dump_path=xml_path,
                output_path=db_path,
                pageviews_path=pv_path,
                target_articles=10,
                min_words=100,
                min_chars=300,
                fts_detail="full",
                workers=1,
            )
            self.assertEqual(2, stats["articles"])
            self.assertEqual(2, stats["redirects"])

            meta = inspect_info(db_path)
            self.assertEqual("1", meta["schema_version"])
            self.assertEqual("2", meta["article_count"])
            self.assertEqual("2", meta["redirect_count"])

            # Verify FTS5 stemmed search & redirect alias matching.
            hits, _ = search_db(db_path, "transistors bell", limit=5)
            self.assertTrue(hits)
            self.assertEqual("Transistor", hits[0]["title"])

            # Verify redirect resolution + section extraction + zlib body.
            page, _ = read_article(db_path, "BJT", section="Operation")
            self.assertIsNotNone(page)
            assert page is not None
            self.assertEqual("Transistor", page["title"])
            self.assertEqual("BJT", page["resolved_from"])
            self.assertEqual("Operation", page["section"])
            self.assertIn("Base collector emitter", page["content"])
            self.assertNotIn("Ignore me", page["content"])

    def test_multistream_parallel_build_and_resume(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            dump_path = root / "multi.xml.bz2"
            index_path = root / "multi-index.txt.bz2"
            db_path = root / "out" / "enwiki-nano.db"

            pages_block_1 = f"""
<page><title>Quantum mechanics</title><ns>0</ns><id>201</id><revision><text xml:space="preserve">Quantum mechanics is fundamental physics.

== Wave function ==
{_long_body("Schrodinger wave function superposition", 30)}</text></revision></page>
<page><title>QM</title><ns>0</ns><id>202</id><revision><text xml:space="preserve">#REDIRECT [[Quantum mechanics]]</text></revision></page>
""".encode("utf-8")
            pages_block_2 = f"""
<page><title>Apollo 11</title><ns>0</ns><id>301</id><revision><text xml:space="preserve">Apollo 11 landed humans on the Moon in 1969.

== Mission ==
{_long_body("Neil Armstrong Buzz Aldrin lunar module", 30)}</text></revision></page>
""".encode("utf-8")

            c1 = bz2.compress(pages_block_1)
            c2 = bz2.compress(pages_block_2)
            off1 = 0
            off2 = len(c1)
            dump_path.write_bytes(c1 + c2)

            idx_lines = (
                f"{off1}:201:Quantum mechanics\n"
                f"{off1}:202:QM\n"
                f"{off2}:301:Apollo 11\n"
            )
            index_path.write_bytes(bz2.compress(idx_lines.encode("utf-8")))

            stats = build_wiki_db(
                dump_path=dump_path,
                index_path=index_path,
                output_path=db_path,
                target_articles=10,
                min_words=100,
                min_chars=300,
                workers=2,
            )
            self.assertEqual(2, stats["articles"])
            self.assertEqual(1, stats["redirects"])

            # Verify resume reuses staging DB and produces valid final DB.
            resumed = build_wiki_db(
                dump_path=dump_path,
                index_path=index_path,
                output_path=db_path,
                target_articles=10,
                min_words=100,
                min_chars=300,
                workers=2,
                resume=True,
            )
            self.assertEqual(2, resumed["articles"])

            conn = sqlite3.connect(db_path)
            try:
                raw_zlib = conn.execute("SELECT body_zlib FROM articles WHERE id = 301").fetchone()[0]
                text = zlib.decompress(raw_zlib).decode("utf-8")
                self.assertIn("Neil Armstrong", text)
            finally:
                conn.close()


try:
    import pyarrow as pa  # type: ignore
    import pyarrow.parquet as pq  # type: ignore
except ImportError:
    pa = None  # type: ignore[assignment]
    pq = None  # type: ignore[assignment]


class HfBuilderTests(unittest.TestCase):
    def test_hf_cleaner_strips_title_promotes_headings_and_truncates_boilerplate(self) -> None:
        raw_text = (
            "Transistor\n\n"
            "A transistor is a semiconductor device used to amplify or switch electrical signals.\n\n"
            "History\n\n"
            + _long_body("Bell Labs bipolar junction transistor invention", 20)
            + "\n\nTypes\n\n"
            + _long_body("Field-effect transistor MOSFET gate source drain", 20)
            + "\n\nSee also\n\n"
            "Semiconductor\n\n"
            "References\n\n"
            "Bardeen, John (1948)."
        )
        res = clean_hf_article("Transistor", ["Transistors"], raw_text, min_words=100, min_chars=300)
        self.assertIsNotNone(res)
        assert res is not None
        clean_text, lead, sections, wc = res

        self.assertFalse(clean_text.startswith("Transistor\n"))
        self.assertTrue(lead.startswith("A transistor is a semiconductor device"))
        self.assertEqual(["History", "Types"], sections)
        self.assertIn("## History\n\n", clean_text)
        self.assertIn("## Types\n\n", clean_text)
        self.assertNotIn("See also", clean_text)
        self.assertNotIn("Bardeen, John", clean_text)
        self.assertGreater(wc, 200)

    def test_hf_cleaner_avoids_table_cell_heading_and_mid_table_notes_truncation(self) -> None:
        raw_text = (
            "Sample Band\n\n"
            + _long_body("Sample Band is a rock group formed in Seattle in 2010", 8)
            + "\n\nDiscography\n\n"
            "Year\n\nTitle\n\nNotes\n\nRef.\n\n2020\n\nFirst Album\n\n"
            + _long_body("Touring and critical reception of the debut album", 18)
            + "\n\nReferences\n\nRolling Stone (2021)."
        )
        res = clean_hf_article("Sample Band", [], raw_text, min_words=100, min_chars=300)
        self.assertIsNotNone(res)
        assert res is not None
        clean_text, _, sections, _ = res
        self.assertIn("Discography", sections)
        self.assertNotIn("Year", sections)
        self.assertNotIn("Ref.", sections)
        self.assertIn("Touring and critical reception", clean_text)
        self.assertNotIn("Rolling Stone (2021)", clean_text)

    def test_hf_disambiguation_and_list_filters(self) -> None:
        self.assertTrue(is_hf_disambiguation("Mercury (disambiguation)", [], "Mercury is a chemical element."))
        self.assertTrue(is_hf_disambiguation("Mercury", ["Mercury (disambiguation)"], "Mercury is a topic."))
        self.assertTrue(is_hf_disambiguation("Foo", [], "Foo may refer to: Bar or Baz."))
        self.assertTrue(is_hf_disambiguation("Foo", [], "In physics, Foo can refer to: something."))
        self.assertTrue(is_hf_disambiguation("Foo", [], "Foo most commonly refers to: X."))
        self.assertFalse(is_hf_disambiguation("Mercury (planet)", ["Planet Mercury"], "Mercury is the first planet."))

        self.assertIsNone(clean_hf_article("List of minor planets: 1–1000", [], _long_body("Asteroid", 40)))
        self.assertIsNone(clean_hf_article("Short", [], "Short\n\nToo short.", min_words=250, min_chars=1500))

    @unittest.skipIf(pa is None or pq is None, "pyarrow not installed in current Python environment")
    def test_hf_end_to_end_parquet_and_pageviews(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            shards_dir = root / "shards"
            shards_dir.mkdir()
            pv_db = root / "pageviews.sqlite"
            out_db = root / "enwiki-nano.db"

            rows = [
                {
                    "path": "Transistor",
                    "title": "Transistor",
                    "aliases": ["BJT", "Transistors"],
                    "text": (
                        "Transistor\n\n"
                        "A transistor is a semiconductor device used to amplify signals.\n\n"
                        "History\n\n"
                        + _long_body("Bell Labs invented the point-contact transistor", 25)
                        + "\n\nReferences\n\nIgnored citation."
                    ),
                },
                {
                    "path": "Apollo_11",
                    "title": "Apollo 11",
                    "aliases": ["First Moon landing"],
                    "text": (
                        "Apollo 11\n\n"
                        "Apollo 11 was the American spaceflight that first landed humans on the Moon.\n\n"
                        "Mission\n\n"
                        + _long_body("Neil Armstrong Buzz Aldrin Eagle lunar module", 25)
                    ),
                },
                {
                    "path": "Mercury",
                    "title": "Mercury",
                    "aliases": ["Mercury (disambiguation)"],
                    "text": "Mercury\n\n" + _long_body("Mercury may refer to:", 20),
                },
            ]
            table = pa.Table.from_pylist(rows)
            pq.write_table(table, shards_dir / "wiki_en_0000.parquet")

            conn = sqlite3.connect(pv_db)
            try:
                conn.execute("CREATE TABLE pages (title TEXT, views INTEGER)")
                conn.execute("INSERT INTO pages VALUES ('transistor', 50000)")
                conn.execute("INSERT INTO pages VALUES ('apollo_11', 150000)")
                conn.commit()
            finally:
                conn.close()

            stats = build_from_hf(
                shards_dir=shards_dir,
                output_path=out_db,
                pageviews_db=pv_db,
                target_articles=10,
                min_words=100,
                min_chars=300,
                fts_detail="full",
                workers=1,
                skip_download=True,
                resume=False,
            )
            self.assertEqual(2, stats["articles"])
            self.assertEqual(3, stats["redirects"])

            meta = inspect_info(out_db)
            self.assertEqual("1", meta["schema_version"])
            self.assertEqual("Ada0220/wikipedia-en-nopic-2026-06-clean", meta["source_dump"])

            hits, _ = search_db(out_db, "bell labs transistor", limit=5)
            self.assertTrue(hits)
            self.assertEqual("Transistor", hits[0]["title"])

            page, _ = read_article(out_db, "BJT", section="History")
            self.assertIsNotNone(page)
            assert page is not None
            self.assertEqual("Transistor", page["title"])
            self.assertEqual("BJT", page["resolved_from"])
            self.assertIn("Bell Labs", page["content"])
            self.assertNotIn("Ignored citation", page["content"])


if __name__ == "__main__":
    unittest.main()
