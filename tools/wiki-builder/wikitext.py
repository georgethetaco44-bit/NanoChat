"""MediaWiki wikitext parsing, filtering, and Markdown cleaning utilities."""

from __future__ import annotations

import html
import re

_WHITESPACE_RE = re.compile(r"\s+")
_REDIRECT_RE = re.compile(
    r"^\s*#redirect\s*:?\s*\[\[([^\]\n|#]+)(?:#[^\]\n|]*)?(?:\|[^\]\n]*)?\]\]",
    re.IGNORECASE,
)
_COMMENT_RE = re.compile(r"<!--.*?-->", re.DOTALL)
_BLOCK_TAG_RE = re.compile(
    r"<(ref|gallery|timeline|score|noinclude|imagemap|templatestyles|math|chem)\b[^>]*>.*?</\1\s*>",
    re.IGNORECASE | re.DOTALL,
)
_SELF_CLOSING_TAG_RE = re.compile(
    r"<(?:ref|templatestyles|br|hr)\b[^>]*/?>",
    re.IGNORECASE,
)
_REMAINING_TAG_RE = re.compile(r"</?[a-zA-Z][^>]*>")
_DISAMBIG_TEMPLATE_RE = re.compile(
    r"\{\{\s*(?:disambiguation|disambig|dab|hndis|geodis|surname|given name|numberdis|"
    r"set index|si|airport disambiguation|hospital disambiguation|school disambiguation|"
    r"road disambiguation|species latin name disambiguation|letter-numbercombdisambig|"
    r"call sign disambiguation|ship index|mountain index)\b",
    re.IGNORECASE,
)
_DISAMBIG_CAT_RE = re.compile(
    r"\[\[\s*Category\s*:[^\]]*disambiguation(?:\s+pages)?\s*(?:\|[^\]]*)?\]\]",
    re.IGNORECASE,
)
_STUB_TEMPLATE_RE = re.compile(
    r"\{\{\s*(?:[a-z0-9 _-]+-)?stub(?:\s*\|[^}]*)?\}\}",
    re.IGNORECASE,
)
_LINK_RE = re.compile(r"\[\[([^\]\n|#]+)(?:#[^\]\n|]*)?(?:\|[^\]\n]*)?\]\]")
_EXT_LINK_RE = re.compile(r"\[https?://[^\s\]]+(?:\s+([^\]]+))?\]")
_HEADING_RE = re.compile(r"^(={2,6})\s*(.+?)\s*\1\s*$", re.MULTILINE)
_BOLD_ITALIC_RE = re.compile(r"'{2,5}")
_MULTI_NEWLINE_RE = re.compile(r"\n{3,}")
_TRAILING_SPACE_RE = re.compile(r"[ \t]+\n")

_IGNORED_NAMESPACES = frozenset({
    "file", "image", "category", "wikipedia", "wp", "help", "template",
    "portal", "special", "module", "media", "talk", "user", "draft",
    "book", "timedtext", "mediawiki",
})

_TRAILING_BOILERPLATE = frozenset({
    "see also", "references", "notes", "further reading", "external links",
    "bibliography", "sources", "citations", "footnotes", "works cited",
    "gallery", "notes and references", "references and notes",
})

_EXCLUDED_LIST_PREFIXES = (
    "index of ",
    "list of minor planets",
    "list of asteroids",
    "list of ngc objects",
    "list of stars in ",
    "list of moths of ",
    "list of beetles of ",
    "list of butterflies of ",
    "list of diptera of ",
    "list of postal codes",
    "list of zip codes",
    "list of telephone area codes",
)


def normalize_title(title: str) -> str:
    """Normalizes a Wikipedia title for case-insensitive canonical/redirect lookup."""
    return _WHITESPACE_RE.sub(" ", title.strip().replace("_", " ")).lower()


def extract_redirect_target(wikitext: str) -> str | None:
    """Returns the redirect target title if [wikitext] is a redirect, else None."""
    if not wikitext:
        return None
    m = _REDIRECT_RE.match(wikitext)
    if not m:
        return None
    target = m.group(1).strip()
    if not target:
        return None
    return target.replace("_", " ")


