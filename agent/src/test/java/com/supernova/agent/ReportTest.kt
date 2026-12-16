package com.supernova.agent

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile
import javax.xml.parsers.DocumentBuilderFactory

class ReportTest {
    private val report = Report("기준 & <목적>", "A <script>alert(0)</script>",
        listOf(Section("핵심 결과", listOf("가", "나", "다", "라", "마"))),
        listOf(Reference("link", "https://example.org/a?x=1&y=2"), Reference("ignore", "javascript:alert(0)")))

    @Test fun safeOfflineHtml() {
        val html = report.html()
        assertFalse(html.contains("<script>"))
        assertFalse(html.contains("javascript:"))
        assertTrue(html.contains("x=1&amp;y=2"))
    }

    @Test fun editableSlidesAndValidXml() {
        val output = File("build/reports/supernova/smoke.pptx")
        output.parentFile.mkdirs()
        Presentation.write(report, output.outputStream())
        val xml = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()
        ZipFile(output).use { zip ->
            val entries = zip.entries().toList()
            assertEquals(4, entries.count { it.name.matches(Regex("ppt/slides/slide[0-9]+.xml")) })
            entries.forEach { xml.parse(zip.getInputStream(it)) }
            val slide = xml.parse(zip.getInputStream(zip.getEntry("ppt/slides/slide2.xml")))
            assertTrue(slide.documentElement.textContent.contains("핵심 결과"))
        }
    }
}
