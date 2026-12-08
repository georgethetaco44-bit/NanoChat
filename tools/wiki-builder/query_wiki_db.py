#!/usr/bin/env python3
"""
CLI query & article reader for `enwiki-nano.db`, mirroring NanoChat's Android
SQLite FTS5 BM25 ranking, redirect lookup, zlib decompression, and section parsing.
"""

from __future__ import annotations

import argparse
import json
import re
import sqlite3
import time
import zlib
from pathlib import Path

from wikitext import normalize_title

_STOPWORDS = frozenset({
    "a", "an", "and", "are", "as", "at", "be", "been", "being", "by", "can",
    "could", "did", "do", "does", "for", "from", "had", "has", "have", "he",
    "her", "hers", "him", "his", "how", "i", "if", "in", "into", "is", "it",
    "its", "may", "me", "might", "more", "most", "much", "must", "my", "no",
    "not", "of", "on", "or", "other", "our", "out", "over", "she", "should",
    "so", "some", "such", "than", "that", "the", "their", "them", "then",
    "there", "these", "they", "this", "those", "through", "to", "too", "under",
    "up", "very", "was", "we", "were", "what", "when", "where", "which", "who",
    "whom", "why", "will", "with", "would", "you", "your",
})
_HEADING_LINE_RE = re.compile(r"^(#{2,6})\s+(.+?)\s*$")


def _tokenize(raw: str) -> list[str]:
    cleaned = "".join(ch.lower() if ch.isalnum() else " " for ch in raw)
    return [tok for tok in cleaned.split() if tok]


def _build_match_queries(raw_query: str) -> list[str]:
    tokens = _tokenize(raw_query)
    if not tokens:
        return []
    strict = " ".join(f'"{t}"' for t in tokens)
    content = [t for t in dict.fromkeys(tokens) if t not in _STOPWORDS]
    queries = [strict]
    if content:
        content_and = " ".join(f'"{t}"' for t in content)
        if content_and != strict:
            queries.append(content_and)
        if len(content) >= 2:
            queries.append(" OR ".join(f'"{t}"' for t in content[:10]))
    return queries


def _combined_score(rank_score: float, title: str, popularity: float, norm_query: str) -> float:
    norm_title = normalize_title(title)
    boost = 6.0 if norm_title == norm_query else (2.5 if norm_title.startswith(norm_query) else 0.0)
    return rank_score - (popularity * 1.5) - boost


def search_db(db_path: Path, query: str, limit: int = 5) -> tuple[list[dict[str, object]], float]:
    t0 = time.perf_counter()
    conn = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True)
    try:
        norm_query = normalize_title(query)
        candidates: dict[int, dict[str, object]] = {}

        row = conn.execute(
            "SELECT id, title, lead, sections, word_count, popularity FROM articles WHERE normalized_title = ? LIMIT 1",
            (norm_query,),
        ).fetchone()
        if row:
            candidates[row[0]] = {
                "id": row[0], "title": row[1], "lead": row[2],
                "sections": json.loads(row[3]), "word_count": row[4],
                "popularity": row[5], "rank_score": -50.0, "exact": 2,
                "matched_redirect": None,
            }

        if not candidates:
            rrow = conn.execute(
                """
                SELECT a.id, a.title, a.lead, a.sections, a.word_count, a.popularity, r.display_title
                FROM redirects r JOIN articles a ON a.id = r.article_id
                WHERE r.normalized_title = ? LIMIT 1
                """,
                (norm_query,),
            ).fetchone()
            if rrow:
                candidates[rrow[0]] = {
                    "id": rrow[0], "title": rrow[1], "lead": rrow[2],
                    "sections": json.loads(rrow[3]), "word_count": rrow[4],
                    "popularity": rrow[5], "rank_score": -40.0, "exact": 1,
                    "matched_redirect": rrow[6],
                }

        cap = max(limit * 4, 25)
        for match_expr in _build_match_queries(query):
            if len(candidates) >= cap:
                break
            rows = conn.execute(
                """
                SELECT a.id, a.title, a.lead, a.sections, a.word_count, a.popularity,
                       bm25(articles_fts, 10.0, 6.0, 3.0, 1.0) AS rank_score
                FROM articles_fts
                JOIN articles a ON a.id = articles_fts.rowid
                WHERE articles_fts MATCH ?
                ORDER BY rank_score ASC
                LIMIT ?
                """,
                (match_expr, cap - len(candidates) + 10),
            ).fetchall()
            for r in rows:
                existing = candidates.get(r[0])
                if existing is None:
                    candidates[r[0]] = {
                        "id": r[0], "title": r[1], "lead": r[2],
                        "sections": json.loads(r[3]), "word_count": r[4],
                        "popularity": r[5], "rank_score": r[6], "exact": 0,
                        "matched_redirect": None,
                    }
                elif r[6] < float(existing["rank_score"]):
                    existing["rank_score"] = r[6]

        ranked = sorted(
            candidates.values(),
            key=lambda c: (-int(c["exact"]), _combined_score(float(c["rank_score"]), str(c["title"]), float(c["popularity"]), norm_query)),
        )[:limit]
        elapsed_ms = (time.perf_counter() - t0) * 1000.0
        return ranked, elapsed_ms
    finally:
        conn.close()


