"""Pack the painted comic sample into comic.cbz and measure its balloons.

The artwork is a 3:4 cover and two 3:2 spreads. Each spread is cut at its
white gutter into a right and a left page, so the archive reads right to left:

  000 cover, 001 spread 1 right, 002 spread 1 left,
  003 spread 2 right, 004 spread 2 left

Balloon boxes in comic.json are measured from the pixels that end up in the
archive. The script stops if a page does not hold exactly the expected number
of clean white ovals, so the lettering can never drift away from the art.

Usage:
  python pack_comic.py ARTWORK_DIR
      # ARTWORK_DIR holds comic_cover.jpg, comic_spread_1.jpg, comic_spread_2.jpg

Requires Pillow and NumPy. Repeated runs produce identical bytes.
"""
from __future__ import annotations

import argparse
import io
import json
import zipfile
from collections import deque
from pathlib import Path

import numpy as np
from PIL import Image

OUT_DIR = Path(__file__).resolve().parents[2] / "app" / "src" / "main" / "assets" / "samples"
PAGE = (1200, 1600)
MAX_ARCHIVE = 2_000_000
# Half of a 1248x832 spread at exactly 3:4, clear of the hairline in the gutter.
SPREAD = (1248, 832)
RIGHT = (627, 2, 1248, 830)
LEFT = (0, 2, 621, 830)

# Top to bottom on every page after the cover.
SCRIPT = [
    [("今夜の図書館は、いつもより静かだね。", "今晚的图书馆，比平时更安静呢。"),
     ("この古い本、星図が挟まれている……。", "这本古书里，夹着一张星图……")],
    [("まるで夜空そのものが、ページの中に眠っているみたい。", "仿佛整片夜空，都沉睡在书页之中。"),
     ("次のページには、どんな星が待っているんだろう。", "下一页里，会有怎样的星星在等着呢？")],
    [("夜風が、少し冷たくなってきたね。", "夜风变得有些凉了呢。"),
     ("……ほら、ページが開くよ。", "……你看，书页自己翻开了。")],
    [("街の灯りより高く、星が昇っていく。", "星辰正升起，比城市的灯火还要高。"),
     ("今夜だけは、ここで読んでいよう。", "就今晚，我们在这里静静读下去吧。")],
]


def pages(source: Path) -> list[Image.Image]:
    cover = Image.open(source / "comic_cover.jpg").convert("RGB")
    cut = [cover]
    for number in (1, 2):
        spread = Image.open(source / f"comic_spread_{number}.jpg").convert("RGB")
        if spread.size != SPREAD:
            raise SystemExit(f"spread {number} is {spread.size}, expected {SPREAD}")
        cut += [spread.crop(RIGHT), spread.crop(LEFT)]
    # Lettering is painted at page resolution, so give it more pixels than the art itself needs.
    return [page.resize(PAGE, Image.LANCZOS) for page in cut]


def encode(images: list[Image.Image]) -> list[bytes]:
    for quality in range(93, 70, -1):
        files = []
        for image in images:
            buffer = io.BytesIO()
            # A fresh image carries no EXIF, ICC profile or density from the source file.
            Image.fromarray(np.asarray(image)).save(
                buffer, "JPEG", quality=quality, optimize=True, progressive=False, subsampling=0)
            files.append(buffer.getvalue())
        if sum(map(len, files)) <= MAX_ARCHIVE - 2048:
            print(f"JPEG quality {quality}, {sum(map(len, files))} bytes")
            return files
    raise SystemExit("the pages do not fit the size budget")


def regions(mask: np.ndarray):
    """Yield every four-connected region of a mask as (rows, columns)."""
    height, width = mask.shape
    seen = ~mask
    for y, x in zip(*np.nonzero(mask)):
        if seen[y, x]:
            continue
        seen[y, x] = True
        queue = deque([(y, x)])
        found = []
        while queue:
            at = queue.popleft()
            found.append(at)
            for v, u in ((at[0] + 1, at[1]), (at[0] - 1, at[1]), (at[0], at[1] + 1), (at[0], at[1] - 1)):
                if 0 <= v < height and 0 <= u < width and not seen[v, u]:
                    seen[v, u] = True
                    queue.append((v, u))
        yield tuple(np.array(found).T)


