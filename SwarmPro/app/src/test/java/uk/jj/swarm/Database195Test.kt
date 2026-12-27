// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.swarm

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 1.9.5: the DHT index opens on Android 11 and 12, and a deleted entry's name is overwritten on every version. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34], application = Application::class)
class Database195Test {
    private fun secure(db: SQLiteDatabase): Int {
        db.beginTransaction()
        try { return db.rawQuery("PRAGMA secure_delete", null).use { it.moveToFirst(); it.getInt(0) } } finally { db.endTransaction() }
    }

    @Test fun opensAndOverwritesDeletedRows() {
        val ctx = ApplicationProvider.getApplicationContext<Application>(); Prefs.init(ctx)
        val file = ctx.getDatabasePath("swarm.db"); file.parentFile!!.mkdirs()
        val db = Db.get(ctx)
        assertEquals(0L, db.dhtCount())
        assertEquals("the connection that makes changes overwrites what it deletes", 1, secure(db.writableDatabase))
        // Reading while a change is open needs a second connection, which is what Android 11 and 12 refused.
        assertTrue(db.dhtInsert("a".repeat(40), "ZebraQuartzName", 10, 1, "ZebraQuartzFile.mkv\t10\n"))
        db.writableDatabase.beginTransactionNonExclusive()
        try {
            var seen = -1L; var error: Throwable? = null
            Thread { try { seen = db.dhtCount() } catch (e: Throwable) { error = e } }.apply { start(); join(20_000) }
            assertEquals(null, error); assertEquals(1L, seen)
        } finally { db.writableDatabase.endTransaction() }
        db.tidy(); assertTrue(file.readBytes().toString(Charsets.ISO_8859_1).contains("ZebraQuartzName"))
        db.writableDatabase.execSQL("DELETE FROM dht"); db.tidy()
        db.writableDatabase.rawQuery("SELECT COUNT(*) FROM dht", null).use { it.moveToFirst(); assertEquals(0L, it.getLong(0)) }
        assertFalse(file.readBytes().toString(Charsets.ISO_8859_1).contains("a".repeat(40)))
    }
}
