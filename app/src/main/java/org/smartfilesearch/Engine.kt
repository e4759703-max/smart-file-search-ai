package org.smartfilesearch

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt

/** Scans a folder chosen through the Android file picker (no storage permission needed). */
class Indexer(private val ctx: Context, private val db: Db) {
    private data class Doc(val uri: Uri, val name: String, val size: Long, val mtime: Long)

    var chunkSize = 900
    var maxMb = 30

    private fun walk(tree: Uri, docId: String, out: MutableList<Doc>) {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
        val proj = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        ctx.contentResolver.query(children, proj, null, null, null)?.use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0) ?: continue
                val name = c.getString(1) ?: continue
                val mime = c.getString(2) ?: ""
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    if (!name.startsWith(".")) walk(tree, id, out)
                } else {
                    out.add(Doc(DocumentsContract.buildDocumentUriUsingTree(tree, id), name, c.getLong(3), c.getLong(4)))
                }
            }
        }
    }

    private fun indexDoc(d: Doc, folder: String): String {
        val ext = if (d.name.contains('.')) d.name.substringAfterLast('.').lowercase() else ""
        val key = d.uri.toString()
        val row = db.fileByUri(key)
        if (row != null && row.size == d.size && row.mtime == d.mtime && row.status == "ok") return "skipped"
        if (d.size > maxMb * 1048576L) {
            val fid = db.upsertFile(key, d.name, ext, d.size, d.mtime, folder)
            db.replaceChunks(fid, emptyList())
            db.setStatus(fid, "failed", "larger than $maxMb MB")
            return "failed"
        }
        val fid = db.upsertFile(key, d.name, ext, d.size, d.mtime, folder)
        return try {
            val chunks = Extraction.chunk(Extraction.extract(ctx, d.uri, ext), chunkSize)
            if (chunks.isEmpty()) throw IllegalStateException("no extractable text")
            val rows = chunks.map { (loc, text) ->
                val t = TP.terms(text)
                ChunkRow(loc, text, t.joinToString(" "), t.size)
            }
            db.replaceChunks(fid, rows)
            db.setStatus(fid, "ok")
            "done"
        } catch (e: Throwable) { // corrupt / unsupported files never stop the run
            db.replaceChunks(fid, emptyList())
            db.setStatus(fid, "failed", "${e.javaClass.simpleName}: ${e.message}".take(200))
            "failed"
        }
    }

    /** progress(index, total, fileName). Unchanged files are skipped, so a stopped run resumes cheaply. */
    fun indexFolder(tree: Uri, stop: AtomicBoolean, progress: (Int, Int, String) -> Unit): Map<String, Int> {
        val st = linkedMapOf("total" to 0, "done" to 0, "skipped" to 0, "failed" to 0, "removed" to 0, "stopped" to 0)
        val docs = ArrayList<Doc>()
        walk(tree, DocumentsContract.getTreeDocumentId(tree), docs)
        val files = docs.filter { d ->
            val ext = if (d.name.contains('.')) d.name.substringAfterLast('.').lowercase() else ""
            ext in Extraction.SUPPORTED
        }
        st["total"] = files.size
        val folder = tree.toString()
        for ((i, d) in files.withIndex()) {
            if (stop.get()) {
                st["stopped"] = 1
                return st
            }
            val r = indexDoc(d, folder)
            st[r] = (st[r] ?: 0) + 1
            progress(i + 1, files.size, d.name)
        }
        val keep = files.map { it.uri.toString() }.toSet()
        for ((id, uri) in db.filesUnder(folder)) {
            if (uri !in keep) {
                db.deleteFile(id)
                st["removed"] = (st["removed"] ?: 0) + 1
            }
        }
        return st
    }
}

/** Hybrid search: BM25 + TF-IDF similarity + fuzzy names + metadata, fused with RRF.
 *  Statistical keyword/similarity search only - it does NOT understand meaning like an LLM. */
