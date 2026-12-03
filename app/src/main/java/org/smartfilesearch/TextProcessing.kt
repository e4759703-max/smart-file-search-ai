package org.smartfilesearch

import java.text.Normalizer

/** Arabic/English normalisation and tokenisation (port of text_processing.py). Original text is never modified. */
object TP {
    private val DIAC = Regex("[\u0610-\u061A\u064B-\u065F\u0670\u06D6-\u06ED\u0640]")
    private val ALEF = Regex("[\u0625\u0623\u0622\u0671]")
    private val TOK = Regex("[\\p{L}\\p{N}\\p{M}]+")
    private val SENT = Regex("(?<=[.!?\u061F\u06D4\\n])\\s+")
    private val WS = Regex("\\s+")

    fun normalize(text: String?): String {
        var t = Normalizer.normalize(text ?: "", Normalizer.Form.NFKC)
        t = DIAC.replace(t, "")
        t = ALEF.replace(t, "\u0627")
        t = t.replace('\u0649', '\u064A').replace('\u0626', '\u064A').replace('\u0624', '\u0648')
        t = t.replace('\u0629', '\u0647')
        return WS.replace(t, " ").trim().lowercase()
    }

    fun tokenize(text: String): List<String> = TOK.findAll(normalize(text)).map { it.value }.toList()

    private const val RAW_STOP = """في من على الى إلى عن ما ماذا هل اين أين ابحث اريد أريد جميع كل التي الذي ملف ملفات الملفات
هذا هذه ذلك او أو و مع انا لي لك التى
the a an of in on to for and or is are where find search me my file files all that which with about contain
contains containing what do i show give"""

    val STOP: Set<String> = RAW_STOP.split(Regex("\\s+")).filter { it.isNotEmpty() }.map { normalize(it) }.toSet()

    fun stem(t: String): String {
        for (p in listOf("\u0648\u0627\u0644", "\u0628\u0627\u0644", "\u0643\u0627\u0644", "\u0641\u0627\u0644", "\u0644\u0644", "\u0627\u0644")) {
            if (t.startsWith(p) && t.length - p.length >= 3) return t.substring(p.length)
        }
        if (t.length > 3 && t.endsWith("s") && !t.endsWith("ss") && t.all { it.code < 128 }) {
            return t.substring(0, t.length - 1)
        }
        return t
    }

    fun terms(text: String, keepStop: Boolean = false): List<String> {
        val toks = tokenize(text).filter { it.length > 1 || it.all { ch -> ch.isDigit() } }
        var out = toks.filter { keepStop || it !in STOP }.map { stem(it) }
        if (out.isEmpty() && !keepStop) out = toks.map { stem(it) }
        return out
    }

    fun match(word: String, term: String): Boolean =
        word == term || (term.length >= 3 && word.startsWith(term))

    fun sentences(text: String): List<String> =
        SENT.split(text).map { it.trim() }.filter { it.isNotEmpty() }

    fun bestSentences(text: String, qterms: List<String>, n: Int = 1, width: Int = 240): List<String> {
        val sents = sentences(text).ifEmpty { listOf(text) }
        val scored = sents.mapIndexed { i, s ->
            val words = terms(s, keepStop = true).toSet()
            val hits = qterms.count { t -> words.any { w -> match(w, t) } }
            Triple(hits, -i, s)
        }.sortedWith(compareByDescending<Triple<Int, Int, String>> { it.first }.thenByDescending { it.second })
        val res = scored.take(n).filter { it.first > 0 }
            .map { if (it.third.length > width) it.third.substring(0, width) + "\u2026" else it.third }
        return res.ifEmpty { listOf(text.take(width)) }
    }
}
