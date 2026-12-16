package com.supernova.agent

import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStream

private fun JSONArray?.items(max: Int): List<JSONObject> {
    if (this == null) return emptyList()
    return (0 until minOf(length(), max)).mapNotNull { optJSONObject(it) }
}

internal fun JSONObject.report() = Report(
    optString("title").ifBlank { "Supernova" }.take(180), optString("answer").take(12000),
    optJSONArray("sections").items(20).map { part ->
        val points = part.getJSONArray("bullets")
        Section(part.getString("heading").take(150),
            (0 until minOf(points.length(), 10)).map { points.getString(it).take(800) })
    },
    optJSONArray("sources").items(30).map { Reference(it.getString("title").take(180), it.getString("url").take(1024)) }
)

internal fun Report.pdf(out: OutputStream) {
    val document = PdfDocument()
    try {
        var page: PdfDocument.Page? = null
        var y = 0
        var number = 0
        fun next() {
            page?.let(document::finishPage)
            page = document.startPage(PdfDocument.PageInfo.Builder(595, 842, ++number).create())
            page!!.canvas.drawText("SUPERNOVA      /      $number", 46f, 43f, TextPaint(1).apply {
                textSize = 10f
                color = Color.rgb(0, 110, 98)
            })
            y = 68
        }
        fun paragraph(text: String, size: Float = 12f, heading: Boolean = false) {
            if (text.isBlank()) return
            val paint = TextPaint(1).apply {
                textSize = size
                isFakeBoldText = heading
                color = if (heading) Color.rgb(0, 105, 96) else Color.rgb(20, 41, 61)
            }
            val lines = StaticLayout.Builder.obtain(text, 0, text.length, paint, 503)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL).setLineSpacing(3f, 1.15f).build()
            var first = 0
            while (first < lines.lineCount) {
                if (y > (if (heading) 715 else 750)) next()
                var end = first + 1
                val startY = lines.getLineTop(first)
                while (end < lines.lineCount && lines.getLineBottom(end) - startY + y <= 792) end++
                val height = lines.getLineBottom(end - 1) - startY
                page!!.canvas.apply {
                    save()
                    translate(46f, (y - startY).toFloat())
                    clipRect(0, startY, 503, startY + height)
                    lines.draw(this)
                    restore()
                }
                y += height + 9
                first = end
            }
        }
        next()
        paragraph(title, 24f, true)
        paragraph(answer)
        sections.forEach { part ->
            paragraph(part.heading, 17f, true)
            part.bullets.forEach { paragraph("•  $it") }
        }
        sources.forEachIndexed { i, ref -> paragraph("[${i + 1}] ${ref.label}\n${ref.url}", 10f) }
        document.finishPage(page!!)
        document.writeTo(out)
    } finally {
        document.close()
    }
}
