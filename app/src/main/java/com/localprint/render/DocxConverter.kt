package com.localprint.render

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.text.style.UnderlineSpan
import com.localprint.core.Frame
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.ZipInputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Minimal but practical .docx → PDF converter.
 *
 * Word's OOXML package is a zip; the body lives in word/document.xml and
 * images in word/media.  We walk the body with XmlPullParser, build a flat
 * block list (paragraphs / images / simple tables) and lay it out with
 * StaticLayout onto a PdfDocument whose page size equals the printer's
 * printable area, so the subsequent PdfRenderer pass is pixel-exact.
 */
object DocxConverter {

    private const val MAX_PART = 24 * 1024 * 1024
    private const val MAX_TOTAL = 96 * 1024 * 1024

    // ------------------------------------------------------------- model

    private class Run(
        var text: String = "",
        var bold: Boolean = false,
        var italic: Boolean = false,
        var underline: Boolean = false,
        var sizePt: Float = 10.5f,
        var color: Int = Color.BLACK
    )

    private sealed class Block
    private class Para(
        val runs: MutableList<Run> = mutableListOf(),
        var align: Layout.Alignment = Layout.Alignment.ALIGN_NORMAL,
        var indentPt: Float = 0f,
        var spaceBeforePt: Float = 0f,
        var spaceAfterPt: Float = 4f,
        var bullet: Boolean = false
    ) : Block()
    private class Picture(val bitmap: Bitmap) : Block()
    private class Break : Block()
    private class Table(val rows: List<List<String>>) : Block()

    // ------------------------------------------------------------ public

    /** Converts [uri] into [outFile]; returns the number of pages written. */
    fun convert(context: Context, uri: Uri, outFile: File, frame: Frame): Int {
        val parts = readPackage(context, uri)
        val rels = parseRels(parts["word/_rels/document.xml.rels"])
        val defaultSize = parseDefaultFontSize(parts["word/styles.xml"])
        val blocks = parseDocument(
            parts["word/document.xml"] ?: throw IllegalArgumentException("这不是有效的 Word 文档（缺少 document.xml）"),
            rels,
            parts,
            defaultSize
        )
        return render(blocks, outFile, frame)
    }
    // --------------------------------------------------------- packaging

    private fun readPackage(context: Context, uri: Uri): Map<String, ByteArray> {
        val out = HashMap<String, ByteArray>()
        var total = 0
        context.contentResolver.openInputStream(uri)?.use { input ->
            ZipInputStream(input.buffered()).use { zip ->
                while (true) {
                    val e = zip.nextEntry ?: break
                    val name = e.name ?: continue
                    if (e.isDirectory) continue
                    val wanted = name == "word/document.xml" ||
                        name == "word/styles.xml" ||
                        name == "word/_rels/document.xml.rels" ||
                        name.startsWith("word/media/")
                    if (!wanted) { zip.closeEntry(); continue }
                    val buf = readLimited(zip, MAX_PART) ?: continue
                    if (total + buf.size > MAX_TOTAL) continue
                    total += buf.size
                    out[name] = buf
                    zip.closeEntry()
                }
            }
        } ?: throw IllegalArgumentException("无法读取文件")
        return out
    }

