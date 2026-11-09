#!/usr/bin/env python3
# Copyright (c) 2026 Jeff DeWall
# SPDX-License-Identifier: GPL-3.0-or-later
"""Writes native/testdata/mini.epub: a two-chapter vertical Japanese EPUB 3
(the public-domain opening of Natsume Soseki's 吾輩は猫である) with ruby,
a nav document and a cover, for the native tests and for trying the
ebook screen on a device."""
import os
import sys
import zipfile

out = sys.argv[1] if len(sys.argv) > 1 else os.path.join(os.path.dirname(__file__), "mini.epub")

css = """html { writing-mode: vertical-rl; -webkit-writing-mode: vertical-rl; }
body { font-family: serif; line-height: 1.8; }
p { margin: 0; text-indent: 1em; }
h1 { font-size: 1.4em; }
"""

def chapter(title, paras):
    body = "\n".join(f"<p>{p}</p>" for p in paras)
    return f"""<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops" xml:lang="ja">
<head><title>{title}</title><link rel="stylesheet" type="text/css" href="../Styles/style.css"/></head>
<body>
<h1>{title}</h1>
{body}
</body>
</html>
"""

ch1 = chapter("一", [
    "<ruby>吾輩<rt>わがはい</rt></ruby>は猫である。名前はまだ無い。",
    "どこで生れたかとんと<ruby>見当<rt>けんとう</rt></ruby>がつかぬ。何でも薄暗いじめじめした所でニャーニャー泣いていた事だけは記憶している。",
    "吾輩はここで始めて人間というものを見た。しかもあとで聞くとそれは書生という人間中で一番<ruby>獰悪<rt>どうあく</rt></ruby>な種族であったそうだ。",
    "「この猫はどこから来たのだ」と主人は言った。「さあ、知りません」",
] * 6)
ch2 = chapter("二", [
    "吾輩は新年来多少有名になったので、猫ながらちょっと鼻が高く感ぜらるるのはありがたい。",
    "元朝早々主人の<ruby>許<rt>もと</rt></ruby>へ一枚の<ruby>絵端書<rt>えはがき</rt></ruby>が来た。",
] * 6)

nav = """<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE html>
<html xmlns="http://www.w3.org/1999/xhtml" xmlns:epub="http://www.idpf.org/2007/ops">
<head><title>目次</title></head>
<body><nav epub:type="toc"><ol>
<li><a href="Text/ch01.xhtml">一</a></li>
<li><a href="Text/ch02.xhtml">二</a></li>
</ol></nav></body></html>
"""

opf = """<?xml version="1.0" encoding="UTF-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="3.0" unique-identifier="id">
<metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
<dc:identifier id="id">wns-reader-test-neko</dc:identifier>
<dc:title>吾輩は猫である（抄）</dc:title>
<dc:creator>夏目漱石</dc:creator>
<dc:language>ja</dc:language>
</metadata>
<manifest>
<item id="nav" href="nav.xhtml" media-type="application/xhtml+xml" properties="nav"/>
<item id="css" href="Styles/style.css" media-type="text/css"/>
<item id="ch01" href="Text/ch01.xhtml" media-type="application/xhtml+xml"/>
<item id="ch02" href="Text/ch02.xhtml" media-type="application/xhtml+xml"/>
</manifest>
<spine page-progression-direction="rtl">
<itemref idref="ch01"/>
<itemref idref="ch02"/>
</spine>
</package>
"""

container = """<?xml version="1.0" encoding="UTF-8"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
<rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
</container>
"""

with zipfile.ZipFile(out, "w") as z:
    z.writestr(zipfile.ZipInfo("mimetype"), "application/epub+zip", compress_type=zipfile.ZIP_STORED)
    for name, data in [
        ("META-INF/container.xml", container),
        ("OEBPS/content.opf", opf),
        ("OEBPS/nav.xhtml", nav),
        ("OEBPS/Styles/style.css", css),
        ("OEBPS/Text/ch01.xhtml", ch1),
        ("OEBPS/Text/ch02.xhtml", ch2),
    ]:
        z.writestr(name, data, compress_type=zipfile.ZIP_DEFLATED)
