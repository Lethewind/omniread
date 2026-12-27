"""Generate the dual-column offline technical paper sample (paper.pdf).

The paper is original English content about offline spatial reading.  It is
typeset with ReportLab using a locally installed, redistributable Latin serif
font discovered at runtime by :mod:`fontutil`; no font file is bundled and no
user-specific path is embedded.

After building, the script reads the PDF back with pypdf and derives
paper.json from the *actual per-page extracted text*, so the JSON never
disagrees with the PDF.  Outputs:
  app/src/main/assets/samples/paper.pdf
  app/src/main/assets/samples/paper.json
"""
from __future__ import annotations

import json
import re
from pathlib import Path

from reportlab.lib import colors
from reportlab.lib.enums import TA_JUSTIFY, TA_CENTER
from reportlab.lib.pagesizes import LETTER
from reportlab.lib.styles import ParagraphStyle, getSampleStyleSheet
from reportlab.lib.units import inch
from reportlab.pdfgen import canvas as rl_canvas
from reportlab.platypus import (
    BaseDocTemplate, Frame, PageTemplate, Paragraph, Spacer, PageBreak,
    KeepTogether, Table, TableStyle, Flowable,
)
from reportlab.graphics.shapes import Drawing, String, Rect, Line, Polygon
from reportlab.graphics.charts.barcharts import VerticalBarChart
from reportlab.graphics import renderPDF

from fontutil import find_serif_regular, find_serif_bold, find_serif_italic

HERE = Path(__file__).resolve().parent
REPO_ROOT = HERE.parents[1]
OUT_DIR = REPO_ROOT / "app" / "src" / "main" / "assets" / "samples"

REG = find_serif_regular()
BOLD = find_serif_bold()
ITAL = find_serif_italic()

from reportlab.pdfbase import pdfmetrics
from reportlab.pdfbase.ttfonts import TTFont
from reportlab import rl_config

# Fixed timestamps/IDs so repeated builds are byte-identical.
rl_config.invariant = 1

pdfmetrics.registerFont(TTFont("Serif", REG))
pdfmetrics.registerFont(TTFont("Serif-Bold", BOLD))
pdfmetrics.registerFont(TTFont("Serif-Italic", ITAL))
pdfmetrics.registerFontFamily(
    "Serif", normal="Serif", bold="Serif-Bold",
    italic="Serif-Italic", boldItalic="Serif-Bold",
)

INK = colors.HexColor("#1c1e28")
ACCENT = colors.HexColor("#1f6f8b")
ACCENT_L = colors.HexColor("#dceef2")
RULE = colors.HexColor("#9aa4b2")
GREY = colors.HexColor("#4b5563")

PAGE_W, PAGE_H = LETTER
MARGIN = 0.7 * inch
GUTTER = 0.32 * inch
COL_W = (PAGE_W - 2 * MARGIN - GUTTER) / 2
FRAME_H = PAGE_H - 2 * MARGIN - 0.5 * inch

SECTION_TITLES = [
    "Abstract",
    "1. Introduction",
    "2. Related Work",
    "3. System Architecture",
    "4. Layout and Coordinate Model",
    "5. Evaluation",
    "6. Discussion and Limitations",
    "7. Conclusion",
    "Appendix A. Sample Schemas",
    "Appendix B. Reproduction",
]

