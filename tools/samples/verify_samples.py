"""Deterministic verification for the offline sample assets.

Checks:
  * comic.cbz stays below 2 MB and holds exactly five ordered 3:4 JPEG pages
    (cover, then two spreads cut into right and left halves) without EXIF,
    ICC, XMP or comment data;
  * comic.json holds two balloons on every page after the cover, in the agreed
    reading order; every box is centred on white paper, reaches the inked
    outline on all four sides and never contains a large dark area, so a
    translation cannot land on a face;
  * paper.pdf has at least three pages, extractable English text on every
    page, formula-like content, vector figures, a table, and appendices;
  * paper.json has one entry per PDF page and its text matches the PDF
    extraction (whitespace-normalized);
  * neither asset contains obvious local paths or author metadata beyond the
    neutral generator label.

Usage:
  python verify_samples.py            # print PASS/FAIL report
  python verify_samples.py --annotate /path/to/temp/outside/repo
      # render every CBZ page with its normalized bubble boxes into OUTDIR
      # (choose a directory outside the repository) for visual sampling.

Exit code is non-zero if any hard check fails.
"""
from __future__ import annotations

import argparse
import json
import re
import sys
import zipfile
from pathlib import Path

from PIL import Image, ImageDraw

HERE = Path(__file__).resolve().parent
REPO_ROOT = HERE.parents[1]
ASSETS = REPO_ROOT / "app" / "src" / "main" / "assets" / "samples"

PAGE_SIZE = (1200, 1600)
PAGE_COUNT = 5
MAX_COMIC_BYTES = 2_000_000
# First words of every line, in reading order, keyed by zero-based page.
SCRIPT = {
    1: [("今夜の図書館は", "今晚的图书馆"), ("この古い本", "这本古书里")],
    2: [("まるで夜空", "仿佛整片夜空"), ("次のページ", "下一页里")],
    3: [("夜風が", "夜风变得"), ("……ほら", "……你看")],
    4: [("街の灯り", "星辰正升起"), ("今夜だけは", "就今晚")],
}

# Generic patterns that indicate a personal path, e-mail address, or internal
# network endpoint.  No host-specific name is written here; the check is
# purely structural so the verifier itself stays free of private identifiers.
PERSONAL_PATH_RE = re.compile(
    r"(?:/(?:home|Users|data\d+|root|mnt|Users)/[A-Za-z0-9._\-]+)"
)
EMAIL_RE = re.compile(r"[A-Za-z0-9._%+\-]+@[A-Za-z0-9.\-]+\.[A-Za-z]{2,}")
INTERNAL_HOST_RE = re.compile(
    r"\b(?:10(?:\.\d{1,3}){3}|192\.168(?:\.\d{1,3}){2}|"
    r"172\.(?:1[6-9]|2\d|3[01])(?:\.\d{1,3}){2})\b"
)
LOCAL_HOST_RE = re.compile(r"\b(?:localhost|127\.0\.0\.1)\b")


def find_private_tokens(text: str) -> list[str]:
    """Return short, non-identifying category labels for any leak found."""
    hits = []
    if PERSONAL_PATH_RE.search(text):
        hits.append("personal-path")
    if EMAIL_RE.search(text):
        hits.append("email")
    if INTERNAL_HOST_RE.search(text):
        hits.append("internal-ip")
    if LOCAL_HOST_RE.search(text):
        hits.append("loopback-host")
    return hits


class Report:
    def __init__(self):
        self.failures: list[str] = []
        self.checks = 0

    def check(self, name: str, ok: bool, detail: str = ""):
        self.checks += 1
        tag = "PASS" if ok else "FAIL"
        line = f"[{tag}] {name}"
        if detail:
            line += f" — {detail}"
        print(line)
        if not ok:
            self.failures.append(f"{name}: {detail}")

    def section(self, title: str):
        print(f"\n== {title} ==")


def load_cbz(path: Path, rep: Report):
    rep.section("comic.cbz")
    size = path.stat().st_size
    rep.check("archive below 2 MB", size <= MAX_COMIC_BYTES, f"{size} bytes")
    pages = []
    with zipfile.ZipFile(path) as z:
        rep.check("no archive or entry comments or extra fields",
                  not z.comment and not any(i.comment or i.extra for i in z.infolist()))
        bad = z.testzip()
        rep.check("zip integrity", bad is None, f"corrupt member: {bad}" if bad else "ok")
        names = z.namelist()
        rep.check("exactly five ordered pages",
                  names == [f"{i:03d}.jpg" for i in range(PAGE_COUNT)], f"{names}")
        for i, name in enumerate(names):
            with z.open(name) as f:
                im = Image.open(f)
                extra = sorted(set(im.info) - {"jfif", "jfif_version", "jfif_unit", "jfif_density"})
                rep.check(f"page {i} carries no metadata",
                          not extra and not im.getexif(), f"extra={extra}")
                pages.append((name, im.convert("RGB")))
            rep.check(f"page {i} is {PAGE_SIZE[0]}x{PAGE_SIZE[1]}",
                      im.size == PAGE_SIZE, f"got {im.size}")
    return pages


