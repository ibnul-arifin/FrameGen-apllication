package com.framegen.root

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast

/**
 * Pintu masuk tanpa UI (dipanggil oleh action.sh):
 *   am start -n com.framegen.root/.LaunchActivity --es cmd start|stop|toggle --ei delay 8 --ef scale 1.0 --ei mode 1
 */
class LaunchActivity : Activity() {

    private var scale = 1f
    private var mode = 1
    private var delay = 6
    private var mult = 2
    private var quality = 1
    private var lat = 1
    private var auto = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(i: Intent) {
        val p = getSharedPreferences("cfg", MODE_PRIVATE)
        scale = if (i.hasExtra("scale")) i.getFloatExtra("scale", 1f) else p.getFloat("scale", 0.75f)
        mode = if (i.hasExtra("mode")) i.getIntExtra("mode", 1) else p.getInt("mode", 1)
        delay = if (i.hasExtra("delay")) i.getIntExtra("delay", 6) else p.getInt("delay", 6)
        mult = if (i.hasExtra("mult")) i.getIntExtra("mult", 2) else p.getInt("mult", 2)
        quality = if (i.hasExtra("quality")) i.getIntExtra("quality", 1) else p.getInt("quality", 0)
        lat = if (i.hasExtra("lat")) i.getIntExtra("lat", 1) else p.getInt("lat", 1)
        auto = i.getIntExtra("auto", 0)
        val cmd = i.getStringExtra("cmd") ?: "toggle"
        val running = FrameGenService.running

        if (cmd == "stop" || (cmd == "toggle" && running)) {
            stopService(Intent(this, FrameGenService::class.java))
            finish(); return
        }
        if (running) { finish(); return }

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "Izinkan 'Tampil di atas aplikasi lain' dulu", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                android.net.Uri.parse("package:" + packageName)))
            finish(); return
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        startActivityForResult(mpm.createScreenCaptureIntent(), 77)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 77 && resultCode == RESULT_OK && data != null) {
            val s = Intent(this, FrameGenService::class.java)
                .putExtra("code", resultCode)
                .putExtra("data", data)
                .putExtra("scale", scale)
                .putExtra("mode", mode)
                .putExtra("delay", delay)
                .putExtra("mult", mult)
                .putExtra("quality", quality)
                .putExtra("lat", lat)
                .putExtra("auto", auto)
            startForegroundService(s)
        } else {
            Toast.makeText(this, "Izin perekaman layar ditolak", Toast.LENGTH_LONG).show()
        }
        finish()
    }
}
