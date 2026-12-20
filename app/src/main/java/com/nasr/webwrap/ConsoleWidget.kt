package com.nasr.webwrap

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.view.View
import android.webkit.CookieManager
import android.widget.RemoteViews
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.DateFormat
import java.time.Instant
import java.util.Date
import kotlin.concurrent.thread

/** Per-widget settings, stored as "w<id>_<key>" in one prefs file. */
class WidgetPrefs(ctx: Context, private val id: Int) {
    private val p = ctx.getSharedPreferences("widget", Context.MODE_PRIVATE)
    private fun k(s: String) = "w${id}_$s"
    fun bool(key: String, def: Boolean) = p.getBoolean(k(key), def)
    fun int(key: String, def: Int) = p.getInt(k(key), def)
    fun str(key: String, def: String) = p.getString(k(key), def) ?: def
    fun edit(block: android.content.SharedPreferences.Editor.((String) -> String) -> Unit) =
        p.edit().apply { block(::k) }.apply()
    fun clear() = p.edit().apply { p.all.keys.filter { it.startsWith("w${id}_") }.forEach(::remove) }.apply()

    val showServer get() = bool("server", true)
    val showAlerts get() = bool("alerts", true)
    val showStaff get() = bool("staff", true)
    val showBusiness get() = bool("business", true)
    val showMoney get() = bool("money", false) // off by default: home screen skips the fingerprint lock
    val showSupport get() = bool("support", true)
    val showLists get() = bool("lists", true)
    val showActions get() = bool("actions", true)
    val notify get() = bool("notify", true)
    val theme get() = str("theme", "lilac-dark")
    val opacity get() = int("opacity", 92)
    val refreshMin get() = int("refresh", 30)
    val title get() = str("title", "Console")
    /** Pinned customers for quick support: "id|name;id|name". */
    val pinned get() = str("pinned", "").split(';').filter { it.contains('|') }.map { it.substringBefore('|') to it.substringAfter('|') }
}

data class Theme(val label: String, val bg: Int, val text: Int, val accent: Int)

val THEMES = linkedMapOf(
    "lilac-dark" to Theme("Midnight Lilac (dark)", 0xFF1A1726.toInt(), 0xFFD9D2EC.toInt(), 0xFFB9A7E6.toInt()),
    "lilac-light" to Theme("Midnight Lilac (light)", 0xFFF2EEFA.toInt(), 0xFF2E2640.toInt(), 0xFF7C5CCB.toInt()),
    "wine-dark" to Theme("Frosted Wine (dark)", 0xFF241820.toInt(), 0xFFECD8DE.toInt(), 0xFFC97B92.toInt()),
    "wine-light" to Theme("Frosted Wine (light)", 0xFFF7EEF1.toInt(), 0xFF3A2029.toInt(), 0xFF8E4357.toInt()),
)

/** Talks to the console API with the login the app's WebView already holds. */
object ConsoleApi {
    class SignedOut : Exception("Open Console to sign in")
    class ServerError(val code: Int) : Exception("Server error $code")

    /** Why a refresh failed, and whether it is the server's fault (red, notify) or the phone's (amber). */
    fun reason(ctx: Context, e: Throwable): Pair<String, Boolean> =
        runCatching { reason1(ctx, e) }.getOrElse { (e.javaClass.simpleName + (e.message?.let { ": " + it.take(40) } ?: "")) to false }

