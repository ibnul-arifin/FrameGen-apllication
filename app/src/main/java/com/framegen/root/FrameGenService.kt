package com.framegen.root

import android.accessibilityservice.AccessibilityService
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceControl
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import java.io.File

class FrameGenService : Service() {

    companion object {
        @Volatile var running = false
        const val CH = "framegen"
        const val TAG = "FrameGen"
    }

    private val main = Handler(Looper.getMainLooper())
    private var proj: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var render: Renderer? = null
    private var wm: WindowManager? = null
    private var sv: SurfaceView? = null
    private var dmgr: DisplayManager? = null
    private var curW = 0
    private var curH = 0
    private var scale = 1f
    private var mode = 1
    private var mult = 2
    private var lat = 1
    private var quality = 1
    private var active = false
    private var autoMode = false
    private var overlayWm: WindowManager? = null
    private var usingA11y = false
    private var a11yWait = 0
    private var setupPending = false

    private val ctl = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val cmd = i.getStringExtra("cmd") ?: return
            main.post {
                if (!running) return@post
                if (cmd == "off") {
                    active = false
                    teardownOverlay()
                    getSystemService(NotificationManager::class.java).notify(1, notif("Jeda: bukan game"))
                } else if (cmd == "on") {
                    var rebuild = !active || sv == null
                    if (i.hasExtra("scale")) {
                        val v = i.getFloatExtra("scale", 1f).coerceIn(0.4f, 1f)
                        if (v != scale) { scale = v; rebuild = true }
                    }
                    if (i.hasExtra("mult")) {
                        val v = i.getIntExtra("mult", 2).coerceIn(2, 8)
                        if (v != mult) { mult = v; rebuild = true }
                    }
                    if (i.hasExtra("quality")) {
                        val v = i.getIntExtra("quality", 1).coerceIn(0, 2)
                        if (v != quality) { quality = v; rebuild = true }
                    }
                    active = true
                    if (rebuild) setupOverlay()
                }
            }
        }
    }

    private val dl = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY) main.post { checkSize() }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, startId: Int): Int {
        if (i?.action == "STOP") {
            stopSelf()
            return START_NOT_STICKY
        }
        if (i == null || running) return START_NOT_STICKY

        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH, "FrameGen", NotificationManager.IMPORTANCE_LOW))
        try {
            startForeground(1, notif("Menyiapkan..."), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } catch (t: Throwable) {
            Log.e(TAG, "startForeground", t)
            stopSelf(); return START_NOT_STICKY
        }

        val code = i.getIntExtra("code", 0)
        @Suppress("DEPRECATION")
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
            i.getParcelableExtra("data", Intent::class.java) else i.getParcelableExtra("data")
        scale = i.getFloatExtra("scale", 1f).coerceIn(0.4f, 1f)
        mode = i.getIntExtra("mode", 1)
        mult = i.getIntExtra("mult", 2).coerceIn(2, 8)
        lat = i.getIntExtra("lat", 1)
        quality = i.getIntExtra("quality", 1).coerceIn(0, 2)
        val delay = i.getIntExtra("delay", 6).coerceIn(0, 60)
        val auto = i.getIntExtra("auto", 0)
        autoMode = auto == 1

        if (data == null) { stopSelf(); return START_NOT_STICKY }
        Hidden.unlock()
        try {
            val mpm = getSystemService(MediaProjectionManager::class.java)
            val p = mpm.getMediaProjection(code, data)
            p.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { main.post { stopSelf() } }
            }, main)
            proj = p
        } catch (t: Throwable) {
            Log.e(TAG, "projection", t)
            Toast.makeText(this, "Gagal membuat projection: " + t.message, Toast.LENGTH_LONG).show()
            stopSelf(); return START_NOT_STICKY
        }

        wm = getSystemService(WindowManager::class.java)
        dmgr = getSystemService(DisplayManager::class.java)
        dmgr?.registerDisplayListener(dl, main)
        running = true
        FgAccessService.onConnected = {
            main.post { if (running && active && !usingA11y) { a11yWait = 0; setupOverlay() } }
        }
        FgAccessService.onDisconnected = {
            main.post { if (running && active && usingA11y) { usingA11y = false; a11yWait = 0; setupOverlay() } }
        }
        Thread { Su.enableA11y(this); if (!autoMode) Su.unlockTouch(this) }.start()
        val flt = IntentFilter("com.framegen.root.CTL")
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(ctl, flt, Context.RECEIVER_EXPORTED)
        else registerReceiver(ctl, flt)
        if (auto == 1) {
            active = false
            getSystemService(NotificationManager::class.java).notify(1, notif("Menunggu game..."))
        } else {
            countdown(delay)
        }
        return START_NOT_STICKY
    }

    private fun countdown(n: Int) {
        if (!running) return
        if (n <= 0) { active = true; setupOverlay(); return }
        getSystemService(NotificationManager::class.java)
            .notify(1, notif("Buka game sekarang... mulai dalam " + n + " dtk"))
        main.postDelayed({ countdown(n - 1) }, 1000)
    }

    private fun notif(text: String): Notification {
        val stop = PendingIntent.getService(
            this, 1, Intent(this, FrameGenService::class.java).setAction("STOP"), PendingIntent.FLAG_IMMUTABLE
        )
        val act = Notification.Action.Builder(
            Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel), "Stop", stop
        ).build()
        return Notification.Builder(this, CH)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("FrameGen aktif")
            .setContentText(text)
            .setOngoing(true)
            .addAction(act)
            .build()
    }

    @Suppress("DEPRECATION")
    private fun realSize(): IntArray {
        val dm = DisplayMetrics()
        wm!!.defaultDisplay.getRealMetrics(dm)
        return intArrayOf(dm.widthPixels, dm.heightPixels)
    }

    private fun checkSize() {
        if (!running || sv == null) return
        val s = realSize()
        if (s[0] != curW || s[1] != curH) setupOverlay()
    }

    private fun setupOverlay() {
        if (!running || !active) return
        if (FgAccessService.instance == null && a11yWait < 16) {
            a11yWait++
            if (a11yWait == 1) {
                getSystemService(NotificationManager::class.java).notify(1, notif("Menunggu aksesibilitas aktif..."))
            }
            if (!setupPending) {
                setupPending = true
                main.postDelayed({ setupPending = false; setupOverlay() }, 500)
            }
            return
        }
        teardownOverlay()
        val base = wm ?: return
        val a11y = FgAccessService.instance
        usingA11y = a11y != null
        if (a11y != null) a11yWait = 0
        val w: WindowManager = if (a11y != null) (a11y.getSystemService(WindowManager::class.java) ?: base) else base
        overlayWm = w
        if (a11y == null) {
            Toast.makeText(this, "Aksesibilitas FrameGen belum aktif - sentuhan bisa terblokir. Buka ulang setelah beberapa detik.", Toast.LENGTH_LONG).show()
        }
        val sz = realSize()
        curW = sz[0]; curH = sz[1]
        @Suppress("DEPRECATION")
        val refresh = base.defaultDisplay.refreshRate

        val lp = WindowManager.LayoutParams(
            curW, curH,
            if (a11y != null) WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
                else WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES

        val v = SurfaceView(a11y ?: this)
        v.setZOrderOnTop(true)
        v.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) { applySkip(v) }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                if (render == null && sv === v) startRender(holder.surface, width, height, refresh)
            }
            override fun surfaceDestroyed(holder: SurfaceHolder) {}
        })
        sv = v
        try {
            w.addView(v, lp)
        } catch (t: Throwable) {
            Toast.makeText(this, "Overlay gagal (izin 'tampil di atas aplikasi lain'?): " + t.message, Toast.LENGTH_LONG).show()
            stopSelf()
        }
    }

    /** Tandai layer overlay agar TIDAK ikut tertangkap (mencegah feedback loop). */
    private fun applySkip(v: SurfaceView) {
        try {
            val sc = v.surfaceControl
            val m = SurfaceControl.Transaction::class.java.getMethod(
                "setSkipScreenshot", SurfaceControl::class.java, java.lang.Boolean.TYPE
            )
            val tx = SurfaceControl.Transaction()
            m.invoke(tx, sc, true)
            tx.apply()
            tx.close()
        } catch (t: Throwable) {
            Log.w(TAG, "setSkipScreenshot tidak tersedia: " + t)
        }
    }

    private fun startRender(surface: Surface, outW: Int, outH: Int, refresh: Float) {
        if (Build.VERSION.SDK_INT >= 30) {
            try { surface.setFrameRate(refresh, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE) } catch (_: Throwable) {}
        }
        val capW = ((outW * scale).toInt() / 2) * 2
        val capH = ((outH * scale).toInt() / 2) * 2
        val vsyncNs = (1e9f / refresh).toLong()
        val r = Renderer(
            surface, outW, outH, capW, capH, vsyncNs, mode == 1, mult, quality, lat == 1,
            { s -> attachCapture(s, capW, capH) },
            { src, out, n, lv -> main.post { onStats(src, out, n, lv, capW, capH, refresh) } }
        )
        render = r
        r.start()
    }

    private fun attachCapture(s: Surface, w: Int, h: Int) {
        val p = proj ?: return
        val dpi = resources.displayMetrics.densityDpi
        try {
            val cur = vd
            if (cur == null) {
                vd = p.createVirtualDisplay(
                    "FrameGenCap", w, h, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, s, null, main
                )
            } else {
                cur.resize(w, h, dpi)
                cur.surface = s
            }
        } catch (t: Throwable) {
            Log.e(TAG, "createVirtualDisplay", t)
            main.post { stopSelf() }
        }
    }

    private fun onStats(src: Float, out: Float, n: Int, lv: Int, w: Int, h: Int, hz: Float) {
        if (!running) return
        val txt = String.format("game %.0f fps -> tampil %.0f fps  [x%d / maks x%d] beban L%d  (%dx%d, %.0fHz)", src, out, n, mult, lv, w, h, hz)
        getSystemService(NotificationManager::class.java).notify(1, notif(txt))
        try {
            val d = getExternalFilesDir(null)
            if (d != null) File(d, "stats.txt").writeText(txt)
        } catch (_: Throwable) {}
    }

    private fun teardownOverlay() {
        try { vd?.surface = null } catch (_: Throwable) {}
        render?.shutdown()
        render = null
        sv?.let { try { (overlayWm ?: wm)?.removeView(it) } catch (_: Throwable) {} }
        sv = null
    }

    override fun onDestroy() {
        running = false
        FgAccessService.onConnected = null
        FgAccessService.onDisconnected = null
        main.removeCallbacksAndMessages(null)
        try { dmgr?.unregisterDisplayListener(dl) } catch (_: Throwable) {}
        try { unregisterReceiver(ctl) } catch (_: Throwable) {}
        teardownOverlay()
        try { vd?.release() } catch (_: Throwable) {}
        vd = null
        try { proj?.stop() } catch (_: Throwable) {}
        proj = null
        if (!autoMode) Thread { Su.restoreTouch(this) }.start()
        super.onDestroy()
    }
}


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

    fun enableA11y(ctx: Context) {
        val me = ctx.packageName + "/com.framegen.root.FgAccessService"
        val cur = run("settings get secure enabled_accessibility_services")
        if (!cur.contains("FgAccessService")) {
            val v = if (cur.isEmpty() || cur == "null") me else cur + ":" + me
            run("settings put secure enabled_accessibility_services " + v)
        }
        run("settings put secure accessibility_enabled 1")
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


/** Service aksesibilitas kosong: hanya dipakai agar overlay bertipe ACCESSIBILITY_OVERLAY (tepercaya, tidak memblokir sentuhan). */
class FgAccessService : AccessibilityService() {
    companion object {
        @Volatile var instance: FgAccessService? = null
        @Volatile var onConnected: (() -> Unit)? = null
        @Volatile var onDisconnected: (() -> Unit)? = null
    }

    override fun onServiceConnected() {
        instance = this
        onConnected?.invoke()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        instance = null
        onDisconnected?.invoke()
        return super.onUnbind(intent)
    }
}
