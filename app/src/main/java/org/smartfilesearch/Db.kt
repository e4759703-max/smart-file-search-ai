package org.smartfilesearch

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class FileRow(
    val id: Long, val uri: String, val name: String, val ext: String,
    val size: Long, val mtime: Long, val status: String, val favorite: Boolean
)

data class ChunkRow(val loc: String, val text: String, val norm: String, val ntok: Int)

class Db(private val ctx: Context) : SQLiteOpenHelper(ctx, "sfs.db", null, 1) {
    @Volatile
    var ver = 0

    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onCreate(d: SQLiteDatabase) {
        d.execSQL(
            "CREATE TABLE files(id INTEGER PRIMARY KEY, uri TEXT UNIQUE NOT NULL, name TEXT, ext TEXT, " +
                    "size INTEGER, mtime INTEGER, status TEXT DEFAULT 'pending', error TEXT, " +
                    "favorite INTEGER DEFAULT 0, folder TEXT)"
        )
        d.execSQL("CREATE TABLE chunks(id INTEGER PRIMARY KEY, file_id INTEGER NOT NULL, loc TEXT, text TEXT, norm TEXT, ntok INTEGER)")
        d.execSQL("CREATE INDEX ix_chunks_file ON chunks(file_id)")
        d.execSQL("CREATE TABLE folders(uri TEXT PRIMARY KEY, name TEXT)")
        d.execSQL("CREATE TABLE history(id INTEGER PRIMARY KEY, q TEXT, ts INTEGER)")
    }

    override fun onUpgrade(d: SQLiteDatabase, o: Int, n: Int) {}

    private val w: SQLiteDatabase get() = writableDatabase

    fun q(sql: String, args: Array<String> = emptyArray()): Cursor = w.rawQuery(sql, args)

    private fun row(c: Cursor) = FileRow(
        c.getLong(0), c.getString(1) ?: "", c.getString(2) ?: "", c.getString(3) ?: "",
        c.getLong(4), c.getLong(5), c.getString(6) ?: "", c.getInt(7) == 1
    )

    private val cols = "id,uri,name,ext,size,mtime,status,favorite"

    fun fileByUri(uri: String): FileRow? =
        q("SELECT $cols FROM files WHERE uri=?", arrayOf(uri)).use { if (it.moveToFirst()) row(it) else null }

    fun fileById(id: Long): FileRow? =
        q("SELECT $cols FROM files WHERE id=?", arrayOf(id.toString())).use { if (it.moveToFirst()) row(it) else null }

    @Synchronized
    fun upsertFile(uri: String, name: String, ext: String, size: Long, mtime: Long, folder: String): Long {
        val cv = ContentValues().apply {
            put("uri", uri); put("name", name); put("ext", ext); put("size", size)
            put("mtime", mtime); put("status", "pending"); put("folder", folder)
        }
        val n = w.update("files", cv, "uri=?", arrayOf(uri))
        if (n == 0) return w.insert("files", null, cv)
        return q("SELECT id FROM files WHERE uri=?", arrayOf(uri)).use { it.moveToFirst(); it.getLong(0) }
    }

    @Synchronized
    fun setStatus(fid: Long, status: String, error: String? = null) {
        val cv = ContentValues().apply { put("status", status); put("error", error) }
        w.update("files", cv, "id=?", arrayOf(fid.toString()))
    }

    @Synchronized
    fun replaceChunks(fid: Long, rows: List<ChunkRow>) {
        val d = w
        d.beginTransaction()
        try {
            d.delete("chunks", "file_id=?", arrayOf(fid.toString()))
            for (r in rows) {
                val cv = ContentValues().apply {
                    put("file_id", fid); put("loc", r.loc); put("text", r.text)
                    put("norm", r.norm); put("ntok", r.ntok)
                }
                d.insert("chunks", null, cv)
            }
            d.setTransactionSuccessful()
        } finally {
            d.endTransaction()
        }
        ver++
    }

    @Synchronized
    fun deleteFile(fid: Long) {
        w.delete("chunks", "file_id=?", arrayOf(fid.toString()))
        w.delete("files", "id=?", arrayOf(fid.toString()))
        ver++
    }

    fun filesUnder(folder: String): List<Pair<Long, String>> {
        val out = ArrayList<Pair<Long, String>>()
        q("SELECT id,uri FROM files WHERE folder=?", arrayOf(folder)).use { c ->
            while (c.moveToNext()) out.add(c.getLong(0) to (c.getString(1) ?: ""))
        }
        return out
    }

    @Synchronized
    fun toggleFavorite(id: Long) {
        w.execSQL("UPDATE files SET favorite=1-favorite WHERE id=?", arrayOf<Any>(id))
    }

    @Synchronized
    fun addFolder(uri: String, name: String) {
        val cv = ContentValues().apply { put("uri", uri); put("name", name) }
        w.insertWithOnConflict("folders", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun folders(): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        q("SELECT uri,name FROM folders ORDER BY name").use { c ->
            while (c.moveToNext()) out.add((c.getString(0) ?: "") to (c.getString(1) ?: ""))
        }
        return out
    }

    fun removeFolder(uri: String) {
        for ((id, _) in filesUnder(uri)) deleteFile(id)
        synchronized(this) { w.delete("folders", "uri=?", arrayOf(uri)) }
    }

    @Synchronized
    fun addHistory(qtext: String) {
        w.execSQL("INSERT INTO history(q,ts) VALUES(?,?)", arrayOf<Any>(qtext, System.currentTimeMillis()))
    }

    fun fileText(fid: Long): String {
        val sb = StringBuilder()
        q("SELECT text FROM chunks WHERE file_id=? ORDER BY id", arrayOf(fid.toString())).use { c ->
            while (c.moveToNext()) sb.append(c.getString(0)).append('\n')
        }
        return sb.toString()
    }

    /** files ok, files failed, folders, db bytes */
    fun stats(): List<Long> {
        fun one(sql: String) = q(sql).use { it.moveToFirst(); it.getLong(0) }
        val size = ctx.getDatabasePath("sfs.db").let { f ->
            listOf("", "-wal").sumOf { s -> java.io.File(f.path + s).let { if (it.exists()) it.length() else 0L } }
        }
        return listOf(
            one("SELECT COUNT(*) FROM files WHERE status='ok'"),
            one("SELECT COUNT(*) FROM files WHERE status='failed'"),
            one("SELECT COUNT(*) FROM folders"),
            size
        )
    }

    @Synchronized
    fun wipe() {
        val d = w
        for (t in listOf("chunks", "files", "folders", "history")) d.execSQL("DELETE FROM $t")
        ver++
        d.execSQL("VACUUM")
    }
}