class SearchEngine(private val db: Db) {
    data class Chunk(val id: Long, val fileId: Long, val loc: String, val text: String, val norm: String, val ntok: Int)
    data class Scored(val bm: Double, val tf: Double, val chunk: Chunk)
    data class Result(
        val id: Long, val name: String, val uri: String, val ext: String, val size: Long, val mtime: Long,
        val favorite: Boolean, val score: Double, val loc: String, val snippet: String
    )
    data class Passage(val fileId: Long, val name: String, val uri: String, val loc: String, val text: String, val terms: List<String>)

    companion object {
        private const val RRF_K = 60
        private val RAW_HINTS = mapOf(
            "pdf" to listOf("pdf"), "word" to listOf("docx"), "docx" to listOf("docx"),
            "excel" to listOf("xlsx", "csv"), "xlsx" to listOf("xlsx"), "csv" to listOf("csv"),
            "powerpoint" to listOf("pptx"), "pptx" to listOf("pptx"), "python" to listOf("py"),
            "\u0628\u0627\u064A\u062B\u0648\u0646" to listOf("py"), "\u062C\u0627\u0641\u0627" to listOf("java"),
            "javascript" to listOf("js"), "html" to listOf("html"), "sql" to listOf("sql"),
            "\u0627\u0643\u0633\u0644" to listOf("xlsx", "csv"), "\u0648\u0648\u0631\u062F" to listOf("docx")
        )
        val EXT_HINTS: Map<String, List<String>> = RAW_HINTS.mapKeys { TP.normalize(it.key) }
        val FORMAT_WORDS: Set<String> = listOf(
            "pdf", "word", "docx", "excel", "xlsx", "csv", "powerpoint", "pptx",
            "\u0627\u0643\u0633\u0644", "\u0648\u0648\u0631\u062F"
        ).map { TP.normalize(it) }.toSet()

        private fun lev(a: String, b: String): Int {
            var prev = IntArray(b.length + 1) { it }
            var cur = IntArray(b.length + 1)
            for (i in 1..a.length) {
                cur[0] = i
                for (j in 1..b.length) {
                    val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                    cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + cost)
                }
                val t = prev; prev = cur; cur = t
            }
            return prev[b.length]
        }

