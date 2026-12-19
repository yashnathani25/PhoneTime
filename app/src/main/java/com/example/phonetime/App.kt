package com.example.phonetime

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.util.LruCache
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.TemporalAdjusters

class MainActivity : ComponentActivity() {
    private val store by lazy { Store(this) }
    private var access by mutableStateOf(false)
    private var callAccess by mutableStateOf(false)
    private var tick by mutableIntStateOf(0)
    private var pending: Pair<String, String>? = null
    private var lastSync = 0L

    private val callPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        callAccess = granted
        if (granted) lifecycleScope.launch(Dispatchers.IO) {
            Sync.run(this@MainActivity)
            withContext(Dispatchers.Main) { tick = tick + 1 }
        }
    }

    private val saver = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
    ) { uri ->
        val p = pending
        if (uri != null && p != null) {
            lifecycleScope.launch(Dispatchers.IO) {
                val ok = try {
                    contentResolver.openOutputStream(uri)?.use { Xlsx.write(it, addAverages(store, p.first, p.second, buildExport(store, p.first, p.second))) }
                    true
                } catch (e: Exception) { false }
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, if (ok) "Exported" else "Export failed", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val appCtx = applicationContext
        Thread { schedule(appCtx) }.start()
        setContent {
            PhoneTimeApp(access, callAccess, tick, store, { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }, { callPermission.launch(android.Manifest.permission.READ_CALL_LOG) }) { f, t, name ->
                pending = f to t
                saver.launch(name)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        access = Sync.hasAccess(this)
        callAccess = checkSelfPermission(android.Manifest.permission.READ_CALL_LOG) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val now = System.currentTimeMillis()
        if (access && now - lastSync > 120_000) {
            lastSync = now
            lifecycleScope.launch(Dispatchers.IO) {
                delay(2500)
                Sync.run(this@MainActivity)
                withContext(Dispatchers.Main) { tick = tick + 1 }
            }
        }
    }
}

private val Bg = Color(0xFF0D1117)
private val Card = Color(0xFF171C24)
private val Accent = Color(0xFF8AB4FF)
private val Dim = Color(0xFF8B95A5)
private val Line = Color(0xFF262D38)

enum class Mode(val title: String) { DAY("Day"), WEEK("Week"), MONTH("Month"), YEAR("Year") }
private data class Snap(val totals: Map<String, Long>, val unlocks: Map<String, Int>, val apps: List<AppUse>)
private data class HomeLoad(val snap: Snap, val appDays: Map<String, Long>, val appTrend: Map<String, Long>, val calls: CallSummary)
private class Opt(val title: String, val sub: String, val from: String, val to: String, val file: String)

private fun fmt(ms: Long): String { val m = ms / 60000; return if (m >= 60) "${m / 60}h ${m % 60}m" else "${m}m" }

private fun rangeOf(m: Mode, a: LocalDate): Pair<LocalDate, LocalDate> = when (m) {
    Mode.DAY -> a to a
    Mode.WEEK -> a.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).let { it to it.plusDays(6) }
    Mode.MONTH -> a.withDayOfMonth(1).let { it to it.plusMonths(1).minusDays(1) }
    Mode.YEAR -> LocalDate.of(a.year, 1, 1) to LocalDate.of(a.year, 12, 31)
}

private fun shift(m: Mode, a: LocalDate, n: Long): LocalDate = when (m) {
    Mode.DAY -> a.plusDays(n)
    Mode.WEEK -> a.plusWeeks(n)
    Mode.MONTH -> a.plusMonths(n)
    Mode.YEAR -> a.plusYears(n)
}

private fun label(m: Mode, a: LocalDate): String {
    val r = rangeOf(m, a)
    val s = DateTimeFormatter.ofPattern("d MMM")
    return when (m) {
        Mode.DAY -> a.format(DateTimeFormatter.ofPattern("EEE, d MMM yyyy"))
        Mode.WEEK -> "${r.first.format(s)} – ${r.second.format(s)}"
        Mode.MONTH -> a.format(DateTimeFormatter.ofPattern("MMMM yyyy"))
        Mode.YEAR -> a.year.toString()
    }
}

private fun buckets(m: Mode, r: Pair<LocalDate, LocalDate>, d: Map<String, Long>): List<Pair<String, Long>> = when (m) {
    Mode.DAY -> emptyList()
    Mode.WEEK -> (0..6).map { i -> "MTWTFSS"[i].toString() to (d[r.first.plusDays(i.toLong()).toString()] ?: 0L) }
    Mode.MONTH -> (0 until r.first.lengthOfMonth()).map { i ->
        (if (i == 0 || (i + 1) % 5 == 0) "${i + 1}" else "") to (d[r.first.plusDays(i.toLong()).toString()] ?: 0L)
    }
    Mode.YEAR -> {
        val sums = LongArray(12)
        for ((k, v) in d) { val mo = k.substring(5, 7).toInt(); sums[mo - 1] += v }
        (1..12).map { mo -> "JFMAMJJASOND"[mo - 1].toString() to sums[mo - 1] }
    }
}

@Composable
fun PhoneTimeApp(access: Boolean, callAccess: Boolean, tick: Int, store: Store, onGrant: () -> Unit, onGrantCalls: () -> Unit, onExport: (String, String, String) -> Unit) {
    MaterialTheme(colorScheme = darkColorScheme(primary = Accent, background = Bg, surface = Card)) {
        Surface(Modifier.fillMaxSize(), color = Bg) {
            if (!access) Permission(onGrant) else Home(callAccess, tick, store, onGrantCalls, onExport)
        }
    }
}

@Composable
private fun Permission(onGrant: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(32.dp), Arrangement.Center, Alignment.CenterHorizontally) {
        Text("Phone Time", color = Color.White, fontSize = 32.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(12.dp))
        Text("To track your screen time, allow Usage access. Everything stays on your phone.", color = Dim, textAlign = TextAlign.Center)
        Spacer(Modifier.height(24.dp))
        Button(onClick = onGrant) { Text("Open settings") }
        Spacer(Modifier.height(12.dp))
        Text("Find “Phone Time” in the list and switch it on.", color = Dim, fontSize = 13.sp, textAlign = TextAlign.Center)
    }
}

@Composable
private fun Home(callAccess: Boolean, tick: Int, store: Store, onGrantCalls: () -> Unit, onExport: (String, String, String) -> Unit) {
    var mode by remember { mutableStateOf(Mode.WEEK) }
    var anchor by remember { mutableStateOf(LocalDate.now()) }
    var sel by remember { mutableStateOf<AppUse?>(null) }
    var dlg by remember { mutableStateOf(false) }
    var snap by remember { mutableStateOf<Snap?>(null) }
    var appDays by remember { mutableStateOf<Map<String, Long>>(emptyMap()) }
    var appTrendDays by remember { mutableStateOf<Map<String, Long>>(emptyMap()) }
    var calls by remember { mutableStateOf(CallSummary()) }
    var avgs by remember { mutableStateOf<List<Pair<String, String>>>(emptyList()) }
    val appCtx = LocalContext.current.applicationContext
    val r = rangeOf(mode, anchor)
    val f = r.first.toString()
    val t = r.second.toString()
    val trendRange = if (mode == Mode.DAY) rangeOf(Mode.WEEK, anchor) else r

    LaunchedEffect(mode, anchor, tick, sel) {
        val a = sel
        val res = withContext(Dispatchers.IO) {
            val s = Snap(store.dailyTotals(f, t), store.unlocks(f, t), store.appTotals(f, t))
            val ad = if (a == null) emptyMap() else store.appDays(a.pkg, f, t)
            val trend = if (a == null) emptyMap() else store.appDays(a.pkg, trendRange.first.toString(), trendRange.second.toString())
            val cs = store.callSummary(f, t)
            HomeLoad(s, ad, trend, cs)
        }
        snap = res.snap
        appDays = res.appDays
        appTrendDays = res.appTrend
        calls = res.calls
    }

    LaunchedEffect(tick) {
        avgs = withContext(Dispatchers.IO) {
            val all = store.dailyTotals("0000-01-01", "9999-12-31")
            val now = LocalDate.now()
            val start = store.trackingStart()?.let { LocalDate.parse(it) } ?: now
            fun perDay(from: LocalDate, to: LocalDate): Long {
                val first = maxOf(from, start)
                val lastDate = minOf(to, now)
                if (lastDate.isBefore(first)) return 0L
                val sum = all.filterKeys { it >= first.toString() && it <= lastDate.toString() }.values.sum()
                return sum / (java.time.temporal.ChronoUnit.DAYS.between(first, lastDate) + 1)
            }
            val w = rangeOf(Mode.WEEK, now)
            val mo = rangeOf(Mode.MONTH, now)
            val y = rangeOf(Mode.YEAR, now)
            val months = generateSequence(start.withDayOfMonth(1)) { it.plusMonths(1) }.takeWhile { !it.isAfter(now.withDayOfMonth(1)) }.toList()
            val years = (start.year..now.year).toList()
            val monthTotals = months.map { month -> all.filterKeys { it.startsWith(month.toString().take(7)) }.values.sum() }
            val yearTotals = years.map { year -> all.filterKeys { it.startsWith(year.toString()) }.values.sum() }
            listOf(
                "Daily avg · this week" to fmt(perDay(w.first, w.second)),
                "Daily avg · this month" to fmt(perDay(mo.first, mo.second)),
                "Daily avg · this year" to fmt(perDay(y.first, y.second)),
                "Daily avg · all time" to fmt(perDay(start, now)),
                "Monthly avg (per month)" to fmt(if (monthTotals.isEmpty()) 0L else monthTotals.sum() / monthTotals.size),
                "Yearly avg (per year)" to fmt(if (yearTotals.isEmpty()) 0L else yearTotals.sum() / yearTotals.size)
            )
        }
    }

    LaunchedEffect(snap) {
        val list = snap?.apps ?: return@LaunchedEffect
        withContext(Dispatchers.IO) { list.take(20).forEach { IconCache.load(appCtx, it.pkg) } }
    }
    BackHandler(enabled = sel != null) { sel = null }

    val s = snap
    val total = s?.totals?.values?.sum() ?: 0L
    val trackingStart = store.trackingStart()?.let { LocalDate.parse(it) } ?: LocalDate.now()
    val periodFirst = maxOf(r.first, trackingStart)
    val periodLast = minOf(r.second, LocalDate.now())
    val trackedDays = if (periodLast.isBefore(periodFirst)) 0L else java.time.temporal.ChronoUnit.DAYS.between(periodFirst, periodLast) + 1
    val unl = s?.unlocks?.values?.sum() ?: 0
    val apps = s?.apps ?: emptyList()
    val maxMs = (apps.firstOrNull()?.ms ?: 1L).coerceAtLeast(1L)
    val canNext = rangeOf(mode, shift(mode, anchor, 1)).first <= LocalDate.now()
    val chosen = sel
    val chartData = remember(mode, anchor, snap) { buckets(mode, r, s?.totals ?: emptyMap()) }
    val appChart = remember(mode, anchor, appDays) { buckets(mode, r, appDays) }
    val appTrendChart = remember(mode, anchor, appTrendDays) { buckets(Mode.WEEK, trendRange, appTrendDays) }

    if (chosen != null) {
        val dayTotal = appDays.values.sum()
        val trackingStart = store.trackingStart()?.let { LocalDate.parse(it) } ?: LocalDate.now()
        val periodFirst = maxOf(r.first, trackingStart)
        val periodLast = minOf(r.second, LocalDate.now())
        val periodDays = if (periodLast.isBefore(periodFirst)) 0L else java.time.temporal.ChronoUnit.DAYS.between(periodFirst, periodLast) + 1
        val dailyAverage = if (periodDays > 0) dayTotal / periodDays else 0L
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("←", color = Color.White, fontSize = 26.sp, modifier = Modifier.clickable { sel = null }.padding(end = 16.dp))
                    AppIcon(chosen.pkg, chosen.label)
                    Spacer(Modifier.width(12.dp))
                    Text(chosen.label, color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            item {
                CardBox {
                    Text(fmt(dayTotal), color = Color.White, fontSize = 40.sp, fontWeight = FontWeight.Bold)
                    Text(label(mode, anchor), color = Dim)
                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.fillMaxWidth()) {
                        Stat("Daily average", fmt(dailyAverage), Modifier.weight(1f))
                        Stat("Days tracked", "$periodDays", Modifier.weight(1f))
                    }
                    Spacer(Modifier.height(16.dp))
                    if (mode == Mode.DAY) {
                        Text("7-day usage trend", color = Dim, fontSize = 12.sp)
                        BarChart(appTrendChart)
                    } else {
                        BarChart(appChart)
                    }
                }
            }
            val list = appDays.entries.filter { it.value > 0 }.sortedByDescending { it.key }
            items(list, key = { it.key }) { e ->
                Row(Modifier.fillMaxWidth().background(Card, RoundedCornerShape(14.dp)).padding(14.dp)) {
                    Text(LocalDate.parse(e.key).format(DateTimeFormatter.ofPattern("EEE, d MMM")), color = Color.White, modifier = Modifier.weight(1f))
                    Text(fmt(e.value), color = Dim)
                }
            }
        }
    } else {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Phone Time", color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    Text("Export", color = Accent, fontWeight = FontWeight.SemiBold, modifier = Modifier.clickable { dlg = true }.padding(8.dp))
                }
            }
            item {
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Card).padding(4.dp)) {
                    Mode.values().forEach { m ->
                        val on = m == mode
                        Box(
                            Modifier.weight(1f).clip(RoundedCornerShape(11.dp))
                                .background(if (on) Accent else Color.Transparent)
                                .clickable { mode = m }.padding(vertical = 10.dp),
                            contentAlignment = Alignment.Center
                        ) { Text(m.title, color = if (on) Bg else Dim, fontWeight = FontWeight.SemiBold) }
                    }
                }
            }
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("‹", color = Color.White, fontSize = 30.sp, modifier = Modifier.clickable { anchor = shift(mode, anchor, -1) }.padding(horizontal = 16.dp))
                    Text(label(mode, anchor), color = Color.White, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center, modifier = Modifier.weight(1f))
                    Text("›", color = if (canNext) Color.White else Line, fontSize = 30.sp,
                        modifier = Modifier.clickable(enabled = canNext) { anchor = shift(mode, anchor, 1) }.padding(horizontal = 16.dp))
                }
            }
            item {
                CardBox {
                    Text(fmt(total), color = Color.White, fontSize = 44.sp, fontWeight = FontWeight.Bold)
                    Text(if (mode == Mode.DAY) "screen time" else "total screen time", color = Dim)
                    Spacer(Modifier.height(16.dp))
                    Row(Modifier.fillMaxWidth()) {
                        if (mode == Mode.DAY) Stat("Most used", apps.firstOrNull()?.label ?: "–", Modifier.weight(1f))
                        else Stat("Daily avg", fmt(if (trackedDays > 0) total / trackedDays else 0L), Modifier.weight(1f))
                        Stat("Unlocks", "$unl", Modifier.weight(1f))
                        Stat("Apps", "${apps.size}", Modifier.weight(1f))
                    }
                }
            }
            if (mode != Mode.DAY) item { CardBox { BarChart(chartData) } }
            item {
                CardBox {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Call duration", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                            Text(if (callAccess) "SIM calls · separate from screen time" else "Allow call-log access to see SIM call statistics", color = Dim, fontSize = 12.sp)
                        }
                        if (!callAccess) TextButton(onClick = onGrantCalls) { Text("Allow") }
                    }
                    if (callAccess) {
                        Spacer(Modifier.height(12.dp))
                        Row(Modifier.fillMaxWidth()) {
                            Stat("Total duration", fmt(calls.durationMs), Modifier.weight(1f))
                            Stat("Calls", "${calls.count}", Modifier.weight(1f))
                            Stat("Avg / call", fmt(calls.averageDurationMs), Modifier.weight(1f))
                        }
                        Spacer(Modifier.height(10.dp))
                        Row(Modifier.fillMaxWidth()) {
                            Stat("Incoming", "${calls.incoming}", Modifier.weight(1f))
                            Stat("Outgoing", "${calls.outgoing}", Modifier.weight(1f))
                            Stat("Missed", "${calls.missed}", Modifier.weight(1f))
                        }
                        Spacer(Modifier.height(10.dp))
                        val daysInRange = trackedDays.coerceAtLeast(1)
                        Stat("Average calls per day", String.format("%.1f", calls.count.toDouble() / daysInRange), Modifier.fillMaxWidth())
                    }
                }
            }
            item {
                CardBox {
                    Text("Averages", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(10.dp))
                    avgs.forEach { (n, v) ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
                            Text(n, color = Dim, modifier = Modifier.weight(1f))
                            Text(v, color = Color.White, fontWeight = FontWeight.Medium)
                        }
                    }
                }
            }
            item { Text("Apps", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold) }
            if (apps.isEmpty()) {
                item { Text("No data for this period yet. Tracking starts from the day you install the app.", color = Dim) }
            } else {
                items(apps, key = { it.pkg }, contentType = { "app" }) { a ->
                    AppRow(a, maxMs) { sel = a }
                }
            }
        }
    }

    if (dlg) {
        val w = rangeOf(Mode.WEEK, anchor)
        val mo = rangeOf(Mode.MONTH, anchor)
        val y = rangeOf(Mode.YEAR, anchor)
        val opts = listOf(
            Opt("Weekly", label(Mode.WEEK, anchor), w.first.toString(), w.second.toString(), "PhoneTime_week_${w.first}.xlsx"),
            Opt("Monthly", label(Mode.MONTH, anchor), mo.first.toString(), mo.second.toString(), "PhoneTime_${mo.first.toString().take(7)}.xlsx"),
            Opt("Yearly", label(Mode.YEAR, anchor), y.first.toString(), y.second.toString(), "PhoneTime_${anchor.year}.xlsx"),
            Opt("All time", "Everything recorded", "0000-01-01", "9999-12-31", "PhoneTime_all_time.xlsx")
        )
        AlertDialog(
            onDismissRequest = { dlg = false },
            containerColor = Card,
            title = { Text("Export to Excel", color = Color.White) },
            text = {
                Column {
                    opts.forEach { o ->
                        Column(Modifier.fillMaxWidth().clickable { dlg = false; onExport(o.from, o.to, o.file) }.padding(vertical = 10.dp)) {
                            Text(o.title, color = Color.White, fontWeight = FontWeight.SemiBold)
                            Text(o.sub, color = Dim, fontSize = 13.sp)
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { dlg = false }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun AppRow(a: AppUse, maxMs: Long, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().background(Card, RoundedCornerShape(16.dp)).clickable(onClick = onClick).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        AppIcon(a.pkg, a.label)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Row {
                Text(a.label, color = Color.White, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text(fmt(a.ms), color = Dim)
            }
            Spacer(Modifier.height(6.dp))
            Box(Modifier.fillMaxWidth().height(4.dp).background(Line, CircleShape)) {
                Box(Modifier.fillMaxWidth((a.ms.toFloat() / maxMs).coerceIn(0.02f, 1f)).fillMaxHeight().background(Accent, CircleShape))
            }
        }
    }
}

@Composable
private fun CardBox(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().background(Card, RoundedCornerShape(20.dp)).padding(18.dp), content = content)
}

@Composable
private fun Stat(title: String, value: String, modifier: Modifier) {
    Column(modifier) {
        Text(value, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(title, color = Dim, fontSize = 12.sp)
    }
}

@Composable
private fun BarChart(items: List<Pair<String, Long>>) {
    val max = (items.maxOfOrNull { it.second } ?: 0L).coerceAtLeast(1L)
    Column {
        Text("Peak ${fmt(max)}", color = Dim, fontSize = 11.sp)
        Spacer(Modifier.height(6.dp))
        Canvas(Modifier.fillMaxWidth().height(140.dp)) {
            val slot = size.width / items.size
            val bw = slot * 0.62f
            items.forEachIndexed { i, b ->
                val h = maxOf(size.height * (b.second.toFloat() / max), 4.dp.toPx())
                drawRoundRect(
                    color = if (b.second > 0) Accent else Line,
                    topLeft = Offset(i * slot + (slot - bw) / 2, size.height - h),
                    size = Size(bw, h),
                    cornerRadius = CornerRadius(bw / 3)
                )
            }
        }
        Row(Modifier.fillMaxWidth().padding(top = 6.dp)) {
            items.forEach { b ->
                Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    Text(b.first, color = Dim, fontSize = 10.sp, maxLines = 1, softWrap = false, modifier = Modifier.wrapContentWidth(unbounded = true))
                }
            }
        }
    }
}

private object IconCache {
    private val cache = LruCache<String, ImageBitmap>(200)
    fun peek(pkg: String): ImageBitmap? = cache.get(pkg)

    @Synchronized
    fun load(ctx: android.content.Context, pkg: String): ImageBitmap? {
        cache.get(pkg)?.let { return it }
        return try {
            val b = ctx.packageManager.getApplicationIcon(pkg).toBitmap(96, 96).asImageBitmap()
            cache.put(pkg, b)
            b
        } catch (e: Exception) { null }
    }
}

@Composable
private fun AppIcon(pkg: String, label: String, size: Dp = 40.dp) {
    val ctx = LocalContext.current.applicationContext
    val bmp by produceState<ImageBitmap?>(IconCache.peek(pkg), pkg) {
        if (value == null) value = withContext(Dispatchers.IO) { IconCache.load(ctx, pkg) }
    }
    val b = bmp
    if (b != null) Image(bitmap = b, contentDescription = null, modifier = Modifier.size(size).clip(RoundedCornerShape(10.dp)))
    else Box(Modifier.size(size).clip(CircleShape).background(Line), contentAlignment = Alignment.Center) {
        Text(label.take(1).uppercase(), color = Accent, fontWeight = FontWeight.Bold)
    }
}
