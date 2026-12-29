package com.chiku.ai

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.util.Locale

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
        // Screen events handled on-demand via rootInActiveWindow / windows
    }

    override fun onInterrupt() {
        // Required override
    }

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    fun performHome(): Boolean = safeGlobalAction(GLOBAL_ACTION_HOME)
    fun performBack(): Boolean = safeGlobalAction(GLOBAL_ACTION_BACK)
    fun performRecents(): Boolean = safeGlobalAction(GLOBAL_ACTION_RECENTS)
    fun performNotifications(): Boolean = safeGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
    fun performQuickSettings(): Boolean = safeGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
    fun performPowerDialog(): Boolean = safeGlobalAction(GLOBAL_ACTION_POWER_DIALOG)
    fun performSplitScreen(): Boolean = safeGlobalAction(GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN)

    fun performScreenshot(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            safeGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
        } else {
            false
        }
    }

    fun performLockScreen(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            safeGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        } else {
            false
        }
    }

    private fun safeGlobalAction(action: Int): Boolean {
        return try {
            performGlobalAction(action)
        } catch (_: Exception) {
            false
        }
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
        } catch (_: Exception) {
            false
        }
    }

    fun tapAt(x: Float, y: Float): Boolean {
        return try {
            val path = Path().apply {
                moveTo(x, y)
                lineTo(x + 1f, y + 1f)
            }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 80L)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()
            dispatchGesture(gesture, null, null)
        } catch (_: Exception) {
            false
        }
    }

    fun clickTextOnScreen(target: String): Boolean {
        val needle = target.trim().lowercase(Locale.getDefault())
        if (needle.isEmpty()) return false
        val root = getActiveAppRoot() ?: return false

        val directMatches = try {
            root.findAccessibilityNodeInfosByText(target.trim())
        } catch (_: Exception) {
            null
        }
        if (!directMatches.isNullOrEmpty()) {
            for (node in directMatches) {
                if (clickSelfOrParent(node)) return true
            }
        }

        val fallback = findNodeByTextOrDesc(root, needle)
        return if (fallback != null) clickSelfOrParent(fallback) else false
    }

    fun typeTextOnScreen(textToType: String): Boolean {
        val root = getActiveAppRoot() ?: return false
        var target: AccessibilityNodeInfo? = try {
            root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        } catch (_: Exception) {
            null
        }
        if (target == null || !target.isEditable) {
            target = findEditableNode(root)
        }
        if (target == null) return false

        return try {
            target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, textToType)
            }
            target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (_: Exception) {
            false
        }
    }

    fun readScreenText(maxChars: Int = 1200): String {
        val root = getActiveAppRoot() ?: return ""
        val sb = StringBuilder()
        collectVisibleText(root, sb, maxChars)
        return sb.toString().trim()
    }

    private fun getActiveAppRoot(): AccessibilityNodeInfo? {
        val direct = try {
            rootInActiveWindow
        } catch (_: Exception) {
            null
        }
        if (direct != null && direct.packageName?.toString() != packageName) {
            return direct
        }
        return try {
            val winList = windows
            if (winList != null) {
                for (win in winList) {
                    val winRoot = win.root ?: continue
                    if (win.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                        winRoot.packageName?.toString() != packageName
                    ) {
                        return winRoot
                    }
                }
            }
            direct
        } catch (_: Exception) {
            direct
        }
    }

    private fun findNodeByTextOrDesc(node: AccessibilityNodeInfo?, needle: String): AccessibilityNodeInfo? {
        if (node == null) return null
        val txt = node.text?.toString()?.lowercase(Locale.getDefault()).orEmpty()
        val desc = node.contentDescription?.toString()?.lowercase(Locale.getDefault()).orEmpty()
        if ((txt.contains(needle) || desc.contains(needle)) && node.isVisibleToUser) {
            return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val match = findNodeByTextOrDesc(child, needle)
            if (match != null) return match
        }
        return null
    }

    private fun findEditableNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && node.isVisibleToUser) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val match = findEditableNode(child)
            if (match != null) return match
        }
        return null
    }

    private fun clickSelfOrParent(startNode: AccessibilityNodeInfo): Boolean {
        var current: AccessibilityNodeInfo? = startNode
        var depth = 0
        while (current != null && depth < 6) {
            if (current.isClickable && current.isEnabled) {
                if (current.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    return true
                }
            }
            current = current.parent
            depth++
        }
        val rect = Rect()
        startNode.getBoundsInScreen(rect)
        return if (!rect.isEmpty && rect.centerX() > 0 && rect.centerY() > 0) {
            tapAt(rect.centerX().toFloat(), rect.centerY().toFloat())
        } else {
            false
        }
    }

    private fun collectVisibleText(node: AccessibilityNodeInfo?, sb: StringBuilder, maxChars: Int) {
        if (node == null || sb.length >= maxChars) return
        if (node.isVisibleToUser) {
            val text = node.text?.toString()?.trim()
            val desc = node.contentDescription?.toString()?.trim()
            val piece = when {
                !text.isNullOrEmpty() -> text
                !desc.isNullOrEmpty() -> desc
                else -> null
            }
            if (piece != null && piece.length > 1) {
                if (sb.isNotEmpty()) sb.append(" | ")
                sb.append(piece)
            }
        }
        for (i in 0 until node.childCount) {
            if (sb.length >= maxChars) break
            collectVisibleText(node.getChild(i), sb, maxChars)
        }
    }
}
