package org.smartfilesearch

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.view.View
import android.view.ViewGroup
import android.webkit.MimeTypeMap
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {
    private lateinit var db: Db
    private lateinit var engine: SearchEngine
    private lateinit var indexer: Indexer

    private val stop = AtomicBoolean(false)
    @Volatile
    private var running = false

    private lateinit var pages: List<LinearLayout>
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var foldersBox: LinearLayout
    private lateinit var statsView: TextView
    private lateinit var qBox: EditText
    private lateinit var sortSpinner: Spinner
    private lateinit var resultsBox: LinearLayout
    private lateinit var askBox: EditText
    private lateinit var askResults: LinearLayout

    private val sortKeys = listOf("relevance", "name", "date", "size")
    private val reqTree = 4711

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        PDFBoxResourceLoader.init(applicationContext)
        db = Db(this)
        engine = SearchEngine(db)
        indexer = Indexer(this, db)
        setContentView(buildUi())
        refreshIndexPage()
        showPage(1)
    }

    // ---------------------------------------------------------------- UI helpers
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        setOnClickListener { onClick() }
    }

    private fun box(): LinearLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun scroll(inner: View) = ScrollView(this).apply { addView(inner) }

    private fun card(title: String, sub: String, body: String, onClick: (() -> Unit)?): View {
        val c = box().apply {
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setBackgroundColor(Color.parseColor("#F1F3F5"))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { setMargins(0, dp(4), 0, dp(4)) }
        }
        c.addView(TextView(this).apply { text = title; textSize = 16f; setTypeface(null, Typeface.BOLD); textDirection = View.TEXT_DIRECTION_FIRST_STRONG })
        if (sub.isNotBlank()) c.addView(TextView(this).apply { text = sub; textSize = 12f; setTextColor(Color.GRAY); textDirection = View.TEXT_DIRECTION_FIRST_STRONG })
        if (body.isNotBlank()) c.addView(TextView(this).apply { text = body; textSize = 14f; textDirection = View.TEXT_DIRECTION_FIRST_STRONG })
        if (onClick != null) c.setOnClickListener { onClick() }
        return c
    }

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_RTL
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        pages = listOf(buildIndexPage(), buildSearchPage(), buildAskPage())
        listOf("\u0627\u0644\u0641\u0647\u0631\u0633", "\u0628\u062D\u062B", "\u0627\u0633\u0623\u0644 \u0645\u0644\u0641\u0627\u062A\u0643").forEachIndexed { i, n ->
            tabs.addView(button(n) { showPage(i) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        root.addView(tabs)
        for (p in pages) root.addView(p, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return root
    }

    private fun showPage(i: Int) {
        pages.forEachIndexed { k, p -> p.visibility = if (k == i) View.VISIBLE else View.GONE }
    }

    // ---------------------------------------------------------------- Index page
    private fun buildIndexPage(): LinearLayout {
        val page = box()
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(button("\u0625\u0636\u0627\u0641\u0629 \u0645\u062C\u0644\u062F") { pickFolder() }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(button("\u062A\u062D\u062F\u064A\u062B \u0627\u0644\u0643\u0644") { startIndex(db.folders().map { it.first }) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(button("\u0625\u064A\u0642\u0627\u0641") { stop.set(true) }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        page.addView(row)
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        page.addView(progress)
        status = TextView(this).apply { textDirection = View.TEXT_DIRECTION_FIRST_STRONG }
        page.addView(status)
        statsView = TextView(this).apply { setTextColor(Color.GRAY) }
        page.addView(statsView)
        foldersBox = box()
        page.addView(scroll(foldersBox), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        page.addView(button("\u062D\u0630\u0641 \u0643\u0644 \u0627\u0644\u0628\u064A\u0627\u0646\u0627\u062A") {
            AlertDialog.Builder(this)
                .setMessage("\u0647\u0644 \u062A\u0631\u064A\u062F \u062D\u0630\u0641 \u0627\u0644\u0641\u0647\u0631\u0633 \u0648\u0643\u0644 \u0627\u0644\u0628\u064A\u0627\u0646\u0627\u062A \u0627\u0644\u0645\u062D\u0644\u064A\u0629\u061F (\u0644\u0646 \u062A\u062D\u0630\u0641 \u0645\u0644\u0641\u0627\u062A\u0643 \u0627\u0644\u0623\u0635\u0644\u064A\u0629)")
                .setPositiveButton("\u062D\u0630\u0641") { _, _ -> db.wipe(); refreshIndexPage() }
                .setNegativeButton("\u0625\u0644\u063A\u0627\u0621", null).show()
        })
        return page
    }

    private fun refreshIndexPage() {
        foldersBox.removeAllViews()
        for ((uri, name) in db.folders()) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(TextView(this).apply { text = name; textSize = 16f }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(button("\u062D\u0630\u0641") { db.removeFolder(uri); refreshIndexPage() })
            foldersBox.addView(row)
        }
        val s = db.stats()
        statsView.text = "\u0645\u0644\u0641\u0627\u062A \u0645\u0641\u0647\u0631\u0633\u0629: ${s[0]}  |  \u0641\u0634\u0644: ${s[1]}  |  \u0645\u062C\u0644\u062F\u0627\u062A: ${s[2]}  |  ${s[3] / 1024} KB"
    }

    private fun pickFolder() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        startActivityForResult(i, reqTree)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != reqTree || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: Exception) {
            // permission stays valid for this session even if it cannot be persisted
        }
        db.addFolder(uri.toString(), folderName(uri))
        refreshIndexPage()
        startIndex(listOf(uri.toString()))
    }

    private fun folderName(tree: Uri): String = try {
        val docUri = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        contentResolver.query(docUri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: tree.lastPathSegment ?: "folder"
    } catch (e: Exception) {
        tree.lastPathSegment ?: "folder"
    }

    private fun startIndex(folders: List<String>) {
        if (folders.isEmpty()) {
            Toast.makeText(this, "\u0623\u0636\u0641 \u0645\u062C\u0644\u062F\u0627\u064B \u0623\u0648\u0644\u0627\u064B", Toast.LENGTH_SHORT).show()
            return
        }
        if (running) {
            Toast.makeText(this, "\u0627\u0644\u0641\u0647\u0631\u0633\u0629 \u062C\u0627\u0631\u064A\u0629 \u0628\u0627\u0644\u0641\u0639\u0644", Toast.LENGTH_SHORT).show()
            return
        }
        running = true
        stop.set(false)
        Thread {
            var summary = ""
            for (f in folders) {
                val st = try {
                    indexer.indexFolder(Uri.parse(f), stop) { i, total, name ->
                        runOnUiThread {
                            progress.progress = if (total == 0) 0 else i * 100 / total
                            status.text = "$i / $total  $name"
                        }
                    }
                } catch (e: Exception) {
                    summary = "\u062E\u0637\u0623: ${e.message}"
                    continue
                }
                summary = "\u0627\u0644\u0645\u062C\u0645\u0648\u0639 ${st["total"]} | \u062C\u062F\u064A\u062F ${st["done"]} | \u062A\u062E\u0637\u064A ${st["skipped"]} | \u0641\u0634\u0644 ${st["failed"]} | \u0645\u062D\u0630\u0648\u0641 ${st["removed"]}" +
                        if (st["stopped"] == 1) " (\u0623\u064F\u0648\u0642\u0641)" else ""
                if (st["stopped"] == 1) break
            }
            running = false
            runOnUiThread {
                status.text = summary
                refreshIndexPage()
            }
        }.start()
    }

    // ---------------------------------------------------------------- Search page
    private fun buildSearchPage(): LinearLayout {
        val page = box()
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        qBox = EditText(this).apply { hint = "\u0627\u0643\u062A\u0628 \u0645\u0627 \u062A\u0628\u062D\u062B \u0639\u0646\u0647"; setSingleLine(true) }
        row.addView(qBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(button("\u0628\u062D\u062B \u0630\u0643\u064A") { doSearch() })
        page.addView(row)
        sortSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item,
                listOf("\u0627\u0644\u0623\u0643\u062B\u0631 \u0635\u0644\u0629", "\u0627\u0644\u0627\u0633\u0645", "\u0627\u0644\u062A\u0627\u0631\u064A\u062E", "\u0627\u0644\u062D\u062C\u0645"))
        }
        page.addView(sortSpinner)
        resultsBox = box()
        page.addView(scroll(resultsBox), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return page
    }

    private fun doSearch() {
        val q = qBox.text.toString()
        val sort = sortKeys[sortSpinner.selectedItemPosition]
        resultsBox.removeAllViews()
        resultsBox.addView(TextView(this).apply { text = "\u2026" })
        Thread {
            val res = try { engine.search(q, sort = sort) } catch (e: Exception) { emptyList() }
            runOnUiThread {
                resultsBox.removeAllViews()
                if (res.isEmpty()) {
                    resultsBox.addView(TextView(this).apply { text = "\u0644\u0627 \u062A\u0648\u062C\u062F \u0646\u062A\u0627\u0626\u062C" })
                }
                for (r in res) {
                    val sub = "${r.ext.uppercase()}  ${r.size / 1024} KB  ${if (r.loc.isNotBlank()) r.loc else ""}  ${r.score.toInt()}%"
                    resultsBox.addView(card((if (r.favorite) "\u2605 " else "") + r.name, sub, r.snippet) { showDetails(r) })
                }
            }
        }.start()
    }

    private fun showDetails(r: SearchEngine.Result) {
        AlertDialog.Builder(this).setTitle(r.name)
            .setMessage("${r.loc}\n\n${r.snippet}")
            .setPositiveButton("\u0641\u062A\u062D") { _, _ -> openFile(r.uri, r.ext) }
            .setNeutralButton("\u062A\u0644\u062E\u064A\u0635") { _, _ -> summarize(r.id, r.name) }
            .setNegativeButton(if (r.favorite) "\u0625\u0632\u0627\u0644\u0629 \u0645\u0646 \u0627\u0644\u0645\u0641\u0636\u0644\u0629" else "\u0645\u0641\u0636\u0644\u0629") { _, _ -> db.toggleFavorite(r.id) }
            .show()
    }

    private fun summarize(id: Long, name: String) {
        Thread {
            val s = Ask.summarize(db, id)
            runOnUiThread {
                AlertDialog.Builder(this).setTitle(name)
                    .setMessage(if (s.isEmpty()) "\u2014" else s.joinToString("\n\n"))
                    .setPositiveButton("\u062D\u0633\u0646\u0627\u064B", null).show()
            }
        }.start()
    }

    private fun openFile(uri: String, ext: String) {
        try {
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
            val i = Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(uri), mime)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            startActivity(i)
        } catch (e: Exception) {
            Toast.makeText(this, "\u0644\u0627 \u064A\u0648\u062C\u062F \u062A\u0637\u0628\u064A\u0642 \u0644\u0641\u062A\u062D \u0647\u0630\u0627 \u0627\u0644\u0645\u0644\u0641", Toast.LENGTH_SHORT).show()
        }
    }

    // ---------------------------------------------------------------- Ask page
    private fun buildAskPage(): LinearLayout {
        val page = box()
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        askBox = EditText(this).apply { hint = "\u0627\u0643\u062A\u0628 \u0633\u0624\u0627\u0644\u0643"; setSingleLine(true) }
        row.addView(askBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(button("\u0627\u0633\u0623\u0644") { doAsk() })
        page.addView(row)
        page.addView(TextView(this).apply {
            text = "\u0627\u0644\u0625\u062C\u0627\u0628\u0629 \u0627\u0633\u062A\u062E\u0631\u0627\u062C\u064A\u0629: \u062C\u0645\u0644 \u0645\u0648\u062C\u0648\u062F\u0629 \u0641\u0639\u0644\u0627\u064B \u0641\u064A \u0645\u0644\u0641\u0627\u062A\u0643 \u0648\u0644\u0627 \u064A\u062A\u0645 \u0627\u062E\u062A\u0631\u0627\u0639 \u0623\u064A \u0645\u0639\u0644\u0648\u0645\u0629."
            textSize = 12f; setTextColor(Color.GRAY)
        })
        askResults = box()
        page.addView(scroll(askResults), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        return page
    }

    private fun doAsk() {
        val q = askBox.text.toString()
        if (q.isBlank()) return
        askResults.removeAllViews()
        Thread {
            val res = try { Ask.ask(engine, q) } catch (e: Exception) { emptyList() }
            runOnUiThread {
                askResults.removeAllViews()
                if (res.isEmpty()) askResults.addView(TextView(this).apply { text = "\u0644\u0645 \u0623\u062C\u062F \u0634\u064A\u0626\u0627\u064B \u0641\u064A \u0645\u0644\u0641\u0627\u062A\u0643" })
                for (a in res) askResults.addView(card(a.name, a.loc, a.sentences.joinToString("\n\n")) { openFile(a.uri, a.name.substringAfterLast('.', "")) })
            }
        }.start()
    }
}
