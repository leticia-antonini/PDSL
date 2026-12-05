"""Gera arquivos de exemplo para o teste de integração (EPUB, PDF e uma pasta com 2 CBZ)."""
import io
import os
import sys
import zipfile

out = sys.argv[1]
os.makedirs(out, exist_ok=True)

# EPUB 3 mínimo com dois capítulos em OEBPS/Text.
with zipfile.ZipFile(os.path.join(out, "Livro de Teste.epub"), "w") as z:
    z.writestr(zipfile.ZipInfo("mimetype"), "application/epub+zip", compress_type=zipfile.ZIP_STORED)
    z.writestr("META-INF/container.xml", """<?xml version="1.0"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
<rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
</container>""")
    z.writestr("OEBPS/content.opf", """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id">
<metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
<dc:identifier id="id">urn:uuid:12345678-1234-1234-1234-123456789012</dc:identifier>
<dc:identifier>urn:isbn:9788573517897</dc:identifier>
<dc:title>Livro de Teste</dc:title><dc:creator>Autora Exemplo</dc:creator><dc:language>pt-BR</dc:language>
<meta property="dcterms:modified">2026-12-05T00:00:00Z</meta>
</metadata>
<manifest>
<item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
<item id="c1" href="Text/c1.xhtml" media-type="application/xhtml+xml"/>
<item id="c2" href="Text/c2.xhtml" media-type="application/xhtml+xml"/>
</manifest>
<spine><itemref idref="c1"/><itemref idref="c2"/></spine>
</package>""")
    z.writestr("OEBPS/nav.xhtml", """<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops"><head><title>nav</title></head>
<body><nav epub:type="toc"><ol><li><a href="Text/c1.xhtml">Um</a></li><li><a href="Text/c2.xhtml">Dois</a></li></ol></nav></body></html>""")
    for i in (1, 2):
        body = "".join(f"<p>Parágrafo {n} do capítulo {i}.</p>" for n in range(200))
        z.writestr(f"OEBPS/Text/c{i}.xhtml", f"""<?xml version="1.0" encoding="UTF-8"?>
<html xmlns="http://www.w3.org/1999/xhtml"><head><title>C{i}</title></head><body><h1>Capítulo {i}</h1>{body}</body></html>""")


def pdf(pages):
    objs = ["<< /Type /Catalog /Pages 2 0 R >>", None]
    kids = []
    for p in range(pages):
        content = f"BT /F1 24 Tf 72 720 Td (Pagina {p + 1}) Tj ET".encode()
        objs.append(f"<< /Length {len(content)} >>\nstream\n".encode() + content + b"\nendstream")
        objs.append(f"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Contents {len(objs)} 0 R /Resources << /Font << /F1 {{FONT}} 0 R >> >> >>")
        kids.append(len(objs))
    objs.append("<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>")
    font = len(objs)
    objs[1] = f"<< /Type /Pages /Kids [{' '.join(f'{k} 0 R' for k in kids)}] /Count {pages} >>"
    buf = io.BytesIO()
    buf.write(b"%PDF-1.4\n")
    offsets = []
    for i, o in enumerate(objs, 1):
        if isinstance(o, str):
            o = o.replace("{FONT}", str(font)).encode()
        offsets.append(buf.tell())
        buf.write(f"{i} 0 obj\n".encode() + o + b"\nendobj\n")
    xref = buf.tell()
    buf.write(f"xref\n0 {len(objs) + 1}\n0000000000 65535 f \n".encode())
    for off in offsets:
        buf.write(f"{off:010d} 00000 n \n".encode())
    buf.write(f"trailer\n<< /Size {len(objs) + 1} /Root 1 0 R >>\nstartxref\n{xref}\n%%EOF\n".encode())
    return buf.getvalue()


with open(os.path.join(out, "Manual de Teste.pdf"), "wb") as f:
    f.write(pdf(10))

# Pasta = publicação com um arquivo por capítulo (SPEC 4.5, forma B).
# PNG 1x1 válido.
png = bytes.fromhex(
    "89504e470d0a1a0a0000000d4948445200000001000000010806000000"
    "1f15c4890000000d49444154789c6360000002000154a24f5d0000000049454e44ae426082")
os.makedirs(os.path.join(out, "Manga Teste"), exist_ok=True)
for cap, n in ((1, 3), (2, 2)):
    with zipfile.ZipFile(os.path.join(out, "Manga Teste", f"Capitulo {cap:02d}.cbz"), "w") as z:
        for p in range(1, n + 1):
            z.writestr(f"{p:02d}.png", png)

# Dois volumes de uma série (ComicInfo.xml), para /series e "próximo volume".
for vol in (1, 2):
    with zipfile.ZipFile(os.path.join(out, f"Saga Vol {vol}.cbz"), "w") as z:
        z.writestr("ComicInfo.xml", f"""<?xml version="1.0"?>
<ComicInfo><Title>Saga {vol}</Title><Series>Saga</Series><Number>{vol}</Number><LanguageISO>pt</LanguageISO></ComicInfo>""")
        z.writestr("01.png", png)

# Fica fora da importação inicial: o teste importa no meio, para gerar uma mudança no catálogo.
with zipfile.ZipFile(os.path.join(out, "Extra.cbz"), "w") as z:
    z.writestr("ComicInfo.xml", """<?xml version="1.0"?>
<ComicInfo><Title>Saga 3</Title><Series>Saga</Series><Number>3</Number></ComicInfo>""")
    z.writestr("01.png", png)
