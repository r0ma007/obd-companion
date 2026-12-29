package com.roman.obdcompanion

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream

/**
 * Renders key screens to PNG files (app/build/screen-renders/) so the
 * UI can be reviewed visually on the build machine — clipped RTL
 * labels, disabled primaries, hierarchy — without a phone or car.
 * The PNGs are the deliverable; the assertions only guard against a
 * blank render silently passing.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xxhdpi")
class ScreenRenderTest {

    private fun render(activity: android.app.Activity, name: String) {
        val root = activity.window.decorView
        val w = 1080; val h = 2400
        root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, w, h)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bmp))
        val dir = File("build/screen-renders").apply { mkdirs() }
        FileOutputStream(File(dir, "$name.png")).use {
            bmp.compress(Bitmap.CompressFormat.PNG, 100, it)
        }
        // Non-blank: more than a handful of distinct colors.
        val colors = HashSet<Int>()
        var y = 0
        while (y < h) { var x = 0
            while (x < w) { colors += bmp.getPixel(x, y); x += 37 }
            y += 37 }
        assertTrue("$name rendered blank (${colors.size} colors)", colors.size > 8)
    }

    @Test fun mainScreenDisconnected() {
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        render(c.get(), "main-disconnected")
    }

    @Test fun mainFullTankLastKnown() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        app.getSharedPreferences("profile", android.content.Context.MODE_PRIVATE)
            .edit()
            .putString("adapterMac", "00:11:22:33:44:55")
            .putString("adapterName", "OBDII")
            .putBoolean("autoStartOnBt", false)
            .putFloat("lastFuelLiters", 47.2f)
            .putFloat("lastOdometerKm", 41348f)
            .putLong("lastKnownAt", System.currentTimeMillis() - 12 * 60_000)
            .commit()
        val c = Robolectric.buildActivity(MainActivity::class.java).setup()
        render(c.get(), "main-full-tank")
    }

    @Test fun statusTabCarIllustration() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        app.getSharedPreferences("profile", android.content.Context.MODE_PRIVATE)
            .edit()
            .putString("adapterMac", "00:11:22:33:44:55")
            .putBoolean("autoStartOnBt", false)
            .putFloat("lastFuelLiters", 39.0f)
            .putFloat("lastOdometerKm", 41398f)
            .putLong("lastKnownAt", System.currentTimeMillis() - 5 * 60_000)
            .putFloat("lastOilTempC", 53f)
            .putFloat("lastInsideTempC", 21.0f)
            .putFloat("lastOutsideTempC", 16.5f)
            .putLong("lastStatusAt", System.currentTimeMillis() - 5 * 60_000)
            .commit()
        // Cluster-validated values 2026-12-28 (FL/FR/RR/RL).
        LiveState.tpmsWheels = listOf(
            TpmsWheel("קדמי שמאלי", 32.4, 18), TpmsWheel("קדמי ימני", 31.6, 18),
            TpmsWheel("אחורי ימני", 32.2, 17), TpmsWheel("אחורי שמאלי", 32.2, 17))
        LiveState.connected = true
        try {
            val c = Robolectric.buildActivity(MainActivity::class.java).setup()
            val a = c.get()
            fun findButton(v: android.view.View, text: String): android.widget.Button? {
                if (v is android.widget.Button && v.text.toString() == text) return v
                if (v is android.view.ViewGroup) for (i in 0 until v.childCount)
                    findButton(v.getChildAt(i), text)?.let { return it }
                return null
            }
            val tab = findButton(a.window.decorView, "סטטוס")
            assertTrue("status tab button exists", tab != null)
            tab!!.performClick()
            render(a, "status-car")
        } finally {
            LiveState.tpmsWheels = null
            LiveState.connected = false
        }
    }

    @Test fun statusTabDashboard() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        app.getSharedPreferences("profile", android.content.Context.MODE_PRIVATE)
            .edit()
            .putString("adapterMac", "00:11:22:33:44:55")
            .putBoolean("autoStartOnBt", false)
            .putFloat("lastFuelLiters", 39.0f)
            .putFloat("lastOdometerKm", 41399f)
            .putLong("lastKnownAt", System.currentTimeMillis() - 60_000)
            .putFloat("lastOilTempC", 58f)
            .putFloat("lastInsideTempC", 21.5f)
            .putFloat("lastOutsideTempC", 16.0f)
            .putLong("lastStatusAt", System.currentTimeMillis() - 60_000)
            .putString("lastDashboard",
                "voltage=14.20;coolant=88.00;intake=24.00;throttle=12.00;" +
                "map=151.00;baro=101.00;ambient=16.00;load=31.00")
            .putLong("lastDashboardAt", System.currentTimeMillis() - 60_000)
            .commit()
        LiveState.tpmsWheels = listOf(
            TpmsWheel("קדמי שמאלי", 32.4, 16), TpmsWheel("קדמי ימני", 31.6, 15),
            TpmsWheel("אחורי ימני", 32.2, 14), TpmsWheel("אחורי שמאלי", 32.2, 14))
        LiveState.connected = true
        LiveState.rpm = 800.0; LiveState.speedKmh = 0.0
        LiveState.voltage = 14.2; LiveState.coolantC = 88.0
        LiveState.intakeC = 24.0; LiveState.throttlePct = 12.0
        LiveState.mapKpa = 151.0; LiveState.baroKpa = 101.0
        LiveState.ambientC = 16.0; LiveState.engineLoadPct = 31.0
        LiveState.fuelRateLh = 0.8
        try {
            val c = Robolectric.buildActivity(MainActivity::class.java).setup()
            val a = c.get()
            fun findButton(v: android.view.View, text: String): android.widget.Button? {
                if (v is android.widget.Button && v.text.toString() == text) return v
                if (v is android.view.ViewGroup) for (i in 0 until v.childCount)
                    findButton(v.getChildAt(i), text)?.let { return it }
                return null
            }
            findButton(a.window.decorView, "סטטוס")!!.performClick()
            // Tall canvas so dashboard cards below the car render too.
            val root = a.window.decorView
            val w = 1080; val h = 4600
            root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, w, h)
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            root.draw(Canvas(bmp))
            val dir = java.io.File("build/screen-renders").apply { mkdirs() }
            java.io.FileOutputStream(java.io.File(dir, "status-dashboard.png")).use {
                bmp.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            val colors = HashSet<Int>()
            var y = 0
            while (y < h) { var x = 0
                while (x < w) { colors += bmp.getPixel(x, y); x += 37 }
                y += 37 }
            assertTrue("dashboard rendered blank", colors.size > 8)
        } finally {
            LiveState.tpmsWheels = null
            LiveState.connected = false
            LiveState.rpm = null; LiveState.speedKmh = null
            LiveState.voltage = null; LiveState.coolantC = null
            LiveState.intakeC = null; LiveState.throttlePct = null
            LiveState.mapKpa = null; LiveState.baroKpa = null
            LiveState.ambientC = null; LiveState.engineLoadPct = null
            LiveState.fuelRateLh = null
        }
    }

    @Test fun explorerFirstStep() {
        val c = Robolectric.buildActivity(ExplorerActivity::class.java).setup()
        render(c.get(), "explorer-step1")
    }

    @Test fun experimentalListGrouped() {
        val app = org.robolectric.RuntimeEnvironment.getApplication()
        app.getSharedPreferences("profile", android.content.Context.MODE_PRIVATE)
            .edit().putBoolean("autoStartOnBt", false).commit()
        // Realistic mix: decoded, raw-only, no-response.
        LiveState.statusValues = StatusPids.experimental.associate { c ->
            c.label to when {
                c.command in listOf("2201A0", "2101", "22BC10") -> "אין תשובה"
                c.command == "2201A4" -> "הילוך 1→1 · מצמד 128/114°C · FF FF"
                c.command == "22BC06" -> "בלם לחוץ · B4 80 00 00 2D"
                else -> "ערך לדוגמה · 01 23 45 67 89 AB CD EF"
            }
        }
        LiveState.connected = true
        try {
            val c = Robolectric.buildActivity(MainActivity::class.java).setup()
            val a = c.get()
            fun find(v: android.view.View, pred: (String) -> Boolean):
                android.view.View? {
                if (v is android.widget.TextView && pred(v.text.toString()))
                    return v
                if (v is android.view.ViewGroup) for (i in 0 until v.childCount)
                    find(v.getChildAt(i), pred)?.let { return it }
                return null
            }
            find(a.window.decorView) { it == "סטטוס" }!!.performClick()
            find(a.window.decorView) { it.startsWith("ניסיוני") }!!
                .performClick()
            org.robolectric.Shadows.shadowOf(
                android.os.Looper.getMainLooper()).idle()
            render(a, "experimental-collapsed")
            find(a.window.decorView) { it.startsWith("גיר ·") }!!
                .performClick()
            org.robolectric.Shadows.shadowOf(
                android.os.Looper.getMainLooper()).idle()
            render(a, "experimental-gear-open")
        } finally {
            LiveState.statusValues = emptyMap()
            LiveState.connected = false
        }
    }
}
