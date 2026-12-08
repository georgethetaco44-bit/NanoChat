"""Streaming loader and optional aggregator for Wikimedia pageview dumps."""

from __future__ import annotations

import bz2
import gzip
import io
import sys
import urllib.parse
from pathlib import Path
from typing import TextIO

from wikitext import normalize_title

_SUPPORTED_PROJECTS = frozenset({"en.wikipedia", "en.wikipedia.m", "en", "en.m"})


def _open_text_stream(path: Path) -> TextIO:
    suffix = path.suffix.lower()
    if suffix == ".bz2":
        return bz2.open(path, "rt", encoding="utf-8", errors="replace")
    if suffix == ".gz":
        return gzip.open(path, "rt", encoding="utf-8", errors="replace")
    if suffix == ".zst":
        try:
            import zstandard  # type: ignore
        except ImportError as exc:
            raise RuntimeError("zstandard package is required to read .zst files") from exc
        fh = path.open("rb")
        dctx = zstandard.ZstdDecompressor()
        return io.TextIOWrapper(dctx.stream_reader(fh), encoding="utf-8", errors="replace")
    return path.open("rt", encoding="utf-8", errors="replace")


def load_pageviews(path: Path) -> dict[str, int]:
    """
    Loads English Wikipedia pageviews from:
    - Wikimedia `pageview_complete` monthly dumps: `en.wikipedia <Title> <id> <access> <total> ...`
    - Legacy `pageviews`: `en <Title> <views> <bytes>`
    - Pre-aggregated 2-column TSV: `<Title>\\t<views>`
    """
    counts: dict[str, int] = {}
    with _open_text_stream(path) as stream:
        for raw_line in stream:
            line = raw_line.strip()
            if not line or line.startswith("#"):
                continue

            if "\t" in line:
                parts = line.split("\t")
                if len(parts) == 2:
                    raw_title, raw_count = parts
                    try:
                        views = int(raw_count)
                    except ValueError:
                        continue
                    title = normalize_title(urllib.parse.unquote(raw_title))
                    if title and views > 0:
                        counts[title] = counts.get(title, 0) + views
                    continue

            parts = line.split()
            if len(parts) < 3:
                continue
            project = parts[0].lower()
            if project not in _SUPPORTED_PROJECTS:
                continue

            raw_title = parts[1]
            if ":" in raw_title and raw_title.split(":", 1)[0].lower() in {
                "special", "file", "category", "wikipedia", "help", "template", "portal", "talk", "user"
            }:
                continue

            views = 0
            if len(parts) >= 5 and parts[0].lower().startswith("en.wikipedia"):
                # pageview_complete: project title page_id access total hourly...
                try:
                    views = int(parts[4])
                except ValueError:
                    continue
            else:
                # Legacy pageviews: en Title views bytes
                try:
                    views = int(parts[2])
                except ValueError:
                    continue

            if views <= 0:
                continue
            title = normalize_title(urllib.parse.unquote(raw_title))
            if title:
                counts[title] = counts.get(title, 0) + views
    return counts


def aggregate_pageviews_to_tsv(input_path: Path, output_path: Path) -> int:
    """Aggregates a raw pageview dump into a compact sorted 2-column TSV (.tsv or .tsv.gz)."""
    counts = load_pageviews(input_path)
    items = sorted(counts.items(), key=lambda kv: kv[1], reverse=True)
    opener = (
        (lambda p: gzip.open(p, "wt", encoding="utf-8"))
        if output_path.suffix.lower() == ".gz"
        else (lambda p: p.open("wt", encoding="utf-8"))
    )
    with opener(output_path) as out:
        for title, views in items:
            out.write(f"{title}\t{views}\n")
    return len(items)


if __name__ == "__main__":
    if len(sys.argv) != 3:
        print("Usage: python3 pageviews.py <monthly_pageviews.bz2> <out.tsv.gz>", file=sys.stderr)
        sys.exit(2)
    in_p = Path(sys.argv[1])
    out_p = Path(sys.argv[2])
    total = aggregate_pageviews_to_tsv(in_p, out_p)
    print(f"Wrote {total:,} normalized pageview entries to {out_p}")
