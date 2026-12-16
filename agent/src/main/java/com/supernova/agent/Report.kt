package com.supernova.agent

import java.io.OutputStream
import java.net.URI
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal data class Section(val heading: String, val bullets: List<String>)
internal data class Reference(val label: String, val url: String) {
    fun safe() = runCatching {
        val uri = URI(url)
        uri.scheme.equals("https", true) && uri.host != null && uri.userInfo == null
    }.getOrDefault(false)
}

internal data class Report(
    val title: String, val answer: String,
    val sections: List<Section>, val references: List<Reference>
) {
    val sources = references.filter(Reference::safe)
    fun plain() = buildString {
        appendLine(title)
        appendLine(answer)
        for (part in sections) {
            appendLine()
            appendLine(part.heading)
            part.bullets.forEach { appendLine("• $it") }
        }
        sources.forEachIndexed { i, ref -> appendLine("\n[${i + 1}] ${ref.label}\n${ref.url}") }
    }.trim()

    fun html() = buildString {
        append("""<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><meta http-equiv="Content-Security-Policy" content="default-src 'none'; style-src 'unsafe-inline'"><title>${title.markup()}</title>
<style>body{max-width:44rem;margin:6vh auto;padding:0 6vw 3rem;font:17px/1.7 system-ui,sans-serif;color:#16283c;overflow-wrap:anywhere}header{border-top:6px solid #008074;padding:1.5rem 0}h1,h2{line-height:1.3}h1{font-size:2.3rem}h2,a{color:#006c64}p{white-space:pre-line}section{border-top:1px solid #ccd7de;padding:1rem 0}li{margin:.6rem 0}footer{font-size:.88rem}</style></head><body><header>SUPERNOVA · REPORT<h1>${title.markup()}</h1><p>${answer.markup()}</p></header>""")
        sections.forEach { section ->
            append("<section><h2>${section.heading.markup()}</h2><ul>")
            section.bullets.forEach { append("<li>${it.markup()}</li>") }
            append("</ul></section>")
        }
        append("<footer><ol>")
        sources.forEach { append("""<li><a href="${it.url.markup()}" rel="noreferrer">${it.label.markup()}</a><br>${it.url.markup()}</li>""") }
        append("</ol></footer></body></html>")
    }
}

private fun String.markup() = filter { it >= ' ' || it == '\n' || it == '\t' }
    .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

/** Native, editable widescreen slides. All text is escaped, with no external relationships. */
internal object Presentation {
    private const val REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
    private const val DRAW = "http://schemas.openxmlformats.org/drawingml/2006/main"
    private const val NS = """xmlns:p="http://schemas.openxmlformats.org/presentationml/2006/main" xmlns:a="$DRAW" xmlns:r="$REL""""
    private const val GROUP = """<p:nvGrpSpPr><p:cNvPr id="1" name=""/><p:cNvGrpSpPr/><p:nvPr/></p:nvGrpSpPr><p:grpSpPr/>"""
    private const val COLORS = """<p:clrMap bg1="lt1" tx1="dk1" bg2="lt2" tx2="dk2" accent1="accent1" accent2="accent2" accent3="accent3" accent4="accent4" accent5="accent5" accent6="accent6" hlink="hlink" folHlink="folHlink"/>"""