        fun ratio(a: String, b: String): Double {
            val m = max(a.length, b.length)
            if (m == 0) return 100.0
            return (1.0 - lev(a, b).toDouble() / m) * 100.0
        }
    }

    private var vocab: List<String>? = null
    private var vver = -1
    private val dfCache = HashMap<String, Int>()
    private var dver = -1

    private fun stats(): Pair<Int, Double> =
        db.q("SELECT COUNT(*), AVG(ntok) FROM chunks").use { c ->
            c.moveToFirst()
            Pair(max(c.getInt(0), 1), max(c.getDouble(1), 1.0))
        }

    private fun vocabTerms(): List<String> {
        if (vocab == null || vver != db.ver) {
            val s = HashSet<String>()
            db.q("SELECT norm FROM chunks").use { c ->
                while (c.moveToNext()) s.addAll((c.getString(0) ?: "").split(' '))
            }
            vocab = s.filter { it.isNotEmpty() }
            vver = db.ver
        }
        return vocab!!
    }

    private fun dfc(t: String): Int {
        if (dver != db.ver) {
            dfCache.clear()
            dver = db.ver
        }
        return dfCache.getOrPut(t) {
            db.q("SELECT COUNT(*) FROM chunks WHERE norm LIKE ?", arrayOf("%$t%")).use { it.moveToFirst(); it.getInt(0) }
        }
    }

    private fun idf(t: String, n: Int): Double {
        val df = minOf(dfc(t), n)
        return ln(1 + (n - df + 0.5) / (df + 0.5))
    }

    private fun qterms(query: String, drop: Set<String>, fuzzy: Boolean): List<String> {
        val base = TP.terms(query)
        val qt = base.filter { it !in drop }.ifEmpty { base }
        val out = qt.distinct().toMutableList()
        if (fuzzy) {
            for (t in out.toList()) {
                if (t.length >= 4 && dfc(t) == 0) {
                    val near = vocabTerms()
                        .filter { it[0] == t[0] && abs(it.length - t.length) <= 2 }
                        .map { it to ratio(t, it) }
                        .filter { it.second >= 78 }
                        .sortedByDescending { it.second }.take(3).map { it.first }
                    for (n in near) if (n !in out) out.add(n)
                }
            }
        }
        return out
    }

    private fun candidates(qt: List<String>, limit: Int = 300): List<Chunk> {
        if (qt.isEmpty()) return emptyList()
        val where = qt.joinToString(" OR ") { "norm LIKE ?" }
        val out = ArrayList<Chunk>()
        db.q(
            "SELECT id,file_id,loc,text,norm,ntok FROM chunks WHERE $where LIMIT ${limit * 4}",
            qt.map { "%$it%" }.toTypedArray()
        ).use { c ->
            while (c.moveToNext()) {
                out.add(Chunk(c.getLong(0), c.getLong(1), c.getString(2) ?: "", c.getString(3) ?: "", c.getString(4) ?: "", c.getInt(5)))
            }
        }
        return out
    }

    private fun scoreChunks(qt: List<String>): List<Scored> {
        val rows = candidates(qt)
        val (n, avg) = stats()
        val idf = qt.associateWith { idf(it, n) }
        val qn = sqrt(idf.values.sumOf { it * it }).let { if (it == 0.0) 1.0 else it }
        return rows.map { r ->
            val words = r.norm.split(' ').filter { it.isNotEmpty() }
            val counts = HashMap<String, Int>()
            for (w in words) counts[w] = (counts[w] ?: 0) + 1
            val dl = max(words.size, 1)
            var bm = 0.0
            var tfs = 0.0
            for (t in qt) {
                val tf = counts.entries.filter { TP.match(it.key, t) }.sumOf { it.value }
                if (tf > 0) {
                    bm += idf.getValue(t) * tf * 2.2 / (tf + 1.2 * (0.25 + 0.75 * dl / avg))
                    tfs += (1 + ln(tf.toDouble())) * idf.getValue(t) * idf.getValue(t)
                }
            }
            Scored(bm, tfs / (qn * sqrt(dl.toDouble())), r)
        }
    }

    fun passages(query: String, limit: Int = 5): List<Passage> {
        val qt = qterms(query, emptySet(), true)
        val sc = scoreChunks(qt).filter { it.bm > 0 }.sortedByDescending { it.bm }
        val res = ArrayList<Passage>()
        val seen = HashMap<Long, Int>()
        for (s in sc) {
            val r = s.chunk
            if ((seen[r.fileId] ?: 0) >= 2) continue
            seen[r.fileId] = (seen[r.fileId] ?: 0) + 1
            val f = db.fileById(r.fileId) ?: continue
            res.add(Passage(r.fileId, f.name, f.uri, r.loc, r.text, qt))
            if (res.size >= limit) break
        }
        return res
    }

    private fun nameLists(qt: List<String>, hints: List<String>): Pair<List<Long>, List<Long>> {
        val fz = ArrayList<Pair<Double, Long>>()
        val meta = ArrayList<Pair<Double, Long>>()
        db.q("SELECT id,name,ext FROM files WHERE status='ok'").use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val name = c.getString(1) ?: ""
                val ext = c.getString(2) ?: ""
                val nt = TP.terms(name.substringBeforeLast('.'))
                if (nt.isEmpty()) continue
                var hit = qt.count { t -> nt.any { w -> TP.match(w, t) } }.toDouble()
                if (hints.isNotEmpty() && ext in hints) hit += 0.5
                if (hit > 0) meta.add(hit to id)
                if (qt.isNotEmpty()) {
                    val s = qt.sumOf { t -> nt.maxOf { w -> ratio(t, w) } } / qt.size
                    if (s >= 78) fz.add(s to id)
                }
            }
        }
        return Pair(fz.sortedByDescending { it.first }.map { it.second }, meta.sortedByDescending { it.first }.map { it.second })
    }

    fun search(query: String, limit: Int = 30, sort: String = "relevance", fuzzy: Boolean = true, record: Boolean = true): List<Result> {
        if (query.isBlank()) return emptyList()
        val toks = TP.tokenize(query)
        val hints = toks.flatMap { EXT_HINTS[it] ?: emptyList() }
        val qt = qterms(query, toks.filter { it in FORMAT_WORDS }.toSet(), fuzzy)
        val sc = if (qt.isNotEmpty()) scoreChunks(qt) else emptyList()

        fun order(key: (Scored) -> Double): List<Long> {
            val seen = LinkedHashSet<Long>()
            for (s in sc.sortedByDescending(key)) seen.add(s.chunk.fileId)
            return seen.toList()
        }

        val ftsL = sc.map { it.chunk.fileId }.distinct()
        val (fzL, metaL) = if (fuzzy || hints.isNotEmpty()) nameLists(qt, hints) else Pair(emptyList(), emptyList())
        val lists = listOf(ftsL, order { it.bm }, order { it.tf }, fzL, metaL).filter { it.isNotEmpty() }
        val rrf = HashMap<Long, Double>()
        for (l in lists) for ((rank, fid) in l.withIndex()) rrf[fid] = (rrf[fid] ?: 0.0) + 1.0 / (RRF_K + rank + 1)
        if (rrf.isEmpty()) return emptyList()
        val best = HashMap<Long, Chunk>()
        for (s in sc.sortedByDescending { it.bm }) best.putIfAbsent(s.chunk.fileId, s.chunk)
        val top = lists.size / (RRF_K + 1.0)
        val res = ArrayList<Result>()
        for ((fid, s) in rrf) {
            val f = db.fileById(fid) ?: continue
            val b = best[fid]
            res.add(
                Result(
                    fid, f.name, f.uri, f.ext, f.size, f.mtime, f.favorite, minOf(100.0, s / top * 100),
                    b?.loc ?: "", if (b != null) TP.bestSentences(b.text, qt)[0] else ""
                )
            )
        }
        val sorted = when (sort) {
            "name" -> res.sortedBy { it.name.lowercase() }
            "date" -> res.sortedByDescending { it.mtime }
            "size" -> res.sortedByDescending { it.size }
            else -> res.sortedByDescending { it.score }
        }
        if (record) db.addHistory(query)
        return sorted.take(limit)
    }
}

