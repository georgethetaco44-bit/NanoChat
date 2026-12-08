#!/usr/bin/env python3
"""
Builds the offline English Wikipedia SQLite FTS5 database (`enwiki-nano.db`)
conforming to NanoChat's schema_version = 1 contract.

Supports both parallel multistream `.xml.bz2` + index builds and single-stream
`.xml` / `.xml.bz2` / `.xml.gz` / `.xml.zst` dumps.
"""

from __future__ import annotations

import argparse
import bz2
import gzip
import io
import json
import math
import multiprocessing as mp
import os
import sqlite3
import sys
import time
import zlib
from collections import defaultdict
from datetime import datetime, timezone
from pathlib import Path
from typing import Iterable, Iterator

try:
    from lxml import etree as ET  # type: ignore
    HAS_LXML = True
except ImportError:
    import xml.etree.ElementTree as ET  # type: ignore
    HAS_LXML = False

from pageviews import load_pageviews
from wikitext import (
    clean_wikitext,
    extract_internal_links,
    extract_redirect_target,
    is_disambiguation,
    is_excluded_list_title,
    is_stub,
    normalize_title,
)

SCHEMA_VERSION = "1"
DEFAULT_TARGET_ARTICLES = 325_000
DEFAULT_MIN_WORDS = 250
DEFAULT_MIN_CHARS = 1_500
DEFAULT_MAX_FTS_BODY_CHARS = 24_000
DEFAULT_MAX_REDIRECTS_PER_ARTICLE = 25
DEFAULT_LEAD_MAX_CHARS = 600


def _local_tag(tag: str) -> str:
    if "}" in tag:
        return tag.rsplit("}", 1)[1]
    return tag


def _parse_pages_from_bytes(xml_bytes: bytes) -> Iterator[tuple[int, int, str, str]]:
    """Yields `(page_id, ns, title, wikitext)` from XML bytes."""
    wrapped = xml_bytes
    if not xml_bytes.lstrip().startswith(b"<mediawiki"):
        wrapped = b"<mediawiki>" + xml_bytes + b"</mediawiki>"

    bio = io.BytesIO(wrapped)
    if HAS_LXML:
        context = ET.iterparse(bio, events=("end",), recover=True)
    else:
        context = ET.iterparse(bio, events=("end",))

    for _, elem in context:
        if _local_tag(elem.tag) != "page":
            continue
        page_id = 0
        ns = -1
        title = ""
        text = ""
        for child in elem:
            ctag = _local_tag(child.tag)
            if ctag == "id" and page_id == 0 and child.text:
                try:
                    page_id = int(child.text)
                except ValueError:
                    page_id = 0
            elif ctag == "ns" and child.text is not None:
                try:
                    ns = int(child.text)
                except ValueError:
                    ns = -1
            elif ctag == "title" and child.text is not None:
                title = child.text
            elif ctag == "revision":
                for rchild in child:
                    if _local_tag(rchild.tag) == "text" and rchild.text is not None:
                        text = rchild.text
                        break
        elem.clear()
        if page_id > 0 and title:
            yield page_id, ns, title, text


def _open_xml_stream(dump_path: Path) -> io.BufferedReader | io.RawIOBase:
    suffix = dump_path.suffix.lower()
    if suffix == ".bz2":
        return bz2.BZ2File(dump_path, "rb")
    if suffix == ".gz":
        return gzip.GzipFile(dump_path, "rb")
    if suffix == ".zst":
        try:
            import zstandard  # type: ignore
        except ImportError as exc:
            raise RuntimeError("zstandard package is required to read .zst dumps") from exc
        fh = dump_path.open("rb")
        dctx = zstandard.ZstdDecompressor()
        return dctx.stream_reader(fh)  # type: ignore[return-value]
    return dump_path.open("rb")


def _iter_single_stream_pages(dump_path: Path) -> Iterator[tuple[int, int, str, str]]:
    """Streaming XML parser for single-stream Wikipedia dumps."""
    with _open_xml_stream(dump_path) as stream:
        if HAS_LXML:
            context = ET.iterparse(stream, events=("end",), recover=True)
        else:
            context = ET.iterparse(stream, events=("end",))
        for _, elem in context:
            if _local_tag(elem.tag) != "page":
                continue
            page_id = 0
            ns = -1
            title = ""
            text = ""
            for child in elem:
                ctag = _local_tag(child.tag)
                if ctag == "id" and page_id == 0 and child.text:
                    try:
                        page_id = int(child.text)
                    except ValueError:
                        page_id = 0
                elif ctag == "ns" and child.text is not None:
                    try:
                        ns = int(child.text)
                    except ValueError:
                        ns = -1
                elif ctag == "title" and child.text is not None:
                    title = child.text
                elif ctag == "revision":
                    for rchild in child:
                        if _local_tag(rchild.tag) == "text" and rchild.text is not None:
                            text = rchild.text
                            break
            elem.clear()
            if page_id > 0 and title:
                yield page_id, ns, title, text


