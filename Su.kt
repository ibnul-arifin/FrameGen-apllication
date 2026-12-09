package com.framegen.root

import android.content.Context

/** Helper root: membuka blokir sentuhan overlay (Android 12+: block_untrusted_touches). */
object Su {
    fun run(cmd: String): String = try {
        val p = Runtime.getRuntime().exec(arrayOf("su", "-c", cmd))
        val out = p.inputStream.bufferedReader().readText().trim()
        p.waitFor()
        out
    } catch (_: Throwable) {
        ""
    }

    fun unlockTouch(ctx: Context) {
        val prefs = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE)
        if (!prefs.contains("orig_btt")) {
            val cur = run("settings get global block_untrusted_touches")
            prefs.edit().putString("orig_btt", if (cur.isEmpty()) "null" else cur).apply()
        }
        run("settings put global block_untrusted_touches 0")
    }

    fun restoreTouch(ctx: Context) {
        val prefs = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE)
        val o = prefs.getString("orig_btt", null) ?: return
        if (o == "null" || o.isEmpty()) run("settings delete global block_untrusted_touches")
        else run("settings put global block_untrusted_touches " + o)
        prefs.edit().remove("orig_btt").apply()
    }
}