/** Ask My Files: extractive only. Shows sentences that really exist in the files; never invents answers. */
object Ask {
    data class Answer(val name: String, val uri: String, val loc: String, val sentences: List<String>)

    fun ask(engine: SearchEngine, question: String, k: Int = 5): List<Answer> =
        engine.passages(question, k).map { p ->
            Answer(p.name, p.uri, p.loc, TP.bestSentences(p.text, p.terms, n = 2, width = 300))
        }

    fun textrank(text: String, n: Int = 5, iters: Int = 20): List<String> {
        val sents = TP.sentences(text).take(80)
        if (sents.size <= n) return sents
        val ws = sents.map { TP.terms(it).toSet() }
        val size = sents.size
        val sim = Array(size) { DoubleArray(size) }
        for (i in 0 until size) for (j in 0 until size) {
            if (i != j && ws[i].size > 1 && ws[j].size > 1) {
                sim[i][j] = ws[i].intersect(ws[j]).size / (ln(ws[i].size + 1.0) + ln(ws[j].size + 1.0))
            }
        }
        val rowSum = DoubleArray(size) { j -> sim[j].sum().let { if (it == 0.0) 1.0 else it } }
        var sc = DoubleArray(size) { 1.0 }
        repeat(iters) {
            val next = DoubleArray(size)
            for (i in 0 until size) {
                var s = 0.0
                for (j in 0 until size) s += sim[j][i] / rowSum[j] * sc[j]
                next[i] = 0.15 + 0.85 * s
            }
            sc = next
        }
        val top = (0 until size).sortedByDescending { sc[it] }.take(n).sorted()
        return top.map { sents[it] }
    }

    fun summarize(db: Db, fileId: Long, n: Int = 5): List<String> = textrank(db.fileText(fileId), n)
}
