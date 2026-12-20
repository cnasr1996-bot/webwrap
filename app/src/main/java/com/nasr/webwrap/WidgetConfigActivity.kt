package com.nasr.webwrap

import android.Manifest
import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.*
import org.json.JSONArray
import kotlin.concurrent.thread

/** Widget settings: shown when the widget is added, and from its gear icon. */
class WidgetConfigActivity : Activity() {
    private var id = AppWidgetManager.INVALID_APPWIDGET_ID

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        if (id == AppWidgetManager.INVALID_APPWIDGET_ID) { finish(); return }
        setResult(RESULT_CANCELED, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id))
        val p = WidgetPrefs(this, id)
        val dp = resources.displayMetrics.density

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding((20 * dp).toInt(), (24 * dp).toInt(), (20 * dp).toInt(), (24 * dp).toInt()) }
        fun header(t: String) = col.addView(TextView(this).apply {
            text = t; textSize = 13f; setTypeface(typeface, Typeface.BOLD); alpha = .7f; setPadding(0, (18 * dp).toInt(), 0, (6 * dp).toInt())
        })
        fun switch(t: String, on: Boolean) = Switch(this).apply { text = t; isChecked = on; textSize = 16f; setPadding(0, (6 * dp).toInt(), 0, (6 * dp).toInt()) }.also(col::addView)
        fun spinner(items: List<String>, sel: Int) = Spinner(this).apply {
            adapter = ArrayAdapter(this@WidgetConfigActivity, android.R.layout.simple_spinner_dropdown_item, items); setSelection(sel.coerceAtLeast(0))
        }.also(col::addView)

        col.addView(TextView(this).apply { text = "Console widget"; textSize = 24f; setTypeface(typeface, Typeface.BOLD) })

        header("Title")
        val title = EditText(this).apply { setText(p.title); setSingleLine() }.also(col::addView)

        header("Look")
        val themeKeys = THEMES.keys.toList()
        val theme = spinner(THEMES.values.map { it.label }, themeKeys.indexOf(p.theme).coerceAtLeast(0))
        val opLabel = TextView(this).also(col::addView)
        val opacity = SeekBar(this).apply {
            max = 100; progress = p.opacity
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, v: Int, u: Boolean) { opLabel.text = "Background opacity: $v%" }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
        }.also(col::addView)
        opLabel.text = "Background opacity: ${p.opacity}%"

        header("Show")
        val sServer = switch("Server: disk, RAM, shops, capacity", p.showServer)
        val sAlerts = switch("Alerts: restart, updates, backups, disk", p.showAlerts)
        val sStaff = switch("Who's working: green / red light for each shop's staff", p.showStaff)
        val sBiz = switch("Customers: active, renewals due, grace", p.showBusiness)
        val sMoney = switch("Show MRR amount (visible without fingerprint)", p.showMoney)
        val sLists = switch("Lists: upcoming renewals and latest payments", p.showLists)
        val sSupport = switch("Quick support buttons", p.showSupport)
        val sActions = switch("Shortcuts: Dashboard, Customers, Payments", p.showActions)

        header("Refresh")
        val intervals = listOf(0, 5, 15, 30, 60, 180)
        val refresh = spinner(listOf("Manual only", "Every 5 min (uses more battery)", "Every 15 min", "Every 30 min", "Every hour", "Every 3 hours"), intervals.indexOf(p.refreshMin))
        val sNotify = switch("Notify me when the server goes down or a new alert appears", p.notify)

        header("Quick support (up to 3 customers)")
        val pinned = p.pinned.toMutableList()
        val pinBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also(col::addView)
        val pinStatus = TextView(this).apply { text = "Loading customers…"; alpha = .7f }.also(pinBox::addView)
        thread {
            val rows = runCatching { JSONArray(ConsoleApi.get(this, "/tenants")) }
            runOnUiThread {
                rows.onFailure { pinStatus.text = if (it is ConsoleApi.SignedOut) "Open Console and sign in, then come back here to pick customers." else "Couldn't load customers: ${it.message}" }
                rows.onSuccess { arr ->
                    pinBox.removeAllViews()
                    if (arr.length() == 0) pinBox.addView(TextView(this).apply { text = "No customers yet." })
                    val boxes = mutableListOf<CheckBox>()
                    for (i in 0 until arr.length()) {
                        val t = arr.getJSONObject(i); val tid = t.optString("id"); val name = t.optString("name")
                        boxes += CheckBox(this).apply {
                            text = name + (t.optString("slug").takeIf { it.isNotBlank() }?.let { "  ·  $it" } ?: "")
                            isChecked = pinned.any { it.first == tid }
                            setOnCheckedChangeListener { b, on ->
                                if (on && pinned.size >= 3) { b.isChecked = false; Toast.makeText(context, "Up to 3 customers", Toast.LENGTH_SHORT).show(); return@setOnCheckedChangeListener }
                                if (on) pinned += tid to name else pinned.removeAll { it.first == tid }
                            }
                        }.also(pinBox::addView)
                    }
                }
            }
        }

        val save = Button(this).apply { text = "Save widget" }
        col.addView(save, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = (24 * dp).toInt() })
        save.setOnClickListener {
            p.edit { k ->
                putString(k("title"), title.text.toString().ifBlank { "Console" })
                putString(k("theme"), themeKeys[theme.selectedItemPosition])
                putInt(k("opacity"), opacity.progress)
                putBoolean(k("server"), sServer.isChecked); putBoolean(k("alerts"), sAlerts.isChecked); putBoolean(k("staff"), sStaff.isChecked)
                putBoolean(k("business"), sBiz.isChecked); putBoolean(k("money"), sMoney.isChecked)
                putBoolean(k("support"), sSupport.isChecked); putBoolean(k("lists"), sLists.isChecked); putBoolean(k("actions"), sActions.isChecked)
                putBoolean(k("notify"), sNotify.isChecked)
                putInt(k("refresh"), intervals[refresh.selectedItemPosition])
                putString(k("pinned"), pinned.joinToString(";") { "${it.first}|${it.second.replace(";", ",").replace("|", "/")}" })
            }
            if (sNotify.isChecked && Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            ConsoleWidget.schedule(this)
            ConsoleWidget.refresh(this, intArrayOf(id), null)
            setResult(RESULT_OK, Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id))
            finish()
        }

        setContentView(ScrollView(this).apply { addView(col) })
    }
}