def _load_multistream_index(index_path: Path, dump_size: int) -> tuple[list[tuple[int, int]], dict[int, int]]:
    """
    Parses `pages-articles-multistream-index.txt(.bz2)`.

    Returns:
    - `blocks`: sorted list of `(start_offset, end_offset)` byte spans in the multistream `.bz2`
    - `page_to_block_offset`: `page_id -> start_offset`
    """
    opener = bz2.open if index_path.suffix.lower() == ".bz2" else open
    offsets_set: set[int] = set()
    page_to_offset: dict[int, int] = {}
    with opener(index_path, "rt", encoding="utf-8", errors="replace") as fh:
        for line in fh:
            line = line.rstrip("\r\n")
            if not line:
                continue
            parts = line.split(":", 2)
            if len(parts) < 3:
                continue
            try:
                offset = int(parts[0])
                page_id = int(parts[1])
            except ValueError:
                continue
            offsets_set.add(offset)
            page_to_offset[page_id] = offset

    sorted_offsets = sorted(offsets_set)
    blocks: list[tuple[int, int]] = []
    for i, start in enumerate(sorted_offsets):
        end = sorted_offsets[i + 1] if i + 1 < len(sorted_offsets) else dump_size
        if end > start:
            blocks.append((start, end))
    return blocks, page_to_offset


def _evaluate_page_pass1(
    page_id: int,
    ns: int,
    title: str,
    text: str,
    min_words: int,
    min_chars: int,
    exclude_all_lists: bool,
) -> tuple[
    tuple[str, str, str] | None,
    tuple[int, str, str, int] | None,
    list[str],
]:
    """
    Evaluates a single Wikipedia page for Pass 1.

    Returns `(redirect_tuple, article_candidate_tuple, internal_link_targets)`.
    """
    if ns != 0 or not text:
        return None, None, []

    redirect_target = extract_redirect_target(text)
    if redirect_target is not None:
        norm_src = normalize_title(title)
        norm_dst = normalize_title(redirect_target)
        if norm_src and norm_dst and norm_src != norm_dst:
            return (norm_src, title.strip(), norm_dst), None, [norm_dst]
        return None, None, []

    links = extract_internal_links(text)
    if len(text) < min_chars:
        return None, None, links
    if is_disambiguation(title, text) or is_excluded_list_title(title, exclude_all_lists):
        return None, None, links

    clean_text, _, _, word_count = clean_wikitext(text)
    if len(clean_text) < min_chars or is_stub(text, word_count, min_words=min_words):
        return None, None, links

    norm_title = normalize_title(title)
    if not norm_title:
        return None, None, links
    return None, (page_id, title.strip(), norm_title, word_count), links


def _pass1_worker(task: tuple[str, list[tuple[int, int]], int, int, bool]) -> tuple[
    list[tuple[str, str, str]],
    list[tuple[int, str, str, int]],
    dict[str, int],
]:
    dump_path_str, spans, min_words, min_chars, exclude_all_lists = task
    redirects: list[tuple[str, str, str]] = []
    articles: list[tuple[int, str, str, int]] = []
    in_links: dict[str, int] = {}

    with open(dump_path_str, "rb") as fh:
        for start, end in spans:
            fh.seek(start)
            compressed = fh.read(end - start)
            if not compressed:
                continue
            try:
                raw_xml = bz2.decompress(compressed)
            except Exception:
                continue
            for page_id, ns, title, text in _parse_pages_from_bytes(raw_xml):
                redir, art, links = _evaluate_page_pass1(
                    page_id, ns, title, text, min_words, min_chars, exclude_all_lists
                )
                if redir is not None:
                    redirects.append(redir)
                if art is not None:
                    articles.append(art)
                for target in links:
                    in_links[target] = in_links.get(target, 0) + 1
    return redirects, articles, in_links