    private fun reason1(ctx: Context, e: Throwable): Pair<String, Boolean> {
        val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java)
        val am = ctx.getSystemService(android.app.ActivityManager::class.java)
        if (cm.activeNetwork == null) return "No internet on phone" to false
        if (cm.isActiveNetworkMetered && cm.restrictBackgroundStatus == android.net.ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED)
            return "Data Saver blocks background refresh" to false
        if (android.os.Build.VERSION.SDK_INT >= 28 && am.isBackgroundRestricted) return "Battery restriction blocks refresh" to false
        return when (e) {
            is ServerError -> "Server error ${e.code}" to (e.code >= 500)
            is java.net.UnknownHostException -> "DNS lookup failed" to false
            is java.net.SocketTimeoutException -> "Server timed out" to true
            is java.net.ConnectException -> "Server refused connection" to true
            is javax.net.ssl.SSLException -> "Secure connection failed" to false
            else -> (e.javaClass.simpleName + (e.message?.let { ": " + it.take(40) } ?: "")) to false
        }
    }

    fun base(ctx: Context) = ctx.getString(R.string.console_url).trimEnd('/')

    /** One retry: the first request after the phone wakes often fails while the radio comes up. */
    fun get(ctx: Context, path: String): String = try { get1(ctx, path) } catch (e: java.io.IOException) {
        Thread.sleep(2000); get1(ctx, path)
    }

    private fun get1(ctx: Context, path: String): String {
        val url = base(ctx) + "/api" + path
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8_000; c.readTimeout = 10_000
        CookieManager.getInstance().getCookie(base(ctx))?.let { c.setRequestProperty("Cookie", it) }
        try {
            if (c.responseCode == 401) throw SignedOut()
            if (c.responseCode !in 200..299) throw ServerError(c.responseCode)
            return c.inputStream.bufferedReader().readText()
        } finally { c.disconnect() }
    }
}

