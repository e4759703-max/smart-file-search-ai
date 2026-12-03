package org.smartfilesearch

import android.content.Context
import android.net.Uri
import android.text.Html
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.zip.ZipInputStream

/** Text extraction. Returns (location, text) segments. Everything is local; nothing is sent anywhere. */
object Extraction {
    class Unsupported(msg: String) : Exception(msg)

    val TEXT_EXTS = setOf(
        "txt", "md", "rst", "log", "csv", "tsv", "json", "xml", "yaml", "yml", "ini", "cfg", "toml", "py", "java",
        "js", "ts", "tsx", "jsx", "c", "h", "cpp", "hpp", "cc", "cs", "css", "php", "sql", "sh", "bat", "go", "rs",
        "rb", "kt", "swift", "lua", "r", "tex", "srt", "vtt"
    )
    val SUPPORTED: Set<String> = TEXT_EXTS + setOf("html", "htm", "docx", "xlsx", "pptx", "pdf")

    private const val MAX_BYTES = 60L * 1024 * 1024
    private val SPLIT = Regex("(?<=[.!?\u061F\u06D4\\n])\\s+")

    fun extract(ctx: Context, uri: Uri, ext: String): List<Pair<String, String>> {
        val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: throw Unsupported("cannot open file")
        if (bytes.size > MAX_BYTES) throw Unsupported("file too large")
        return when (ext.lowercase()) {
            "docx" -> docx(bytes)
            "xlsx" -> xlsx(bytes)
            "pptx" -> pptx(bytes)
            "pdf" -> pdf(bytes)
            "html", "htm" -> listOf("" to html(decode(bytes)))
            else -> {
                if (ext.lowercase() !in TEXT_EXTS) throw Unsupported("unsupported type: $ext")
                listOf("" to decode(bytes))
            }
        }
    }

