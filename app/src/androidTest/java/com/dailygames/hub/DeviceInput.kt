package com.dailygames.hub

import android.app.Activity
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.MotionEvent
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Reliable real-touch injection for emulator / device tests on Android 14+.
 *
 * Headless CI emulators occasionally pop a transient system ANR dialog ("System UI isn't responding")
 * or leave the keyguard/status shade above the test Activity right after cold boot, causing
 * [android.app.Instrumentation.sendPointerSync] (`injectInputEventToTarget`) to throw
 * `IllegalArgumentException: Targeted input event injection ... was not directed at a window owned by uid`.
 */
internal object DeviceInput {
    private val configuredGlobalSettings = AtomicBoolean(false)

    private fun runShellQuietly(cmd: String) {
        runCatching {
            val pfd: ParcelFileDescriptor =
                InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(cmd)
            ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
        }
    }

    private fun dismissSystemOverlays() {
        if (configuredGlobalSettings.compareAndSet(false, true)) {
            runShellQuietly("settings put global hide_error_dialogs 1")
        }
        runCatching {
            val root = InstrumentationRegistry.getInstrumentation().uiAutomation.rootInActiveWindow
            if (root != null) {
                val pkg = root.packageName?.toString().orEmpty()
                if (pkg == "android" || pkg == "com.android.systemui") {
                    for (id in listOf("android:id/aerr_wait", "android:id/aerr_close", "android:id/button1")) {
                        val nodes = root.findAccessibilityNodeInfosByViewId(id)
                        if (!nodes.isNullOrEmpty()) {
                            nodes[0].performAction(AccessibilityNodeInfo.ACTION_CLICK)
                            break
                        }
                    }
                }
            }
        }
        runShellQuietly("wm dismiss-keyguard")
        runShellQuietly("cmd statusbar collapse")
    }

    fun <A : Activity> ensureWindowFocused(scenario: ActivityScenario<A>, timeoutMs: Long = 4_000L): Boolean {
        scenario.onActivity { a ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                a.setShowWhenLocked(true)
                a.setTurnScreenOn(true)
            } else {
                @Suppress("DEPRECATION")
                a.window.addFlags(
                    WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                        WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or
                        WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD
                )
            }
        }
        var focused = false
        scenario.onActivity { a -> focused = a.hasWindowFocus() }
        if (focused) return true

        dismissSystemOverlays()
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            scenario.onActivity { a -> focused = a.hasWindowFocus() }
            if (focused) return true
            SystemClock.sleep(100)
        }
        return focused
    }

    private fun <A : Activity> dispatchToDecor(
        scenario: ActivityScenario<A>,
        downTime: Long,
        eventTime: Long,
        action: Int,
        screenX: Float,
        screenY: Float
    ) {
        scenario.onActivity { a ->
            val decor = a.window.decorView
            val loc = IntArray(2)
            decor.getLocationOnScreen(loc)
            val ev = MotionEvent.obtain(
                downTime,
                eventTime,
                action,
                screenX - loc[0],
                screenY - loc[1],
                0
            )
            try {
                decor.dispatchTouchEvent(ev)
            } finally {
                ev.recycle()
            }
        }
    }

    fun <A : Activity> tapScreen(scenario: ActivityScenario<A>, sx: Float, sy: Float) {
        ensureWindowFocused(scenario)
        val inst = InstrumentationRegistry.getInstrumentation()

        fun trySendPointer(): Boolean {
            val t = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, sx, sy, 0)
            try {
                inst.sendPointerSync(down)
            } catch (_: IllegalArgumentException) {
                return false
            } finally {
                down.recycle()
            }
            val up = MotionEvent.obtain(t, t + 80L, MotionEvent.ACTION_UP, sx, sy, 0)
            try {
                inst.sendPointerSync(up)
            } catch (_: IllegalArgumentException) {
                dispatchToDecor(scenario, t, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, sx, sy)
                return false
            } finally {
                up.recycle()
            }
            return true
        }

        if (!trySendPointer()) {
            dismissSystemOverlays()
            ensureWindowFocused(scenario, 2_000L)
            if (!trySendPointer()) {
                val t = SystemClock.uptimeMillis()
                dispatchToDecor(scenario, t, t, MotionEvent.ACTION_DOWN, sx, sy)
                SystemClock.sleep(40)
                dispatchToDecor(scenario, t, t + 80L, MotionEvent.ACTION_UP, sx, sy)
            }
        }
        inst.waitForIdleSync()
    }

    fun <A : Activity> swipeScreen(
        scenario: ActivityScenario<A>,
        x0: Float,
        x1: Float,
        y: Float,
        steps: Int,
        stepSleepMs: Long,
        syntheticStepDeltaMs: Long? = null
    ) {
        ensureWindowFocused(scenario)
        val inst = InstrumentationRegistry.getInstrumentation()

        fun trySendPointerSwipe(): Boolean {
            val t = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x0, y, 0)
            try {
                inst.sendPointerSync(down)
            } catch (_: IllegalArgumentException) {
                return false
            } finally {
                down.recycle()
            }
            try {
                for (i in 1..steps) {
                    val evTime = if (syntheticStepDeltaMs != null) {
                        t + i * syntheticStepDeltaMs
                    } else {
                        SystemClock.uptimeMillis()
                    }
                    val xi = x0 + (x1 - x0) * i / steps
                    val move = MotionEvent.obtain(t, evTime, MotionEvent.ACTION_MOVE, xi, y, 0)
                    try {
                        inst.sendPointerSync(move)
                    } finally {
                        move.recycle()
                    }
                    Thread.sleep(stepSleepMs)
                }
                val upTime = if (syntheticStepDeltaMs != null) {
                    t + (steps + 1) * syntheticStepDeltaMs
                } else {
                    SystemClock.uptimeMillis()
                }
                val up = MotionEvent.obtain(t, upTime, MotionEvent.ACTION_UP, x1, y, 0)
                try {
                    inst.sendPointerSync(up)
                } finally {
                    up.recycle()
                }
                return true
            } catch (_: IllegalArgumentException) {
                dispatchToDecor(scenario, t, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, x1, y)
                return false
            }
        }

        if (!trySendPointerSwipe()) {
            dismissSystemOverlays()
            ensureWindowFocused(scenario, 2_000L)
            if (!trySendPointerSwipe()) {
                val t = SystemClock.uptimeMillis()
                dispatchToDecor(scenario, t, t, MotionEvent.ACTION_DOWN, x0, y)
                for (i in 1..steps) {
                    val evTime = if (syntheticStepDeltaMs != null) {
                        t + i * syntheticStepDeltaMs
                    } else {
                        SystemClock.uptimeMillis()
                    }
                    val xi = x0 + (x1 - x0) * i / steps
                    dispatchToDecor(scenario, t, evTime, MotionEvent.ACTION_MOVE, xi, y)
                    Thread.sleep(stepSleepMs)
                }
                val upTime = if (syntheticStepDeltaMs != null) {
                    t + (steps + 1) * syntheticStepDeltaMs
                } else {
                    SystemClock.uptimeMillis()
                }
                dispatchToDecor(scenario, t, upTime, MotionEvent.ACTION_UP, x1, y)
            }
        }
        inst.waitForIdleSync()
    }
}