def _pass2_worker(
    task: tuple[
        str,
        list[tuple[int, int]],
        dict[int, tuple[str, float, list[str]]],
        int,
        int,
    ]
) -> list[tuple[int, str, str, str, str, bytes, int, float, str, str, str]]:
    """
    Returns rows ready for insertion into `articles` and `articles_fts`:
    `(id, title, normalized_title, lead, sections_json, body_zlib, word_count, popularity, aliases, headings_str, fts_body)`
    """
    dump_path_str, spans, selected_map, max_fts_body_chars, lead_max_chars = task
    rows: list[tuple[int, str, str, str, str, bytes, int, float, str, str, str]] = []

    with open(dump_path_str, "rb") as fh:
        for start, end in spans:
            fh.seek(start)
            compressed = fh.read(end - start)
            if not compressed:
                continue
            try:
                raw_xml = bz2.decompress(compressed)
            except Exception:
                continue
            for page_id, ns, title, text in _parse_pages_from_bytes(raw_xml):
                if ns != 0 or page_id not in selected_map:
                    continue
                norm_title, popularity, aliases = selected_map[page_id]
                clean_text, lead, sections, word_count = clean_wikitext(text, lead_max_chars=lead_max_chars)
                if not clean_text:
                    continue
                body_zlib = zlib.compress(clean_text.encode("utf-8"), level=6)
                sections_json = json.dumps(sections, ensure_ascii=False)
                headings_str = " ".join(sections)
                aliases_str = " ".join(aliases)
                fts_body = clean_text[:max_fts_body_chars]
                rows.append((
                    page_id,
                    title.strip(),
                    norm_title,
                    lead,
                    sections_json,
                    body_zlib,
                    word_count,
                    popularity,
                    aliases_str,
                    headings_str,
                    fts_body,
                ))
    return rows


def _resolve_redirect_target(
    norm_title: str,
    redirects: dict[str, tuple[str, str]],
    max_depth: int = 2,
) -> str | None:
    cur = norm_title
    seen: set[str] = {cur}
    for _ in range(max_depth):
        entry = redirects.get(cur)
        if entry is None:
            return cur if cur != norm_title else None
        nxt = entry[1]
        if nxt in seen:
            return None
        seen.add(nxt)
        cur = nxt
    return cur


