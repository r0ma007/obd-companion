package com.roman.obdcompanion

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class Refuel(val id: Long, val at: Long, val liters: Double, val pricePerLiter: Double,
                  val odometerKm: Double, val kmSincePrev: Double, val auto: Boolean,
                  val totalCost: Double = 0.0, val levelBefore: Double = -1.0,
                  val levelAfter: Double = -1.0, val confirmed: Boolean = false,
                  val full: Boolean = true) {
    /** Total paid is the source of truth (v1.6); older rows only have
     *  price-per-liter, so derive their total for display. */
    val totalOrDerived: Double
        get() = if (totalCost > 0) totalCost
            else if (pricePerLiter > 0 && liters > 0) pricePerLiter * liters else 0.0
    val pricePerLiterOrDerived: Double
        get() = if (totalCost > 0 && liters > 0) totalCost / liters else pricePerLiter
}
data class SessionRow(val id: Long, val startedAt: Long, val endedAt: Long, val km: Double, val fuelL: Double)
data class ScanRow(val id: Long, val at: Long, val header: String, val command: String,
                   val classification: String, val label: String, val responseHex: String,
                   val session: String = "")
data class CustomSensor(val id: Long, val name: String, val header: String, val command: String,
                        val formula: String, val unit: String)
data class ExperimentRow(val id: Long, val at: Long, val name: String, val template: String,
                         val eventsJson: String, val samplesText: String, val resultText: String)

/**
 * All Store instances share one SQLiteOpenHelper (review 1.3.2): several
 * helpers on the same file, none closed and no WAL, meant concurrent
 * service+explorer writes could hit "database is locked" silently.
 */
class Store(ctx: Context) {
    private val helper = sharedHelper(ctx.applicationContext)
    private val writableDatabase get() = helper.writableDatabase
    private val readableDatabase get() = helper.readableDatabase

    companion object {
        @Volatile private var shared: Helper? = null
        private fun sharedHelper(appCtx: Context): Helper =
            shared ?: synchronized(this) { shared ?: Helper(appCtx).also { shared = it } }
    }

