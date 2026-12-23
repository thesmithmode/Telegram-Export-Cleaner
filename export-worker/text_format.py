import re
from bisect import bisect_right
from datetime import datetime
from typing import Optional
from urllib.parse import quote

from models import ExportedMessage, MessageEntity


EXPORT_TEXT_FORMAT_VERSION = 2
_CARD_TYPES = frozenset({"bank_card", "bank_card_number"})
_NEWLINE_RE = re.compile(r"\r\n|\r|\n")
_URL_SCHEME_RE = re.compile(r"^([A-Za-z][A-Za-z0-9+.-]*):")
_ALLOWED_LINK_SCHEMES = {"http", "https", "ftp", "ftps", "mailto", "tel", "tg", "geo", "magnet"}


def format_java_export_date(date_str: Optional[str]) -> str:
    if not date_str:
        return ""
    if len(date_str) > 19 and date_str[19] in ("+", "-", "Z"):
        return ""
    try:
        normalized = date_str[:19]
        dt = datetime.strptime(normalized, "%Y-%m-%dT%H:%M:%S")
        return dt.strftime("%Y%m%d")
    except (TypeError, ValueError):
        return ""


def parse_keywords(raw: Optional[str]) -> list[str]:
    if not raw:
        return []
    return [part.strip().lower() for part in raw.split(",") if part.strip()]


def normalize_export_text(text: str) -> str:
    return _NEWLINE_RE.sub(" ", text)


def _utf16_slice_map(text: str) -> list[Optional[int]]:
    """Map Telegram UTF-16 code-unit offsets to Python string indexes."""
    offsets = [0]
    for index, char in enumerate(text):
        if ord(char) > 0xFFFF:
            offsets.append(None)  # UTF-16 offset inside a surrogate pair is not a character boundary.
        offsets.append(index + 1)
    return offsets


def for_export(msg: ExportedMessage) -> ExportedMessage:
    """Apply Telegram's explicit bank-card spans to output, without changing the canonical message."""
    entities = msg.text_entities
    if not entities:
        return msg
    ranges = sorted((e.offset, e.offset + e.length) for e in entities if e.type in _CARD_TYPES)
    if not ranges:
        return msg

    value = msg.text or ""
    offsets = _utf16_slice_map(value)
    merged: list[tuple[int, int]] = []
    for start, end in ranges:
        if start < 0 or end <= start or end >= len(offsets) or offsets[start] is None or offsets[end] is None:
            # An explicit marker without trustworthy boundaries cannot be safely expanded.
            return msg.model_copy(update={"text": "[CARD]", "text_entities": None})
        if merged and start < merged[-1][1]:
            merged[-1] = (merged[-1][0], max(merged[-1][1], end))
        else:
            merged.append((start, end))

    parts = []
    ends = []
    shifts = [0]
    cursor = 0
    for start, end in merged:
        parts.extend((value[cursor:offsets[start]], "[CARD]"))
        cursor = offsets[end]
        ends.append(end)
        shifts.append(shifts[-1] + len("[CARD]") - (end - start))
    parts.append(value[cursor:])

    adjusted = []
    for entity in entities:
        if entity.type in _CARD_TYPES:
            continue
        before = bisect_right(ends, entity.offset)
        if before < len(merged) and merged[before][0] < entity.offset + entity.length:
            # Do not retain a link target or formatting overlapping the masked span.
            continue
        adjusted.append(entity.model_copy(update={"offset": entity.offset + shifts[before]}))
    return msg.model_copy(update={"text": "".join(parts), "text_entities": adjusted or None})


def _markdown_link_escape(value: str) -> str:
    return re.sub(r"([\\`*_{}\[\]()#+|>~-])", r"\\\1", value)


def _markdown_url_escape(value: str) -> str:
    return quote(value, safe=":/?#@!$&'*+,;=%-._~")


def render_message_links(text: str, entities: list[MessageEntity] | None) -> str:
    """Render embedded Telegram links, preserving the text of invalid entities."""
    if not entities:
        return text
    offsets = _utf16_slice_map(text)
    spans = []
    for entity in entities:
        if entity.type not in {"text_url", "text_link"} or not entity.url:
            continue
        start = entity.offset
        end = start + entity.length
        if start < 0 or entity.length <= 0 or end >= len(offsets):
            continue
        py_start, py_end = offsets[start], offsets[end]
        if py_start is None or py_end is None:
            continue
        url = entity.url.strip()
        scheme = _URL_SCHEME_RE.match(url)
        if not url or url.startswith("//") or (scheme and scheme.group(1).lower() not in _ALLOWED_LINK_SCHEMES):
            continue
        try:
            escaped_url = _markdown_url_escape(url)
        except UnicodeError:
            continue
        label = _markdown_link_escape(text[py_start:py_end])
        spans.append((py_start, py_end, f"[{label}]({escaped_url})"))
    # Keep only valid, non-overlapping entities. Stable order favors earliest Telegram entity.
    spans.sort(key=lambda span: (span[0], span[1]))
    output = []
    cursor = 0
    for start, end, rendered in spans:
        if start < cursor:
            continue
        output.append(text[cursor:start])
        output.append(rendered)
        cursor = end
    output.append(text[cursor:])
    return "".join(output)


def format_linked_message_line(msg: ExportedMessage, include_keywords=None, exclude_keywords=None) -> Optional[str]:
    if msg is None or msg.type == "service":
        return None
    date = format_java_export_date(msg.date)
    if not date:
        return None
    msg = for_export(msg)
    visible_text = msg.text or ""
    if not line_matches_keywords(visible_text.lower(), include_keywords, exclude_keywords):
        return None
    if not visible_text.strip():
        return None
    return f"{date} {normalize_export_text(render_message_links(visible_text, msg.text_entities))}"


def build_export_cache_fields(msg: ExportedMessage) -> tuple[Optional[str], Optional[str], int]:
    if msg is None or msg.type == "service":
        return None, None, EXPORT_TEXT_FORMAT_VERSION
    date = format_java_export_date(msg.date)
    if not date:
        return None, None, EXPORT_TEXT_FORMAT_VERSION
    text = for_export(msg).text or ""
    if not text.strip():
        return None, text.lower(), EXPORT_TEXT_FORMAT_VERSION
    normalized = normalize_export_text(text)
    return f"{date} {normalized}", text.lower(), EXPORT_TEXT_FORMAT_VERSION


def line_matches_keywords(
    filter_text: Optional[str],
    include_keywords: Optional[list[str]] = None,
    exclude_keywords: Optional[list[str]] = None,
) -> bool:
    text = filter_text or ""
    if include_keywords and not any(kw in text for kw in include_keywords):
        return False
    if exclude_keywords and any(kw in text for kw in exclude_keywords):
        return False
    return True


def format_cached_message_line(
    msg: ExportedMessage,
    include_keywords: Optional[list[str]] = None,
    exclude_keywords: Optional[list[str]] = None,
) -> Optional[str]:
    line, filter_text, _ = build_export_cache_fields(msg)
    if line is None:
        return None
    if not line_matches_keywords(filter_text, include_keywords, exclude_keywords):
        return None
    return line
