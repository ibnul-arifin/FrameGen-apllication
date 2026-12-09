package com.framegen.root

import java.lang.reflect.Method

/** Membuka pembatasan hidden API (dibutuhkan untuk SurfaceControl.Transaction.setSkipScreenshot). */
object Hidden {
    fun unlock() {
        try {
            val forName = Class::class.java.getDeclaredMethod("forName", String::class.java)
            val getDeclaredMethod = Class::class.java.getDeclaredMethod(
                "getDeclaredMethod", String::class.java, arrayOf<Class<*>>()::class.java
            )
            val vmRuntime = forName.invoke(null, "dalvik.system.VMRuntime") as Class<*>
            val getRuntime = getDeclaredMethod.invoke(vmRuntime, "getRuntime", null) as Method
            val setExempt = getDeclaredMethod.invoke(
                vmRuntime, "setHiddenApiExemptions", arrayOf(arrayOf<String>()::class.java)
            ) as Method
            setExempt.invoke(getRuntime.invoke(null), arrayOf("L"))
        } catch (_: Throwable) {
        }
    }
}