    private class Helper(ctx: Context) : SQLiteOpenHelper(ctx, "obd.db", null, 5) {
        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            try { db.enableWriteAheadLogging() } catch (_: Exception) {}
        }
        override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE refuels(id INTEGER PRIMARY KEY AUTOINCREMENT, at INTEGER, liters REAL, price REAL, odo REAL, km_prev REAL, auto INTEGER, total REAL DEFAULT 0, level_before REAL DEFAULT -1, level_after REAL DEFAULT -1, confirmed INTEGER DEFAULT 0, full INTEGER DEFAULT 1)")
        db.execSQL("CREATE TABLE sessions(id INTEGER PRIMARY KEY AUTOINCREMENT, started INTEGER, ended INTEGER, km REAL, fuel REAL)")
        createExplorerTables(db)
    }
    override fun onUpgrade(db: SQLiteDatabase, o: Int, n: Int) {
            createExplorerTables(db)
            if (o < 5) {
                // v1.8.2 full/partial fills. Existing rows default to
                // full: Roman's recorded fills were full (25/12 too).
                try { db.execSQL("ALTER TABLE refuels ADD COLUMN full INTEGER DEFAULT 1") }
                catch (_: Exception) {}
            }
            if (o < 3) {
                // v1.6 refuel simplification: total paid, gauge levels
                // before/after, actively-confirmed flag. Existing rows
                // survive untouched; manual rows (auto=0) were entered
                // with pump liters, so they count as confirmed.
                fun addCol(sql: String) { try { db.execSQL(sql) } catch (_: Exception) {} }
                addCol("ALTER TABLE refuels ADD COLUMN total REAL DEFAULT 0")
                addCol("ALTER TABLE refuels ADD COLUMN level_before REAL DEFAULT -1")
                addCol("ALTER TABLE refuels ADD COLUMN level_after REAL DEFAULT -1")
                addCol("ALTER TABLE refuels ADD COLUMN confirmed INTEGER DEFAULT 0")
                try { db.execSQL("UPDATE refuels SET confirmed=1 WHERE auto=0") } catch (_: Exception) {}
            }
        }
        private fun createExplorerTables(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE IF NOT EXISTS scan_results(id INTEGER PRIMARY KEY AUTOINCREMENT, at INTEGER, header TEXT, command TEXT, classification TEXT, label TEXT, response TEXT, session TEXT DEFAULT '')")
            db.execSQL("CREATE TABLE IF NOT EXISTS custom_sensors(id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT, header TEXT, command TEXT, formula TEXT, unit TEXT)")
            db.execSQL("CREATE TABLE IF NOT EXISTS experiments(id INTEGER PRIMARY KEY AUTOINCREMENT, at INTEGER, name TEXT, template TEXT, events TEXT, samples TEXT, result TEXT)")
        }
    }

    fun addRefuel(at: Long, liters: Double, price: Double, odo: Double, kmPrev: Double, auto: Boolean,
                  total: Double = 0.0, levelBefore: Double = -1.0, levelAfter: Double = -1.0,
                  confirmed: Boolean = false, full: Boolean = true): Long =
        writableDatabase.insert("refuels", null, ContentValues().apply {
            put("at", at); put("liters", liters); put("price", price); put("odo", odo)
            put("km_prev", kmPrev); put("auto", if (auto) 1 else 0)
            put("total", total); put("level_before", levelBefore)
            put("level_after", levelAfter); put("confirmed", if (confirmed) 1 else 0)
            put("full", if (full) 1 else 0)
        })
    fun deleteRefuel(id: Long) { writableDatabase.delete("refuels", "id=?", arrayOf(id.toString())) }
    fun updateRefuel(id: Long, liters: Double, price: Double, total: Double = -1.0,
                     confirmed: Boolean? = null, levelAfter: Double? = null, full: Boolean? = null) {
        writableDatabase.update("refuels", ContentValues().apply {
            put("liters", liters); put("price", price)
            if (total >= 0) put("total", total)
            confirmed?.let { put("confirmed", if (it) 1 else 0) }
            levelAfter?.let { put("level_after", it) }
            full?.let { put("full", if (it) 1 else 0) }
        }, "id=?", arrayOf(id.toString()))
    }
    fun refuelById(id: Long): Refuel? =
        readableDatabase.query("refuels", null, "id=?", arrayOf(id.toString()), null, null, null)
            .use { c -> if (c.moveToNext()) rowToRefuel(c) else null }
    fun refuels(limit: Int = 50): List<Refuel> {
        val out = mutableListOf<Refuel>()
        readableDatabase.query("refuels", null, null, null, null, null, "at DESC, id DESC", limit.toString()).use { c ->
            while (c.moveToNext()) out += rowToRefuel(c)
        }
        return out
    }
    private fun rowToRefuel(c: android.database.Cursor): Refuel {
        // Every field by column name (v1.6.5): positional indices
        // silently swap values if a migration ever reorders columns.
        fun dbl(name: String, def: Double): Double {
            val i = c.getColumnIndex(name); return if (i >= 0 && !c.isNull(i)) c.getDouble(i) else def
        }
        fun int(name: String, def: Int): Int {
            val i = c.getColumnIndex(name); return if (i >= 0 && !c.isNull(i)) c.getInt(i) else def
        }
        fun lng(name: String): Long = c.getLong(c.getColumnIndexOrThrow(name))
        return Refuel(lng("id"), lng("at"), dbl("liters", 0.0), dbl("price", 0.0),
            dbl("odo", 0.0), dbl("km_prev", 0.0), int("auto", 0) == 1,
            totalCost = dbl("total", 0.0), levelBefore = dbl("level_before", -1.0),
            levelAfter = dbl("level_after", -1.0), confirmed = int("confirmed", 0) == 1,
            full = int("full", 1) == 1)
    }
    fun addSession(started: Long, ended: Long, km: Double, fuel: Double) {
        if (km < 0.05 && fuel < 0.01) return
        writableDatabase.insert("sessions", null, ContentValues().apply {
            put("started", started); put("ended", ended); put("km", km); put("fuel", fuel)
        })
    }
    fun sessions(limit: Int = 30): List<SessionRow> {
        val out = mutableListOf<SessionRow>()
        readableDatabase.query("sessions", null, null, null, null, null, "started DESC", limit.toString()).use { c ->
            while (c.moveToNext()) out += SessionRow(c.getLong(0), c.getLong(1), c.getLong(2), c.getDouble(3), c.getDouble(4))
        }
        return out
    }

    // ---------- PID explorer ----------
    /** Save scan rows (called incrementally during a scan, v1.8, so a
     *  cancelled/killed scan keeps what it found). Rows carry a session
     *  id; only the newest 3 sessions are kept. */
    fun saveScanResults(rows: List<ScanRow>, session: String = "") {
        if (rows.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (r in rows) db.insert("scan_results", null, ContentValues().apply {
                put("at", r.at); put("header", r.header); put("command", r.command)
                put("classification", r.classification); put("label", r.label); put("response", r.responseHex)
                put("session", session.ifEmpty { r.session })
            })
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        try {
            db.execSQL(
                "DELETE FROM scan_results WHERE session NOT IN " +
                "(SELECT session FROM scan_results GROUP BY session ORDER BY MAX(at) DESC LIMIT 3)")
        } catch (_: Exception) {}
    }
    fun scanResults(onlyPositive: Boolean = false, limit: Int = 2000): List<ScanRow> {
        val out = mutableListOf<ScanRow>()
        val sel = if (onlyPositive) "classification='POSITIVE'" else null
        readableDatabase.query("scan_results", null, sel, null, null, null, "at DESC, header, command", limit.toString()).use { c ->
            fun str(name: String): String {
                val i = c.getColumnIndex(name); return if (i >= 0) c.getString(i) ?: "" else ""
            }
            while (c.moveToNext()) out += ScanRow(
                c.getLong(c.getColumnIndexOrThrow("id")), c.getLong(c.getColumnIndexOrThrow("at")),
                str("header"), str("command"), str("classification"), str("label"),
                str("response"), str("session"))
        }
        return out
    }
    fun clearScanResults() { writableDatabase.delete("scan_results", null, null) }

    fun addCustomSensor(name: String, header: String, command: String, formula: String, unit: String): Long =
        writableDatabase.insert("custom_sensors", null, ContentValues().apply {
            put("name", name); put("header", header); put("command", command); put("formula", formula); put("unit", unit)
        })
    fun updateCustomSensor(s: CustomSensor) {
        writableDatabase.update("custom_sensors", ContentValues().apply {
            put("name", s.name); put("header", s.header); put("command", s.command)
            put("formula", s.formula); put("unit", s.unit)
        }, "id=?", arrayOf(s.id.toString()))
    }
    fun deleteCustomSensor(id: Long) { writableDatabase.delete("custom_sensors", "id=?", arrayOf(id.toString())) }
    fun customSensors(): List<CustomSensor> {
        val out = mutableListOf<CustomSensor>()
        readableDatabase.query("custom_sensors", null, null, null, null, null, "name").use { c ->
            while (c.moveToNext()) out += CustomSensor(c.getLong(0), c.getString(1) ?: "", c.getString(2) ?: "",
                c.getString(3) ?: "", c.getString(4) ?: "", c.getString(5) ?: "")
        }
        return out
    }

    fun saveExperiment(name: String, template: String, eventsJson: String, samplesText: String, resultText: String): Long {
        val id = writableDatabase.insert("experiments", null, ContentValues().apply {
            put("at", System.currentTimeMillis()); put("name", name); put("template", template)
            put("events", eventsJson); put("samples", samplesText); put("result", resultText)
        })
        // Bounded retention (v1.8): keep the newest 50 experiments.
        try {
            writableDatabase.execSQL(
                "DELETE FROM experiments WHERE id NOT IN " +
                "(SELECT id FROM experiments ORDER BY at DESC, id DESC LIMIT 50)")
        } catch (_: Exception) {}
        return id
    }
    fun experiments(limit: Int = 50): List<ExperimentRow> {
        val out = mutableListOf<ExperimentRow>()
        readableDatabase.query("experiments", null, null, null, null, null, "at DESC", limit.toString()).use { c ->
            while (c.moveToNext()) out += ExperimentRow(c.getLong(0), c.getLong(1), c.getString(2) ?: "",
                c.getString(3) ?: "", c.getString(4) ?: "", c.getString(5) ?: "", c.getString(6) ?: "")
        }
        return out
    }
}