def erode(mask: np.ndarray, steps: int) -> np.ndarray:
    """Alternate a cross and a square, which approximates a round brush."""
    for step in range(steps):
        inner = np.pad(mask, 1)
        kept = inner[1:-1, 1:-1] & inner[:-2, 1:-1] & inner[2:, 1:-1] & inner[1:-1, :-2] & inner[1:-1, 2:]
        if step % 2:
            kept &= inner[:-2, :-2] & inner[:-2, 2:] & inner[2:, :-2] & inner[2:, 2:]
        mask = kept
    return mask


def body(region, shape) -> tuple[int, int, int, int] | None:
    """Fill the lettering, shave off the tail and accept only a clean oval."""
    top, bottom, left, right = region[0].min(), region[0].max(), region[1].min(), region[1].max()
    if top == 0 or left == 0 or bottom == shape[0] - 1 or right == shape[1] - 1:
        return None
    ink = np.ones((bottom - top + 3, right - left + 3), bool)
    ink[region[0] - top + 1, region[1] - left + 1] = False
    outside = next(regions(ink))
    solid = np.ones(ink.shape, bool)
    solid[outside] = False
    # The brush is wider than a tail but rounder than the poles of the oval, so those stay exact.
    brush = min(ink.shape) // 8
    solid = np.pad(solid, brush)
    opened = ~erode(~erode(solid, brush), brush)[brush:-brush, brush:-brush]
    if not opened.any():
        return None
    ys, xs = np.nonzero(opened)
    box = (left + xs.min() - 1, top + ys.min() - 1, left + xs.max(), top + ys.max())
    fill = len(xs) / ((box[2] - box[0]) * (box[3] - box[1]))
    return box if .74 < fill < .9 else None


def balloons(data: bytes) -> list[tuple[int, int, int, int]]:
    paper = np.asarray(Image.open(io.BytesIO(data)).convert("RGB")).min(axis=2) >= 236
    found = []
    for region in regions(paper):
        if len(region[0]) < paper.size * .012:
            continue
        box = body(region, paper.shape)
        if box:
            # Include the inked outline, which the reader keeps.
            found.append((box[0] - 4, box[1] - 4, box[2] + 4, box[3] + 4))
    return sorted(found, key=lambda box: box[1])


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("artwork", type=Path)
    files = encode(pages(parser.parse_args().artwork))
    records = []
    if balloons(files[0]):
        raise SystemExit("the cover should not hold a balloon")
    for page, lines in enumerate(SCRIPT, 1):
        boxes = balloons(files[page])
        if len(boxes) != len(lines):
            raise SystemExit(f"page {page}: {len(boxes)} balloons for {len(lines)} lines")
        for (left, top, right, bottom), (ja, zh) in zip(boxes, lines):
            records.append({
                "page": page,
                "left": round(float(left / PAGE[0]), 4), "top": round(float(top / PAGE[1]), 4),
                "right": round(float(right / PAGE[0]), 4), "bottom": round(float(bottom / PAGE[1]), 4),
                "ja": ja, "zh": zh,
            })
            print(f"page {page}: {left}, {top}, {right}, {bottom} {zh}")
    with zipfile.ZipFile(OUT_DIR / "comic.cbz", "w", zipfile.ZIP_STORED) as archive:
        for index, data in enumerate(files):
            archive.writestr(zipfile.ZipInfo(f"{index:03d}.jpg", (2026, 1, 1, 0, 0, 0)), data)
    text = json.dumps(records, ensure_ascii=False, indent=2)
    (OUT_DIR / "comic.json").write_text(text + "\n", encoding="utf-8")
    print(f"comic.cbz {(OUT_DIR / 'comic.cbz').stat().st_size} bytes, {len(records)} balloons")


if __name__ == "__main__":
    main()