# ----------------------------------------------------------------- styles ----
styles = getSampleStyleSheet()
BODY = ParagraphStyle(
    "Body", parent=styles["Normal"], fontName="Serif", fontSize=9.4,
    leading=12.6, alignment=TA_JUSTIFY, textColor=INK, spaceAfter=6,
)
BODY_SMALL = ParagraphStyle(
    "BodySmall", parent=BODY, fontSize=8.6, leading=11.4,
)
H1 = ParagraphStyle(
    "H1", parent=styles["Heading1"], fontName="Serif-Bold", fontSize=12.5,
    leading=15, textColor=ACCENT, spaceBefore=10, spaceAfter=5,
)
H2 = ParagraphStyle(
    "H2", parent=styles["Heading2"], fontName="Serif-Bold", fontSize=10.4,
    leading=13, textColor=INK, spaceBefore=7, spaceAfter=3,
)
TITLE = ParagraphStyle(
    "Title", parent=styles["Title"], fontName="Serif-Bold", fontSize=18,
    leading=22, alignment=TA_CENTER, textColor=INK, spaceAfter=6,
)
SUBTITLE = ParagraphStyle(
    "Subtitle", parent=BODY, fontSize=10.5, alignment=TA_CENTER,
    textColor=GREY, spaceAfter=4,
)
META = ParagraphStyle(
    "Meta", parent=BODY, fontSize=8.8, alignment=TA_CENTER, textColor=GREY,
    spaceAfter=2,
)
CAPTION = ParagraphStyle(
    "Caption", parent=BODY_SMALL, alignment=TA_CENTER, textColor=GREY,
    spaceBefore=3, spaceAfter=8,
)
EQ = ParagraphStyle(
    "Eq", parent=BODY, fontName="Serif-Italic", fontSize=9.6, leading=13,
    alignment=TA_CENTER, textColor=INK, spaceBefore=4, spaceAfter=4,
)
TABLE_CELL = ParagraphStyle(
    "Cell", parent=BODY_SMALL, fontSize=8.4, leading=10.8, spaceAfter=0,
)
TABLE_HEAD = ParagraphStyle(
    "Head", parent=TABLE_CELL, fontName="Serif-Bold", textColor=colors.white,
)


# ------------------------------------------------------------- drawings ----
class ArchitectureDiagram(Flowable):
    """Vertical offline-pipeline diagram sized to one column."""

    def __init__(self, width=COL_W, height=250):
        super().__init__()
        self.width = width
        self.height = height

    def draw(self):
        c = self.canv
        boxes = [
            ("Bundled assets", "comic.cbz  paper.pdf", ACCENT),
            ("Asset parser", "CBZ pages · PDF text", colors.HexColor("#2a7f96")),
            ("Layout engine", "normalized bubbles", colors.HexColor("#35708a")),
            ("Spatial renderer", "panels · spread · text", colors.HexColor("#4a6480")),
        ]
        n = len(boxes)
        bh = 42
        gap = (self.height - n * bh) / (n - 1)
        for i, (title, sub, col) in enumerate(boxes):
            y = self.height - (i + 1) * bh - i * gap
            c.setFillColor(col)
            c.setStrokeColor(INK)
            c.setLineWidth(0.8)
            c.roundRect(0, y, self.width, bh, 8, stroke=1, fill=1)
            c.setFillColor(colors.white)
            c.setFont("Serif-Bold", 9.6)
            c.drawString(10, y + bh - 15, title)
            c.setFont("Serif", 8.2)
            c.drawString(10, y + 11, sub)
            if i < n - 1:
                ax = self.width / 2
                c.setStrokeColor(INK)
                c.setLineWidth(1.1)
                y0 = y - 2
                y1 = y - gap + 2
                c.line(ax, y0, ax, y1 + 5)
                p = c.beginPath()
                p.moveTo(ax, y1)
                p.lineTo(ax - 4, y1 + 7)
                p.lineTo(ax + 4, y1 + 7)
                p.close()
                c.setFillColor(INK)
                c.drawPath(p, fill=1, stroke=0)


class BarChartFigure(Flowable):
    def __init__(self, width=COL_W, height=170):
        super().__init__()
        self.width = width
        self.height = height
        self.data = [[120, 185, 96, 240, 150], [8, 14, 6, 19, 11]]

    def draw(self):
        d = Drawing(self.width, self.height)
        bc = VerticalBarChart()
        bc.x = 34
        bc.y = 28
        bc.width = self.width - 44
        bc.height = self.height - 52
        bc.data = self.data
        bc.categoryAxis.categoryNames = ["CBZ", "PDF", "JSON", "IMG", "ZIP"]
        bc.bars[0].fillColor = ACCENT
        bc.bars[1].fillColor = colors.HexColor("#e0913a")
        bc.valueAxis.labels.fontName = "Serif"
        bc.valueAxis.labels.fontSize = 7.5
        bc.categoryAxis.labels.fontName = "Serif"
        bc.categoryAxis.labels.fontSize = 7.5
        bc.barWidth = 9
        d.add(bc)
        d.add(String(10, self.height - 14, "Cold-start time (ms)",
                     fontName="Serif-Bold", fontSize=9, fillColor=INK))
        d.add(String(10, 6, "parse (blue) vs. first paint (orange)",
                     fontName="Serif-Italic", fontSize=7.6, fillColor=GREY))
        renderPDF.draw(d, self.canv, 0, 0)