def _run_pass1(
    dump_path: Path,
    index_path: Path | None,
    pageviews: dict[str, int] | None,
    target_articles: int,
    min_words: int,
    min_chars: int,
    exclude_all_lists: bool,
    max_redirects_per_article: int,
    workers: int,
) -> tuple[
    list[tuple[int, str, str, float]],
    list[tuple[str, str, int]],
    dict[int, int] | None,
]:
    """
    Runs Pass 1: filters candidates, counts backlinks, resolves redirects, ranks top N,
    and returns `(selected_articles, selected_redirects, page_to_offset)`.
    """
    t0 = time.monotonic()
    redirects: dict[str, tuple[str, str]] = {}
    candidates: dict[str, tuple[int, str, int]] = {}  # norm_title -> (page_id, title, word_count)
    in_links: dict[str, int] = {}
    page_to_offset: dict[int, int] | None = None

    if index_path is not None:
        dump_size = dump_path.stat().st_size
        blocks, page_to_offset = _load_multistream_index(index_path, dump_size)
        chunk_size = max(1, min(24, len(blocks) // max(1, workers * 4) or 1))
        tasks = [
            (str(dump_path), blocks[i : i + chunk_size], min_words, min_chars, exclude_all_lists)
            for i in range(0, len(blocks), chunk_size)
        ]
        print(f"[Pass 1] Multistream mode: {len(blocks):,} blocks across {workers} worker(s)...")
        if workers <= 1 or len(tasks) <= 1:
            results = (_pass1_worker(t) for t in tasks)
            for idx, (r_list, a_list, links_map) in enumerate(results, 1):
                for src, disp, dst in r_list:
                    redirects[src] = (disp, dst)
                for pid, title, norm, words in a_list:
                    candidates.setdefault(norm, (pid, title, words))
                for target, cnt in links_map.items():
                    in_links[target] = in_links.get(target, 0) + cnt
                if idx % 200 == 0 or idx == len(tasks):
                    print(f"  Pass 1 batches: {idx}/{len(tasks)} | candidates={len(candidates):,} | redirects={len(redirects):,}")
        else:
            with mp.Pool(processes=workers) as pool:
                for idx, (r_list, a_list, links_map) in enumerate(pool.imap_unordered(_pass1_worker, tasks), 1):
                    for src, disp, dst in r_list:
                        redirects[src] = (disp, dst)
                    for pid, title, norm, words in a_list:
                        candidates.setdefault(norm, (pid, title, words))
                    for target, cnt in links_map.items():
                        in_links[target] = in_links.get(target, 0) + cnt
                    if idx % 200 == 0 or idx == len(tasks):
                        print(f"  Pass 1 batches: {idx}/{len(tasks)} | candidates={len(candidates):,} | redirects={len(redirects):,}")
    else:
        print(f"[Pass 1] Single-stream mode: scanning {dump_path.name}...")
        scanned = 0
        for page_id, ns, title, text in _iter_single_stream_pages(dump_path):
            scanned += 1
            redir, art, links = _evaluate_page_pass1(
                page_id, ns, title, text, min_words, min_chars, exclude_all_lists
            )
            if redir is not None:
                redirects[redir[0]] = (redir[1], redir[2])
            if art is not None:
                candidates.setdefault(art[2], (art[0], art[1], art[3]))
            for target in links:
                in_links[target] = in_links.get(target, 0) + 1
            if scanned % 100_000 == 0:
                print(f"  Scanned {scanned:,} pages | candidates={len(candidates):,} | redirects={len(redirects):,}")

    print(f"[Pass 1] Scan complete in {time.monotonic() - t0:.1f}s: {len(candidates):,} eligible articles, {len(redirects):,} redirects.")

    # Credit backlinks pointing to redirects onto their canonical targets (depth <= 2).
    resolved_redirects: list[tuple[str, str, str]] = []
    for src_norm, (disp_title, _) in redirects.items():
        canonical = _resolve_redirect_target(src_norm, redirects, max_depth=2)
        if canonical and canonical in candidates:
            resolved_redirects.append((src_norm, disp_title, canonical))
            extra_links = in_links.get(src_norm, 0)
            if extra_links:
                in_links[canonical] = in_links.get(canonical, 0) + extra_links

    # Score and select top `target_articles`.
    scored: list[tuple[float, int, str, str]] = []
    has_pv = bool(pageviews)
    for norm_title, (pid, title, words) in candidates.items():
        bl = in_links.get(norm_title, 0)
        len_term = math.log1p(min(words, 5000))
        if has_pv:
            pv = pageviews.get(norm_title, 0)  # type: ignore[union-attr]
            score = 0.65 * math.log1p(pv) + 0.25 * math.log1p(bl) + 0.10 * len_term
        else:
            score = 0.75 * math.log1p(bl) + 0.25 * len_term
        scored.append((score, pid, title, norm_title))

    scored.sort(key=lambda item: (-item[0], item[1]))
    top = scored[:target_articles]

    if not top:
        return [], [], page_to_offset

    max_score = top[0][0]
    min_score = top[-1][0]
    span = max_score - min_score

    selected_articles: list[tuple[int, str, str, float]] = []
    selected_norm_to_id: dict[str, int] = {}
    for score, pid, title, norm_title in top:
        popularity = 1.0 if span <= 1e-12 else max(0.0, min(1.0, (score - min_score) / span))
        selected_articles.append((pid, title, norm_title, popularity))
        selected_norm_to_id[norm_title] = pid

    # Group and cap redirects per selected article.
    redirects_by_article: dict[int, list[tuple[str, str]]] = defaultdict(list)
    for src_norm, disp_title, canonical_norm in resolved_redirects:
        aid = selected_norm_to_id.get(canonical_norm)
        if aid is not None and src_norm != canonical_norm:
            redirects_by_article[aid].append((src_norm, disp_title))

    selected_redirects: list[tuple[str, str, int]] = []
    for aid, items in redirects_by_article.items():
        # Prefer shorter / cleaner redirect display titles first.
        items.sort(key=lambda pair: (len(pair[1]), pair[0]))
        for src_norm, disp_title in items[:max_redirects_per_article]:
            selected_redirects.append((src_norm, disp_title, aid))

    print(
        f"[Pass 1] Selected {len(selected_articles):,} articles and {len(selected_redirects):,} redirects "
        f"(total Pass 1: {time.monotonic() - t0:.1f}s)."
    )
    return selected_articles, selected_redirects, page_to_offset


def _save_staging(
    staging_path: Path,
    selected_articles: list[tuple[int, str, str, float]],
    selected_redirects: list[tuple[str, str, int]],
    config_sig: str,
) -> None:
    tmp = staging_path.with_suffix(".db.tmp")
    if tmp.exists():
        tmp.unlink()
    conn = sqlite3.connect(tmp)
    try:
        conn.execute("PRAGMA journal_mode = OFF")
        conn.execute("PRAGMA synchronous = OFF")
        conn.execute("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
        conn.execute(
            "CREATE TABLE selected_articles (id INTEGER PRIMARY KEY, title TEXT NOT NULL, normalized_title TEXT NOT NULL, popularity REAL NOT NULL)"
        )
        conn.execute(
            "CREATE TABLE selected_redirects (normalized_title TEXT PRIMARY KEY, display_title TEXT NOT NULL, article_id INTEGER NOT NULL)"
        )
        conn.executemany("INSERT INTO selected_articles VALUES (?, ?, ?, ?)", selected_articles)
        conn.executemany("INSERT OR IGNORE INTO selected_redirects VALUES (?, ?, ?)", selected_redirects)
        conn.execute("INSERT INTO meta VALUES ('config_sig', ?)", (config_sig,))
        conn.execute("INSERT INTO meta VALUES ('pass1_done', '1')")
        conn.commit()
    finally:
        conn.close()
    os.replace(tmp, staging_path)


def _load_staging(
    staging_path: Path,
    config_sig: str,
) -> tuple[list[tuple[int, str, str, float]], list[tuple[str, str, int]]] | None:
    if not staging_path.is_file():
        return None
    conn = sqlite3.connect(staging_path)
    try:
        meta = dict(conn.execute("SELECT key, value FROM meta").fetchall())
        if meta.get("pass1_done") != "1" or meta.get("config_sig") != config_sig:
            return None
        articles = conn.execute(
            "SELECT id, title, normalized_title, popularity FROM selected_articles"
        ).fetchall()
        redirects = conn.execute(
            "SELECT normalized_title, display_title, article_id FROM selected_redirects"
        ).fetchall()
        return articles, redirects
    except Exception:
        return None
    finally:
        conn.close()


def _create_output_schema(conn: sqlite3.Connection, fts_detail: str) -> None:
    conn.execute("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
    conn.execute(
        """
        CREATE TABLE articles (
            id INTEGER PRIMARY KEY,
            title TEXT NOT NULL,
            normalized_title TEXT NOT NULL,
            lead TEXT NOT NULL,
            sections TEXT NOT NULL,
            body_zlib BLOB NOT NULL,
            word_count INTEGER NOT NULL,
            popularity REAL NOT NULL DEFAULT 0.0
        )
        """
    )
    conn.execute("CREATE UNIQUE INDEX idx_articles_norm_title ON articles(normalized_title)")
    conn.execute(
        """
        CREATE TABLE redirects (
            normalized_title TEXT PRIMARY KEY,
            display_title TEXT NOT NULL,
            article_id INTEGER NOT NULL
        )
        """
    )
    conn.execute("CREATE INDEX idx_redirects_article_id ON redirects(article_id)")
    conn.execute(
        f"""
        CREATE VIRTUAL TABLE articles_fts USING fts5(
            title,
            aliases,
            headings,
            body,
            content='',
            detail={fts_detail},
            tokenize='porter unicode61 remove_diacritics 2'
        )
        """
    )


def _run_pass2_and_finalize(
    dump_path: Path,
    index_path: Path | None,
    page_to_offset: dict[int, int] | None,
    output_path: Path,
    selected_articles: list[tuple[int, str, str, float]],
    selected_redirects: list[tuple[str, str, int]],
    fts_detail: str,
    max_fts_body_chars: int,
    lead_max_chars: int,
    min_words: int,
    target_articles: int,
    workers: int,
    vacuum: bool,
) -> dict[str, object]:
    t0 = time.monotonic()
    aliases_by_id: dict[int, list[str]] = defaultdict(list)
    for _, disp_title, aid in selected_redirects:
        aliases_by_id[aid].append(disp_title)

    selected_map: dict[int, tuple[str, float, list[str]]] = {
        pid: (norm_title, popularity, aliases_by_id.get(pid, []))
        for pid, _, norm_title, popularity in selected_articles
    }

    tmp_out = output_path.with_suffix(output_path.suffix + ".tmp")
    if tmp_out.exists():
        tmp_out.unlink()

    conn = sqlite3.connect(tmp_out)
    inserted_articles = 0
    total_zlib_bytes = 0
    try:
        conn.execute("PRAGMA journal_mode = MEMORY")
        conn.execute("PRAGMA synchronous = OFF")
        conn.execute("PRAGMA temp_store = MEMORY")
        conn.execute("PRAGMA cache_size = -65536")
        _create_output_schema(conn, fts_detail)

        def insert_batch(rows: list[tuple[int, str, str, str, str, bytes, int, float, str, str, str]]) -> None:
            nonlocal inserted_articles, total_zlib_bytes
            if not rows:
                return
            conn.executemany(
                "INSERT OR IGNORE INTO articles(id, title, normalized_title, lead, sections, body_zlib, word_count, popularity) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                [(r[0], r[1], r[2], r[3], r[4], r[5], r[6], r[7]) for r in rows],
            )
            conn.executemany(
                "INSERT INTO articles_fts(rowid, title, aliases, headings, body) VALUES (?, ?, ?, ?, ?)",
                [(r[0], r[1], r[8], r[9], r[10]) for r in rows],
            )
            inserted_articles += len(rows)
            total_zlib_bytes += sum(len(r[5]) for r in rows)

        if index_path is not None:
            dump_size = dump_path.stat().st_size
            if page_to_offset is None:
                blocks, page_to_offset = _load_multistream_index(index_path, dump_size)
            else:
                blocks, _ = _load_multistream_index(index_path, dump_size)

            needed_offsets = {page_to_offset[pid] for pid in selected_map if pid in page_to_offset}
            block_end_map = {start: end for start, end in blocks}
            needed_blocks = sorted((start, block_end_map[start]) for start in needed_offsets if start in block_end_map)
            offset_to_ids: dict[int, set[int]] = defaultdict(set)
            for pid in selected_map:
                off = page_to_offset.get(pid)
                if off is not None:
                    offset_to_ids[off].add(pid)

            chunk_size = max(1, min(16, len(needed_blocks) // max(1, workers * 4) or 1))
            tasks = []
            for i in range(0, len(needed_blocks), chunk_size):
                span_slice = needed_blocks[i : i + chunk_size]
                sub_map = {
                    pid: selected_map[pid]
                    for start, _ in span_slice
                    for pid in offset_to_ids[start]
                }
                tasks.append((str(dump_path), span_slice, sub_map, max_fts_body_chars, lead_max_chars))

            print(
                f"[Pass 2] Multistream mode: reading {len(needed_blocks):,}/{len(blocks):,} blocks "
                f"for {len(selected_map):,} articles..."
            )
            if workers <= 1 or len(tasks) <= 1:
                for idx, rows in enumerate((_pass2_worker(t) for t in tasks), 1):
                    insert_batch(rows)
                    if idx % 200 == 0 or idx == len(tasks):
                        print(f"  Pass 2 batches: {idx}/{len(tasks)} | inserted={inserted_articles:,}")
            else:
                with mp.Pool(processes=workers) as pool:
                    for idx, rows in enumerate(pool.imap_unordered(_pass2_worker, tasks), 1):
                        insert_batch(rows)
                        if idx % 200 == 0 or idx == len(tasks):
                            print(f"  Pass 2 batches: {idx}/{len(tasks)} | inserted={inserted_articles:,}")
        else:
            print(f"[Pass 2] Single-stream mode: extracting {len(selected_map):,} articles...")
            batch: list[tuple[int, str, str, str, str, bytes, int, float, str, str, str]] = []
            for page_id, ns, title, text in _iter_single_stream_pages(dump_path):
                if ns != 0 or page_id not in selected_map:
                    continue
                norm_title, popularity, aliases = selected_map[page_id]
                clean_text, lead, sections, word_count = clean_wikitext(text, lead_max_chars=lead_max_chars)
                if not clean_text:
                    continue
                body_zlib = zlib.compress(clean_text.encode("utf-8"), level=6)
                batch.append((
                    page_id,
                    title.strip(),
                    norm_title,
                    lead,
                    json.dumps(sections, ensure_ascii=False),
                    body_zlib,
                    word_count,
                    popularity,
                    " ".join(aliases),
                    " ".join(sections),
                    clean_text[:max_fts_body_chars],
                ))
                if len(batch) >= 500:
                    insert_batch(batch)
                    batch.clear()
                    if inserted_articles % 25_000 == 0:
                        print(f"  Pass 2 inserted: {inserted_articles:,}/{len(selected_map):,}")
            if batch:
                insert_batch(batch)

        # Insert redirects only for articles actually inserted.
        inserted_ids = {row[0] for row in conn.execute("SELECT id FROM articles").fetchall()}
        valid_redirects = [r for r in selected_redirects if r[2] in inserted_ids]
        conn.executemany(
            "INSERT OR IGNORE INTO redirects(normalized_title, display_title, article_id) VALUES (?, ?, ?)",
            valid_redirects,
        )

        actual_articles = conn.execute("SELECT COUNT(*) FROM articles").fetchone()[0]
        actual_redirects = conn.execute("SELECT COUNT(*) FROM redirects").fetchone()[0]

        meta_rows = [
            ("schema_version", SCHEMA_VERSION),
            ("built_at", datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")),
            ("source_dump", dump_path.name),
            ("article_count", str(actual_articles)),
            ("redirect_count", str(actual_redirects)),
            ("fts_detail", fts_detail),
            ("min_words", str(min_words)),
            ("target_articles", str(target_articles)),
        ]
        conn.executemany("INSERT OR REPLACE INTO meta(key, value) VALUES (?, ?)", meta_rows)

        print("[Finalize] Optimizing FTS5 index & running ANALYZE...")
        conn.execute("INSERT INTO articles_fts(articles_fts) VALUES('optimize')")
        conn.execute("ANALYZE")
        conn.commit()
        conn.execute("PRAGMA journal_mode = DELETE")
        if vacuum:
            print("[Finalize] Running VACUUM...")
            conn.execute("VACUUM")
        conn.commit()
    finally:
        conn.close()

    if output_path.exists():
        output_path.unlink()
    os.replace(tmp_out, output_path)
    db_size = output_path.stat().st_size

    return {
        "articles": actual_articles,
        "redirects": actual_redirects,
        "db_bytes": db_size,
        "avg_zlib_bytes": (total_zlib_bytes / actual_articles) if actual_articles else 0.0,
        "elapsed_sec": time.monotonic() - t0,
    }


def build_wiki_db(
    dump_path: Path,
    output_path: Path,
    index_path: Path | None = None,
    pageviews_path: Path | None = None,
    target_articles: int = DEFAULT_TARGET_ARTICLES,
    min_words: int = DEFAULT_MIN_WORDS,
    min_chars: int = DEFAULT_MIN_CHARS,
    fts_detail: str = "full",
    max_fts_body_chars: int = DEFAULT_MAX_FTS_BODY_CHARS,
    max_redirects_per_article: int = DEFAULT_MAX_REDIRECTS_PER_ARTICLE,
    lead_max_chars: int = DEFAULT_LEAD_MAX_CHARS,
    exclude_all_lists: bool = False,
    workers: int | None = None,
    staging_dir: Path | None = None,
    resume: bool = False,
    vacuum: bool = False,
) -> dict[str, object]:
    """End-to-end builder producing `enwiki-nano.db`."""
    if fts_detail not in ("full", "column"):
        raise ValueError(f"Unsupported fts_detail '{fts_detail}' (expected 'full' or 'column')")

    output_path.parent.mkdir(parents=True, exist_ok=True)
    worker_count = max(1, workers or min(os.cpu_count() or 2, 8))

    staging_root = staging_dir if staging_dir is not None else output_path.parent
    staging_root.mkdir(parents=True, exist_ok=True)
    staging_path = staging_root / f"{output_path.stem}.staging.db"

    config_sig = json.dumps({
        "dump": dump_path.name,
        "size": dump_path.stat().st_size,
        "pageviews": pageviews_path.name if pageviews_path else None,
        "target": target_articles,
        "min_words": min_words,
        "min_chars": min_chars,
        "max_redirects": max_redirects_per_article,
        "exclude_all_lists": exclude_all_lists,
    }, sort_keys=True)

    loaded = _load_staging(staging_path, config_sig) if resume else None
    page_to_offset: dict[int, int] | None = None

    if loaded is not None:
        selected_articles, selected_redirects = loaded
        print(
            f"[Resume] Loaded Pass 1 staging ({len(selected_articles):,} articles, "
            f"{len(selected_redirects):,} redirects) from {staging_path}"
        )
    else:
        pv_map: dict[str, int] | None = None
        if pageviews_path is not None:
            print(f"[Setup] Loading pageviews from {pageviews_path}...")
            pv_map = load_pageviews(pageviews_path)
            print(f"[Setup] Loaded {len(pv_map):,} pageview entries.")

        selected_articles, selected_redirects, page_to_offset = _run_pass1(
            dump_path=dump_path,
            index_path=index_path,
            pageviews=pv_map,
            target_articles=target_articles,
            min_words=min_words,
            min_chars=min_chars,
            exclude_all_lists=exclude_all_lists,
            max_redirects_per_article=max_redirects_per_article,
            workers=worker_count,
        )
        _save_staging(staging_path, selected_articles, selected_redirects, config_sig)

    stats = _run_pass2_and_finalize(
        dump_path=dump_path,
        index_path=index_path,
        page_to_offset=page_to_offset,
        output_path=output_path,
        selected_articles=selected_articles,
        selected_redirects=selected_redirects,
        fts_detail=fts_detail,
        max_fts_body_chars=max_fts_body_chars,
        lead_max_chars=lead_max_chars,
        min_words=min_words,
        target_articles=target_articles,
        workers=worker_count,
        vacuum=vacuum,
    )
    print(
        f"\n[Done] Wrote {output_path}\n"
        f"  Articles:        {stats['articles']:,}\n"
        f"  Redirects:       {stats['redirects']:,}\n"
        f"  Database size:   {stats['db_bytes'] / 1e9:.3f} GB ({stats['db_bytes'] / (1024 * 1024):.1f} MiB)\n"
        f"  Avg zlib body:   {stats['avg_zlib_bytes']:.0f} bytes\n"
        f"  FTS detail:      {fts_detail}\n"
        f"  Pass 2 time:     {stats['elapsed_sec']:.1f}s"
    )
    return stats


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Build offline English Wikipedia SQLite FTS5 DB for NanoChat.")
    parser.add_argument("--dump", type=Path, required=True, help="Path to Wikipedia articles XML (.xml, .xml.bz2, .xml.gz, .xml.zst)")
    parser.add_argument("--index", type=Path, default=None, help="Path to multistream index (.txt or .txt.bz2) for parallel Pass 1/2")
    parser.add_argument("--pageviews", type=Path, default=None, help="Optional Wikimedia pageviews dump or aggregated TSV")
    parser.add_argument("--output", type=Path, default=Path("enwiki-nano.db"), help="Output SQLite DB path (default: enwiki-nano.db)")
    parser.add_argument("--target-articles", type=int, default=DEFAULT_TARGET_ARTICLES, help="Maximum number of articles to keep (default: 325000)")
    parser.add_argument("--min-words", type=int, default=DEFAULT_MIN_WORDS, help="Minimum cleaned word count (default: 250)")
    parser.add_argument("--min-chars", type=int, default=DEFAULT_MIN_CHARS, help="Minimum cleaned character count (default: 1500)")
    parser.add_argument("--fts-detail", choices=["full", "column"], default="full", help="FTS5 index detail mode (default: full)")
    parser.add_argument("--max-fts-body-chars", type=int, default=DEFAULT_MAX_FTS_BODY_CHARS, help="Max body chars indexed per article in FTS5 (default: 24000)")
    parser.add_argument("--max-redirects-per-article", type=int, default=DEFAULT_MAX_REDIRECTS_PER_ARTICLE, help="Max redirects stored per canonical article (default: 25)")
    parser.add_argument("--lead-max-chars", type=int, default=DEFAULT_LEAD_MAX_CHARS, help="Max chars stored in articles.lead (default: 600)")
    parser.add_argument("--exclude-all-lists", action="store_true", help="Exclude all 'List of ...' / 'Lists of ...' articles")
    parser.add_argument("--workers", type=int, default=None, help="Worker process count for multistream builds")
    parser.add_argument("--staging-dir", type=Path, default=None, help="Directory for Pass 1 staging DB")
    parser.add_argument("--resume", action="store_true", help="Resume Pass 2 from existing staging DB if config matches")
    parser.add_argument("--vacuum", action="store_true", help="Run VACUUM at the end of build")
    args = parser.parse_args(argv)

    build_wiki_db(
        dump_path=args.dump,
        output_path=args.output,
        index_path=args.index,
        pageviews_path=args.pageviews,
        target_articles=args.target_articles,
        min_words=args.min_words,
        min_chars=args.min_chars,
        fts_detail=args.fts_detail,
        max_fts_body_chars=args.max_fts_body_chars,
        max_redirects_per_article=args.max_redirects_per_article,
        lead_max_chars=args.lead_max_chars,
        exclude_all_lists=args.exclude_all_lists,
        workers=args.workers,
        staging_dir=args.staging_dir,
        resume=args.resume,
        vacuum=args.vacuum,
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