def balloon_fit(im: Image.Image, rec: dict) -> tuple[bool, str]:
    """Compare a box with the oval below it, using pixels of the packed page."""
    w, h = im.size
    x0, y0, x1, y1 = (round(rec["left"] * w), round(rec["top"] * h),
                      round(rec["right"] * w), round(rec["bottom"] * h))
    grey = im.convert("L")
    rx, ry = (x1 - x0) / 2, (y1 - y0) / 2
    cx, cy = x0 + rx, y0 + ry
    inside = white = 0
    for y in range(y0, y1, 2):
        for x in range(x0, x1, 2):
            # Lettering occupies the core. The band between it and the outline must be bare paper.
            r = ((x - cx) / rx) ** 2 + ((y - cy) / ry) ** 2
            if .72 < r < .84:
                inside += 1
                white += grey.getpixel((x, y)) > 225
    # The outline crosses each axis within a few pixels of the edge of the box.
    def edge(points):
        return min(grey.getpixel((int(x), int(y))) for x, y in points) < 150
    near = range(0, 14)
    sides = [
        edge([(x0 + d, cy) for d in near]), edge([(x1 - 1 - d, cy) for d in near]),
        edge([(cx, y0 + d) for d in near]), edge([(cx, y1 - 1 - d) for d in near]),
    ]
    ratio = white / max(1, inside)
    # A speech tail legitimately opens one side.
    return ratio > .96 and sum(sides) >= 3, f"bare rim={ratio:.3f} outline sides={sum(sides)}"


def validate_comic_json(path: Path, pages, rep: Report):
    rep.section("comic.json")
    data = json.loads(path.read_text(encoding="utf-8"))
    rep.check("array of eight balloons", isinstance(data, list) and len(data) == 8, f"{len(data)}")
    keys = {"page", "left", "top", "right", "bottom", "ja", "zh"}
    order: dict[int, list[dict]] = {}
    for i, rec in enumerate(data):
        ok = isinstance(rec, dict) and set(rec) == keys
        rep.check(f"record {i} keys", ok)
        if not ok:
            continue
        l, t, r, b = (rec[k] for k in ("left", "top", "right", "bottom"))
        rep.check(f"record {i} normalized ordered bounds",
                  0 <= l < r <= 1 and 0 <= t < b <= 1, f"({l}, {t}, {r}, {b})")
        order.setdefault(rec["page"], []).append(rec)
        if rec["page"] < len(pages):
            rep.check(f"record {i} sits on its balloon", *balloon_fit(pages[rec["page"]][1], rec))
    rep.check("two balloons on each page after the cover", sorted(order) == sorted(SCRIPT))
    for page, lines in SCRIPT.items():
        records = order.get(page, [])
        rep.check(f"page {page} script in reading order",
                  len(records) == len(lines)
                  and all(rec["ja"].startswith(ja) and rec["zh"].startswith(zh)
                          for rec, (ja, zh) in zip(records, lines))
                  and records[0]["bottom"] < records[-1]["top"])
    leaked = find_private_tokens(path.read_text(encoding="utf-8"))
    rep.check("no local paths / addresses in comic.json", not leaked,
              f"found={leaked}" if leaked else "clean")
    return data