def read_article(db_path: Path, title: str, section: str | None = None, max_chars: int = 8_000) -> tuple[dict[str, object] | None, float]:
    t0 = time.perf_counter()
    conn = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True)
    try:
        norm = normalize_title(title)
        redirect_from: str | None = None
        row = conn.execute(
            "SELECT id, title, sections, body_zlib, word_count FROM articles WHERE normalized_title = ? LIMIT 1",
            (norm,),
        ).fetchone()
        if row is None:
            rrow = conn.execute(
                """
                SELECT a.id, a.title, a.sections, a.body_zlib, a.word_count, r.display_title
                FROM redirects r JOIN articles a ON a.id = r.article_id
                WHERE r.normalized_title = ? LIMIT 1
                """,
                (norm,),
            ).fetchone()
            if rrow is not None:
                row = rrow[:5]
                redirect_from = rrow[5]

        if row is None:
            tokens = _tokenize(title)
            if tokens:
                tq = "title : (" + " ".join(f'"{t}"' for t in tokens[:10]) + ")"
                row = conn.execute(
                    """
                    SELECT a.id, a.title, a.sections, a.body_zlib, a.word_count
                    FROM articles_fts JOIN articles a ON a.id = articles_fts.rowid
                    WHERE articles_fts MATCH ?
                    ORDER BY bm25(articles_fts, 10.0, 6.0, 3.0, 1.0) ASC, a.popularity DESC
                    LIMIT 1
                    """,
                    (tq,),
                ).fetchone()

        if row is None:
            return None, (time.perf_counter() - t0) * 1000.0

        body = zlib.decompress(row[3]).decode("utf-8")
        content = body
        resolved_section = "Full article"
        if section:
            req = section.strip().lower()
            lines = body.splitlines(keepends=True)
            headings: list[tuple[int, str, int]] = []
            pos = 0
            for ln in lines:
                m = _HEADING_LINE_RE.match(ln.rstrip("\r\n"))
                if m:
                    headings.append((len(m.group(1)), m.group(2).strip(), pos))
                pos += len(ln)
            if req in ("lead", "intro", "introduction", "summary"):
                end_pos = headings[0][2] if headings else len(body)
                content = body[:end_pos].strip()
                resolved_section = "Lead"
            else:
                match = next((h for h in headings if h[1].lower() == req), None)
                if match is None:
                    match = next((h for h in headings if h[1].lower().startswith(req)), None)
                if match is None:
                    match = next((h for h in headings if req in h[1].lower()), None)
                if match is not None:
                    idx = headings.index(match)
                    end_pos = next((h[2] for h in headings[idx + 1 :] if h[0] <= match[0]), len(body))
                    content = body[match[2] : end_pos].strip()
                    resolved_section = match[1]
                else:
                    content = f"[Section '{section}' not found]"

        elapsed_ms = (time.perf_counter() - t0) * 1000.0
        return {
            "title": row[1],
            "sections": json.loads(row[2]),
            "section": resolved_section,
            "word_count": row[4],
            "resolved_from": redirect_from,
            "content": content[:max_chars],
            "truncated": len(content) > max_chars,
        }, elapsed_ms
    finally:
        conn.close()


def inspect_info(db_path: Path) -> dict[str, str]:
    conn = sqlite3.connect(f"file:{db_path}?mode=ro", uri=True)
    try:
        return dict(conn.execute("SELECT key, value FROM meta").fetchall())
    finally:
        conn.close()


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Query an offline NanoChat Wikipedia SQLite database.")
    parser.add_argument("--db", type=Path, required=True, help="Path to enwiki-nano.db")
    parser.add_argument("--search", type=str, default=None, help="Search query")
    parser.add_argument("--read", type=str, default=None, help="Article title to read")
    parser.add_argument("--section", type=str, default=None, help="Optional section name for --read")
    parser.add_argument("--limit", type=int, default=5, help="Max search hits (default: 5)")
    parser.add_argument("--max-chars", type=int, default=8_000, help="Max article chars to print (default: 8000)")
    parser.add_argument("--info", action="store_true", help="Show database metadata")
    args = parser.parse_args(argv)

    if args.info:
        meta = inspect_info(args.db)
        print(f"Database: {args.db} ({args.db.stat().st_size / 1e6:.2f} MB)")
        for k in sorted(meta):
            print(f"  {k}: {meta[k]}")

    if args.search:
        hits, ms = search_db(args.db, args.search, limit=args.limit)
        print(f"\nSearch '{args.search}' -> {len(hits)} hit(s) in {ms:.2f} ms:")
        for i, h in enumerate(hits, 1):
            redir = f" (via redirect: {h['matched_redirect']})" if h["matched_redirect"] else ""
            print(f"  [{i}] {h['title']}{redir} — {h['word_count']} words, pop={h['popularity']:.3f}")
            print(f"      {h['lead']}")

    if args.read:
        page, ms = read_article(args.db, args.read, section=args.section, max_chars=args.max_chars)
        if page is None:
            print(f"\nArticle '{args.read}' not found ({ms:.2f} ms).")
            return 1
        redir = f" (redirected from {page['resolved_from']})" if page["resolved_from"] else ""
        print(f"\n=== {page['title']}{redir} [{page['section']}] ({ms:.2f} ms) ===")
        print(f"Sections: {', '.join(page['sections'])}\n")
        print(page["content"])
        if page["truncated"]:
            print("\n... [truncated]")

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
