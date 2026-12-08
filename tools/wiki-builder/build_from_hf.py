#!/usr/bin/env python3
"""
Builds the offline English Wikipedia SQLite FTS5 database (`enwiki-nano.db`)
from the Hugging Face Parquet dataset `Ada0220/wikipedia-en-nopic-2026-06-clean`
joined with `NeuML/wikipedia-20260401` (`pageviews.sqlite`).

Conforms strictly to NanoChat's Shared Database Contract (`schema_version = 1`).
"""

from __future__ import annotations

import argparse
import concurrent.futures
import json
import math
import multiprocessing as mp
import os
import re
import sqlite3
import sys
import time
import urllib.error
import urllib.request
import zlib
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

try:
    import pyarrow.parquet as pq  # type: ignore
except ImportError:
    pq = None  # type: ignore[assignment]

from wikitext import (
    _TRAILING_BOILERPLATE,
    _extract_lead,
    is_excluded_list_title,
    normalize_title,
)

SCHEMA_VERSION = "1"
SOURCE_DUMP_NAME = "Ada0220/wikipedia-en-nopic-2026-06-clean"
HF_TREE_URL = "https://huggingface.co/api/datasets/Ada0220/wikipedia-en-nopic-2026-06-clean/tree/main/wiki_parquet_clean"
HF_RESOLVE_BASE = "https://huggingface.co/datasets/Ada0220/wikipedia-en-nopic-2026-06-clean/resolve/main/"
USER_AGENT = "NanoChat-WikiBuilder/1.0 (https://github.com/nanochat; offline-wiki-setup)"

DEFAULT_TARGET_ARTICLES = 325_000
DEFAULT_MIN_WORDS = 250
DEFAULT_MIN_CHARS = 1_500
DEFAULT_MAX_FTS_BODY_CHARS = 24_000
DEFAULT_MAX_REDIRECTS_PER_ARTICLE = 25
DEFAULT_LEAD_MAX_CHARS = 600
DEFAULT_DOWNLOAD_WORKERS = 6

_WS_RE = re.compile(r"\s+")
_COMPACT_RE = re.compile(r"[\s_]+")
_DAB_LEAD_RE = re.compile(
    r"\b(?:may(?: also)? refer to:|can(?: also)? refer to:|most commonly refers to:)",
    re.IGNORECASE,
)
_NUM_LIST_RE = re.compile(r"^\d+[.)]\s+")
_BULLET_RE = re.compile(r"^[-*•]\s+")
_YEAR_OR_NUM_RE = re.compile(r"^[\d\s.,:/–—+%-]+$")
_HATNOTE_PREFIXES = (
    "main article:",
    "main articles:",
    "see also:",
    "further information:",
    "further reading:",
)
_TABLE_SIBLINGS = frozenset({
    "ref", "ref.", "refs", "reference", "references",
    "year", "title", "length", "role", "historiography",
})
_BOILERPLATE_HEADINGS = _TRAILING_BOILERPLATE | frozenset({"citations and references"})


def _is_prose_block(blk: str) -> bool:
    if "\n" in blk:
        return True
    if len(blk.split()) >= 12:
        return True
    if len(blk) >= 55 and blk[-1] in ".?!\"'":
        return True
    return False


def _is_heading_candidate(blk: str) -> bool:
    if "\n" in blk:
        return False
    s = _WS_RE.sub(" ", blk).strip()
    if not (1 <= len(s) <= 80) or len(s.split()) > 10:
        return False
    if s[-1] in ".?!:;,":
        return False
    sl = s.lower()
    if sl.startswith(_HATNOTE_PREFIXES):
        return False
    if _NUM_LIST_RE.match(s) or _BULLET_RE.match(s) or _YEAR_OR_NUM_RE.match(s):
        return False
    if not any(ch.isalpha() for ch in s):
        return False
    return True


def is_hf_disambiguation(title: str, aliases: list[str] | None, lead_preview: str) -> bool:
    """Returns True when an HF Wikipedia row is a disambiguation page."""
    if title.strip().lower().endswith("(disambiguation)"):
        return True
    if aliases:
        for alias in aliases:
            if alias and alias.strip().lower().endswith("(disambiguation)"):
                return True
    if _DAB_LEAD_RE.search(lead_preview[:350]):
        return True
    return False