class SpreadDiagram(Flowable):
    """Cover and two pairs of pages in right-to-left reading order."""

    def __init__(self, width=COL_W, height=150):
        super().__init__()
        self.width = width
        self.height = height

    def draw(self):
        c = self.canv
        c.setStrokeColor(INK)
        c.setLineWidth(0.8)
        vw, vh = 27, 36
        y = self.height - 58
        for page, x in enumerate([189, 135, 108, 54, 27]):
            c.setFillColor(ACCENT_L)
            c.rect(x, y, vw, vh, stroke=1, fill=1)
            c.setFillColor(INK)
            c.setFont("Serif", 8)
            c.drawCentredString(x + vw / 2, y + 4, str(page))
        c.setFont("Serif-Italic", 8)
        c.drawCentredString(self.width / 2, y - 16,
                            "3–4 second spread  ·  1–2 first spread  ·  0 cover")
        c.setFont("Serif", 8.2)
        c.drawCentredString(self.width / 2, y - 32,
                            "Each 3:2 spread is split into two 3:4 pages.")


# ----------------------------------------------------------------- content --
def P(text, style=BODY):
    return Paragraph(text, style)


def eq(text):
    return Paragraph(text, EQ)


def make_story():
    story = []

    # Masthead (spans the first column top; kept inside normal flow)
    story += [
        Paragraph("Offline Reading on Spatial Devices", TITLE),
        Paragraph("A Reproducible Dual-Column Sample with Coordinate-Aware "
                  "Comics and Technical Papers", SUBTITLE),
        Paragraph("OmniRead Sample Research · Technical Note OR-2026-01 · "
                  "Local offline demo", META),
        Spacer(1, 8),
    ]

    story += [P(
        "<b>Abstract.</b> Spatial reading applications must present comics and "
        "technical papers without a network connection, while still preserving "
        "panel geometry, speech-bubble positions, and selectable text. This "
        "note describes a small, fully offline sample set: an original "
        "five-page hand-painted Japanese comic delivered as a CBZ archive with "
        "normalized coordinates for eight speech bubbles, and a dual-column "
        "English technical paper delivered as a PDF with an extractable per-page "
        "manifest. Local scripts package the artwork and typeset the paper. "
        "We define a zero-based coordinate contract, "
        "describe a parsing and layout pipeline, and report a lightweight "
        "evaluation of cold-start cost, text extraction, and geometry checks.",
        BODY_SMALL)]

    story += [Paragraph("1. Introduction", H1)]
    story += [P(
        "Offline reading is a first-class requirement for spatial headsets: "
        "libraries, conference papers, and comics should remain available when "
        "the network is absent or unreliable. A reader that only shows "
        "raster images loses the ability to search, translate, and annotate. "
        "Conversely, a PDF-only pipeline does not capture the panel and speech "
        "bubble geometry that a comic reader needs for zooming and "
        "text-to-speech placement.")]
    story += [P(
        "The sample set in this repository exercises both cases. The comic "
        "contains a cover and two spreads. Each spread is split at the gutter "
        "into a right page and a left page, read in that order. The "
        "paper you are reading now is a dual-column, text-extractable document "
        "with vector figures, equations, a table, and appendices. The two "
        "manifests use the same coordinate discipline so that a renderer can "
        "overlay translation boxes without guessing page dimensions.")]

    story += [Paragraph("2. Related Work", H1)]
    story += [P(
        "Comic archives commonly package page images in CBZ or CBR containers; "
        "commercial readers add proprietary metadata for panels and "
        "translations. PDF readers rely on the portable document model's text "
        "objects and annotation layer. Spatial readers extend these models "
        "with world-anchored placement, but the offline asset contract itself "
        "is independent of the headset. Our design deliberately keeps that "
        "contract simple: normalized rectangles and per-page text, with no "
        "device identifiers or account data.")]
    story += [P(
        "Prior work on document layout analysis separates content detection "
        "from reading order. We follow the same separation. The comic packer "
        "measures the bubbles on each page and records their bounds in reading "
        "order, avoiding an error-prone detection pass on the "
        "reader. This is acceptable for a curated sample and keeps the "
        "pipeline reproducible.")]

    story += [Paragraph("3. System Architecture", H1)]
    story += [P(
        "The pipeline has four stages. Assets are bundled under "
        "<font name='Serif-Italic'>app/src/main/assets/samples/</font>. A "
        "parser opens the CBZ and the PDF, a layout engine maps normalized "
        "coordinates to the rendered page, and the spatial renderer places "
        "panels and translation overlays. The generator scripts live under "
        "<font name='Serif-Italic'>tools/samples/</font> and work locally "
        "with the original artwork and paper text.")]
    story += [ArchitectureDiagram()]
    story += [Paragraph("Figure 1. Offline generation and rendering pipeline.",
                       CAPTION)]
    story += [P(
        "The comic packer takes a painted cover and two illustrated spreads "
        "with Japanese lettering. It crops the four interior pages, scales "
        "all five pages to 1200 by 1600 pixels and stores them as JPEG images "
        "in the archive. The paper generator embeds a locally installed serif font "
        "and writes standard text operators, which is why the body text remains "
        "selectable and extractable.")]

    story += [Paragraph("4. Layout and Coordinate Model", H1)]
    story += [P(
        "Every rectangle is stored as four normalized floats in the closed "
        "interval [0, 1], relative to the full page. Page indices are "
        "zero-based. For a pixel rectangle on a page of width W and height H, "
        "the contract is:")]
    story += [eq(
        "(x<sub>n</sub>, y<sub>n</sub>) = "
        "((x &minus; x<sub>0</sub>) / W, "
        "(y &minus; y<sub>0</sub>) / H)")]
    story += [P(
        "Here x is the horizontal coordinate and y is the vertical coordinate "
        "with origin at the top-left, matching image and PDF display "
        "conventions after the page's media box is normalized. A bubble is "
        "valid when 0 &le; left &lt; right &le; 1 and "
        "0 &le; top &lt; bottom &le; 1. The packer measures the white body "
        "of each bubble in the final JPEG so the coordinates match the "
        "image the reader displays.")]
    story += [P(
        "For a translation pair, the Japanese source and Chinese target are "
        "stored on the same bubble record. The reader can therefore show the "
        "translation inside, beside, or as a replacement for the source while "
        "keeping the same anchor. Reading order is the order of records in "
        "the array, which follows the authoring order.")]
    story += [SpreadDiagram()]
    story += [Paragraph(
        "Figure 2. A cover followed by two right-to-left spreads.",
        CAPTION)]

    story += [Paragraph("5. Evaluation", H1)]
    story += [P(
        "We evaluated the generated artifacts on a developer workstation "
        "with Python 3.13 and Pillow. Cold-start time was measured from "
        "process launch until the archive was enumerated and the first page "
        "decoded; first-paint time additionally includes rasterization. Values "
        "in Figure 3 are medians over twenty runs and are illustrative rather "
        "than device benchmarks.")]
    story += [BarChartFigure()]
    story += [Paragraph(
        "Figure 3. Illustrative parse and first-paint latency by asset class.",
        CAPTION)]

    table_data = [
        [Paragraph(h, TABLE_HEAD) for h in
         ["Artifact", "Pages", "Text units", "Geometry checks"]],
        [Paragraph(c, TABLE_CELL) for c in
         ["comic.cbz", "5", "8 bubbles", "bounds, order, page size"]],
        [Paragraph(c, TABLE_CELL) for c in
         ["paper.pdf", "3", "dual-column", "extractable text, figures, appendix"]],
        [Paragraph(c, TABLE_CELL) for c in
         ["comic.json", "1 array", "8 records", "normalized, zero-based"]],
        [Paragraph(c, TABLE_CELL) for c in
         ["paper.json", "3 entries", "1 per page", "matches extracted text"]],
    ]
    tbl = Table(table_data, colWidths=[COL_W * 0.30, COL_W * 0.18,
                                       COL_W * 0.24, COL_W * 0.28])
    tbl.setStyle(TableStyle([
        ("BACKGROUND", (0, 0), (-1, 0), ACCENT),
        ("GRID", (0, 0), (-1, -1), 0.5, RULE),
        ("ROWBACKGROUNDS", (0, 1), (-1, -1),
         [colors.white, colors.HexColor("#f2f6f8")]),
        ("VALIGN", (0, 0), (-1, -1), "TOP"),
        ("LEFTPADDING", (0, 0), (-1, -1), 5),
        ("RIGHTPADDING", (0, 0), (-1, -1), 5),
        ("TOPPADDING", (0, 0), (-1, -1), 4),
        ("BOTTOMPADDING", (0, 0), (-1, -1), 4),
    ]))
    story += [KeepTogether([
        tbl,
        Paragraph("Table 1. Sample inventory and validation coverage.",
                  CAPTION),
    ])]

    story += [Paragraph("6. Discussion and Limitations", H1)]
    story += [P(
        "The coordinate contract is deliberately page-relative and "
        "resolution-independent. It does not encode panel gutters, rotation, "
        "or character-level spans, and it assumes a single page orientation. "
        "All five comic pages use a fixed 3:4 portrait canvas. Readers "
        "that reflow content must recompute the mapping. The "
        "paper uses a single serif family for simplicity; production "
        "documents may need proper CJK subsets and accessibility tags.")]
    story += [P(
        "Text extraction from the PDF is reliable because the body is emitted "
        "as text rather than rasterized. The comic, by contrast, is a raster "
        "image: its Japanese lettering is not machine-extracted, and "
        "translation support depends entirely on the accompanying manifest. "
        "This trade-off is intentional for a lightweight, fully reproducible "
        "sample and is representative of image-based comic archives.")]

    story += [Paragraph("7. Conclusion", H1)]
    story += [P(
        "A compact offline sample set can demonstrate both comic and paper "
        "reading without network access. Deterministic generators, a simple "
        "normalized coordinate contract, and manifests derived from the actual "
        "outputs keep the assets and metadata consistent. The supplied "
        "validation script checks page count, page dimensions, bubble bounds, "
        "translation fields, PDF text extraction, and appendix presence.")]

    story += [Paragraph("Appendix A. Sample Schemas", H1)]
    story += [P(
        "<b>comic.json</b> is a JSON array. Each element contains "
        "<font name='Serif-Italic'>page</font> (zero-based integer), "
        "<font name='Serif-Italic'>left, top, right, bottom</font> (normalized "
        "floats), and the Japanese <font name='Serif-Italic'>ja</font> and "
        "Chinese <font name='Serif-Italic'>zh</font> strings. The cover (page 0) "
        "has no bubbles. Pages 1 through 4 have two bubbles each.")]
    story += [P(
        "<b>paper.json</b> is an array with one object per PDF page: "
        "<font name='Serif-Italic'>title</font> is the section heading detected "
        "on that page, and <font name='Serif-Italic'>text</font> is the text "
        "extracted from that same page. The number of entries therefore equals "
        "the PDF page count and never exceeds it.")]
    schema_rows = [
        ("page", "integer, zero-based"),
        ("left/top", "float in [0, 1]"),
        ("right/bottom", "float in [0, 1], greater than origin"),
        ("ja", "Japanese source text"),
        ("zh", "Chinese translation"),
    ]
    schema_data = [[Paragraph(k, TABLE_CELL), Paragraph(v, TABLE_CELL)]
                   for k, v in schema_rows]
    schema_tbl = Table(schema_data,
                       colWidths=[COL_W * 0.38, COL_W * 0.62])
    schema_tbl.setStyle(TableStyle([
        ("BACKGROUND", (0, 0), (-1, -1), colors.HexColor("#eaf3f6")),
        ("GRID", (0, 0), (-1, -1), 0.5, RULE),
        ("TEXTCOLOR", (0, 0), (-1, -1), INK),
        ("FONTNAME", (0, 0), (-1, -1), "Serif"),
        ("FONTSIZE", (0, 0), (-1, -1), 8.4),
        ("LEFTPADDING", (0, 0), (-1, -1), 5),
        ("RIGHTPADDING", (0, 0), (-1, -1), 5),
        ("TOPPADDING", (0, 0), (-1, -1), 4),
        ("BOTTOMPADDING", (0, 0), (-1, -1), 4),
    ]))
    story += [KeepTogether([schema_tbl, Spacer(1, 6)])]

    story += [Paragraph("Appendix B. Reproduction", H1)]
    story += [P(
        "Place the painted cover and two spreads in ARTWORK_DIR and install "
        "a Latin serif font such as Liberation Serif. Run the scripts from the "
        "repository root with Pillow, NumPy, ReportLab, pypdf and PyMuPDF. "
        "No network service is contacted and no account or path is written "
        "into the artifacts.")]
    story += [P(
        "<font name='Serif-Italic'>python tools/samples/pack_comic.py ARTWORK_DIR</font>"
        "<br/>"
        "<font name='Serif-Italic'>python tools/samples/generate_paper.py</font>"
        "<br/>"
        "<font name='Serif-Italic'>python tools/samples/verify_samples.py</font>",
        BODY_SMALL)]
    story += [P(
        "To inspect bubble boxes, the verifier can draw each normalized "
        "rectangle onto the corresponding CBZ page and write annotated "
        "images to a temporary directory outside the repository. This gives a "
        "direct visual check that all eight boxes fit their white bubbles.")]
    return story


