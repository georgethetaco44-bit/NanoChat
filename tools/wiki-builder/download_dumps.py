#!/usr/bin/env python3
"""
Discovers and downloads the latest English Wikipedia multistream dump, index,
and latest monthly Wikimedia pageview_complete dump with HTTP Range resume.
"""

from __future__ import annotations

import argparse
import re
import shutil
import sys
import urllib.error
import urllib.request
from pathlib import Path

WIKI_LATEST_BASE = "https://dumps.wikimedia.org/enwiki/latest/"
PAGEVIEWS_BASE = "https://dumps.wikimedia.org/other/pageview_complete/monthly/"
USER_AGENT = "NanoChat-WikiBuilder/1.0 (https://github.com/nanochat; offline-wiki-setup)"

ARTICLES_FILENAME = "enwiki-latest-pages-articles-multistream.xml.bz2"
INDEX_FILENAME = "enwiki-latest-pages-articles-multistream-index.txt.bz2"
RECOMMENDED_FREE_BYTES = 55 * 1024 * 1024 * 1024  # ~55 GB headroom for dumps + staging + DB


def _http_get_text(url: str) -> str:
    req = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    with urllib.request.urlopen(req, timeout=30) as resp:
        return resp.read().decode("utf-8", errors="replace")


def _head_size(url: str) -> int | None:
    req = urllib.request.Request(url, method="HEAD", headers={"User-Agent": USER_AGENT})
    try:
        with urllib.request.urlopen(req, timeout=30) as resp:
            cl = resp.headers.get("Content-Length")
            return int(cl) if cl and cl.isdigit() else None
    except Exception:
        return None


def discover_latest_pageviews_url() -> str | None:
    """Finds the latest `pageviews-YYYYMM-user.bz2` URL from Wikimedia dumps."""
    try:
        root_html = _http_get_text(PAGEVIEWS_BASE)
    except Exception:
        return None
    years = sorted(set(re.findall(r'href="(\d{4})/"', root_html)), reverse=True)
    for year in years[:2]:
        try:
            year_html = _http_get_text(f"{PAGEVIEWS_BASE}{year}/")
        except Exception:
            continue
        months = sorted(set(re.findall(r'href="(\d{4}-\d{2})/"', year_html)), reverse=True)
        for ym in months:
            try:
                month_html = _http_get_text(f"{PAGEVIEWS_BASE}{year}/{ym}/")
            except Exception:
                continue
            matches = re.findall(r'href="(pageviews-\d{6}-user\.bz2)"', month_html)
            if matches:
                return f"{PAGEVIEWS_BASE}{year}/{ym}/{sorted(matches)[-1]}"
    return None


def download_file(url: str, dest: Path, dry_run: bool = False) -> None:
    remote_size = _head_size(url)
    existing_size = dest.stat().st_size if dest.exists() else 0

    size_label = f"{remote_size / 1e9:.2f} GB" if remote_size else "unknown size"
    if dry_run:
        print(f"[Dry-run] {url} -> {dest} ({size_label}, local={existing_size / 1e9:.2f} GB)")
        return

    if remote_size is not None and existing_size == remote_size:
        print(f"[Skip] Already complete: {dest.name} ({size_label})")
        return

    dest.parent.mkdir(parents=True, exist_ok=True)
    headers = {"User-Agent": USER_AGENT}
    mode = "wb"
    if existing_size > 0 and (remote_size is None or existing_size < remote_size):
        headers["Range"] = f"bytes={existing_size}-"
        mode = "ab"
        print(f"[Resume] {dest.name} from {existing_size / 1e6:.1f} MB ({size_label})")
    else:
        existing_size = 0
        print(f"[Download] {dest.name} ({size_label})")

    req = urllib.request.Request(url, headers=headers)
    try:
        with urllib.request.urlopen(req, timeout=60) as resp:
            if mode == "ab" and resp.status != 206:
                mode = "wb"
                existing_size = 0
            downloaded = existing_size
            last_report = downloaded
            with dest.open(mode) as fh:
                while True:
                    chunk = resp.read(1024 * 1024)
                    if not chunk:
                        break
                    fh.write(chunk)
                    downloaded += len(chunk)
                    if downloaded - last_report >= 50 * 1024 * 1024:
                        last_report = downloaded
                        if remote_size:
                            pct = 100.0 * downloaded / remote_size
                            print(f"  {dest.name}: {downloaded / 1e9:.2f} / {remote_size / 1e9:.2f} GB ({pct:.1f}%)")
                        else:
                            print(f"  {dest.name}: {downloaded / 1e9:.2f} GB")
        print(f"[Done] {dest.name}")
    except urllib.error.HTTPError as exc:
        if exc.code == 416 and remote_size is not None and existing_size >= remote_size:
            print(f"[Skip] Already complete: {dest.name}")
            return
        raise


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="Download English Wikipedia dumps for offline NanoChat build.")
    parser.add_argument("--out-dir", type=Path, default=Path("wiki-dumps"), help="Output directory (default: ./wiki-dumps)")
    parser.add_argument("--skip-pageviews", action="store_true", help="Skip downloading monthly pageviews dump")
    parser.add_argument("--dry-run", action="store_true", help="Discover URLs and sizes without downloading")
    args = parser.parse_args(argv)

    args.out_dir.mkdir(parents=True, exist_ok=True)
    free_bytes = shutil.disk_usage(args.out_dir).free
    if free_bytes < RECOMMENDED_FREE_BYTES:
        print(
            f"[Warning] Free disk space in {args.out_dir} is {free_bytes / 1e9:.1f} GB "
            f"(recommended >= {RECOMMENDED_FREE_BYTES / 1e9:.0f} GB).",
            file=sys.stderr,
        )

    urls: list[tuple[str, Path]] = [
        (WIKI_LATEST_BASE + INDEX_FILENAME, args.out_dir / INDEX_FILENAME),
        (WIKI_LATEST_BASE + ARTICLES_FILENAME, args.out_dir / ARTICLES_FILENAME),
    ]

    if not args.skip_pageviews:
        pv_url = discover_latest_pageviews_url()
        if pv_url:
            urls.append((pv_url, args.out_dir / pv_url.rsplit("/", 1)[-1]))
        else:
            print("[Warning] Could not auto-discover latest pageview_complete URL; skipping pageviews.", file=sys.stderr)

    for url, dest in urls:
        download_file(url, dest, dry_run=args.dry_run)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