    private fun readLimited(input: java.io.InputStream, limit: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > limit) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun parseRels(data: ByteArray?): Map<String, String> {
        if (data == null) return emptyMap()
        val map = HashMap<String, String>()
        val parser = newParser(data)
        var ev = parser.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG && local(parser.name) == "Relationship") {
                val id = parser.getAttributeValue(null, "Id")
                val target = parser.getAttributeValue(null, "Target")
                if (id != null && target != null) {
                    map[id] = if (target.startsWith("/")) target.substring(1) else "word/$target"
                }
            }
            ev = parser.next()
        }
        return map
    }

    private fun parseDefaultFontSize(data: ByteArray?): Float {
        if (data == null) return 10.5f
        return try {
            val parser = newParser(data)
            var ev = parser.eventType
            while (ev != XmlPullParser.END_DOCUMENT) {
                if (ev == XmlPullParser.START_TAG && local(parser.name) == "sz") {
                    val v = parser.getAttributeValue(null, "val")?.toFloatOrNull()
                    if (v != null && v > 0) return v / 2f
                }
                ev = parser.next()
            }
            10.5f
        } catch (t: Throwable) {
            10.5f
        }
    }

    private fun newParser(data: ByteArray): XmlPullParser {
        val f = XmlPullParserFactory.newInstance()
        f.isNamespaceAware = false
        val p = f.newPullParser()
        p.setInput(ByteArrayInputStream(data), "UTF-8")
        return p
    }

    private fun local(name: String?): String {
        if (name == null) return ""
        val i = name.indexOf(':')
        return if (i >= 0) name.substring(i + 1) else name
    }

    private fun attr(node: XmlPullParser, name: String): String? {
        for (i in 0 until node.attributeCount) {
            if (local(node.getAttributeName(i)) == name) return node.getAttributeValue(i)
        }
        return null
    }

    // ------------------------------------------------------------ parsing

    private fun parseDocument(
        data: ByteArray,
        rels: Map<String, String>,
        parts: Map<String, ByteArray>,
        defaultSize: Float
    ): List<Block> {
        val blocks = ArrayList<Block>()

        var para: Para? = null
        var run: Run? = null
        var inTable = 0
        var rows: MutableList<List<String>>? = null
        var row: MutableList<String>? = null
        var cellText: StringBuilder? = null

        val parser = newParser(data)
        var ev = parser.eventType
        while (ev != XmlPullParser.END_DOCUMENT) {
            if (ev == XmlPullParser.START_TAG) {
                when (local(parser.name)) {
                    "tbl" -> {
                        inTable++
                        if (inTable == 1) { rows = ArrayList(); para = null; run = null }
                    }
                    "tr" -> if (inTable == 1) { row = ArrayList() }
                    "tc" -> if (inTable == 1) { cellText = StringBuilder() }
                    "p" -> {
                        if (inTable == 1) {
                            // paragraphs inside a cell just separate lines
                            cellText?.append('\n')
                        } else {
                            para = Para()
                            run = null
                        }
                    }
                    "jc" -> para?.let { p ->
                        when (attr(parser, "val")) {
                            "center" -> p.align = Layout.Alignment.ALIGN_CENTER
                            "right", "end" -> p.align = Layout.Alignment.ALIGN_OPPOSITE
                            "both", "distribute" -> p.align = Layout.Alignment.ALIGN_NORMAL
                        }
                    }
                    "ind" -> para?.let { p ->
                        attr(parser, "left")?.toFloatOrNull()?.let { p.indentPt = max(0f, it / 20f) }
                    }
                    "spacing" -> para?.let { p ->
                        attr(parser, "before")?.toFloatOrNull()?.let { p.spaceBeforePt = max(0f, it / 20f) }
                        attr(parser, "after")?.toFloatOrNull()?.let { p.spaceAfterPt = max(0f, it / 20f) }
                    }
                    "numPr" -> para?.bullet = true
                    "pStyle" -> {
                        val st = attr(parser, "val") ?: ""
                        if (st.contains("Heading", true) || st.contains("标题")) {
                            val level = st.filter { it.isDigit() }.toIntOrNull() ?: 1
                            para?.let { p ->
                                val size = when (level) { 1 -> 20f; 2 -> 16f; 3 -> 14f; else -> 12f }
                                p.runs.add(Run(sizePt = size, bold = true))
                                p.spaceBeforePt = 10f
                                p.spaceAfterPt = 6f
                            }
                        }
                    }
                    "b" -> run?.bold = true
                    "i" -> run?.italic = true
                    "u" -> run?.underline = true
                    "sz" -> {
                        val v = attr(parser, "val")?.toFloatOrNull()
                        if (v != null && v > 0) run?.sizePt = v / 2f
                    }
                    "color" -> {
                        val v = attr(parser, "val")
                        if (v != null && v.length == 6) {
                            run?.color = 0xFF000000.toInt() or v.toLong(16).toInt()
                        }
                    }
                    "r" -> {
                        if (inTable == 0) {
                            val p = para ?: Para().also { para = it }
                            val r = Run(sizePt = defaultSize)
                            if (p.runs.size == 1 && p.runs[0].text.isEmpty() && p.runs[0].sizePt > 12f) {
                                // keep heading size
                                r.sizePt = p.runs[0].sizePt
                                r.bold = true
                                p.runs.clear()
                            }
                            p.runs.add(r)
                            run = r
                        } else {
                            run = null
                        }
                    }
                    "t" -> {
                        val text = parser.nextText()
                        if (inTable > 0) {
                            cellText?.append(text)
                        } else {
                            run?.text = (run?.text ?: "") + text
                        }
                    }
                    "tab" -> {
                        if (inTable > 0) cellText?.append('\t') else run?.text = (run?.text ?: "") + "    "
                    }
                    "br" -> {
                        if (attr(parser, "type") == "page") {
                            blocks.add(Break())
                        } else if (inTable > 0) {
                            cellText?.append('\n')
                        } else {
                            run?.text = (run?.text ?: "") + "\n"
                        }
                    }
                    "blip" -> {
                        val id = attr(parser, "embed")
                        val target = id?.let { rels[it] }
                        val bytes = target?.let { parts[it] }
                        if (bytes != null) {
                            val bmp = decodeQuietly(bytes)
                            if (bmp != null) blocks.add(Picture(bmp))
                        }
                    }
                }
            } else if (ev == XmlPullParser.END_TAG) {
                when (local(parser.name)) {
                    "tc" -> if (inTable == 1) {
                        row?.add((cellText?.toString() ?: "").trim())
                        cellText = null
                    }
                    "tr" -> if (inTable == 1) {
                        row?.let { rows?.add(it) }
                        row = null
                    }
                    "tbl" -> {
                        inTable--
                        if (inTable == 0) {
                            rows?.let { if (it.isNotEmpty()) blocks.add(Table(it)) }
                            rows = null
                        }
                    }
                    "p" -> {
                        if (inTable == 0) {
                            val p = para
                            if (p != null) {
                                p.runs.removeAll { it.text.isEmpty() }
                                if (p.runs.isNotEmpty()) blocks.add(p)
                            }
                            para = null
                            run = null
                        }
                    }
                    "r" -> run = null
                }
            }
            ev = parser.next()
        }
        return blocks
    }

    private fun decodeQuietly(bytes: ByteArray): Bitmap? = try {
        val opts = BitmapFactory.Options()
        opts.inJustDecodeBounds = true
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        var sample = 1
        while (opts.outWidth / sample > 2200 || opts.outHeight / sample > 2200) sample *= 2
        val o2 = BitmapFactory.Options()
        o2.inSampleSize = sample
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o2)
    } catch (t: Throwable) {
        null
    }

    // ---------------------------------------------------------- rendering

    private fun render(blocks: List<Block>, outFile: File, frame: Frame): Int {
        val doc = PdfDocument()
        // 绘制阶段任何异常都不能漏掉 close，否则 PdfDocument 的原生资源泄漏
        return try {
            renderInto(doc, blocks, outFile, frame)
        } finally {
            runCatching { doc.close() }
        }
    }

    private fun renderInto(doc: PdfDocument, blocks: List<Block>, outFile: File, frame: Frame): Int {
        val pageW = max(120f, frame.widthPt)
        val pageH = max(120f, frame.heightPt)
        val pad = 4f
        val contentW = pageW - 2 * pad
        val bottom = pageH - pad

        var pageNo = 0
        var page: PdfDocument.Page? = null
        var canvas: Canvas? = null
        var y = pad

        fun newPage() {
            page?.let { doc.finishPage(it) }
            pageNo++
            val info = PdfDocument.PageInfo.Builder(
                pageW.roundToInt(), pageH.roundToInt(), pageNo
            ).create()
            val p = doc.startPage(info)
            p.canvas.drawColor(Color.WHITE)
            page = p
            canvas = p.canvas
            y = pad
        }

        fun ensure(space: Float) {
            if (canvas == null || y + space > bottom) newPage()
        }

        newPage()

        for (b in blocks) {
            when (b) {
                is Break -> newPage()

                is Picture -> {
                    var bw = b.bitmap.width.toFloat()
                    var bh = b.bitmap.height.toFloat()
                    var scale = min(1f, contentW / bw)
                    var h = bh * scale
                    if (h > bottom - pad) {
                        scale *= (bottom - pad) / h
                        h = bottom - pad
                    }
                    val w = bw * scale
                    ensure(h)
                    val c = canvas ?: continue
                    val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                    val left = pad + (contentW - w) / 2f
                    c.drawBitmap(b.bitmap, null, android.graphics.RectF(left, y, left + w, y + h), paint)
                    y += h + 6f
                    // 图片已绘制完毕，立刻释放原生内存，避免图文混排文档峰值过高
                    runCatching { b.bitmap.recycle() }
                }

                is Table -> y = drawTable(b, y, pad, contentW, bottom, ::newPage, { canvas })

                is Para -> {
                    val layout = buildLayout(b, contentW)
                    if (layout.lineCount == 0) continue
                    if (b.spaceBeforePt > 0) ensure(b.spaceBeforePt)
                    y += b.spaceBeforePt

                    var line = 0
                    while (line < layout.lineCount) {
                        if (y >= bottom - 1f) newPage()
                        val avail = bottom - y
                        var last = line
                        while (last < layout.lineCount &&
                            layout.getLineBottom(last) - layout.getLineTop(line) <= avail
                        ) {
                            last++
                        }
                        if (last == line) {
                            newPage()
                            continue
                        }
                        val c = canvas ?: break
                        c.save()
                        c.clipRect(pad, y, pad + contentW, y + avail)
                        c.translate(pad, y - layout.getLineTop(line))
                        layout.draw(c)
                        c.restore()
                        y += layout.getLineBottom(last - 1) - layout.getLineTop(line)
                        line = last
                    }
                    y += b.spaceAfterPt
                }
            }
        }

        page?.let { doc.finishPage(it) }
        outFile.outputStream().use { doc.writeTo(it) }
        return max(1, pageNo)
    }

    private fun buildLayout(para: Para, width: Float): StaticLayout {
        val ssb = SpannableStringBuilder()
        if (para.bullet) ssb.append("•  ")
        for (r in para.runs) {
            val start = ssb.length
            ssb.append(r.text)
            val end = ssb.length
            if (end == start) continue
            if (r.bold) ssb.setSpan(StyleSpan(Typeface.BOLD), start, end, 0)
            if (r.italic) ssb.setSpan(StyleSpan(Typeface.ITALIC), start, end, 0)
            if (r.underline) ssb.setSpan(UnderlineSpan(), start, end, 0)
            if (r.color != Color.BLACK) ssb.setSpan(ForegroundColorSpan(r.color), start, end, 0)
            ssb.setSpan(AbsoluteSizeSpan(r.sizePt.roundToInt(), false), start, end, 2)
        }
        if (ssb.isEmpty()) return StaticLayout.Builder
            .obtain("", 0, 0, TextPaint(), max(1f, width).toInt())
            .build()

        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 10.5f
            color = Color.BLACK
            typeface = Typeface.SERIF
        }
        val w = max(1, (width - para.indentPt).roundToInt())
        return StaticLayout.Builder
            .obtain(ssb, 0, ssb.length, paint, w)
            .setAlignment(para.align)
            .setLineSpacing(2f, 1.12f)
            .setIncludePad(false)
            .build()
    }

    private fun drawTable(
        table: Table,
        startY: Float,
        pad: Float,
        contentW: Float,
        bottom: Float,
        newPage: () -> Unit,
        getCanvas: () -> Canvas?
    ): Float {
        var y = startY
        val cols = max(1, table.rows.maxOf { it.size })
        val colW = contentW / cols
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = 9.5f
            color = Color.BLACK
        }
        val line = Paint().apply { color = 0xFF888888.toInt(); strokeWidth = 0.5f }
        val hPad = 3f
        val vPad = 2f

        for (row in table.rows) {
            val layouts = (0 until cols).map { i ->
                val text = row.getOrNull(i) ?: ""
                StaticLayout.Builder
                    .obtain(text, 0, text.length, paint, max(1, (colW - 2 * hPad).roundToInt()))
                    .setIncludePad(false)
                    .build()
            }
            val rowH = layouts.maxOf { it.height.toFloat() } + 2 * vPad
            if (y + rowH > bottom) {
                newPage()
                y = pad
            }
            val c = getCanvas() ?: return y
            var x = pad
            for (i in 0 until cols) {
                c.drawRect(x, y, x + colW, y + rowH, line.apply { style = Paint.Style.STROKE })
                c.save()
                c.translate(x + hPad, y + vPad)
                layouts[i].draw(c)
                c.restore()
                x += colW
            }
            y += rowH
        }
        return y + 6f
    }
}