def clean_hf_article(
    title: str,
    aliases: list[str] | None,
    text: str,
    min_words: int = DEFAULT_MIN_WORDS,
    min_chars: int = DEFAULT_MIN_CHARS,
    lead_max_chars: int = DEFAULT_LEAD_MAX_CHARS,
    exclude_all_lists: bool = False,
) -> tuple[str, str, list[str], int] | None:
    """
    Cleans and filters an HF plain-text Wikipedia article.

    Returns `(clean_text, lead, sections, word_count)` or `None` if filtered out.
    """
    if not title or not text:
        return None
    if is_excluded_list_title(title, exclude_all_lists=exclude_all_lists):
        return None

    blocks = [b.strip() for b in re.split(r"\n\s*\n", text) if b.strip()]
    if not blocks:
        return None

    # Strip redundant leading title line/paragraph if it matches `title`.
    if _COMPACT_RE.sub("", blocks[0]).lower() == _COMPACT_RE.sub("", title).lower():
        blocks = blocks[1:]
    if not blocks:
        return None

    lead_preview = " ".join(blocks[:3])[:350]
    if is_hf_disambiguation(title, aliases, lead_preview):
        return None

    total_chars = sum(len(b) for b in blocks)
    out_blocks: list[str] = []
    sections: list[str] = []
    chars_so_far = 0
    n = len(blocks)

    for i, blk in enumerate(blocks):
        if _is_heading_candidate(blk):
            norm_b = _WS_RE.sub(" ", blk).strip()
            b_low = norm_b.lower()
            if b_low in _BOILERPLATE_HEADINGS:
                nxt = _WS_RE.sub(" ", blocks[i + 1]).strip().lower() if i + 1 < n else ""
                if (
                    chars_so_far >= total_chars * 0.5
                    and nxt not in _TABLE_SIBLINGS
                    and not re.match(r"^\d{4}$", nxt)
                ):
                    break

            next_prose = (i + 1 < n) and _is_prose_block(blocks[i + 1])
            next2_prose = (
                (i + 2 < n)
                and _is_heading_candidate(blocks[i + 1])
                and _is_prose_block(blocks[i + 2])
            )
            prev_prose = (i > 0) and _is_prose_block(blocks[i - 1])
            if next_prose or next2_prose or prev_prose:
                sections.append(norm_b)
                out_blocks.append(f"## {norm_b}")
                chars_so_far += len(blk)
                continue

        out_blocks.append(blk)
        chars_so_far += len(blk)

    clean_text = "\n\n".join(out_blocks).strip()
    if len(clean_text) < min_chars:
        return None
    word_count = len(clean_text.split())
    if word_count < min_words:
        return None

    lead = _extract_lead(clean_text, lead_max_chars)
    return clean_text, lead, sections, word_count


