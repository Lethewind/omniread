"""Runtime discovery of redistributable fonts already installed on this machine.

No font files are copied into the repository and no user-specific absolute
paths are hard-coded: the search uses fontconfig (fc-match) when available and
otherwise scans standard system locations and the current user's font
directory via Path.home().
"""
from __future__ import annotations

import os
import subprocess
from pathlib import Path

SYSTEM_FONT_ROOTS = [
    Path("/usr/share/fonts"),
    Path("/usr/local/share/fonts"),
    Path("/usr/lib/fonts"),
]

# (family query, candidate globs in preference order)
_CJK_QUERIES = [
    "Noto Sans CJK JP",
    "Noto Sans CJK",
    "IPAGothic",
    "IPAexGothic",
    "TakaoGothic",
    "Source Han Sans JP",
]
_CJK_GLOBS = [
    "**/NotoSansCJK*Regular*.ttc",
    "**/NotoSansCJK*.ttc",
    "**/NotoSerifCJK*Regular*.ttc",
    "**/ipa*gothic*.ttf",
    "**/IPA*.ttf",
    "**/TakaoGothic*.ttf",
    "**/SourceHanSans*JP*.otf",
]

_SERIF_QUERIES = [
    "Liberation Serif",
    "DejaVu Serif",
    "Times New Roman",
    "Noto Serif",
]
_SERIF_GLOBS = [
    "**/LiberationSerif-Regular.ttf",
    "**/LiberationSerif.ttf",
    "**/DejaVuSerif.ttf",
    "**/NotoSerif-Regular.ttf",
]
_BOLD_GLOBS = [
    "**/LiberationSerif-Bold.ttf",
    "**/DejaVuSerif-Bold.ttf",
    "**/NotoSerif-Bold.ttf",
]
_ITALIC_GLOBS = [
    "**/LiberationSerif-Italic.ttf",
    "**/DejaVuSerif-Italic.ttf",
    "**/NotoSerif-Italic.ttf",
]


def _fc_match(query: str) -> str | None:
    try:
        out = subprocess.run(
            ["fc-match", "-f", "%{file}", query],
            capture_output=True,
            text=True,
            timeout=10,
        )
    except (FileNotFoundError, subprocess.SubprocessError):
        return None
    path = out.stdout.strip()
    if path and Path(path).is_file():
        return path
    return None


def _scan(globs: list[str]) -> str | None:
    roots = SYSTEM_FONT_ROOTS + [Path.home() / ".local" / "share" / "fonts"]
    for root in roots:
        if not root.is_dir():
            continue
        for pattern in globs:
            hits = sorted(root.glob(pattern))
            if hits:
                return str(hits[0])
    return None


def find_cjk_font() -> tuple[str, int]:
    """Return (path, ttc face index) for a Japanese-capable font."""
    env = os.environ.get("OMNIREAD_CJK_FONT")
    if env and Path(env).is_file():
        return env, 0
    for query in _CJK_QUERIES:
        hit = _fc_match(query)
        if hit:
            return hit, 0
    hit = _scan(_CJK_GLOBS)
    if hit:
        # Noto Sans CJK ttc ships JP as face 0 in the common packaging.
        return hit, 0
    raise RuntimeError(
        "No Japanese CJK font found. Install Noto Sans CJK JP or set "
        "OMNIREAD_CJK_FONT to a local font file."
    )


def _find_serif(globs: list[str]) -> str:
    env = os.environ.get("OMNIREAD_LATIN_FONT")
    if env and Path(env).is_file():
        return env
    for query in _SERIF_QUERIES:
        hit = _fc_match(query)
        if hit:
            return hit
    hit = _scan(globs)
    if hit:
        return hit
    raise RuntimeError(
        "No Latin serif font found. Install Liberation Serif or DejaVu Serif."
    )


def find_serif_regular() -> str:
    return _find_serif(_SERIF_GLOBS)


def find_serif_bold() -> str:
    env = os.environ.get("OMNIREAD_LATIN_BOLD_FONT")
    if env and Path(env).is_file():
        return env
    hit = _fc_match("Liberation Serif:bold") or _fc_match("DejaVu Serif:bold")
    if hit:
        return hit
    hit = _scan(_BOLD_GLOBS)
    if hit:
        return hit
    return find_serif_regular()


def find_serif_italic() -> str:
    env = os.environ.get("OMNIREAD_LATIN_ITALIC_FONT")
    if env and Path(env).is_file():
        return env
    hit = _fc_match("Liberation Serif:italic") or _fc_match("DejaVu Serif:italic")
    if hit:
        return hit
    hit = _scan(_ITALIC_GLOBS)
    if hit:
        return hit
    return find_serif_regular()
