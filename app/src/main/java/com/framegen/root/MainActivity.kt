package com.framegen.root

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.text.InputType

class MainActivity : Activity() {

    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val p = getSharedPreferences("cfg", MODE_PRIVATE)

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(48, 96, 48, 48)

        fun tv(t: String, size: Float = 15f): TextView {
            val v = TextView(this); v.text = t; v.textSize = size; v.setPadding(0, 16, 0, 16); return v
        }
        fun btn(t: String, click: () -> Unit): Button {
            val b = Button(this); b.text = t; b.setOnClickListener { click() }; return b
        }

        root.addView(tv("FrameGen Root", 26f))
        root.addView(tv("Interpolasi frame real-time di GPU: tiap frame game disisipi 1 frame hasil motion-compensation => tampilan 2x FPS."))
        status = tv("")
        root.addView(status)

        root.addView(btn("1) Izinkan overlay (sekali)") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + packageName)))
        })

        root.addView(tv("Resolusi capture (lebih kecil = lebih ringan):"))
        val rg = RadioGroup(this)
        val opts = floatArrayOf(1f, 0.75f, 0.5f)
        val names = arrayOf("100% (terbaik)", "75% (seimbang)", "50% (paling ringan)")
        for (k in opts.indices) {
            val rb = RadioButton(this); rb.text = names[k]; rb.id = 100 + k
            rb.isChecked = Math.abs(p.getFloat("scale", 0.75f) - opts[k]) < 0.01f
            rg.addView(rb)
        }
        rg.setOnCheckedChangeListener { _, id -> p.edit().putFloat("scale", opts[id - 100]).apply() }
        root.addView(rg)

        root.addView(tv("Pengali FPS (maks):"))
        val rx = RadioGroup(this)
        val mults = intArrayOf(2, 4, 6, 8)
        for (k in mults.indices) {
            val rb = RadioButton(this); rb.text = mults[k].toString() + "x"; rb.id = 300 + k
            rb.isChecked = p.getInt("mult", 2) == mults[k]
            rx.addView(rb)
        }
        rx.setOnCheckedChangeListener { _, id -> p.edit().putInt("mult", mults[id - 300]).apply() }
        root.addView(rx)

        root.addView(tv("Kualitas motion (Hemat = paling ringan):"))
        val rq = RadioGroup(this)
        val qn = arrayOf("Hemat", "Normal", "Tinggi")
        for (k in qn.indices) {
            val rb = RadioButton(this); rb.text = qn[k]; rb.id = 400 + k
            rb.isChecked = p.getInt("quality", 0) == k
            rq.addView(rb)
        }
        rq.setOnCheckedChangeListener { _, id -> p.edit().putInt("quality", id - 400).apply() }
        root.addView(rq)

        root.addView(tv("Gaya frame:"))
        val rl = RadioGroup(this)
        val l1 = RadioButton(this); l1.text = "Latensi rendah (disarankan, sentuhan lebih responsif)"; l1.id = 501
        val l0 = RadioButton(this); l0.text = "Halus (interpolasi, latensi lebih tinggi)"; l0.id = 500
        rl.addView(l1); rl.addView(l0)
        (if (p.getInt("lat", 1) == 1) l1 else l0).isChecked = true
        rl.setOnCheckedChangeListener { _, id -> p.edit().putInt("lat", id - 500).apply() }
        root.addView(rl)

        root.addView(tv("Mode:"))
        val rm = RadioGroup(this)
        val m1 = RadioButton(this); m1.text = "Interpolasi (2x FPS)"; m1.id = 201
        val m0 = RadioButton(this); m0.text = "Passthrough (uji tanpa interpolasi)"; m0.id = 200
        rm.addView(m1); rm.addView(m0)
        (if (p.getInt("mode", 1) == 1) m1 else m0).isChecked = true
        rm.setOnCheckedChangeListener { _, id -> p.edit().putInt("mode", id - 200).apply() }
        root.addView(rm)

        root.addView(tv("Jeda sebelum mulai (detik) - buka game dalam jeda ini:"))
        val et = EditText(this)
        et.inputType = InputType.TYPE_CLASS_NUMBER
        et.setText(p.getInt("delay", 6).toString())
        root.addView(et)

        root.addView(btn("2) MULAI") {
            p.edit().putInt("delay", et.text.toString().toIntOrNull() ?: 6).apply()
            startActivity(Intent(this, LaunchActivity::class.java).putExtra("cmd", "start"))
        })
        root.addView(btn("STOP") {
            startActivity(Intent(this, LaunchActivity::class.java).putExtra("cmd", "stop"))
        })

        root.addView(tv(
            "\nAturan emas:\n" +
            "- Pengali nyata = refresh layar / FPS game. Layar 120Hz: 2x -> game 60, 4x -> game 30, 6x -> game 20, 8x -> game 15.\n" +
            "- Jika FPS game terlalu tinggi, pengali otomatis turun (lihat notifikasi x N).\n" +
            "- Game 60Hz/60FPS tidak bisa digandakan (tidak ada ruang vsync).\n" +
            "- Mulai dari dalam game dalam orientasi yang sama (landscape).\n" +
            "- Statistik ada di notifikasi: 'game X fps -> tampil Y fps'.\n" +
            "- Lebih nyaman lewat tombol Action modul Magisk."
        ))

        val sc = ScrollView(this)
        sc.addView(root)
        setContentView(sc)
    }

    override fun onResume() {
        super.onResume()
        status.text = "Status: " + (if (FrameGenService.running) "AKTIF" else "mati") +
            "\nOverlay: " + (if (Settings.canDrawOverlays(this)) "diizinkan" else "BELUM diizinkan")
    }
}