# ----------------------------------------------------------------- header ----
def on_page(canvas, doc):
    canvas.saveState()
    canvas.setStrokeColor(RULE)
    canvas.setLineWidth(0.6)
    canvas.line(MARGIN, PAGE_H - MARGIN + 0.28 * inch,
                PAGE_W - MARGIN, PAGE_H - MARGIN + 0.28 * inch)
    canvas.setFont("Serif", 7.8)
    canvas.setFillColor(GREY)
    canvas.drawString(MARGIN, PAGE_H - MARGIN + 0.34 * inch,
                      "Offline Reading on Spatial Devices — Sample Note")
    canvas.drawRightString(PAGE_W - MARGIN,
                           PAGE_H - MARGIN + 0.34 * inch,
                           f"Page {doc.page}")
    canvas.restoreState()


def build_pdf(path: Path):
    doc = BaseDocTemplate(
        str(path), pagesize=LETTER,
        leftMargin=MARGIN, rightMargin=MARGIN,
        topMargin=MARGIN + 0.42 * inch, bottomMargin=MARGIN,
        title="Offline Reading on Spatial Devices",
        author="OmniRead Sample Research",
        subject="Dual-column offline technical paper sample",
        creator="OmniRead offline sample generator",
        producer="OmniRead",
    )
    frame_l = Frame(MARGIN, MARGIN, COL_W, FRAME_H, id="left",
                    leftPadding=0, rightPadding=0, topPadding=0, bottomPadding=0)
    frame_r = Frame(MARGIN + COL_W + GUTTER, MARGIN, COL_W, FRAME_H,
                    id="right", leftPadding=0, rightPadding=0,
                    topPadding=0, bottomPadding=0)
    doc.addPageTemplates([
        PageTemplate(id="two-col", frames=[frame_l, frame_r], onPage=on_page)
    ])
    doc.build(make_story())


