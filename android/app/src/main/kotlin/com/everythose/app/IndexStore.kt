package com.everythose.app

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Keeps the last scan in SQLite, so the app can search immediately on start
 * while a fresh scan runs in the background.
 */
class IndexStore(context: Context) : SQLiteOpenHelper(context, "index.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE files (path TEXT NOT NULL, name TEXT NOT NULL, size INTEGER NOT NULL, " +
                "mtime INTEGER NOT NULL, dir INTEGER NOT NULL)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS files")
        onCreate(db)
    }

    /** Rows are written in the snapshot's (name-sorted) order, so loading needs no sort. */
    fun save(snap: Snapshot) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.execSQL("DELETE FROM files")
            val stmt = db.compileStatement("INSERT INTO files (path, name, size, mtime, dir) VALUES (?, ?, ?, ?, ?)")
            for (i in 0 until snap.size) {
                stmt.bindString(1, snap.paths[i])
                stmt.bindString(2, snap.names[i])
                stmt.bindLong(3, snap.sizes[i])
                stmt.bindLong(4, snap.mtimes[i])
                stmt.bindLong(5, if (snap.dirs[i]) 1 else 0)
                stmt.executeInsert()
                stmt.clearBindings()
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun load(): Snapshot {
        readableDatabase.rawQuery("SELECT path, name, size, mtime, dir FROM files ORDER BY rowid", null).use { c ->
            val n = c.count
            val paths = arrayOfNulls<String>(n)
            val names = arrayOfNulls<String>(n)
            val lower = arrayOfNulls<String>(n)
            val sizes = LongArray(n)
            val mtimes = LongArray(n)
            val dirs = BooleanArray(n)
            var i = 0
            while (c.moveToNext() && i < n) {
                paths[i] = c.getString(0)
                names[i] = c.getString(1)
                lower[i] = names[i]!!.lowercase()
                sizes[i] = c.getLong(2)
                mtimes[i] = c.getLong(3)
                dirs[i] = c.getInt(4) != 0
                i++
            }
            @Suppress("UNCHECKED_CAST")
            return Snapshot(
                paths as Array<String>, names as Array<String>, lower as Array<String>,
                sizes, mtimes, dirs,
            )
        }
    }
}