def list_hf_shards() -> list[tuple[str, int]]:
    """Fetches the list of `(remote_path, size_bytes)` for all Parquet shards."""
    req = urllib.request.Request(HF_TREE_URL, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(req, timeout=30) as resp:
        items = json.loads(resp.read().decode("utf-8"))
    shards = [
        (item["path"], int(item["size"]))
        for item in items
        if item.get("path", "").endswith(".parquet")
    ]
    shards.sort(key=lambda x: x[0])
    return shards


def _download_one_shard(
    remote_path: str,
    expected_size: int,
    shards_dir: Path,
    retries: int = 4,
) -> tuple[str, int, bool]:
    """Downloads a single Parquet shard with Range resume. Returns `(name, size, skipped)`."""
    filename = remote_path.rsplit("/", 1)[-1]
    dest = shards_dir / filename
    part = shards_dir / f"{filename}.part"

    if dest.is_file() and dest.stat().st_size == expected_size:
        return filename, expected_size, True

    url = f"{HF_RESOLVE_BASE}{remote_path}"
    for attempt in range(1, retries + 1):
        try:
            existing = part.stat().st_size if part.is_file() else 0
            if existing > expected_size:
                part.unlink()
                existing = 0

            headers = {"User-Agent": USER_AGENT}
            mode = "wb"
            if existing > 0:
                headers["Range"] = f"bytes={existing}-"
                mode = "ab"

            req = urllib.request.Request(url, headers=headers)
            with urllib.request.urlopen(req, timeout=120) as resp:
                if mode == "ab" and resp.status != 206:
                    mode = "wb"
                    existing = 0
                with part.open(mode) as fh:
                    while True:
                        chunk = resp.read(1024 * 1024)
                        if not chunk:
                            break
                        fh.write(chunk)

            if part.stat().st_size == expected_size:
                os.replace(part, dest)
                return filename, expected_size, False
            raise IOError(
                f"Size mismatch for {filename}: got {part.stat().st_size}, expected {expected_size}"
            )
        except Exception as exc:
            if attempt == retries:
                raise RuntimeError(f"Failed downloading {filename} after {retries} attempts: {exc}") from exc
            time.sleep(min(2**attempt, 10))
    raise AssertionError("unreachable")


def download_all_shards(shards_dir: Path, workers: int = DEFAULT_DOWNLOAD_WORKERS) -> list[Path]:
    """Downloads all HF Parquet shards concurrently with resume support."""
    shards_dir.mkdir(parents=True, exist_ok=True)
    remote_shards = list_hf_shards()
    total_bytes = sum(sz for _, sz in remote_shards)
    print(f"[Download] Found {len(remote_shards)} Parquet shards ({total_bytes / 1e9:.3f} GB total).")

    t0 = time.monotonic()
    completed = 0
    skipped_count = 0
    downloaded_bytes = 0

    with concurrent.futures.ThreadPoolExecutor(max_workers=workers) as pool:
        futs = {
            pool.submit(_download_one_shard, rpath, rsize, shards_dir): (rpath, rsize)
            for rpath, rsize in remote_shards
        }
        for fut in concurrent.futures.as_completed(futs):
            name, sz, skipped = fut.result()
            completed += 1
            if skipped:
                skipped_count += 1
            else:
                downloaded_bytes += sz
            if completed % 25 == 0 or completed == len(remote_shards):
                elapsed = time.monotonic() - t0
                rate = (downloaded_bytes / 1e6 / elapsed) if elapsed > 0 else 0.0
                print(
                    f"  Shards: {completed}/{len(remote_shards)} "
                    f"(skipped={skipped_count}, fetched={downloaded_bytes / 1e9:.2f} GB @ {rate:.1f} MB/s)"
                )

    return sorted(shards_dir.glob("*.parquet"))


def _pass1_shard_worker(
    task: tuple[int, str, int, int, bool]
) -> list[tuple[int, int, str, str, int, int]]:
    """Scans one Parquet shard and returns surviving `(shard_idx, row_idx, title, norm_title, words, alias_count)`."""
    if pq is None:
        raise RuntimeError("pyarrow is required to read Parquet shards (install via uv/pip).")
    shard_idx, shard_path, min_words, min_chars, exclude_all_lists = task
    table = pq.read_table(shard_path, columns=["title", "aliases", "text"], use_threads=False)
    titles = table["title"].to_pylist()
    aliases_col = table["aliases"].to_pylist()
    texts = table["text"].to_pylist()

    out: list[tuple[int, int, str, str, int, int]] = []
    for row_idx, (title, aliases, text) in enumerate(zip(titles, aliases_col, texts)):
        if not title or not text or len(text) < min_chars:
            continue
        res = clean_hf_article(
            title=title,
            aliases=aliases,
            text=text,
            min_words=min_words,
            min_chars=min_chars,
            exclude_all_lists=exclude_all_lists,
        )
        if res is None:
            continue
        _, _, _, wc = res
        norm = normalize_title(title)
        if not norm:
            continue
        alias_cnt = len(aliases) if aliases else 0
        out.append((shard_idx, row_idx, title.strip(), norm, wc, alias_cnt))
    return out


def _lookup_pageviews_sqlite(pageviews_db: Path, norm_titles: set[str]) -> dict[str, int]:
    """
    Single sequential scan over `pageviews.sqlite` (`pages(title, views)`),
    returning `norm_title -> max(views)` only for keys present in `norm_titles`.
    """
    pv_key_to_norm: dict[str, str] = {nt.replace(" ", "_"): nt for nt in norm_titles}
    counts: dict[str, int] = {}

    conn = sqlite3.connect(f"file:{pageviews_db}?mode=ro", uri=True)
    try:
        conn.execute("PRAGMA cache_size = -32768")
        cur = conn.execute("SELECT title, views FROM pages")
        while True:
            rows = cur.fetchmany(100_000)
            if not rows:
                break
            for raw_key, views in rows:
                if not raw_key or not views:
                    continue
                norm = pv_key_to_norm.get(raw_key)
                if norm is None:
                    norm = pv_key_to_norm.get(raw_key.lower())
                if norm is not None and views > counts.get(norm, 0):
                    counts[norm] = int(views)
    finally:
        conn.close()
    return counts


def run_pass1(
    shard_paths: list[Path],
    pageviews_db: Path | None,
    min_words: int,
    min_chars: int,
    exclude_all_lists: bool,
    workers: int,
) -> list[tuple[float, int, int, str, str, int]]:
    """
    Streams all shards in Pass 1, joins against `pageviews.sqlite`, and returns
    all surviving articles sorted by descending score:
    `(score, shard_idx, row_idx, title, norm_title, word_count)`.
    """
    t0 = time.monotonic()
    tasks = [
        (idx, str(p), min_words, min_chars, exclude_all_lists)
        for idx, p in enumerate(shard_paths)
    ]
    print(f"[Pass 1] Scanning {len(shard_paths)} Parquet shards across {workers} worker(s)...")

    # norm_title -> (shard_idx, row_idx, title, words, alias_count)
    candidates: dict[str, tuple[int, int, str, int, int]] = {}
    if workers <= 1 or len(tasks) <= 1:
        iterator = (_pass1_shard_worker(t) for t in tasks)
        for done, rows in enumerate(iterator, 1):
            for s_idx, r_idx, title, norm, wc, alias_cnt in rows:
                prev = candidates.get(norm)
                if prev is None or wc > prev[3]:
                    candidates[norm] = (s_idx, r_idx, title, wc, alias_cnt)
            if done % 30 == 0 or done == len(tasks):
                print(f"  Pass 1 shards: {done}/{len(tasks)} | surviving={len(candidates):,}")
    else:
        with mp.Pool(processes=workers) as pool:
            for done, rows in enumerate(pool.imap_unordered(_pass1_shard_worker, tasks), 1):
                for s_idx, r_idx, title, norm, wc, alias_cnt in rows:
                    prev = candidates.get(norm)
                    if prev is None or wc > prev[3]:
                        candidates[norm] = (s_idx, r_idx, title, wc, alias_cnt)
                if done % 30 == 0 or done == len(tasks):
                    print(f"  Pass 1 shards: {done}/{len(tasks)} | surviving={len(candidates):,}")

    print(f"[Pass 1] Shard scan finished in {time.monotonic() - t0:.1f}s: {len(candidates):,} surviving articles.")

    pv_map: dict[str, int] = {}
    if pageviews_db is not None and pageviews_db.is_file():
        tpv = time.monotonic()
        print(f"[Pass 1] Joining {len(candidates):,} candidates against {pageviews_db.name}...")
        pv_map = _lookup_pageviews_sqlite(pageviews_db, set(candidates.keys()))
        print(f"[Pass 1] Matched {len(pv_map):,} articles with pageviews in {time.monotonic() - tpv:.1f}s.")

    scored: list[tuple[float, int, int, str, str, int]] = []
    has_pv = bool(pv_map)
    for norm, (s_idx, r_idx, title, wc, alias_cnt) in candidates.items():
        len_term = math.log1p(min(wc, 5000))
        if has_pv:
            pv = pv_map.get(norm, 0)
            score = 0.65 * math.log1p(pv) + 0.25 * math.log1p(alias_cnt) + 0.10 * len_term
        else:
            score = 0.75 * math.log1p(alias_cnt) + 0.25 * len_term
        scored.append((score, s_idx, r_idx, title, norm, wc))

    scored.sort(key=lambda x: (-x[0], x[1], x[2]))
    return scored


def _normalize_selected(
    scored: list[tuple[float, int, int, str, str, int]],
    target_articles: int,
) -> list[tuple[int, int, str, str, float, int]]:
    top = scored[:target_articles]
    if not top:
        return []
    max_score = top[0][0]
    min_score = top[-1][0]
    span = max_score - min_score
    selected: list[tuple[int, int, str, str, float, int]] = []
    for score, s_idx, r_idx, title, norm, wc in top:
        pop = 1.0 if span <= 1e-12 else max(0.0, min(1.0, (score - min_score) / span))
        selected.append((s_idx, r_idx, title, norm, pop, wc))
    return selected


def _save_staging(
    staging_path: Path,
    scored: list[tuple[float, int, int, str, str, int]],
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
            """
            CREATE TABLE selected (
                rank_idx INTEGER PRIMARY KEY,
                score REAL NOT NULL,
                shard_idx INTEGER NOT NULL,
                row_idx INTEGER NOT NULL,
                title TEXT NOT NULL,
                normalized_title TEXT NOT NULL,
                word_count INTEGER NOT NULL
            )
            """
        )
        conn.executemany(
            "INSERT INTO selected VALUES (?, ?, ?, ?, ?, ?, ?)",
            [(i, score, s_idx, r_idx, title, norm, wc) for i, (score, s_idx, r_idx, title, norm, wc) in enumerate(scored)],
        )
        conn.execute("INSERT INTO meta VALUES ('config_sig', ?)", (config_sig,))
        conn.execute("INSERT INTO meta VALUES ('pass1_done', '1')")
        conn.commit()
    finally:
        conn.close()
    os.replace(tmp, staging_path)


def _load_staging(
    staging_path: Path,
    config_sig: str,
) -> list[tuple[float, int, int, str, str, int]] | None:
    if not staging_path.is_file():
        return None
    conn = sqlite3.connect(staging_path)
    try:
        meta = dict(conn.execute("SELECT key, value FROM meta").fetchall())
        if meta.get("pass1_done") != "1" or meta.get("config_sig") != config_sig:
            return None
        return conn.execute(
            "SELECT score, shard_idx, row_idx, title, normalized_title, word_count FROM selected ORDER BY rank_idx ASC"
        ).fetchall()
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


def _pass2_shard_worker(
    task: tuple[
        str,
        list[tuple[int, int, float]],
        int,
        int,
        int,
        int,
        bool,
    ]
) -> list[tuple[int, str, str, str, str, bytes, int, float, list[tuple[str, str]], str, str]]:
    """
    Reads selected rows from one Parquet shard and prepares compressed DB rows.
    Returns list of `(article_id, title, norm_title, lead, sections_json, body_zlib, word_count, popularity, raw_aliases, headings_str, fts_body)`.
    """
    if pq is None:
        raise RuntimeError("pyarrow is required to read Parquet shards (install via uv/pip).")
    shard_path, items, min_words, min_chars, max_fts_body_chars, lead_max_chars, exclude_all_lists = task
    table = pq.read_table(shard_path, columns=["title", "aliases", "text"], use_threads=False)
    titles = table["title"].to_pylist()
    aliases_col = table["aliases"].to_pylist()
    texts = table["text"].to_pylist()

    out: list[tuple[int, str, str, str, str, bytes, int, float, list[tuple[str, str]], str, str]] = []
    for row_idx, article_id, popularity in items:
        title = titles[row_idx]
        aliases = aliases_col[row_idx] or []
        text = texts[row_idx]
        res = clean_hf_article(
            title=title,
            aliases=aliases,
            text=text,
            min_words=min_words,
            min_chars=min_chars,
            lead_max_chars=lead_max_chars,
            exclude_all_lists=exclude_all_lists,
        )
        if res is None:
            continue
        clean_text, lead, sections, word_count = res
        norm_title = normalize_title(title)
        body_zlib = zlib.compress(clean_text.encode("utf-8"), level=6)
        sections_json = json.dumps(sections, ensure_ascii=False)
        headings_str = " ".join(sections)
        fts_body = clean_text[:max_fts_body_chars]

        dedup_aliases: list[tuple[str, str]] = []
        seen_local: set[str] = {norm_title}
        for a in aliases:
            if not a:
                continue
            disp = a.strip()
            anorm = normalize_title(disp)
            if not anorm or anorm in seen_local:
                continue
            seen_local.add(anorm)
            dedup_aliases.append((anorm, disp))
        dedup_aliases.sort(key=lambda pair: (len(pair[1]), pair[0]))

        out.append((
            article_id,
            title.strip(),
            norm_title,
            lead,
            sections_json,
            body_zlib,
            word_count,
            popularity,
            dedup_aliases,
            headings_str,
            fts_body,
        ))
    return out


def run_pass2_and_finalize(
    shard_paths: list[Path],
    selected: list[tuple[int, int, str, str, float, int]],
    output_path: Path,
    fts_detail: str,
    max_fts_body_chars: int,
    max_redirects_per_article: int,
    lead_max_chars: int,
    min_words: int,
    min_chars: int,
    target_articles: int,
    exclude_all_lists: bool,
    workers: int,
) -> dict[str, Any]:
    """Builds the SQLite FTS5 DB (`schema_version = 1`), optimizes FTS5, runs ANALYZE, sets DELETE mode."""
    t0 = time.monotonic()
    output_path.parent.mkdir(parents=True, exist_ok=True)
    tmp_out = output_path.with_suffix(output_path.suffix + ".tmp")
    if tmp_out.exists():
        tmp_out.unlink()

    # Assign deterministic article_id = 1..N in descending popularity order so higher-popularity
    # articles claim colliding redirect aliases first.
    by_shard: dict[int, list[tuple[int, int, float]]] = {}
    canonical_norms: set[str] = set()
    for rank_idx, (s_idx, r_idx, _, norm_title, pop, _) in enumerate(selected, start=1):
        by_shard.setdefault(s_idx, []).append((r_idx, rank_idx, pop))
        canonical_norms.add(norm_title)

    tasks = [
        (
            str(shard_paths[s_idx]),
            items,
            min_words,
            min_chars,
            max_fts_body_chars,
            lead_max_chars,
            exclude_all_lists,
        )
        for s_idx, items in sorted(by_shard.items())
    ]

    # Collect per-shard results sorted by article_id? Better: stream into SQLite in batches,
    # and resolve global redirect uniqueness in article_id (popularity) order.
    # To keep RAM bounded during Pass 2, store redirects per article_id in memory only as
    # (article_id, [(anorm, disp), ...]) — ~350k * 10 aliases is small, OR stream shards in order!
    # Processing tasks with imap and buffering by shard_idx or simply claiming redirects in
    # popularity order after inserting articles? Wait: `articles_fts` needs `aliases` at insert time!
    # With Pool.imap(tasks) in shard order, total RAM for `articles_fts` rows is streamed directly
    # to SQLite; only `claimed_redirects: set[str]` (~3-5M short strings ~250MB) is needed if we
    # process in order, OR we process shard results as they arrive and deduplicate redirects against
    # `claimed_redirects`! Wait: if two articles share an alias, deterministic popularity priority
    # is nice, or since shards are alphabetical, sorting tasks? Actually `claimed_redirects` checked
    # as shards complete is deterministic in `imap` order and uses <300 MB RAM!
    claimed_redirects: set[str] = set(canonical_norms)
    seen_article_norms: set[str] = set()

    conn = sqlite3.connect(tmp_out)
    inserted_articles = 0
    inserted_redirects = 0
    total_zlib_bytes = 0
    try:
        conn.execute("PRAGMA journal_mode = MEMORY")
        conn.execute("PRAGMA synchronous = OFF")
        conn.execute("PRAGMA temp_store = MEMORY")
        conn.execute("PRAGMA cache_size = -65536")
        _create_output_schema(conn, fts_detail)

        print(f"[Pass 2] Building {output_path.name} from {len(tasks)} shards ({len(selected):,} articles, detail={fts_detail}, max_fts_body={max_fts_body_chars})...")

        def write_shard_rows(rows: list[tuple[int, str, str, str, str, bytes, int, float, list[tuple[str, str]], str, str]]) -> None:
            nonlocal inserted_articles, inserted_redirects, total_zlib_bytes
            if not rows:
                return
            art_batch = []
            fts_batch = []
            redir_batch = []
            for (
                aid, title, norm_title, lead, sections_json,
                body_zlib, wc, pop, raw_aliases, headings_str, fts_body
            ) in rows:
                if norm_title in seen_article_norms:
                    continue
                seen_article_norms.add(norm_title)

                kept_aliases: list[str] = []
                for anorm, disp in raw_aliases:
                    if len(kept_aliases) >= max_redirects_per_article:
                        break
                    if anorm in claimed_redirects:
                        continue
                    claimed_redirects.add(anorm)
                    kept_aliases.append(disp)
                    redir_batch.append((anorm, disp, aid))

                art_batch.append((aid, title, norm_title, lead, sections_json, body_zlib, wc, pop))
                fts_batch.append((aid, title, " ".join(kept_aliases), headings_str, fts_body))
                total_zlib_bytes += len(body_zlib)

            if art_batch:
                conn.executemany(
                    "INSERT INTO articles(id, title, normalized_title, lead, sections, body_zlib, word_count, popularity) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                    art_batch,
                )
                conn.executemany(
                    "INSERT INTO articles_fts(rowid, title, aliases, headings, body) VALUES (?, ?, ?, ?, ?)",
                    fts_batch,
                )
                inserted_articles += len(art_batch)
            if redir_batch:
                conn.executemany(
                    "INSERT OR IGNORE INTO redirects(normalized_title, display_title, article_id) VALUES (?, ?, ?)",
                    redir_batch,
                )
                inserted_redirects += len(redir_batch)

        if workers <= 1 or len(tasks) <= 1:
            for done, task in enumerate(tasks, 1):
                write_shard_rows(_pass2_shard_worker(task))
                if done % 30 == 0 or done == len(tasks):
                    print(f"  Pass 2 shards: {done}/{len(tasks)} | articles={inserted_articles:,} | redirects={inserted_redirects:,}")
        else:
            with mp.Pool(processes=workers) as pool:
                for done, rows in enumerate(pool.imap(_pass2_shard_worker, tasks), 1):
                    write_shard_rows(rows)
                    if done % 30 == 0 or done == len(tasks):
                        print(f"  Pass 2 shards: {done}/{len(tasks)} | articles={inserted_articles:,} | redirects={inserted_redirects:,}")

        actual_articles = conn.execute("SELECT COUNT(*) FROM articles").fetchone()[0]
        actual_redirects = conn.execute("SELECT COUNT(*) FROM redirects").fetchone()[0]

        meta_rows = [
            ("schema_version", SCHEMA_VERSION),
            ("built_at", datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")),
            ("source_dump", SOURCE_DUMP_NAME),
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
        "bytes_per_article": (db_size / actual_articles) if actual_articles else 0.0,
        "elapsed_sec": time.monotonic() - t0,
    }


def stratified_sample(
    selected: list[tuple[int, int, str, str, float, int]],
    sample_size: int,
) -> list[tuple[int, int, str, str, float, int]]:
    """Selects `sample_size` evenly spaced entries across the ranked list for accurate size calibration."""
    if sample_size >= len(selected):
        return list(selected)
    step = len(selected) / sample_size
    return [selected[int(i * step)] for i in range(sample_size)]


def build_from_hf(
    shards_dir: Path,
    output_path: Path,
    pageviews_db: Path | None = None,
    target_articles: int = DEFAULT_TARGET_ARTICLES,
    min_words: int = DEFAULT_MIN_WORDS,
    min_chars: int = DEFAULT_MIN_CHARS,
    fts_detail: str = "full",
    max_fts_body_chars: int = DEFAULT_MAX_FTS_BODY_CHARS,
    max_redirects_per_article: int = DEFAULT_MAX_REDIRECTS_PER_ARTICLE,
    lead_max_chars: int = DEFAULT_LEAD_MAX_CHARS,
    exclude_all_lists: bool = False,
    workers: int | None = None,
    download_workers: int = DEFAULT_DOWNLOAD_WORKERS,
    skip_download: bool = False,
    staging_path: Path | None = None,
    resume: bool = True,
    calibrate_n: int = 0,
) -> dict[str, Any]:
    if fts_detail not in ("full", "column"):
        raise ValueError(f"Unsupported fts_detail '{fts_detail}' (expected 'full' or 'column')")

    if skip_download:
        shard_paths = sorted(shards_dir.glob("*.parquet"))
        if not shard_paths:
            raise FileNotFoundError(f"No .parquet shards found in {shards_dir}")
    else:
        shard_paths = download_all_shards(shards_dir, workers=download_workers)

    worker_count = max(1, workers or min(os.cpu_count() or 2, 6))
    staging = staging_path or (output_path.parent / f"{output_path.stem}.staging.db")
    config_sig = json.dumps({
        "source": SOURCE_DUMP_NAME,
        "shards": len(shard_paths),
        "pageviews": pageviews_db.name if pageviews_db else None,
        "min_words": min_words,
        "min_chars": min_chars,
        "exclude_all_lists": exclude_all_lists,
    }, sort_keys=True)

    scored = _load_staging(staging, config_sig) if resume else None
    if scored is not None:
        print(f"[Resume] Loaded Pass 1 staging ({len(scored):,} ranked articles) from {staging}")
    else:
        scored = run_pass1(
            shard_paths=shard_paths,
            pageviews_db=pageviews_db,
            min_words=min_words,
            min_chars=min_chars,
            exclude_all_lists=exclude_all_lists,
            workers=worker_count,
        )
        _save_staging(staging, scored, config_sig)

    selected = _normalize_selected(scored, target_articles)
    print(f"[Selection] Using top {len(selected):,} / {len(scored):,} surviving articles.")

    run_list = stratified_sample(selected, calibrate_n) if calibrate_n > 0 else selected
    stats = run_pass2_and_finalize(
        shard_paths=shard_paths,
        selected=run_list,
        output_path=output_path,
        fts_detail=fts_detail,
        max_fts_body_chars=max_fts_body_chars,
        max_redirects_per_article=max_redirects_per_article,
        lead_max_chars=lead_max_chars,
        min_words=min_words,
        min_chars=min_chars,
        target_articles=len(run_list) if calibrate_n > 0 else target_articles,
        exclude_all_lists=exclude_all_lists,
        workers=worker_count,
    )

    bpa = float(stats["bytes_per_article"])
    print(
        f"\n[Done] Wrote {output_path}\n"
        f"  Articles:        {stats['articles']:,}\n"
        f"  Redirects:       {stats['redirects']:,}\n"
        f"  Database size:   {stats['db_bytes'] / 1e9:.4f} GB ({stats['db_bytes']:,} bytes)\n"
        f"  Bytes/article:   {bpa:,.1f} B (avg zlib={stats['avg_zlib_bytes']:,.1f} B)\n"
        f"  FTS detail:      {fts_detail} (max_fts_body_chars={max_fts_body_chars})\n"
        f"  Pass 2 time:     {stats['elapsed_sec']:.1f}s"
    )
    if calibrate_n > 0:
        for proj_n in (300_000, 325_000, 350_000):
            print(f"  [Projection @ {proj_n:,}]: ~{bpa * proj_n / 1e9:.2f} GB")
    return stats


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Build offline English Wikipedia SQLite FTS5 DB from Hugging Face Parquet shards."
    )
    parser.add_argument("--shards-dir", type=Path, default=Path("/home/deck/wiki-build/shards"))
    parser.add_argument("--pageviews-db", type=Path, default=Path("/home/deck/wiki-build/pageviews.sqlite"))
    parser.add_argument("--output", type=Path, default=Path("/home/deck/wiki-build/enwiki-nano.db"))
    parser.add_argument("--staging", type=Path, default=None, help="Optional Pass 1 staging DB path")
    parser.add_argument("--target-articles", type=int, default=DEFAULT_TARGET_ARTICLES)
    parser.add_argument("--min-words", type=int, default=DEFAULT_MIN_WORDS)
    parser.add_argument("--min-chars", type=int, default=DEFAULT_MIN_CHARS)
    parser.add_argument("--fts-detail", choices=["full", "column"], default="full")
    parser.add_argument("--max-fts-body-chars", type=int, default=DEFAULT_MAX_FTS_BODY_CHARS)
    parser.add_argument("--max-redirects-per-article", type=int, default=DEFAULT_MAX_REDIRECTS_PER_ARTICLE)
    parser.add_argument("--lead-max-chars", type=int, default=DEFAULT_LEAD_MAX_CHARS)
    parser.add_argument("--exclude-all-lists", action="store_true")
    parser.add_argument("--workers", type=int, default=None)
    parser.add_argument("--download-workers", type=int, default=DEFAULT_DOWNLOAD_WORKERS)
    parser.add_argument("--skip-download", action="store_true")
    parser.add_argument("--no-resume", action="store_true")
    parser.add_argument("--calibrate", type=int, default=0, help="Build a stratified N-article calibration DB")
    args = parser.parse_args(argv)

    pv = args.pageviews_db if args.pageviews_db and str(args.pageviews_db).lower() != "none" else None
    build_from_hf(
        shards_dir=args.shards_dir,
        output_path=args.output,
        pageviews_db=pv,
        target_articles=args.target_articles,
        min_words=args.min_words,
        min_chars=args.min_chars,
        fts_detail=args.fts_detail,
        max_fts_body_chars=args.max_fts_body_chars,
        max_redirects_per_article=args.max_redirects_per_article,
        lead_max_chars=args.lead_max_chars,
        exclude_all_lists=args.exclude_all_lists,
        workers=args.workers,
        download_workers=args.download_workers,
        skip_download=args.skip_download,
        staging_path=args.staging,
        resume=not args.no_resume,
        calibrate_n=args.calibrate,
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