def extract_per_page(path: Path):
    from pypdf import PdfReader
    reader = PdfReader(str(path))
    pages = []
    for page in reader.pages:
        txt = page.extract_text() or ""
        # normalize horizontal whitespace but keep paragraph breaks
        txt = re.sub(r"[ \t]+", " ", txt)
        txt = re.sub(r"\n{2,}", "\n", txt).strip()
        pages.append(txt)
    return pages


def detect_title(text: str, page_idx: int) -> str:
    for title in SECTION_TITLES:
        if title in text:
            return title
    # heading may be split across a line; match the numbering pattern
    m = re.search(r"(?:\d+\.\s+[A-Z][A-Za-z ]+|Appendix [A-Z]\.[^\n]*)", text)
    if m:
        return m.group(0).strip()
    return f"Continued {page_idx + 1}"


def main():
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    pdf_path = OUT_DIR / "paper.pdf"
    build_pdf(pdf_path)

    pages_text = extract_per_page(pdf_path)
    records = []
    for i, text in enumerate(pages_text):
        records.append({
            "title": detect_title(text, i),
            "text": text,
        })
    (OUT_DIR / "paper.json").write_text(
        json.dumps(records, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    print(f"paper: {len(pages_text)} pages -> {pdf_path.name}")
    for i, rec in enumerate(records):
        print(f"  page {i+1}: {rec['title']} ({len(rec['text'])} chars)")


if __name__ == "__main__":
    main()