def is_disambiguation(title: str, wikitext: str) -> bool:
    """Returns True when an article is a disambiguation or set-index page."""
    if title.strip().lower().endswith("(disambiguation)"):
        return True
    if _DISAMBIG_TEMPLATE_RE.search(wikitext):
        return True
    if _DISAMBIG_CAT_RE.search(wikitext):
        return True
    return False


def is_stub(wikitext: str, word_count: int, min_words: int = 250) -> bool:
    """Returns True when an article is a stub or falls below [min_words]."""
    if word_count < min_words:
        return True
    if word_count < 600 and _STUB_TEMPLATE_RE.search(wikitext):
        return True
    return False


def is_excluded_list_title(title: str, exclude_all_lists: bool = False) -> bool:
    """Filters out directory-style spam/index lists (or all 'List of ...' pages)."""
    norm = normalize_title(title)
    if exclude_all_lists and norm.startswith(("list of ", "lists of ")):
        return True
    return norm.startswith(_EXCLUDED_LIST_PREFIXES)


def extract_internal_links(wikitext: str) -> list[str]:
    """Extracts normalized mainspace internal Wikipedia link targets from [wikitext]."""
    targets: list[str] = []
    for match in _LINK_RE.finditer(wikitext):
        raw = match.group(1).strip()
        if not raw:
            continue
        if ":" in raw:
            prefix = raw.split(":", 1)[0].strip().lower()
            if prefix in _IGNORED_NAMESPACES or (2 <= len(prefix) <= 3 and prefix.isalpha()):
                continue
        norm = normalize_title(raw)
        if norm:
            targets.append(norm)
    return targets


def _strip_tables(text: str) -> str:
    """Removes MediaWiki `{| ... |}` tables using balanced delimiter depth."""
    out: list[str] = []
    i = 0
    n = len(text)
    depth = 0
    while i < n:
        if text[i : i + 2] == "{|":
            depth += 1
            i += 2
            continue
        if depth > 0 and text[i : i + 2] == "|}":
            depth -= 1
            i += 2
            continue
        if depth == 0:
            out.append(text[i])
        i += 1
    return "".join(out)


def _rescue_template(inner: str) -> str:
    """Extracts readable inline text for common formatting templates; drops others."""
    if not inner:
        return ""
    if ":" in inner and "|" not in inner.split(":", 1)[0]:
        head, arg = inner.split(":", 1)
        name = head.strip().lower()
        if name == "formatnum":
            return arg.strip()
        return ""

    parts = inner.split("|")
    name = parts[0].strip().lower()
    args = [p.strip() for p in parts[1:] if not re.match(r"^[a-zA-Z0-9_-]+\s*=", p.strip())]
    kv = {}
    for p in parts[1:]:
        if "=" in p:
            k, v = p.split("=", 1)
            kv[k.strip().lower()] = v.strip()

    if name == "convert" and len(args) >= 2:
        if len(args) >= 4 and args[1] in ("to", "and", "-", "–"):
            return f"{args[0]} {args[1]} {args[2]} {args[3]}".strip()
        return f"{args[0]} {args[1]}".strip()
    if (name == "lang" or name.startswith("lang-")) and args:
        return args[-1]
    if name == "nihongo" and args:
        return args[0]
    if name in ("circa", "c."):
        return f"c. {args[0]}" if args else "c."
    if name == "as of" and args:
        return f"As of {' '.join(args[:2])}".strip()
    if name in ("nowrap", "small", "big", "strong") and args:
        return args[0]
    if name == "abbr" and args:
        return args[0]
    if name == "formatnum" and args:
        return args[0]
    if name == "val" and args:
        unit = kv.get("u") or kv.get("ul") or (args[1] if len(args) > 1 else "")
        return f"{args[0]} {unit}".strip()
    return ""


def _process_templates(text: str) -> str:
    """Removes/rescues balanced `{{ ... }}` templates without catastrophic backtracking."""
    out: list[str] = []
    stack: list[int] = []
    i = 0
    n = len(text)
    while i < n:
        if text[i : i + 2] == "{{":
            stack.append(len(out))
            out.append("{{")
            i += 2
            continue
        if text[i : i + 2] == "}}" and stack:
            start_idx = stack.pop()
            raw_inner = "".join(out[start_idx + 1 :])
            del out[start_idx:]
            rescued = _rescue_template(raw_inner)
            if rescued:
                out.append(rescued)
            i += 2
            continue
        out.append(text[i])
        i += 1
    return "".join(out)