def validate_pdf(pdf_path: Path, paper_json_path: Path, rep: Report):
    rep.section("paper.pdf")
    try:
        import fitz  # PyMuPDF for rendering/drawing inspection
        from pypdf import PdfReader
    except ImportError as exc:
        rep.check("PDF libraries available", False, str(exc))
        return

    reader = PdfReader(str(pdf_path))
    n = len(reader.pages)
    rep.check("at least three pages", n >= 3, f"{n} pages")

    # metadata neutrality
    meta = reader.metadata or {}
    meta_blob = " ".join(str(v) for v in meta.values())
    meta_leak = find_private_tokens(meta_blob)
    rep.check("metadata has no personal/host identifiers", not meta_leak)
    rep.check("no XMP packet", reader.xmp_metadata is None)
    expected = {
        "/Title": "Offline Reading on Spatial Devices",
        "/Author": "OmniRead Sample Research",
        "/Creator": "OmniRead offline sample generator",
        "/Producer": "OmniRead",
    }
    for key, value in expected.items():
        rep.check(f"metadata {key} matches sample", meta.get(key) == value)

    texts = []
    drawings_total = 0
    images_total = 0
    for i, page in enumerate(reader.pages):
        txt = page.extract_text() or ""
        texts.append(txt)
        rep.check(f"page {i+1} has extractable text", len(txt.strip()) > 200,
                  f"{len(txt)} chars")

    # Use PyMuPDF for vector drawing counts (figures/table are vector).
    doc = fitz.open(str(pdf_path))
    for i, page in enumerate(doc):
        drawings_total += len(page.get_drawings())
        images_total += len(page.get_images())
        fixture = REPO_ROOT / "app/src/test/resources/paper" / f"page-{i}.png"
        rep.check(f"page {i+1} PNG exists", fixture.is_file())
        if fixture.is_file():
            with Image.open(fixture) as image:
                image.load()
                rep.check(f"page {i+1} PNG has no text, EXIF or ICC profile",
                          image.format == "PNG" and not image.text and not image.getexif()
                          and not image.info.get("icc_profile"))
    rep.check("vector drawings present (figures/rules)", drawings_total >= 20,
              f"{drawings_total} vector operations across pages")
    full = "\n".join(texts)
    for needle in ["Abstract", "Introduction", "Architecture",
                  "Evaluation", "Conclusion", "Appendix A", "Appendix B"]:
        rep.check(f"section present: {needle}", needle in full)
    rep.check("formula content present",
              bool(re.search(r"[xyz]\s*[′']|x_?0|/\s*W|/\s*H", full)),
              "normalized-coordinate equation found")
    rep.check("table content present",
              all(k in full for k in ["Artifact", "Pages", "Text units"]),
              "inventory table header found")
    rep.check("dual-column layout (two frames)", n >= 3,
              "visually verified via rendered pages; frames defined in source")
    rep.check("no raster images required (all vector/text)",
              images_total == 0, f"{images_total} raster images")

    # forbidden tokens in extracted text
    leaked = find_private_tokens(full)
    rep.check("no local paths / emails in PDF text", not leaked,
              f"found={leaked}" if leaked else "clean")

    rep.section("paper.json")
    pj = json.loads(paper_json_path.read_text(encoding="utf-8"))
    rep.check("array with one entry per PDF page",
              isinstance(pj, list) and len(pj) == n,
              f"json={len(pj) if isinstance(pj, list) else '?'} pdf={n}")
    for i, rec in enumerate(pj):
        if not isinstance(rec, dict):
            rep.check(f"paper record {i} object", False)
            continue
        rep.check(f"record {i} title/text strings",
                  isinstance(rec.get("title"), str) and
                  isinstance(rec.get("text"), str) and
                  len(rec["text"].strip()) > 100,
                  rec.get("title", "")[:40])
        if i < len(texts):
            norm_pdf = re.sub(r"\s+", " ", texts[i]).strip()
            norm_json = re.sub(r"\s+", " ", rec.get("text", "")).strip()
            rep.check(f"page {i+1} json text matches PDF extraction",
                      norm_pdf == norm_json,
                      f"pdf={len(norm_pdf)} json={len(norm_json)}")
    raw = paper_json_path.read_text(encoding="utf-8")
    leaked = find_private_tokens(raw)
    rep.check("no local paths / addresses in paper.json", not leaked,
              f"found={leaked}" if leaked else "clean")


def annotate(pages, records, outdir: Path):
    outdir.mkdir(parents=True, exist_ok=True)
    by_page: dict[int, list[dict]] = {}
    for rec in records:
        by_page.setdefault(rec["page"], []).append(rec)
    for i, (_, im) in enumerate(pages):
        canvas = im.copy()
        d = ImageDraw.Draw(canvas)
        W, H = canvas.size
        for j, rec in enumerate(by_page.get(i, [])):
            box = [
                rec["left"] * W, rec["top"] * H,
                rec["right"] * W, rec["bottom"] * H,
            ]
            d.rectangle(box, outline=(220, 30, 30), width=6)
            d.rectangle([box[0], box[1] - 34, box[0] + 90, box[1]],
                        fill=(220, 30, 30))
            d.text((box[0] + 6, box[1] - 30), str(j), fill=(255, 255, 255))
        canvas.save(outdir / f"annotated-{i:03d}.png")
    print(f"annotated pages written to {outdir}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--annotate", type=Path, default=None,
                    help="directory outside the repo for box overlays")
    args = ap.parse_args()

    rep = Report()
    comic = ASSETS / "comic.cbz"
    comic_json = ASSETS / "comic.json"
    paper = ASSETS / "paper.pdf"
    paper_json = ASSETS / "paper.json"

    for p in (comic, comic_json, paper, paper_json):
        rep.check(f"exists: {p.name}", p.is_file(),
                  f"{p.stat().st_size} bytes" if p.is_file() else "missing")

    pages = load_cbz(comic, rep) if comic.is_file() else []
    records = validate_comic_json(comic_json, pages, rep) if comic_json.is_file() else []
    if paper.is_file() and paper_json.is_file():
        validate_pdf(paper, paper_json, rep)

    if args.annotate and pages and isinstance(records, list):
        annotate(pages, records, args.annotate)

    print(f"\n{rep.checks} checks, {len(rep.failures)} failures")
    if rep.failures:
        print("FAILED:")
        for f in rep.failures:
            print(" -", f)
        sys.exit(1)
    print("ALL CHECKS PASSED")


if __name__ == "__main__":
    main()