    fun decode(b: ByteArray): String {
        if (b.size >= 2 && ((b[0] == 0xFF.toByte() && b[1] == 0xFE.toByte()) ||
                    (b[0] == 0xFE.toByte() && b[1] == 0xFF.toByte()))
        ) return String(b, Charsets.UTF_16)
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(b)).toString().removePrefix("\uFEFF")
        } catch (e: CharacterCodingException) {
            String(b, Charset.forName("windows-1256"))
        }
    }

    private fun html(s: String): String {
        val clean = s.replace(Regex("(?is)<(script|style)[^>]*>.*?</\\1>"), " ")
        return Html.fromHtml(clean, Html.FROM_HTML_MODE_LEGACY).toString()
    }

    private fun unxml(s: String): String =
        s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'")
            .replace(Regex("&#(\\d+);")) { m -> m.groupValues[1].toIntOrNull()?.let { String(Character.toChars(it)) } ?: "" }
            .replace("&amp;", "&")

    private fun zread(bytes: ByteArray, want: (String) -> Boolean): Map<String, ByteArray> {
        val m = LinkedHashMap<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
            var e = z.nextEntry
            while (e != null) {
                if (!e.isDirectory && want(e.name)) m[e.name] = z.readBytes()
                e = z.nextEntry
            }
        }
        return m
    }

    private fun num(name: String): Int = Regex("(\\d+)\\.xml$").find(name)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    private fun docx(bytes: ByteArray): List<Pair<String, String>> {
        val doc = zread(bytes) { it == "word/document.xml" }["word/document.xml"]
            ?: throw Unsupported("not a valid docx")
        val tRe = Regex("<w:t(?: [^>]*)?>([^<]*)</w:t>")
        val text = String(doc, Charsets.UTF_8).split("</w:p>")
            .map { p -> tRe.findAll(p).joinToString("") { unxml(it.groupValues[1]) } }
            .filter { it.isNotBlank() }.joinToString("\n")
        return listOf("" to text)
    }

    private fun xlsx(bytes: ByteArray): List<Pair<String, String>> {
        val files = zread(bytes) { it == "xl/sharedStrings.xml" || Regex("xl/worksheets/sheet\\d+\\.xml").matches(it) }
        val tRe = Regex("<t(?: [^>]*)?>([^<]*)</t>")
        val shared = files["xl/sharedStrings.xml"]?.let { b ->
            Regex("<si>(.*?)</si>", RegexOption.DOT_MATCHES_ALL).findAll(String(b, Charsets.UTF_8))
                .map { si -> tRe.findAll(si.groupValues[1]).joinToString("") { unxml(it.groupValues[1]) } }.toList()
        } ?: emptyList()
        val rowRe = Regex("<row(?: [^>]*)?>(.*?)</row>", RegexOption.DOT_MATCHES_ALL)
        val cellRe = Regex("<c(\\s[^>]*?)?(?:/>|>(.*?)</c>)", RegexOption.DOT_MATCHES_ALL)
        val out = ArrayList<Pair<String, String>>()
        for (name in files.keys.filter { it.startsWith("xl/worksheets/") }.sortedBy { num(it) }) {
            val xml = String(files.getValue(name), Charsets.UTF_8)
            val lines = ArrayList<String>()
            for (row in rowRe.findAll(xml)) {
                val cells = ArrayList<String>()
                for (c in cellRe.findAll(row.groupValues[1])) {
                    val attrs = c.groupValues[1]
                    val inner = c.groupValues[2]
                    if (inner.isEmpty()) continue
                    val type = Regex("t=\"(\\w+)\"").find(attrs)?.groupValues?.get(1)
                    val v = when (type) {
                        "s" -> Regex("<v>(\\d+)</v>").find(inner)?.groupValues?.get(1)?.toIntOrNull()?.let { shared.getOrNull(it) } ?: ""
                        "inlineStr" -> tRe.findAll(inner).joinToString("") { unxml(it.groupValues[1]) }
                        else -> Regex("<v>([^<]*)</v>").find(inner)?.groupValues?.get(1)?.let { unxml(it) } ?: ""
                    }
                    if (v.isNotBlank()) cells.add(v.trim())
                }
                if (cells.isNotEmpty()) lines.add(cells.joinToString(" | "))
            }
            if (lines.isNotEmpty()) out.add("sheet ${num(name)}" to lines.joinToString("\n"))
        }
        if (out.isEmpty()) throw Unsupported("no text in workbook")
        return out
    }

    private fun pptx(bytes: ByteArray): List<Pair<String, String>> {
        val slides = zread(bytes) { Regex("ppt/slides/slide\\d+\\.xml").matches(it) }
        val tRe = Regex("<a:t(?: [^>]*)?>([^<]*)</a:t>")
        val out = ArrayList<Pair<String, String>>()
        for (name in slides.keys.sortedBy { num(it) }) {
            val xml = String(slides.getValue(name), Charsets.UTF_8)
            val text = xml.split("</a:p>").map { p -> tRe.findAll(p).joinToString("") { unxml(it.groupValues[1]) } }
                .filter { it.isNotBlank() }.joinToString("\n")
            if (text.isNotBlank()) out.add("slide ${num(name)}" to text)
        }
        if (out.isEmpty()) throw Unsupported("no text in presentation")
        return out
    }

    private fun pdf(bytes: ByteArray): List<Pair<String, String>> {
        val doc = PDDocument.load(ByteArrayInputStream(bytes))
        try {
            val pages = minOf(doc.getNumberOfPages(), 400)
            val st = PDFTextStripper()
            val out = ArrayList<Pair<String, String>>()
            for (p in 1..pages) {
                st.setStartPage(p)
                st.setEndPage(p)
                val t = st.getText(doc)
                if (t.isNotBlank()) out.add("page $p" to t)
            }
            if (out.isEmpty()) throw Unsupported("no text layer (scanned PDF? OCR not supported)")
            return out
        } finally {
            doc.close()
        }
    }

    private fun pieces(s: String, size: Int): List<String> = s.chunked(size)

    fun chunk(segs: List<Pair<String, String>>, size: Int = 900): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        for ((loc, raw) in segs) {
            val text = raw.replace("\u0000", " ").trim()
            if (text.isEmpty()) continue
            if (text.length <= size) {
                out.add(loc to text)
                continue
            }
            val buf = StringBuilder()
            for (s in SPLIT.split(text)) {
                val ps = if (s.length > size) pieces(s, size) else listOf(s)
                for (p in ps) {
                    if (buf.isNotEmpty() && buf.length + p.length + 1 > size) {
                        out.add(loc to buf.toString().trim())
                        buf.setLength(0)
                    }
                    buf.append(p).append(' ')
                }
            }
            if (buf.toString().isNotBlank()) out.add(loc to buf.toString().trim())
        }
        return out
    }
}
