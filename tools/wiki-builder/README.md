# NanoChat Offline Wikipedia Builder (`tools/wiki-builder`)

Builds a self-contained **~5 GB**, **100% offline** English Wikipedia SQLite FTS5 knowledge base (`enwiki-nano.db`) of **~300,000–350,000** high-value full-length articles for NanoChat's on-device Gemini Nano tool calling (`search_wikipedia` and `read_wikipedia_article`).

## Prerequisites
- **Python 3.10+** with SQLite FTS5 enabled (verified on Python stdlib `sqlite3`).
- Optional speedup: `pip install lxml` (uses `lxml.etree` if available, falls back to stdlib `xml.etree.ElementTree`).
- Disk space: ~60 GB free during build (~22 GB compressed dump + ~1 GB pageviews + staging + ~5 GB output `.db`; you can delete dumps afterward).

## 1. Download English Wikipedia Dumps
Dry-run first to inspect URLs and sizes:
```bash
python3 tools/wiki-builder/download_dumps.py --out-dir ./wiki-dumps --dry-run
```
Download the multistream articles dump, multistream index, and latest monthly Wikimedia `pageview_complete` dump (supports HTTP `Range` resume):
```bash
python3 tools/wiki-builder/download_dumps.py --out-dir ./wiki-dumps
```

*(Optional)* Pre-aggregate monthly pageviews into a compact `.tsv.gz` for faster re-runs:
```bash
python3 tools/wiki-builder/pageviews.py ./wiki-dumps/pageviews-*-user.bz2 ./wiki-dumps/pageviews.tsv.gz
```

## 2. Build `enwiki-nano.db` (~5 GB Target)
Recommended build command using parallel multistream workers, pageviews + backlinks ranking, and `--target-articles 325000`:
```bash
python3 tools/wiki-builder/build_wiki_db.py \
  --dump ./wiki-dumps/enwiki-latest-pages-articles-multistream.xml.bz2 \
  --index ./wiki-dumps/enwiki-latest-pages-articles-multistream-index.txt.bz2 \
  --pageviews ./wiki-dumps/pageviews-*.bz2 \
  --output ./enwiki-nano.db \
  --target-articles 325000 \
  --min-words 250 \
  --min-chars 1500 \
  --fts-detail full
```

If interrupted after Pass 1, resume Pass 2 directly from staging:
```bash
python3 tools/wiki-builder/build_wiki_db.py ... --resume
```

### Size & Pruning Tuning
| Setting | Typical Size | Notes |
| --- | --- | --- |
| `--target-articles 325000 --fts-detail full` | **~4.7–5.3 GB** | Full phrase/proximity FTS5 BM25 + 325k full zlib-compressed articles |
| `--target-articles 350000 --fts-detail column` | **~3.4–3.9 GB** | Smaller FTS5 postings (`detail=column`); still supports full BM25 + AND/OR |
| `--target-articles 350000 --fts-detail full --max-fts-body-chars 18000` | **~4.6–5.0 GB** | Keeps 350k full articles while capping indexed FTS body length |

Omit `--pageviews` to rank strictly by internal Wikipedia backlinks + article length.

## Alternative: Fast Hugging Face Parquet Build (`build_from_hf.py`)
Instead of parsing the ~22 GB raw MediaWiki XML dump, you can build `enwiki-nano.db` directly from the pre-cleaned Hugging Face Parquet dataset (`Ada0220/wikipedia-en-nopic-2026-06-clean`, 286 shards / ~9.3 GB) joined with `NeuML/wikipedia-20260401` (`pageviews.sqlite`, ~2.06 GB):

1. Create a venv with `pyarrow` and download `pageviews.sqlite`:
   ```bash
   mkdir -p /home/deck/wiki-build
   uv venv /home/deck/wiki-build/.venv
   uv pip install --python /home/deck/wiki-build/.venv/bin/python pyarrow
   curl -L -C - -o /home/deck/wiki-build/pageviews.sqlite \
     https://huggingface.co/datasets/NeuML/wikipedia-20260401/resolve/main/pageviews.sqlite
   ```
2. Optional 3,000-article size calibration (saves Pass 1 staging for instant Pass 2 reuse):
   ```bash
   /home/deck/wiki-build/.venv/bin/python tools/wiki-builder/build_from_hf.py \
     --shards-dir /home/deck/wiki-build/shards \
     --pageviews-db /home/deck/wiki-build/pageviews.sqlite \
     --staging /home/deck/wiki-build/enwiki-nano.staging.db \
     --output /home/deck/wiki-build/cal-3k.db \
     --target-articles 325000 \
     --calibrate 3000
   ```
3. Build `/home/deck/wiki-build/enwiki-nano.db` (reusing downloaded shards & Pass 1 staging):
   ```bash
   /home/deck/wiki-build/.venv/bin/python tools/wiki-builder/build_from_hf.py \
     --shards-dir /home/deck/wiki-build/shards \
     --pageviews-db /home/deck/wiki-build/pageviews.sqlite \
     --staging /home/deck/wiki-build/enwiki-nano.staging.db \
     --output /home/deck/wiki-build/enwiki-nano.db \
     --target-articles 325000 \
     --fts-detail full \
     --max-fts-body-chars 24000 \
     --skip-download
   ```

## 3. Verify Locally
```bash
python3 tools/wiki-builder/query_wiki_db.py --db ./enwiki-nano.db --info
python3 tools/wiki-builder/query_wiki_db.py --db ./enwiki-nano.db --search "transistor bell labs"
python3 tools/wiki-builder/query_wiki_db.py --db ./enwiki-nano.db --read "Apollo 11" --section "Mission"
```

Run the builder test suite:
```bash
python3 -m unittest discover -s tools/wiki-builder -v
```

## 4. Deploy to Pixel 11 Pro (or any Android device)
Push directly over USB via `adb` (exact destination path is also displayed in NanoChat **Settings → Offline Wikipedia**):
```bash
adb shell mkdir -p /sdcard/Android/data/dev.nanochat/files/wiki
adb push ./enwiki-nano.db /sdcard/Android/data/dev.nanochat/files/wiki/enwiki-nano.db
```
Then open NanoChat → **Settings → Offline Wikipedia** and tap **Scan** (or use **Import .db** to pick a file from Downloads/USB storage).