    fun write(report: Report, output: OutputStream) {
        val pages = buildList {
            add(Section(report.title, listOf(report.answer)))
            report.sections.forEach { section ->
                section.bullets.chunked(4).forEach { add(Section(section.heading, it)) }
            }
            report.sources.mapIndexed { i, ref -> "[${i + 1}] ${ref.label}\n${ref.url}" }
                .chunked(3).forEach { add(Section("References", it)) }
        }
        ZipOutputStream(output).use { zip ->
            fun part(path: String, xml: String) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?>""" + xml).toByteArray())
                zip.closeEntry()
            }
            fun rels(path: String, targets: List<Pair<String, String>>) {
                val items = targets.mapIndexed { i, (kind, path) ->
                    """<Relationship Id="rId${i + 1}" Type="$REL/$kind" Target="$path"/>"""
                }.joinToString("")
                part(path, """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">$items</Relationships>""")
            }
            val slides = pages.indices.map { "slide" to "slides/slide${it + 1}.xml" }
            val types = listOf("presentation.main" to "presentation.xml",
                "slideMaster" to "slideMasters/slideMaster1.xml", "slideLayout" to "slideLayouts/slideLayout1.xml") + slides
            val overrides = types.joinToString("") { (kind, name) ->
                """<Override PartName="/ppt/$name" ContentType="application/vnd.openxmlformats-officedocument.presentationml.$kind+xml"/>"""
            }
            part("[Content_Types].xml", """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/ppt/theme/theme1.xml" ContentType="application/vnd.openxmlformats-officedocument.theme+xml"/>$overrides</Types>""")
            rels("_rels/.rels", listOf("officeDocument" to "ppt/presentation.xml"))
            rels("ppt/_rels/presentation.xml.rels", listOf("slideMaster" to "slideMasters/slideMaster1.xml") + slides)
            val ids = pages.indices.joinToString("") { """<p:sldId id="${256 + it}" r:id="rId${2 + it}"/>""" }
            part("ppt/presentation.xml", """<p:presentation $NS><p:sldMasterIdLst><p:sldMasterId id="2147483648" r:id="rId1"/></p:sldMasterIdLst><p:sldIdLst>$ids</p:sldIdLst><p:sldSz cx="12192000" cy="6858000"/><p:notesSz cx="6858000" cy="9144000"/></p:presentation>""")
            val blank = "<p:cSld><p:spTree>$GROUP</p:spTree></p:cSld>"
            part("ppt/slideMasters/slideMaster1.xml", """<p:sldMaster $NS>$blank$COLORS<p:sldLayoutIdLst><p:sldLayoutId id="2147483649" r:id="rId1"/></p:sldLayoutIdLst></p:sldMaster>""")
            rels("ppt/slideMasters/_rels/slideMaster1.xml.rels", listOf(
                "slideLayout" to "../slideLayouts/slideLayout1.xml", "theme" to "../theme/theme1.xml"))
            part("ppt/slideLayouts/slideLayout1.xml", """<p:sldLayout $NS type="blank" preserve="1">$blank</p:sldLayout>""")
            rels("ppt/slideLayouts/_rels/slideLayout1.xml.rels", listOf("slideMaster" to "../slideMasters/slideMaster1.xml"))
            part("ppt/theme/theme1.xml", theme())
            pages.forEachIndexed { i, section ->
                part("ppt/slides/slide${i + 1}.xml", slide(section, i + 1, pages.size))
                rels("ppt/slides/_rels/slide${i + 1}.xml.rels", listOf("slideLayout" to "../slideLayouts/slideLayout1.xml"))
            }
        }
    }

    private fun slide(section: Section, page: Int, count: Int): String {
        val cover = page == 1
        val bg = if (cover) "14293D" else "F5F8FA"
        val ink = if (cover) "FFFFFF" else "14293D"
        val teal = if (cover) "6AE3C8" else "006E62"
        fun box(id: Int, text: String, y: Int, height: Int, size: Int, color: String, bold: Int = 0): String {
            val runs = text.lines().joinToString("") {
                """<a:p><a:r><a:rPr sz="$size" b="$bold"><a:solidFill><a:srgbClr val="$color"/></a:solidFill><a:latin typeface="Aptos"/><a:ea typeface="Malgun Gothic"/></a:rPr><a:t>${it.markup()}</a:t></a:r></a:p>"""
            }
            return """<p:sp><p:nvSpPr><p:cNvPr id="$id" name="Text $id"/><p:cNvSpPr txBox="1"/><p:nvPr/></p:nvSpPr><p:spPr><a:xfrm><a:off x="720000" y="$y"/><a:ext cx="10700000" cy="$height"/></a:xfrm><a:prstGeom prst="rect"><a:avLst/></a:prstGeom><a:noFill/></p:spPr><p:txBody><a:bodyPr wrap="square" anchor="ctr"><a:normAutofit/></a:bodyPr><a:lstStyle/>$runs</p:txBody></p:sp>"""
        }
        val items = buildString {
            append(box(2, "SUPERNOVA     /     $page   —   $count", 320000, 400000, 1300, teal, 1))
            append(box(3, section.heading, 840000, 1220000, if (cover) 3700 else 3000, ink, 1))
            val step = 4110000 / maxOf(1, section.bullets.size)
            section.bullets.forEachIndexed { i, line ->
                val text = if (cover || line.startsWith("[")) line else "•   $line"
                val size = if (line.length > 220) 1300 else if (line.length > 90) 1550 else 2000
                append(box(4 + i, text, 2210000 + step * i, step, size, ink))
            }
        }
        return """<p:sld $NS><p:cSld><p:bg><p:bgPr><a:solidFill><a:srgbClr val="$bg"/></a:solidFill></p:bgPr></p:bg><p:spTree>$GROUP$items</p:spTree></p:cSld></p:sld>"""
    }

    private fun theme(): String {
        val names = "dk1 lt1 dk2 lt2 accent1 accent2 accent3 accent4 accent5 accent6 hlink folHlink".split(" ")
        val colors = "14293D FFFFFF 213C57 F5F8FA 006E62 24508C B45931 775E92 F2C35F 387080 006E62 674985".split(" ")
        val scheme = names.zip(colors).joinToString("") { (n, c) -> """<a:$n><a:srgbClr val="$c"/></a:$n>""" }
        val font = """<a:latin typeface="Aptos"/><a:ea typeface="Malgun Gothic"/><a:cs typeface="Arial"/>"""
        val fill = """<a:solidFill><a:schemeClr val="phClr"/></a:solidFill>"""
        val lines = "<a:ln>$fill</a:ln>".repeat(3)
        val effects = "<a:effectStyle><a:effectLst/></a:effectStyle>".repeat(3)
        return """<a:theme xmlns:a="$DRAW" name="Supernova"><a:themeElements><a:clrScheme name="Ocean">$scheme</a:clrScheme><a:fontScheme name="Sans"><a:majorFont>$font</a:majorFont><a:minorFont>$font</a:minorFont></a:fontScheme><a:fmtScheme name="Clean"><a:fillStyleLst>${fill.repeat(3)}</a:fillStyleLst><a:lnStyleLst>$lines</a:lnStyleLst><a:effectStyleLst>$effects</a:effectStyleLst><a:bgFillStyleLst>${fill.repeat(3)}</a:bgFillStyleLst></a:fmtScheme></a:themeElements></a:theme>"""
    }
}
