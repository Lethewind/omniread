# Offline sample generator

Reproducible tools for the OmniRead offline sample assets.

## Outputs

| File | Purpose |
| --- | --- |
| `app/src/main/assets/samples/comic.cbz` | Five painted 3:4 pages: a cover and two spreads, each cut at the gutter into a right and a left page. |
| `app/src/main/assets/samples/comic.json` | One measured record for each of the eight speech balloons (none on the cover), with zero-based `page`, `left/top/right/bottom` in `[0,1]`, and `ja` / `zh` text. |
| `app/src/main/assets/samples/paper.pdf` | Three-page dual-column English technical paper with vector figures, equation, table and appendices. |
| `app/src/main/assets/samples/paper.json` | One `{title, text}` entry per PDF page; text matches PDF extraction. |

## Regenerate

Requires Python 3.10+ with Pillow and NumPy for the comic, ReportLab for the
paper, and pypdf plus PyMuPDF for the checks:

```sh
python tools/samples/pack_comic.py /path/to/artwork
python tools/samples/generate_paper.py
python tools/samples/verify_samples.py
```

The artwork directory holds `comic_cover.jpg` (3:4), `comic_spread_1.jpg` and
`comic_spread_2.jpg` (1248x832). It stays outside the repository. The packer
scales every page to 1200x1600 so that lettering can be painted sharply, drops
all source metadata, keeps the archive below 2 MB, and measures the balloons
from the packed pixels. It stops if a page does not hold exactly two clean
ovals.

The paper script discovers fonts at runtime through `fc-match` / standard font
directories:

- Latin: Liberation Serif, DejaVu Serif, or another local serif font.

Override with `OMNIREAD_LATIN_FONT`,
`OMNIREAD_LATIN_BOLD_FONT`, `OMNIREAD_LATIN_ITALIC_FONT`.

No font file is copied into the repository. No network service, account
identifier, or machine path is embedded in the artifacts. CBZ entries and PDF
metadata are timestamp-normalized so repeated builds are byte-identical.

## Visual sampling

Draw every manifest box onto its CBZ page into a directory outside the repo:

```sh
python tools/samples/verify_samples.py --annotate /path/to/temp/dir
```

Open `annotated-000.png` … `annotated-004.png`; the red rectangle is the
recorded bubble body.

## Coordinate contract

`left/top/right/bottom` are normalized to the full page, origin top-left,
`0 <= left < right <= 1`, `0 <= top < bottom <= 1`, page indices zero-based.
