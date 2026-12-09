package com.framegen.root

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Process
import android.util.Log
import android.view.Surface
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Multiplier frame generation (2x/4x/6x/8x).
 * Tiap frame game baru C (sebelumnya P) -> tampilkan N frame: (N-1) hasil interpolasi di t=k/N lalu C,
 * masing-masing dijadwalkan dengan presentation-time agar jarak antar-frame rata (anti-stutter).
 * N efektif = min(multiplier, refresh_layar / fps_game): tidak bisa melebihi kapasitas vsync layar.
 */
class Renderer(
    private val outSurface: Surface,
    private val outW: Int,
    private val outH: Int,
    private val capW: Int,
    private val capH: Int,
    private val vsyncNs: Long,
    private val interpolate: Boolean,
    private val maxMult: Int,
    private val quality: Int,
    private val lowLat: Boolean,
    private val onCaptureSurface: (Surface) -> Unit,
    private val onStats: (Float, Float, Int, Int) -> Unit
) : Thread("FG-Render") {

    @Volatile private var running = true
    private val sem = Semaphore(0)

    private var dpy: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var ctx: EGLContext = EGL14.EGL_NO_CONTEXT
    private var esurf: EGLSurface = EGL14.EGL_NO_SURFACE

    private var st: SurfaceTexture? = null
    private var cbThread: android.os.HandlerThread? = null
    private var capSurface: Surface? = null
    private var oesTex = 0
    private val texs = IntArray(2)
    private val fbos = IntArray(2)
    private val mvTex = IntArray(2)
    private val mvFbo = IntArray(2)
    private var mvIdx = 0
    private var mvLast = 0
    private var parity = false
    // Motion estimation di setengah resolusi (jauh lebih ringan); kualitas 'Tinggi' = resolusi penuh
    private val meDiv = if (quality >= 2) 1 else 2
    private val meW = (capW + meDiv - 1) / meDiv
    private val meH = (capH + meDiv - 1) / meDiv
    private val mvW = (meW + 7) / 8
    private val mvH = (meH + 7) / 8
    private val lowTex = IntArray(2)
    private val lowFbo = IntArray(2)

    // governor adaptif: 0 normal, 1 hemat, 2 tanpa motion search (crossfade), 3 passthrough
    private var lvl = 0
    private var dropped = 0
    private var calm = 0
    private val tm = FloatArray(16)

    private var pOes = 0
    private var pMe = 0
    private var pInterp = 0
    private var pBlit = 0

    private var curIdx = 0
    private var prevIdx = 1
    private var received = 0
    private var lastNew = 0L
    private var ema = 0f
    private var srcCount = 0
    private var outCount = 0

    // penjadwalan grup frame
    private var curN = 1
    private var candLast = 1
    private var candCount = 0
    private var pending = false
    private var groupBase = 0L
    private var interval = 0L
    private var nEff = 1
    private var slot = 1
    private val lead = vsyncNs * 3 / 2

    fun shutdown() {
        running = false
        sem.release()
        try { join(2000) } catch (_: Throwable) {}
    }

    override fun run() {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
        } catch (_: Throwable) {}
        try {
            setup()
            loop()
        } catch (t: Throwable) {
            Log.e("FrameGen", "render crash", t)
        } finally {
            release()
        }
    }

    // ------------------------------------------------------------------ setup
    private fun setup() {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        EGL14.eglInitialize(dpy, ver, 0, ver, 1)
        val attr = intArrayOf(
            EGL14.EGL_RENDERABLE_TYPE, 0x0040,
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8,
            EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
            EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
            EGL14.EGL_NONE
        )
        val cfgs = arrayOfNulls<EGLConfig>(1)
        val n = IntArray(1)
        EGL14.eglChooseConfig(dpy, attr, 0, cfgs, 0, 1, n, 0)
        ctx = EGL14.eglCreateContext(
            dpy, cfgs[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0
        )
        esurf = EGL14.eglCreateWindowSurface(dpy, cfgs[0], outSurface, intArrayOf(EGL14.EGL_NONE), 0)
        EGL14.eglMakeCurrent(dpy, esurf, esurf, ctx)
        EGL14.eglSwapInterval(dpy, 1)

        pOes = program(FS_OES)
        pMe = program(FS_ME)
        pInterp = program(FS_INTERP)
        pBlit = program(FS_BLIT)

        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        oesTex = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        for (i in 0..1) {
            texs[i] = tex2d(capW, capH)
            fbos[i] = fbo(texs[i])
        }
        if (meDiv == 2) {
            for (i in 0..1) {
                lowTex[i] = tex2d(meW, meH)
                lowFbo[i] = fbo(lowTex[i])
            }
        }
        for (i in 0..1) {
            mvTex[i] = tex2d(mvW, mvH)
            mvFbo[i] = fbo(mvTex[i])
            GLES20.glClearColor(0.5f, 0.5f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        }

        val s = SurfaceTexture(oesTex)
        s.setDefaultBufferSize(capW, capH)
        val ht = android.os.HandlerThread("FG-Frame")
        ht.start()
        cbThread = ht
        s.setOnFrameAvailableListener({ sem.release() }, android.os.Handler(ht.looper))
        st = s
        val cs = Surface(s)
        capSurface = cs
        onCaptureSurface(cs)
    }

    private fun tex2d(w: Int, h: Int): Int {
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0])
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return t[0]
    }

    private fun fbo(tex: Int): Int {
        val f = IntArray(1)
        GLES20.glGenFramebuffers(1, f, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, f[0])
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, tex, 0)
        return f[0]
    }

    private fun shader(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) throw RuntimeException("shader error: " + GLES20.glGetShaderInfoLog(s))
        return s
    }

    private fun program(fs: String): Int {
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, VS))
        GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glLinkProgram(p)
        val ok = IntArray(1)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) throw RuntimeException("link error: " + GLES20.glGetProgramInfoLog(p))
        return p
    }

    private fun bindTex(unit: Int, tex: Int) {
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
    }

    private fun u(p: Int, n: String) = GLES20.glGetUniformLocation(p, n)

    // ------------------------------------------------------------------ loop
    private fun loop() {
        var lastStat = System.nanoTime()
        while (running) {
            var waitNs = 15_000_000L
            if (pending) {
                val target = groupBase + (slot - 1) * interval
                val dueIn = target - lead - System.nanoTime()
                if (dueIn <= 0L) {
                    renderSlot()
                    waitNs = if (pending) 0L else 15_000_000L
                } else if (dueIn < waitNs) {
                    waitNs = dueIn
                }
            }
            if (sem.tryAcquire(waitNs, TimeUnit.NANOSECONDS)) {
                sem.drainPermits()
                if (!running) break
                handleNew()
            }
            val now = System.nanoTime()
            if (now - lastStat >= 1_000_000_000L) {
                val dt = (now - lastStat) / 1e9f
                if (interpolate) {
                    if (dropped >= 3) { if (lvl < 3) lvl++; calm = 0 }
                    else if (dropped == 0) { calm++; if (calm >= 10 && lvl > 0) { lvl--; calm = 0 } }
                    else calm = 0
                }
                dropped = 0
                onStats(srcCount / dt, outCount / dt, curN, lvl)
                srcCount = 0; outCount = 0; lastStat = now
            }
        }
    }

    private fun swap() {
        EGL14.eglSwapBuffers(dpy, esurf)
    }

    private fun handleNew() {
        val s = st ?: return
        if (pending && slot <= nEff) dropped++
        s.updateTexImage()
        s.getTransformMatrix(tm)
        val now = System.nanoTime()
        if (lastNew != 0L) {
            val dt = (now - lastNew).toFloat()
            if (dt > 250_000_000f) {
                ema = 0f; curN = 1; candCount = 0; received = 0   // game diam/pindah scene: reset
            } else {
                ema = if (ema == 0f) dt else ema * 0.85f + dt * 0.15f
            }
        }
        lastNew = now
        srcCount++
        received++

        prevIdx = curIdx
        curIdx = 1 - curIdx
        renderOes(curIdx)
        if (interpolate && meDiv == 2 && lvl < 2) downsample(curIdx)
        pending = false

        if (!interpolate || lvl >= 3 || received < 3 || ema <= 0f) {
            drawBlit(texs[curIdx]); swap(); outCount++
            return
        }

        // multiplier efektif + histeresis (turun langsung, naik setelah 8 grup konsisten)
        val raw = Math.floor((ema / vsyncNs.toFloat() + 0.12f).toDouble()).toInt().coerceIn(1, maxMult)
        if (raw < curN) {
            curN = raw; candCount = 0
        } else if (raw > curN) {
            if (raw == candLast) candCount++ else { candLast = raw; candCount = 1 }
            if (candCount >= 8) { curN = raw; candCount = 0 }
        } else {
            candCount = 0
        }

        if (curN < 2) {
            drawBlit(texs[curIdx]); swap(); outCount++
            return
        }
        if (lvl < 2) motionEstimate()
        nEff = curN
        interval = (ema / nEff).toLong()
        groupBase = now
        slot = 1
        pending = true
        renderSlot()   // slot 1 langsung
    }

    private fun renderSlot() {
        val k = slot
        if (lowLat) {
            // latensi rendah: frame asli langsung tampil, sisanya ekstrapolasi maju (t > 1)
            if (k == 1) drawBlit(texs[curIdx]) else drawInterp(1f + (k - 1).toFloat() / nEff.toFloat())
        } else {
            if (k < nEff) drawInterp(k.toFloat() / nEff.toFloat()) else drawBlit(texs[curIdx])
        }
        try {
            EGLExt.eglPresentationTimeANDROID(dpy, esurf, groupBase + (k - 1) * interval)
        } catch (_: Throwable) {}
        swap()
        outCount++
        slot++
        if (slot > nEff) pending = false
    }

    private fun renderOes(idx: Int) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbos[idx])
        GLES20.glViewport(0, 0, capW, capH)
        GLES20.glUseProgram(pOes)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES20.glUniform1i(u(pOes, "uTex"), 0)
        GLES20.glUniformMatrix4fv(u(pOes, "uTm"), 1, false, tm, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 3)
    }

    private fun downsample(idx: Int) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, lowFbo[idx])
        GLES20.glViewport(0, 0, meW, meH)
        GLES20.glUseProgram(pBlit)
        bindTex(0, texs[idx])
        GLES20.glUniform1i(u(pBlit, "uTex"), 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 3)
    }

    private fun motionEstimate() {
        val w = mvIdx
        val r = 1 - mvIdx
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, mvFbo[w])
        GLES20.glViewport(0, 0, mvW, mvH)
        GLES20.glUseProgram(pMe)
        bindTex(0, if (meDiv == 2) lowTex[prevIdx] else texs[prevIdx])
        bindTex(1, if (meDiv == 2) lowTex[curIdx] else texs[curIdx])
        bindTex(2, mvTex[r])
        GLES20.glUniform1i(u(pMe, "uPrev"), 0)
        GLES20.glUniform1i(u(pMe, "uCur"), 1)
        GLES20.glUniform1i(u(pMe, "uPrevMv"), 2)
        GLES20.glUniform2i(u(pMe, "uSize"), meW, meH)
        GLES20.glUniform2i(u(pMe, "uMvSize"), mvW, mvH)
        GLES20.glUniform1i(u(pMe, "uN"), if (quality == 0) 3 else 4)
        GLES20.glUniform1i(u(pMe, "uStride"), if (quality == 0) 3 else 2)
        parity = !parity
        val base = when (quality) { 0 -> 6; 2 -> 10; else -> 8 }
        val jump = if (lvl >= 1) 0 else if (parity) base * 2 else base
        GLES20.glUniform1i(u(pMe, "uJump"), jump)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 3)
        mvLast = w
        mvIdx = r
    }

    private fun drawInterp(t: Float) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, outW, outH)
        GLES20.glUseProgram(pInterp)
        bindTex(0, texs[prevIdx])
        bindTex(1, texs[curIdx])
        bindTex(2, mvTex[mvLast])
        GLES20.glUniform1i(u(pInterp, "uPrev"), 0)
        GLES20.glUniform1i(u(pInterp, "uCur"), 1)
        GLES20.glUniform1i(u(pInterp, "uMv"), 2)
        GLES20.glUniform1f(u(pInterp, "uT"), t)
        GLES20.glUniform2f(u(pInterp, "uInv"), 1f / meW, 1f / meH)
        GLES20.glUniform2f(u(pInterp, "uMvScale"), meW / (8f * mvW), meH / (8f * mvH))
        GLES20.glUniform1f(u(pInterp, "uNoMv"), if (lvl >= 2) 1f else 0f)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 3)
    }

    private fun drawBlit(tex: Int) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, outW, outH)
        GLES20.glUseProgram(pBlit)
        bindTex(0, tex)
        GLES20.glUniform1i(u(pBlit, "uTex"), 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, 3)
    }

    private fun release() {
        try { cbThread?.quitSafely() } catch (_: Throwable) {}
        try { capSurface?.release() } catch (_: Throwable) {}
        try { st?.release() } catch (_: Throwable) {}
        try {
            EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(dpy, esurf)
            EGL14.eglDestroyContext(dpy, ctx)
            EGL14.eglTerminate(dpy)
        } catch (_: Throwable) {}
    }

    companion object {
        private const val VS = """#version 300 es
out vec2 uv;
void main() {
    vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
    uv = p;
    gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
}
"""

        private const val FS_OES = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
uniform samplerExternalOES uTex;
uniform mat4 uTm;
in vec2 uv;
out vec4 o;
void main() {
    o = vec4(texture(uTex, (uTm * vec4(uv, 0.0, 1.0)).xy).rgb, 1.0);
}
"""

        private const val FS_BLIT = """#version 300 es
precision mediump float;
uniform sampler2D uTex;
in vec2 uv;
out vec4 o;
void main() {
    o = vec4(texture(uTex, uv).rgb, 1.0);
}
"""

        // Predictive block matching (ala PMVFAST): kandidat = nol, MV frame sebelumnya (blok sendiri + 4 tetangga),
        // cincin lompatan 8 arah (bergantian jarak), lalu refine step 2 -> step 1. Encoding MV: d/48 + 0.5
        private const val FS_ME = """#version 300 es
precision highp float;
precision highp int;
uniform sampler2D uPrev;
uniform sampler2D uCur;
uniform sampler2D uPrevMv;
uniform ivec2 uSize;
uniform ivec2 uMvSize;
uniform int uJump;
uniform int uN;
uniform int uStride;
out vec4 o;
float P[16];
float bestS;
ivec2 best;
float lumC(ivec2 p) {
    p = clamp(p, ivec2(0), uSize - ivec2(1));
    return dot(texelFetch(uCur, p, 0).rgb, vec3(0.299, 0.587, 0.114));
}
float sad(ivec2 c, ivec2 d) {
    float s = 0.0;
    for (int j = 0; j < uN; j++) {
        for (int i = 0; i < uN; i++) {
            s += abs(P[j * uN + i] - lumC(c + ivec2(i * uStride - 3, j * uStride - 3) + d));
        }
    }
    return s / float(uN * uN);
}
void tryD(ivec2 c, ivec2 d) {
    d = clamp(d, ivec2(-23), ivec2(23));
    float s = sad(c, d);
    if (s < bestS) { bestS = s; best = d; }
}
ivec2 fetchMv(ivec2 b) {
    b = clamp(b, ivec2(0), uMvSize - ivec2(1));
    vec2 m = texelFetch(uPrevMv, b, 0).rg;
    return ivec2(floor((m - 0.5) * 48.0 + 0.5));
}
void main() {
    ivec2 b = ivec2(gl_FragCoord.xy);
    ivec2 c = b * 8 + ivec2(4);
    for (int j = 0; j < uN; j++) {
        for (int i = 0; i < uN; i++) {
            ivec2 q = clamp(c + ivec2(i * uStride - 3, j * uStride - 3), ivec2(0), uSize - ivec2(1));
            P[j * uN + i] = dot(texelFetch(uPrev, q, 0).rgb, vec3(0.299, 0.587, 0.114));
        }
    }
    float zero = sad(c, ivec2(0));
    bestS = zero * 0.92;
    best = ivec2(0);
    tryD(c, fetchMv(b));
    tryD(c, fetchMv(b + ivec2(1, 0)));
    tryD(c, fetchMv(b + ivec2(-1, 0)));
    tryD(c, fetchMv(b + ivec2(0, 1)));
    tryD(c, fetchMv(b + ivec2(0, -1)));
    if (uJump > 0) {
        int j = uJump;
        tryD(c, ivec2(j, 0)); tryD(c, ivec2(-j, 0)); tryD(c, ivec2(0, j)); tryD(c, ivec2(0, -j));
        tryD(c, ivec2(j, j)); tryD(c, ivec2(j, -j)); tryD(c, ivec2(-j, j)); tryD(c, ivec2(-j, -j));
    }
    ivec2 ctr = best;
    for (int y = -1; y <= 1; y++) {
        for (int x = -1; x <= 1; x++) {
            if (x == 0 && y == 0) continue;
            tryD(c, ctr + ivec2(x, y) * 2);
        }
    }
    ctr = best;
    for (int y = -1; y <= 1; y++) {
        for (int x = -1; x <= 1; x++) {
            if (x == 0 && y == 0) continue;
            tryD(c, ctr + ivec2(x, y));
        }
    }
    float conf = min(bestS, zero);
    o = vec4(vec2(best) / 48.0 + 0.5, clamp(conf * 4.0, 0.0, 1.0), 1.0);
}
"""

        // Frame di waktu t (0..1) antara prev dan cur
        private const val FS_INTERP = """#version 300 es
precision highp float;
uniform sampler2D uPrev;
uniform sampler2D uCur;
uniform sampler2D uMv;
uniform vec2 uInv;
uniform vec2 uMvScale;
uniform float uT;
uniform float uNoMv;
in vec2 uv;
out vec4 o;
void main() {
    vec3 m = texture(uMv, uv * uMvScale).rgb;
    vec2 d = (m.xy - 0.5) * 48.0 * uInv * (1.0 - uNoMv);
    vec3 a = texture(uPrev, uv - d * uT).rgb;
    vec3 b = texture(uCur, uv + d * (1.0 - uT)).rgb;
    float wt = clamp(uT, 0.0, 1.0);
    vec3 mc = mix(a, b, wt);
    vec3 p0 = texture(uPrev, uv).rgb;
    vec3 c0 = texture(uCur, uv).rgb;
    float err = mix(max(length(a - b), m.b), length(a - b), uNoMv);
    float w = smoothstep(0.12, 0.35, err);
    vec3 fb = mix(p0, c0, wt);
    o = vec4(mix(mc, fb, w), 1.0);
}
"""
    }
}
