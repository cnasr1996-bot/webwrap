package com.nasr.webwrap

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.widget.Toast
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.URL
import kotlin.concurrent.thread

/**
 * In-app update from GitHub Releases. Release tag "v<versionCode>" (e.g. v2) with an .apk asset.
 * Updates only install if signed with the same key as the installed app.
 */
object Updater {
    private const val LATEST = "https://api.github.com/repos/cnasr1996-bot/webwrap/releases/latest"

    fun check(a: Activity) = thread {
        try {
            val rel = JSONObject(URL(LATEST).readText())
            val latest = rel.getString("tag_name").removePrefix("v").toIntOrNull() ?: return@thread
            if (latest <= BuildConfig.VERSION_CODE) return@thread
            val assets = rel.getJSONArray("assets")
            val apkUrl = (0 until assets.length()).map { assets.getJSONObject(it) }
                .firstOrNull { it.getString("name").endsWith(".apk") }
                ?.getString("browser_download_url") ?: return@thread
            a.runOnUiThread {
                if (a.isFinishing || a.isDestroyed) return@runOnUiThread
                AlertDialog.Builder(a)
                    .setTitle("Update available")
                    .setMessage("Version $latest is out (you have ${BuildConfig.VERSION_CODE}). Install now?")
                    .setPositiveButton("Update") { _, _ -> download(a, apkUrl) }
                    .setNegativeButton("Later", null)
                    .show()
            }
        } catch (_: Exception) { /* offline or rate-limited: try next launch */ }
    }

    private fun download(a: Activity, url: String) {
        Toast.makeText(a, "Downloading update…", Toast.LENGTH_SHORT).show()
        thread {
            try {
                val apk = File(File(a.cacheDir, "updates").apply { mkdirs() }, "webwrap.apk")
                URL(url).openStream().use { inp -> apk.outputStream().use { inp.copyTo(it) } }
                val uri = FileProvider.getUriForFile(a, a.packageName + ".fileprovider", apk)
                a.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
            } catch (e: Exception) {
                a.runOnUiThread { Toast.makeText(a, "Update failed: ${e.message}", Toast.LENGTH_LONG).show() }
            }
        }
    }
}