class ConsoleWidget : AppWidgetProvider() {

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) = refresh(ctx, ids, goAsync())

    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action == ACTION_REFRESH) {
            val ids = AppWidgetManager.getInstance(ctx).getAppWidgetIds(ComponentName(ctx, ConsoleWidget::class.java))
            refresh(ctx, ids, goAsync())
        } else super.onReceive(ctx, intent)
    }

    override fun onDeleted(ctx: Context, ids: IntArray) = ids.forEach { WidgetPrefs(ctx, it).clear() }
    override fun onEnabled(ctx: Context) = schedule(ctx)
    override fun onDisabled(ctx: Context) {
        ctx.getSystemService(AlarmManager::class.java).cancel(refreshIntent(ctx))
    }

    companion object {
        const val ACTION_REFRESH = "com.nasr.webwrap.WIDGET_REFRESH"
        private const val CHANNEL = "server_alerts"

        fun refreshIntent(ctx: Context): PendingIntent = PendingIntent.getBroadcast(
            ctx, 0, Intent(ctx, ConsoleWidget::class.java).setAction(ACTION_REFRESH),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        /** One alarm for all widgets, at the shortest interval any of them asks for (0 = manual only). */
        fun schedule(ctx: Context) {
            val ids = AppWidgetManager.getInstance(ctx).getAppWidgetIds(ComponentName(ctx, ConsoleWidget::class.java))
            val mins = ids.map { WidgetPrefs(ctx, it).refreshMin }.filter { it > 0 }.minOrNull()
            val am = ctx.getSystemService(AlarmManager::class.java)
            am.cancel(refreshIntent(ctx))
            if (mins != null) am.setInexactRepeating(AlarmManager.ELAPSED_REALTIME,
                SystemClock.elapsedRealtime() + mins * 60_000L, mins * 60_000L, refreshIntent(ctx))
        }

        fun refreshAll(ctx: Context) = ctx.sendBroadcast(Intent(ctx, ConsoleWidget::class.java).setAction(ACTION_REFRESH))

        fun refresh(ctx: Context, ids: IntArray, done: PendingResult?) {
            val mgr = AppWidgetManager.getInstance(ctx)
            val cache = ctx.getSharedPreferences("widget", Context.MODE_PRIVATE)
            // show the last data at once, then fetch
            ids.forEach { mgr.updateAppWidget(it, render(ctx, it, cache.getString("last", null), "Updating…")) }
            thread {
                var json: String? = null
                var status: String
                var why = ""
                // Both requests at once, with a hard limit: Android kills a background refresh that runs too long,
                // which left the widget stuck on "Updating…".
                val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
                val dash = pool.submit<String> { ConsoleApi.get(ctx, "/dashboard") }
                val pres = pool.submit<String> { ConsoleApi.get(ctx, "/presence") }
                val until = System.currentTimeMillis() + 25_000
                try {
                    json = dash.get(25, java.util.concurrent.TimeUnit.SECONDS)
                    cache.edit().putString("last", json).putLong("lastAt", System.currentTimeMillis()).apply()
                    // who's working in each shop (an older console has no /presence: keep going without it)
                    runCatching { pres.get(maxOf(1L, until - System.currentTimeMillis()), java.util.concurrent.TimeUnit.MILLISECONDS) }
                        .onSuccess { cache.edit().putString("presence", it).apply() }
                    status = "online"
                } catch (e: java.util.concurrent.TimeoutException) {
                    status = "phone"; why = "Refresh timed out"
                } catch (x: Exception) {
                    val e = (x as? java.util.concurrent.ExecutionException)?.cause ?: x
                    if (e is ConsoleApi.SignedOut) status = "signin" else {
                        val (r, server) = ConsoleApi.reason(ctx, e)
                        status = if (server) "offline" else "phone"; why = r
                    }
                } finally { pool.shutdownNow() }
                // a failure here must never take the open Console app down with it (same process)
                try {
                    cache.edit().putString("why", why).apply()
                    ids.forEach { mgr.updateAppWidget(it, render(ctx, it, json ?: cache.getString("last", null), status)) }
                    if (ids.any { WidgetPrefs(ctx, it).notify }) notifyChanges(ctx, status, json)
                } catch (e: Throwable) {
                    runCatching { java.io.File(ctx.filesDir, "crash.txt").writeText("Widget refresh: " + e.stackTraceToString().take(4000)) }
                } finally { runCatching { done?.finish() } }
            }
        }

        private fun hoursAgo(iso: String?): Double {
            if (iso.isNullOrBlank() || iso == "null") return Double.POSITIVE_INFINITY
            return try { (System.currentTimeMillis() - Instant.parse(iso).toEpochMilli()) / 3.6e6 } catch (_: Exception) { Double.NaN }
        }

        /** Same rules as the console dashboard's warnings. */
        fun alerts(d: JSONObject): List<String> {
            val h = d.optJSONObject("health") ?: return emptyList()
            val w = mutableListOf<String>()
            val restart = h.optJSONObject("restart")
            if (restart?.optBoolean("needed") == true && h.isNull("planned")) w += "Restart needed for security updates"
            h.optJSONObject("planned")?.optString("at")?.takeIf { it.isNotBlank() }?.let { w += "Restart planned " + fmtWhen(it) }
            h.optJSONObject("disk")?.let { if (it.optInt("usedPct") >= 80) w += "Disk ${it.optInt("usedPct")}% full (${it.optString("freeGb")} GB free)" }
            val sec = h.optJSONObject("updates")?.optInt("security") ?: 0
            val upd = h.optJSONObject("updates")?.optInt("count") ?: 0
            if (sec > 0) w += "$sec security update${if (sec > 1) "s" else ""} waiting" else if (upd > 0) w += "$upd update${if (upd > 1) "s" else ""} available"
            if (h.has("lastBackup") && hoursAgo(h.optString("lastBackup", null)) > 36) w += "Platform backup older than a day"
            if (h.has("offsite") && hoursAgo(h.optString("offsite", null)) > 72) w += "Off-server backup older than 3 days"
            if (h.optJSONObject("updateState")?.optString("state") == "updating") w += "Updates installing now"
            return w
        }

        private fun fmtWhen(iso: String) = try {
            DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date.from(Instant.parse(iso)))
        } catch (_: Exception) { iso }

        private fun open(ctx: Context, widgetId: Int, slot: Int, path: String): PendingIntent =
            PendingIntent.getActivity(ctx, widgetId * 100 + slot,
                Intent(ctx, ConsoleActivity::class.java).putExtra("path", path)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        fun render(ctx: Context, id: Int, json: String?, status: String): RemoteViews {
            val p = WidgetPrefs(ctx, id)
            val t = THEMES[p.theme] ?: THEMES.values.first()
            val v = RemoteViews(ctx.packageName, R.layout.widget_console)
            val d = json?.let { runCatching { JSONObject(it) }.getOrNull() }

            // theme
            v.setInt(R.id.bg, "setColorFilter", t.bg)
            v.setInt(R.id.bg, "setImageAlpha", p.opacity * 255 / 100)
            listOf(R.id.title, R.id.status, R.id.updated, R.id.sup1, R.id.sup2, R.id.sup3, R.id.a1, R.id.a2, R.id.a3,
                R.id.v1, R.id.v2, R.id.v3, R.id.v4, R.id.v5, R.id.v6, R.id.v7, R.id.v8,
                R.id.l1, R.id.l2, R.id.l3, R.id.l4, R.id.l5, R.id.l6, R.id.l7, R.id.l8).forEach { v.setTextColor(it, t.text) }
            v.setInt(R.id.refresh, "setColorFilter", t.text)
            v.setInt(R.id.settings, "setColorFilter", t.text)
            v.setTextViewText(R.id.title, p.title)

            // status light
            val (dot, label) = when (status) {
                "online" -> 0xFF22C55E.toInt() to ("Online" + (d?.optJSONObject("server")?.optInt("uptimeH")?.let { " · up ${upTxt(it)}" } ?: ""))
                "signin" -> 0xFFF59E0B.toInt() to "Tap to sign in"
                "offline" -> 0xFFEF4444.toInt() to ctx.getSharedPreferences("widget", Context.MODE_PRIVATE).getString("why", "Can't reach server")!!
                "phone" -> 0xFFF59E0B.toInt() to ctx.getSharedPreferences("widget", Context.MODE_PRIVATE).getString("why", "Refresh failed")!!
                else -> t.accent to status
            }
            v.setInt(R.id.dot, "setColorFilter", dot)
            v.setTextViewText(R.id.status, label)

            // server
            val s = d?.optJSONObject("server"); val c = d?.optJSONObject("counts"); val h = d?.optJSONObject("health")
            v.setViewVisibility(R.id.sec_server, if (p.showServer && d != null) View.VISIBLE else View.GONE)
            if (d != null) {
                val disk = h?.optJSONObject("disk")
                cell(v, 1, disk?.let { "${it.optInt("usedPct")}%" } ?: "–", "Disk used")
                cell(v, 2, s?.let { "${it.optString("freeGb")} GB" } ?: "–", "RAM free")
                cell(v, 3, c?.let { "${it.optInt("running")}/${it.optInt("hosted")}" } ?: "–", "Shops up")
                cell(v, 4, s?.optInt("cpus")?.toString() ?: "–", "CPUs")
                val cap = s?.optInt("capacity") ?: 0
                v.setProgressBar(R.id.cap, 100, if (cap > 0) minOf(100, (c?.optInt("hosted") ?: 0) * 100 / cap) else 0, false)
            }

            // alerts
            val al = d?.let(::alerts).orEmpty()
            v.setViewVisibility(R.id.alerts, if (p.showAlerts && d != null) View.VISIBLE else View.GONE)
            v.setTextViewText(R.id.alerts, if (al.isEmpty()) "✓ All good: backups, disk and updates" else al.joinToString("\n") { "⚠ $it" })
            val lightBg = p.theme.endsWith("-light")
            v.setTextColor(R.id.alerts, if (al.isEmpty()) 0xFF4ADE80.toInt().let { if (lightBg) 0xFF15803D.toInt() else it } else 0xFFFBBF24.toInt().let { if (lightBg) 0xFFB45309.toInt() else it })

            // who's working: a green dot for each person using the app now, red for the others
            val staff = ctx.getSharedPreferences("widget", Context.MODE_PRIVATE).getString("presence", null)
                ?.let { runCatching { staffText(org.json.JSONArray(it), lightBg) }.getOrNull() }
            v.setViewVisibility(R.id.staff, if (p.showStaff && !staff.isNullOrEmpty()) View.VISIBLE else View.GONE)
            if (staff != null) { v.setTextViewText(R.id.staff, staff); v.setTextColor(R.id.staff, t.text) }

            // business
            v.setViewVisibility(R.id.sec_business, if (p.showBusiness && d != null) View.VISIBLE else View.GONE)
            if (d != null) {
                val m = d.optJSONObject("money")
                cell(v, 5, c?.optInt("active")?.toString() ?: "–", "Active")
                cell(v, 6, d.optJSONArray("due")?.length()?.toString() ?: "0", "Renewals due")
                cell(v, 7, c?.let { "${it.optInt("grace") + it.optInt("expiring")}" } ?: "–", "Grace/expiring")
                cell(v, 8, if (p.showMoney) m?.let { "$" + Math.round(it.optDouble("mrr", 0.0)) } ?: "–" else "•••", "MRR")
            }

            // upcoming renewals + latest payments
            val lines = mutableListOf<String>()
            d?.optJSONArray("due")?.let { a ->
                if (a.length() > 0) lines += "Renewals due"
                for (i in 0 until minOf(3, a.length())) a.getJSONObject(i).let { t ->
                    val n = if (t.isNull("days_left")) null else t.optInt("days_left")
                    lines += "  ${t.optString("name")} · " + when { n == null -> shortDate(t.optString("expires_at")); n > 0 -> "$n days left"; n == 0 -> "ends today"; else -> "${-n} days ago" }
                }
            }
            d?.optJSONArray("payments")?.let { a ->
                if (a.length() > 0) lines += "Latest payments"
                for (i in 0 until minOf(3, a.length())) a.getJSONObject(i).let { pm ->
                    lines += "  ${pm.optString("tenant")} · ${shortDate(pm.optString("paid_at"))}" + if (p.showMoney) " · $" + pm.optString("amount") else ""
                }
            }
            v.setViewVisibility(R.id.lists, if (p.showLists && lines.isNotEmpty()) View.VISIBLE else View.GONE)
            v.setTextViewText(R.id.lists, lines.joinToString("\n"))
            v.setTextColor(R.id.lists, t.text)

            // quick support
            val pins = p.pinned
            v.setViewVisibility(R.id.sec_support, if (p.showSupport && pins.isNotEmpty()) View.VISIBLE else View.GONE)
            listOf(R.id.sup1, R.id.sup2, R.id.sup3).forEachIndexed { i, vid ->
                val pin = pins.getOrNull(i)
                v.setViewVisibility(vid, if (pin != null) View.VISIBLE else View.INVISIBLE)
                if (pin != null) {
                    v.setTextViewText(vid, "🛟 " + pin.second)
                    v.setOnClickPendingIntent(vid, open(ctx, id, 10 + i, "#/c/" + pin.first))
                }
            }

            // actions
            v.setViewVisibility(R.id.sec_actions, if (p.showActions) View.VISIBLE else View.GONE)
            v.setOnClickPendingIntent(R.id.a1, open(ctx, id, 1, "#/"))
            v.setOnClickPendingIntent(R.id.a2, open(ctx, id, 2, "#/customers"))
            v.setOnClickPendingIntent(R.id.a3, open(ctx, id, 3, "#/payments"))
            v.setOnClickPendingIntent(R.id.bg, open(ctx, id, 0, "#/"))
            v.setOnClickPendingIntent(R.id.refresh, refreshIntent(ctx))
            v.setOnClickPendingIntent(R.id.settings, PendingIntent.getActivity(ctx, id * 100 + 50,
                Intent(ctx, WidgetConfigActivity::class.java).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))

            val at = ctx.getSharedPreferences("widget", Context.MODE_PRIVATE).getLong("lastAt", 0)
            val stamp = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(at))
            v.setTextViewText(R.id.updated, when {
                at == 0L -> ""
                status == "online" || status == "Updating…" -> "Updated $stamp"
                else -> "Showing data from $stamp · tap ⟳ to retry"
            })
            return v
        }

        /** "Freddy  2 of 4 working" then "● Georgio  ● Youssef …", each dot green (working) or red. */
        private fun staffText(shops: org.json.JSONArray, lightBg: Boolean): CharSequence {
            val green = if (lightBg) 0xFF15803D.toInt() else 0xFF22C55E.toInt()
            val red = if (lightBg) 0xFFB91C1C.toInt() else 0xFFEF4444.toInt()
            val out = android.text.SpannableStringBuilder()
            for (i in 0 until shops.length()) {
                val s = shops.getJSONObject(i)
                val users = s.optJSONArray("users") ?: continue
                if (users.length() == 0) continue
                var on = 0
                for (j in 0 until users.length()) if (users.getJSONObject(j).optBoolean("online")) on++
                if (out.isNotEmpty()) out.append("\n")
                val head = out.length
                out.append(s.optString("name"))
                out.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), head, out.length, 0)
                out.append("  $on of ${users.length()} working\n")
                for (j in 0 until users.length()) {
                    val u = users.getJSONObject(j)
                    val dot = out.length
                    out.append("●")
                    out.setSpan(android.text.style.ForegroundColorSpan(if (u.optBoolean("online")) green else red), dot, dot + 1, 0)
                    out.append(" ").append(u.optString("name")).append(if (j < users.length() - 1) "   " else "")
                }
            }
            return out
        }

        private fun shortDate(iso: String) = try {
            DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date.from(Instant.parse(iso)))
        } catch (_: Exception) { iso.take(10) }

        private fun upTxt(h: Int) = if (h >= 48) "${h / 24}d" else "${h}h"

        private val VAL = intArrayOf(R.id.v1, R.id.v2, R.id.v3, R.id.v4, R.id.v5, R.id.v6, R.id.v7, R.id.v8)
        private val LBL = intArrayOf(R.id.l1, R.id.l2, R.id.l3, R.id.l4, R.id.l5, R.id.l6, R.id.l7, R.id.l8)

        private fun cell(v: RemoteViews, i: Int, value: String, label: String) {
            v.setTextViewText(VAL[i - 1], value)
            v.setTextViewText(LBL[i - 1], label)
        }

        /** Notify when the server goes down/comes back or a new alert appears. */
        private fun notifyChanges(ctx: Context, status: String, json: String?) {
            val st = ctx.getSharedPreferences("widget", Context.MODE_PRIVATE)
            val prevStatus = st.getString("nStatus", "online")
            val now = json?.let { runCatching { alerts(JSONObject(it)) }.getOrNull() }.orEmpty()
            val prev = st.getString("nAlerts", "")!!.split('\n').filter { it.isNotBlank() }.toSet()
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Server alerts", NotificationManager.IMPORTANCE_DEFAULT))
            fun post(nid: Int, title: String, text: String) {
                val pi = PendingIntent.getActivity(ctx, 9000 + nid, Intent(ctx, ConsoleActivity::class.java).putExtra("path", "#/")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                runCatching {
                    nm.notify(nid, android.app.Notification.Builder(ctx, CHANNEL).setSmallIcon(android.R.drawable.stat_notify_error)
                        .setContentTitle(title).setContentText(text).setStyle(android.app.Notification.BigTextStyle().bigText(text))
                        .setContentIntent(pi).setAutoCancel(true).build())
                }
            }
            if (status == "offline" && prevStatus == "online") post(1, "Server unreachable", "The console didn't answer. Shops may be down.")
            if (status == "online" && prevStatus == "offline") post(1, "Server back online", "The console is answering again.")
            val fresh = now.filter { it !in prev }
            if (status == "online" && fresh.isNotEmpty()) post(2, "Console needs attention", fresh.joinToString("\n"))
            st.edit().putString("nStatus", if (status == "signin" || status == "phone") prevStatus else status)
                .apply { if (status == "online") putString("nAlerts", now.joinToString("\n")) }.apply()
        }
    }
}
