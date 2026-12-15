package com.personal.ironfocus

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.time.LocalDate

data class HabitItem(
    val id: Long,
    val name: String,
    val isBadHabit: Boolean,
    val urgesResisted: Int,
    val relapses: Int,
    val completedToday: Boolean
)

data class EpisodeSummary(
    val totalEpisodes: Int,
    val quitCount: Int,
    val recentBrier: Double,
    val highRiskHour: Int?
)

class BrainDatabaseHelper(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "ironfocus_apex_brain.db", null, 1) {

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE ml_state (key TEXT PRIMARY KEY, val TEXT NOT NULL)")
        db.execSQL(
            "CREATE TABLE episodes (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "ts_ms INTEGER NOT NULL, " +
                "hour_of_day INTEGER NOT NULL, " +
                "target_name TEXT NOT NULL, " +
                "arm_id INTEGER NOT NULL, " +
                "predicted_risk REAL NOT NULL, " +
                "relapsed INTEGER NOT NULL, " +
                "reward REAL NOT NULL, " +
                "session_sec INTEGER NOT NULL, " +
                "zombie_triggered INTEGER NOT NULL)"
        )
        db.execSQL(
            "CREATE TABLE habits (" +
                "id INTEGER PRIMARY KEY AUTOINCREMENT, " +
                "name TEXT NOT NULL, " +
                "is_bad_habit INTEGER NOT NULL, " +
                "urges_resisted INTEGER NOT NULL DEFAULT 0, " +
                "relapses INTEGER NOT NULL DEFAULT 0, " +
                "last_done_date TEXT NOT NULL DEFAULT '')"
        )

        insertDefaultHabit(db, "Compulsive Short-Form / Social Scrolling", true)
        insertDefaultHabit(db, "45-Min Deep Focus Work Block", false)
        insertDefaultHabit(db, "20-Min Long-Form Reading (No Phone)", false)
    }

    private fun insertDefaultHabit(db: SQLiteDatabase, name: String, isBad: Boolean) {
        val cv = ContentValues().apply {
            put("name", name)
            put("is_bad_habit", if (isBad) 1 else 0)
        }
        db.insert("habits", null, cv)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Initial v1 schema
    }

    fun saveState(key: String, value: String) {
        val cv = ContentValues().apply {
            put("key", key)
            put("val", value)
        }
        writableDatabase.insertWithOnConflict("ml_state", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun loadState(key: String): String? {
        readableDatabase.rawQuery("SELECT val FROM ml_state WHERE key = ?", arrayOf(key)).use { c ->
            return if (c.moveToFirst()) c.getString(0) else null
        }
    }

    fun logEpisode(
        hourOfDay: Int,
        targetName: String,
        armId: Int,
        predictedRisk: Double,
        relapsed: Boolean,
        reward: Double,
        sessionSec: Int,
        zombieTriggered: Boolean
    ) {
        val cv = ContentValues().apply {
            put("ts_ms", System.currentTimeMillis())
            put("hour_of_day", hourOfDay)
            put("target_name", targetName)
            put("arm_id", armId)
            put("predicted_risk", predictedRisk)
            put("relapsed", if (relapsed) 1 else 0)
            put("reward", reward)
            put("session_sec", sessionSec)
            put("zombie_triggered", if (zombieTriggered) 1 else 0)
        }
        writableDatabase.insert("episodes", null, cv)
    }

    fun getEpisodeSummary(): EpisodeSummary {
        var total = 0
        var quits = 0
        readableDatabase.rawQuery(
            "SELECT COUNT(*), SUM(CASE WHEN relapsed = 0 THEN 1 ELSE 0 END) FROM episodes",
            null
        ).use { c ->
            if (c.moveToFirst()) {
                total = c.getInt(0)
                quits = if (c.isNull(1)) 0 else c.getInt(1)
            }
        }

        var brierSum = 0.0
        var brierCount = 0
        readableDatabase.rawQuery(
            "SELECT predicted_risk, relapsed FROM episodes ORDER BY id DESC LIMIT 30",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val p = c.getDouble(0)
                val y = c.getInt(1).toDouble()
                brierSum += (p - y) * (p - y)
                brierCount++
            }
        }
        val brier = if (brierCount > 0) brierSum / brierCount else 0.25

        var peakHour: Int? = null
        readableDatabase.rawQuery(
            "SELECT hour_of_day, COUNT(*) as cnt FROM episodes WHERE relapsed = 1 GROUP BY hour_of_day HAVING cnt >= 2 ORDER BY cnt DESC LIMIT 1",
            null
        ).use { c ->
            if (c.moveToFirst()) peakHour = c.getInt(0)
        }

        return EpisodeSummary(total, quits, brier, peakHour)
    }

    fun getArmStats(): Map<Int, Pair<Int, Double>> {
        val map = mutableMapOf<Int, Pair<Int, Double>>()
        readableDatabase.rawQuery(
            "SELECT arm_id, COUNT(*), AVG(reward) FROM episodes GROUP BY arm_id",
            null
        ).use { c ->
            while (c.moveToNext()) {
                map[c.getInt(0)] = Pair(c.getInt(1), c.getDouble(2))
            }
        }
        return map
    }

    fun getHabits(): List<HabitItem> {
        val today = LocalDate.now().toString()
        val list = mutableListOf<HabitItem>()
        readableDatabase.rawQuery(
            "SELECT id, name, is_bad_habit, urges_resisted, relapses, last_done_date FROM habits ORDER BY is_bad_habit DESC, id ASC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    HabitItem(
                        id = c.getLong(0),
                        name = c.getString(1),
                        isBadHabit = c.getInt(2) == 1,
                        urgesResisted = c.getInt(3),
                        relapses = c.getInt(4),
                        completedToday = c.getString(5) == today
                    )
                )
            }
        }
        return list
    }

    fun addHabit(name: String, isBadHabit: Boolean) {
        val cv = ContentValues().apply {
            put("name", name.trim())
            put("is_bad_habit", if (isBadHabit) 1 else 0)
        }
        writableDatabase.insert("habits", null, cv)
    }

    fun deleteHabit(id: Long) {
        writableDatabase.delete("habits", "id = ?", arrayOf(id.toString()))
    }

    fun recordBadHabitOutcome(id: Long, resisted: Boolean) {
        val col = if (resisted) "urges_resisted" else "relapses"
        writableDatabase.execSQL("UPDATE habits SET $col = $col + 1 WHERE id = ?", arrayOf(id))
    }

    fun toggleGoodHabitToday(id: Long, currentlyDone: Boolean) {
        val newDate = if (currentlyDone) "" else LocalDate.now().toString()
        val cv = ContentValues().apply { put("last_done_date", newDate) }
        writableDatabase.update("habits", cv, "id = ?", arrayOf(id.toString()))
    }
}
