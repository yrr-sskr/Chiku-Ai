package com.chiku.ai

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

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
        // Screen updates yahan se live track ho sakte hain
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    // Screen par kisi bhi text/app/button ka exact (X, Y) coordinate dhoondhta hai
    fun findNodeCenter(targetText: String): Pair<Int, Int>? {
        val root = rootInActiveWindow ?: return null
        val query = targetText.trim().lowercase()
        if (query.isEmpty()) return null
        return searchRecursive(root, query)
    }

    private fun searchRecursive(node: AccessibilityNodeInfo?, query: String): Pair<Int, Int>? {
        if (node == null) return null

        val text = node.text?.toString()?.lowercase().orEmpty()
        val desc = node.contentDescription?.toString()?.lowercase().orEmpty()

        if ((text.contains(query) || desc.contains(query)) && node.isVisibleToUser) {
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.width() > 0 && rect.height() > 0) {
                return Pair(rect.centerX(), rect.centerY())
            }
        }

        for (i in 0 until node.childCount) {
            val hit = searchRecursive(node.getChild(i), query)
            if (hit != null) return hit
        }
        return null
    }

    // Backup non-root tap
    fun performTap(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        dispatchGesture(gesture, null, null)
    }
}
