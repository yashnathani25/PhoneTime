package com.example.phonetime

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.os.Process
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.io.OutputStream
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import android.content.Intent
import android.provider.CallLog

data class AppUse(val pkg: String, val label: String, val ms: Long)
data class DayRow(val day: String, val pkg: String, val label: String, val ms: Long)
data class CallSummary(val durationMs: Long = 0L, val count: Int = 0, val incoming: Int = 0, val outgoing: Int = 0, val missed: Int = 0) {
    val averageDurationMs: Long get() = if (count > 0) durationMs / count else 0L
}

class Store(ctx: Context) : SQLiteOpenHelper(ctx.applicationContext, "usage.db", null, 3) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE usage(day TEXT, pkg TEXT, label TEXT, ms INTEGER, PRIMARY KEY(day, pkg))")
        db.execSQL("CREATE TABLE daily(day TEXT PRIMARY KEY, unlocks INTEGER)")
        db.execSQL("CREATE TABLE calls(day TEXT PRIMARY KEY, duration_ms INTEGER NOT NULL, call_count INTEGER NOT NULL, incoming INTEGER NOT NULL, outgoing INTEGER NOT NULL, missed INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE tracking_state(id INTEGER PRIMARY KEY CHECK(id=1), start_day TEXT NOT NULL)")
    }
    override fun onUpgrade(db: SQLiteDatabase, o: Int, n: Int) {
        if (o < 2) db.execSQL("CREATE TABLE IF NOT EXISTS calls(day TEXT PRIMARY KEY, duration_ms INTEGER NOT NULL, call_count INTEGER NOT NULL, incoming INTEGER NOT NULL, outgoing INTEGER NOT NULL, missed INTEGER NOT NULL)")
        if (o < 3) {
            db.execSQL("CREATE TABLE IF NOT EXISTS tracking_state(id INTEGER PRIMARY KEY CHECK(id=1), start_day TEXT NOT NULL)")
            db.execSQL("INSERT OR IGNORE INTO tracking_state(id, start_day) SELECT 1, MIN(day) FROM daily HAVING MIN(day) IS NOT NULL")
        }
    }

    private fun <T> q(sql: String, vararg a: String, f: (Cursor) -> T): List<T> {
        val out = ArrayList<T>()
        readableDatabase.rawQuery(sql, arrayOf(*a)).use { while (it.moveToNext()) out.add(f(it)) }
        return out
    }

    @Synchronized
    fun saveDay(day: String, apps: List<AppUse>, unlocks: Int) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("usage", "day=?", arrayOf(day))
            for (a in apps) {
                val cv = ContentValues()
                cv.put("day", day); cv.put("pkg", a.pkg); cv.put("label", a.label); cv.put("ms", a.ms)
                db.insertWithOnConflict("usage", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            }
            val d = ContentValues()
            d.put("day", day); d.put("unlocks", unlocks)
            db.insertWithOnConflict("daily", null, d, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    fun lastDay(): String? = q("SELECT MAX(day) FROM daily") { if (it.isNull(0)) null else it.getString(0) }.firstOrNull()
    @Synchronized
    fun ensureTrackingStart(day: String) { writableDatabase.execSQL("INSERT OR IGNORE INTO tracking_state(id, start_day) VALUES(1, ?)", arrayOf(day)) }
    fun trackingStart(): String? = q("SELECT start_day FROM tracking_state WHERE id=1") { it.getString(0) }.firstOrNull()
    fun dailyTotals(f: String, t: String): Map<String, Long> =
        q("SELECT day, SUM(ms) FROM usage WHERE day BETWEEN ? AND ? GROUP BY day", f, t) { it.getString(0) to it.getLong(1) }.toMap()
    fun unlocks(f: String, t: String): Map<String, Int> =
        q("SELECT day, unlocks FROM daily WHERE day BETWEEN ? AND ?", f, t) { it.getString(0) to it.getInt(1) }.toMap()
    fun appTotals(f: String, t: String): List<AppUse> =
        q("SELECT pkg, label, SUM(ms) s FROM usage WHERE day BETWEEN ? AND ? GROUP BY pkg ORDER BY s DESC", f, t) {
            AppUse(it.getString(0), it.getString(1), it.getLong(2))
        }
    fun appDays(pkg: String, f: String, t: String): Map<String, Long> =
        q("SELECT day, ms FROM usage WHERE pkg=? AND day BETWEEN ? AND ?", pkg, f, t) { it.getString(0) to it.getLong(1) }.toMap()
    @Synchronized
    fun saveCallDay(day: String, summary: CallSummary) {
        val cv = ContentValues().apply {
            put("day", day); put("duration_ms", summary.durationMs); put("call_count", summary.count)
            put("incoming", summary.incoming); put("outgoing", summary.outgoing); put("missed", summary.missed)
        }
        writableDatabase.insertWithOnConflict("calls", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun callSummary(f: String, t: String): CallSummary =
        q("SELECT COALESCE(SUM(duration_ms),0), COALESCE(SUM(call_count),0), COALESCE(SUM(incoming),0), COALESCE(SUM(outgoing),0), COALESCE(SUM(missed),0) FROM calls WHERE day BETWEEN ? AND ?", f, t) {
            CallSummary(it.getLong(0), it.getInt(1), it.getInt(2), it.getInt(3), it.getInt(4))
        }.firstOrNull() ?: CallSummary()

    fun rows(f: String, t: String): List<DayRow> =
        q("SELECT day, pkg, label, ms FROM usage WHERE day BETWEEN ? AND ?", f, t) {
            DayRow(it.getString(0), it.getString(1), it.getString(2), it.getLong(3))
        }
}

object Sync {
    @Suppress("DEPRECATION")
    fun hasAccess(c: Context): Boolean {
        val ops = c.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), c.packageName)
        return if (mode == AppOpsManager.MODE_DEFAULT)
            c.checkCallingOrSelfPermission("android.permission.PACKAGE_USAGE_STATS") == PackageManager.PERMISSION_GRANTED
        else mode == AppOpsManager.MODE_ALLOWED
    }

    @Synchronized
    fun run(c: Context) {
        if (!hasAccess(c)) return
        val store = Store(c)
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val last = store.lastDay()?.let { LocalDate.parse(it) }
        var d = if (last == null) today.minusDays(9) else last.minusDays(1)
        if (d.isBefore(today.minusDays(9))) d = today.minusDays(9)
        store.ensureTrackingStart(d.toString())
        while (!d.isAfter(today)) { syncDay(c, store, d, zone); d = d.plusDays(1) }
        if (c.checkSelfPermission(android.Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED) syncCalls(c, store, today, zone)
    }

    private fun syncCalls(c: Context, store: Store, today: LocalDate, zone: ZoneId) {
        var day = today.minusDays(9)
        while (!day.isAfter(today)) {
            val from = day.atStartOfDay(zone).toInstant().toEpochMilli()
            val to = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
            var durationMs = 0L
            var count = 0
            var incoming = 0
            var outgoing = 0
            var missed = 0
            val projection = arrayOf(CallLog.Calls.TYPE, CallLog.Calls.DURATION)
            c.contentResolver.query(
                CallLog.Calls.CONTENT_URI, projection,
                "${CallLog.Calls.DATE} >= ? AND ${CallLog.Calls.DATE} < ?",
                arrayOf(from.toString(), to.toString()), null
            )?.use { cursor ->
                val typeCol = cursor.getColumnIndexOrThrow(CallLog.Calls.TYPE)
                val durationCol = cursor.getColumnIndexOrThrow(CallLog.Calls.DURATION)
                while (cursor.moveToNext()) {
                    val type = cursor.getInt(typeCol)
                    val seconds = cursor.getLong(durationCol).coerceAtLeast(0L)
                    when (type) {
                        CallLog.Calls.INCOMING_TYPE -> { incoming++; if (seconds > 0) { count++; durationMs += seconds * 1000L } }
                        CallLog.Calls.OUTGOING_TYPE -> { outgoing++; if (seconds > 0) { count++; durationMs += seconds * 1000L } }
                        CallLog.Calls.MISSED_TYPE -> missed++
                    }
                }
            }
            store.saveCallDay(day.toString(), CallSummary(durationMs, count, incoming, outgoing, missed))
            day = day.plusDays(1)
        }
    }

    private fun syncDay(c: Context, store: Store, day: LocalDate, zone: ZoneId) {
        val usm = c.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
        val from = day.atStartOfDay(zone).toInstant().toEpochMilli()
        val end = day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli()
        val to = minOf(end, System.currentTimeMillis())
        if (to <= from) return
        val ev = usm.queryEvents(from, to)
        val e = UsageEvents.Event()
        val open = HashMap<String, Long>()
        val total = HashMap<String, Long>()
        var unlocks = 0
        while (ev.hasNextEvent()) {
            ev.getNextEvent(e)
            val t = e.timeStamp
            when (e.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> if (!open.containsKey(e.packageName)) open[e.packageName] = t
                UsageEvents.Event.ACTIVITY_PAUSED -> open.remove(e.packageName)?.let { s -> total.merge(e.packageName, t - s, Long::plus) }
                UsageEvents.Event.SCREEN_NON_INTERACTIVE -> {
                    for ((p, s) in open) total.merge(p, t - s, Long::plus)
                    open.clear()
                }
                UsageEvents.Event.KEYGUARD_HIDDEN -> unlocks++
            }
        }
        val cap = if (to == end) 600_000L else Long.MAX_VALUE
        for ((p, s) in open) total.merge(p, minOf(to - s, cap), Long::plus)
        val pm = c.packageManager
                val launchers = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
            .map { it.activityInfo.packageName }.toSet()
        // Remove the call interval from the foreground Phone/Dialer app total.
        // Call duration remains available only in the separate call statistics table.
        if (c.checkSelfPermission(android.Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED) {
            var callMs = 0L
            c.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(CallLog.Calls.DURATION, CallLog.Calls.TYPE),
                "${CallLog.Calls.DATE} >= ? AND ${CallLog.Calls.DATE} < ?",
                arrayOf(from.toString(), end.toString()), null
            )?.use { cursor ->
                val durationCol = cursor.getColumnIndexOrThrow(CallLog.Calls.DURATION)
                val typeCol = cursor.getColumnIndexOrThrow(CallLog.Calls.TYPE)
                while (cursor.moveToNext()) {
                    val type = cursor.getInt(typeCol)
                    if (type == CallLog.Calls.INCOMING_TYPE || type == CallLog.Calls.OUTGOING_TYPE) {
                        callMs += cursor.getLong(durationCol).coerceAtLeast(0L) * 1000L
                    }
                }
            }
            val phonePkg = total.keys
                .filter { it.contains("dialer", true) || it.contains("incall", true) || it.contains("phone", true) }
                .maxByOrNull { total[it] ?: 0L }
            if (phonePkg != null && callMs > 0L) total[phonePkg] = ((total[phonePkg] ?: 0L) - callMs).coerceAtLeast(0L)
        }
        val apps = total.filter { it.value >= 1000 && it.key != c.packageName && it.key != "com.android.systemui" && it.key !in launchers }
            .map { (p, ms) ->
                val label = try { pm.getApplicationLabel(pm.getApplicationInfo(p, 0)).toString() }
                catch (x: Exception) { p.substringAfterLast('.') }
                AppUse(p, label, ms)
            }
        store.saveDay(day.toString(), apps, unlocks)
    }
}

class SyncWorker(c: Context, p: WorkerParameters) : Worker(c, p) {
    override fun doWork(): Result { Sync.run(applicationContext); return Result.success() }
}

fun schedule(c: Context) {
    WorkManager.getInstance(c).enqueueUniquePeriodicWork(
        "sync", ExistingPeriodicWorkPolicy.KEEP,
        PeriodicWorkRequestBuilder<SyncWorker>(6, TimeUnit.HOURS).build()
    )
}

object Xlsx {
    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

    private fun sheet(rows: List<List<Any>>): String {
        val sb = StringBuilder("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>""")
        rows.forEachIndexed { r, row ->
            sb.append("<row r=\"${r + 1}\">")
            row.forEachIndexed { c, v ->
                val ref = "${'A' + c}${r + 1}"
                if (v is Number) sb.append("<c r=\"$ref\"><v>$v</v></c>")
                else sb.append("<c r=\"$ref\" t=\"inlineStr\"><is><t>${esc(v.toString())}</t></is></c>")
            }
            sb.append("</row>")
        }
        return sb.append("</sheetData></worksheet>").toString()
    }

    fun write(out: OutputStream, sheets: List<Pair<String, List<List<Any>>>>) {
        val x = """<?xml version="1.0" encoding="UTF-8" standalone="yes"?>"""
        val rel = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
        ZipOutputStream(out).use { z ->
            fun put(n: String, s: String) { z.putNextEntry(ZipEntry(n)); z.write(s.toByteArray()); z.closeEntry() }
            val ct = StringBuilder("""$x<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>""")
            val wb = StringBuilder("""$x<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="$rel"><sheets>""")
            val wr = StringBuilder("""$x<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""")
            sheets.forEachIndexed { i, (name, rows) ->
                val n = i + 1
                ct.append("""<Override PartName="/xl/worksheets/sheet$n.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>""")
                wb.append("""<sheet name="${esc(name)}" sheetId="$n" r:id="rId$n"/>""")
                wr.append("""<Relationship Id="rId$n" Type="$rel/worksheet" Target="worksheets/sheet$n.xml"/>""")
                put("xl/worksheets/sheet$n.xml", sheet(rows))
            }
            put("[Content_Types].xml", ct.append("</Types>").toString())
            put("_rels/.rels", """$x<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="$rel/officeDocument" Target="xl/workbook.xml"/></Relationships>""")
            put("xl/workbook.xml", wb.append("</sheets></workbook>").toString())
            put("xl/_rels/workbook.xml.rels", wr.append("</Relationships>").toString())
        }
    }
}

private fun mins(ms: Long): Double = Math.round(ms / 6000.0) / 10.0
private fun hm(ms: Long): String { val m = ms / 60000; return "${m / 60}:${(m % 60).toString().padStart(2, '0')}" }

fun buildExport(store: Store, from: String, to: String): List<Pair<String, List<List<Any>>>> {
    val rows = store.rows(from, to)
    val unl = store.unlocks(from, to)
    val byDay = rows.groupBy { it.day }
    val daily = mutableListOf<List<Any>>(listOf("Date", "Total minutes", "Total (h:mm)", "Unlocks", "Apps used"))
    for (d in (byDay.keys + unl.keys).sorted()) {
        val ms = byDay[d]?.sumOf { it.ms } ?: 0L
        daily.add(listOf(d, mins(ms), hm(ms), unl[d] ?: 0, byDay[d]?.size ?: 0))
    }
    val apps = mutableListOf<List<Any>>(listOf("Date", "App", "Package", "Minutes"))
    for (r in rows.sortedWith(compareBy<DayRow> { it.day }.thenByDescending { it.ms })) apps.add(listOf(r.day, r.label, r.pkg, mins(r.ms)))
    val tot = mutableListOf<List<Any>>(listOf("App", "Package", "Total minutes", "Total hours", "Days used", "Avg min per day used"))
    rows.groupBy { it.pkg }.values.sortedByDescending { l -> l.sumOf { it.ms } }.forEach { l ->
        val ms = l.sumOf { it.ms }
        tot.add(listOf(l[0].label, l[0].pkg, mins(ms), Math.round(ms / 360000.0) / 10.0, l.size, mins(ms / l.size)))
    }
    return listOf("Daily Summary" to daily, "App Usage" to apps, "App Totals" to tot)
}
fun addAverages(
    store: Store, from: String, to: String,
    sheets: List<Pair<String, List<List<Any>>>>
): List<Pair<String, List<List<Any>>>> {
    val dayMs = store.dailyTotals(from, to)
    val unl = store.unlocks(from, to)
    val appsPerDay = store.rows(from, to).groupBy { it.day }.mapValues { it.value.size }
    val trackingStart = store.trackingStart()?.let { LocalDate.parse(it) }
    val requestedFirst = LocalDate.parse(from)
    val requestedLast = minOf(LocalDate.parse(to), LocalDate.now())
    val firstTracked = trackingStart?.let { maxOf(requestedFirst, it) } ?: requestedFirst
    val n = if (requestedLast.isBefore(firstTracked)) 0L else java.time.temporal.ChronoUnit.DAYS.between(firstTracked, requestedLast) + 1
    val total = dayMs.values.sum()
    val avg = if (n > 0) total / n else 0L
    val months = if (n > 0) generateSequence(firstTracked.withDayOfMonth(1)) { it.plusMonths(1) }
        .takeWhile { !it.isAfter(requestedLast.withDayOfMonth(1)) }
        .map { month -> dayMs.filterKeys { it.startsWith(month.toString().take(7)) }.values.sum() }.toList()
    else emptyList()
    val side = mutableListOf<List<Any>>(
        listOf("AVERAGES", ""),
        listOf("Days tracked", n),
        listOf("Total (h:mm)", hm(total)),
        listOf("Daily average (h:mm)", hm(avg)),
        listOf("Daily average (minutes)", mins(avg)),
        listOf("Avg unlocks per tracked day", if (n > 0) Math.round(unl.values.sum() * 10.0 / n) / 10.0 else 0.0),
        listOf("Avg apps used per tracked day", if (n > 0) Math.round(appsPerDay.values.sum() * 10.0 / n) / 10.0 else 0.0)
    )
    if (months.size > 1) side.add(listOf("Monthly average (h:mm)", hm(months.sum() / months.size)))

    val idx = sheets.indexOfFirst { it.first == "Daily Summary" }.let { if (it < 0) 0 else it }
    val rows = sheets[idx].second
    val width = (rows.maxOfOrNull { it.size } ?: 0) + 1
    val out = ArrayList<List<Any>>()
    for (i in 0 until maxOf(rows.size, side.size)) {
        val left: List<Any> = if (i < rows.size) rows[i] else emptyList()
        val pad: List<Any> = List(width - left.size) { "" }
        val right: List<Any> = if (i < side.size) side[i] else emptyList()
        out.add(left + pad + right)
    }
    return sheets.mapIndexed { i, s -> if (i == idx) (s.first to out) else s }
}
