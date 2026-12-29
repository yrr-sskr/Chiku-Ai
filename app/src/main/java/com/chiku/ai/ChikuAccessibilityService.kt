package com.chiku.ai

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent

class ChikuAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: ChikuAccessibilityService? = null
            private set
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Future screen reading features ke liye
    }

    override fun onInterrupt() {
        // Required override
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    fun performHome(): Boolean = try {
        performGlobalAction(GLOBAL_ACTION_HOME)
    } catch (e: Exception) {
        false
    }

    fun performBack(): Boolean = try {
        performGlobalAction(GLOBAL_ACTION_BACK)
    } catch (e: Exception) {
        false
    }

    fun performRecents(): Boolean = try {
        performGlobalAction(GLOBAL_ACTION_RECENTS)
    } catch (e: Exception) {
        false
    }

    fun performNotifications(): Boolean = try {
        performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
    } catch (e: Exception) {
        false
    }

    fun scrollScreen(forward: Boolean): Boolean {
        return try {
            val metrics = resources.displayMetrics
            val centerX = metrics.widthPixels * 0.5f
            val startY = if (forward) metrics.heightPixels * 0.72f else metrics.heightPixels * 0.30f
            val endY = if (forward) metrics.heightPixels * 0.28f else metrics.heightPixels * 0.72f

            val path = Path().apply {
                moveTo(centerX, startY)
                lineTo(centerX, endY)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 320L)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            dispatchGesture(gesture, null, null)
        } catch (e: Exception) {
            false
        }
    }
}
