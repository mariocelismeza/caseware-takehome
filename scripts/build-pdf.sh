#!/usr/bin/env bash
# Renders docs/architecture.md to docs/architecture.pdf (US Letter), stamps page numbers, prints the page count.
# Requires pandoc, wkhtmltopdf, pdfinfo (poppler-utils) and Python with pypdf + reportlab.
set -euo pipefail
cd "$(dirname "$0")/.."
tmp="$(mktemp -d)"
pandoc docs/architecture.md -s --metadata pagetitle="Pending Template Updates" -c "$PWD/docs/pdf.css" -o "$tmp/a.html"
wkhtmltopdf -q --enable-local-file-access -s Letter -T 16mm -B 16mm -L 17mm -R 17mm "$tmp/a.html" "$tmp/a.pdf"
python3 - "$tmp/a.pdf" docs/architecture.pdf <<'PY'
import io, sys
from pypdf import PdfReader, PdfWriter
from reportlab.pdfgen import canvas
reader, writer = PdfReader(sys.argv[1]), PdfWriter()
n = len(reader.pages)
for i, page in enumerate(reader.pages, 1):
    w, h = float(page.mediabox.width), float(page.mediabox.height)
    buf = io.BytesIO(); c = canvas.Canvas(buf, pagesize=(w, h))
    c.setFont("Helvetica", 7); c.setFillGray(0.45)
    c.drawString(48, 24, "Caseware take-home - Pending Template Updates")
    c.drawRightString(w - 48, 24, f"{i} / {n}")
    c.save(); buf.seek(0)
    page.merge_page(PdfReader(buf).pages[0]); writer.add_page(page)
with open(sys.argv[2], "wb") as f:
    writer.write(f)
PY
rm -rf "$tmp"
pdfinfo docs/architecture.pdf | grep Pages