def _process_wikilinks(text: str) -> str:
    """Strips File/Image/Category/interwiki links and converts `[[Target|Display]]` to text."""
    out: list[str] = []
    i = 0
    n = len(text)
    while i < n:
        if text[i : i + 2] == "[[":
            depth = 1
            j = i + 2
            while j < n and depth > 0:
                if text[j : j + 2] == "[[":
                    depth += 1
                    j += 2
                elif text[j : j + 2] == "]]":
                    depth -= 1
                    j += 2
                else:
                    j += 1
            if depth == 0:
                inner = text[i + 2 : j - 2]
                target = inner.split("|", 1)[0].strip()
                if ":" in target:
                    prefix = target.split(":", 1)[0].strip().lower()
                    if prefix in _IGNORED_NAMESPACES or (2 <= len(prefix) <= 3 and prefix.isalpha()):
                        i = j
                        continue
                if "|" in inner:
                    display = inner.rsplit("|", 1)[1].strip()
                    out.append(display or target.split("#", 1)[0].strip())
                else:
                    out.append(target.split("#", 1)[0].strip())
                i = j
                continue
        out.append(text[i])
        i += 1
    return "".join(out)


def _extract_lead(full_text: str, max_chars: int) -> str:
    """Extracts the article lead before the first `##` heading, trimmed cleanly."""
    if not full_text:
        return ""
    lines = full_text.splitlines()
    lead_lines: list[str] = []
    for line in lines:
        if line.startswith("## "):
            break
        lead_lines.append(line)
    lead = _WHITESPACE_RE.sub(" ", " ".join(lead_lines)).strip()
    if len(lead) <= max_chars:
        return lead
    cut = lead.rfind(". ", 0, max_chars)
    if cut >= max_chars // 2:
        return lead[: cut + 1].strip()
    space = lead.rfind(" ", 0, max_chars - 1)
    if space >= max_chars // 2:
        return lead[:space].strip() + "…"
    return lead[: max_chars - 1].strip() + "…"


def clean_wikitext(wikitext: str, lead_max_chars: int = 600) -> tuple[str, str, list[str], int]:
    """
    Converts raw MediaWiki wikitext into clean Markdown text.

    Returns `(full_clean_text, lead_text, section_headings, word_count)`.
    """
    if not wikitext:
        return "", "", [], 0

    text = _COMMENT_RE.sub(" ", wikitext)
    text = _BLOCK_TAG_RE.sub(" ", text)
    text = _SELF_CLOSING_TAG_RE.sub(" ", text)
    text = _strip_tables(text)
    text = _process_templates(text)
    text = _process_wikilinks(text)
    text = _EXT_LINK_RE.sub(lambda m: m.group(1).strip() if m.group(1) else "", text)
    text = _REMAINING_TAG_RE.sub("", text)
    text = html.unescape(text)
    text = _BOLD_ITALIC_RE.sub("", text)

    # Convert MediaWiki headings and strip trailing boilerplate sections.
    sections: list[str] = []
    cleaned_lines: list[str] = []
    for raw_line in text.splitlines():
        line = raw_line.strip()
        m = _HEADING_RE.match(line)
        if m:
            level = len(m.group(1))
            heading = _WHITESPACE_RE.sub(" ", m.group(2)).strip()
            if level == 2 and heading.lower() in _TRAILING_BOILERPLATE:
                break
            if heading:
                sections.append(heading)
                cleaned_lines.append(f"{'#' * level} {heading}")
            continue
        if line.startswith(("[[Category:", "[[category:")):
            continue
        cleaned_lines.append(raw_line.rstrip())

    joined = "\n".join(cleaned_lines)
    joined = _TRAILING_SPACE_RE.sub("\n", joined)
    joined = _MULTI_NEWLINE_RE.sub("\n\n", joined).strip()

    lead = _extract_lead(joined, lead_max_chars)
    word_count = len(joined.split())
    return joined, lead, sections, word_count
