package com.chiku.ai // Apna exact package name yahan rakhna

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class ChikuAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "ChikuAccessibility"
        var instance: ChikuAccessibilityService? = null
            private set
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var lastScrollDirectionRight = true

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.d(TAG, "ChikuAccessibilityService connected!")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Screen change events yahan future proactive checks ke liye listen kar sakte hain
    }

    override fun onInterrupt() {
        Log.w(TAG, "ChikuAccessibilityService interrupted")
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instance == this) instance = null
    }

    private fun getScreenSize(): Pair<Int, Int> {
        val dm: DisplayMetrics = resources.displayMetrics
        return Pair(dm.widthPixels, dm.heightPixels)
    }

    /**
     * Horizontal swipe (Left <-> Right) apps aur home screens ke liye
     */
    fun swipeHorizontal(swipeToRightPage: Boolean, durationMs: Long = 220L, onDone: ((Boolean) -> Unit)? = null) {
        val (w, h) = getScreenSize()
        val y = h * 0.50f
        // Next page (right side apps) dekhne ke liye finger right-to-left jayegi
        val startX = if (swipeToRightPage) w * 0.85f else w * 0.15f
        val endX = if (swipeToRightPage) w * 0.15f else w * 0.85f

        dispatchSwipe(startX, y, endX, y, durationMs, onDone)
    }

    /**
     * Vertical swipe (fallback ke liye agar koi app drawer vertical ho)
     */
    fun swipeVertical(scrollDown: Boolean, durationMs: Long = 220L, onDone: ((Boolean) -> Unit)? = null) {
        val (w, h) = getScreenSize()
        val x = w * 0.50f
        val startY = if (scrollDown) h * 0.78f else h * 0.22f
        val endY = if (scrollDown) h * 0.22f else h * 0.78f

        dispatchSwipe(x, startY, x, endY, durationMs, onDone)
    }

    private fun dispatchSwipe(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        durationMs: Long,
        onDone: ((Boolean) -> Unit)?
    ) {
        val path = Path().apply {
            moveTo(startX, startY)
            lineTo(endX, endY)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()

        mainHandler.post {
            val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    onDone?.invoke(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    onDone?.invoke(false)
                }
            }, mainHandler)

            if (!dispatched) {
                onDone?.invoke(false)
            }
        }
    }

    /**
     * Smart Search + Self-Correcting Loop:
     * 1. Current screen par app/text dhoondho
     * 2. Na mile to Left-Right horizontal swipe karo
     * 3. Agar screen content change na ho (end aa gaya), to direction flip karo
     * 4. Milte hi click kar do
     */
    fun findAndClickAppSmart(
        targetText: String,
        maxSwipes: Int = 6,
        attempt: Int = 0,
        onResult: (Boolean) -> Unit
    ) {
        val root = rootInActiveWindow
        if (root == null) {
            onResult(false)
            return
        }

        // Step 1: Current screen check karo
        val matchedNode = findNodeByTextOrDesc(root, targetText)
        if (matchedNode != null) {
            val clicked = clickNodeOrParent(matchedNode)
            if (clicked) {
                onResult(true)
                return
            }
        }

        if (attempt >= maxSwipes) {
            onResult(false)
            return
        }

        // Screen snapshot signature (check karne ke liye ki swipe se screen badli ya nahi)
        val beforeSignature = getScreenSignature(root)

        // Step 2: Horizontal swipe pehle (tumhare launcher ke liye)
        swipeHorizontal(lastScrollDirectionRight) { _ ->
            mainHandler.postDelayed({
                val newRoot = rootInActiveWindow
                val afterSignature = if (newRoot != null) getScreenSignature(newRoot) else ""

                // Step 3: Self-correcting — agar screen nahi badli to direction flip karo
                if (afterSignature == beforeSignature) {
                    lastScrollDirectionRight = !lastScrollDirectionRight
                    Log.d(TAG, "Screen end reached, flipping scroll direction to right=$lastScrollDirectionRight")
                }

                findAndClickAppSmart(targetText, maxSwipes, attempt + 1, onResult)
            }, 420L)
        }
    }

    private fun findNodeByTextOrDesc(root: AccessibilityNodeInfo?, query: String): AccessibilityNodeInfo? {
        if (root == null) return null
        val q = query.trim().lowercase()

        val text = root.text?.toString()?.lowercase() ?: ""
        val desc = root.contentDescription?.toString()?.lowercase() ?: ""
        if (text.contains(q) || desc.contains(q)) {
            return root
        }

        for (i in 0 until root.childCount) {
            val found = findNodeByTextOrDesc(root.getChild(i), q)
            if (found != null) return found
        }
        return null
    }

    private fun clickNodeOrParent(node: AccessibilityNodeInfo?): Boolean {
        var current = node
        var depth = 0
        while (current != null && depth < 5) {
            if (current.isClickable) {
                return current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            }
            current = current.parent
            depth++
        }
        return node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false
    }

    private fun getScreenSignature(root: AccessibilityNodeInfo?): String {
        if (root == null) return ""
        val sb = StringBuilder()
        collectLabels(root, sb, 0)
        return sb.toString()
    }

    private fun collectLabels(node: AccessibilityNodeInfo?, sb: StringBuilder, depth: Int) {
        if (node == null || depth > 4 || sb.length > 300) return
        node.text?.let { if (it.isNotBlank()) sb.append(it).append('|') }
        node.contentDescription?.let { if (it.isNotBlank()) sb.append(it).append('|') }
        for (i in 0 until node.childCount) {
            collectLabels(node.getChild(i), sb, depth + 1)
        }
    }

    /**
     * Spatial Awareness:
     * Screen ke saare visible buttons/text/icons ke bounds scan karke
     * aisa khali (x, y) spot return karta hai jahan Chiku baith sake.
     */
    fun findEmptySpot(avatarWidth: Int = 180, avatarHeight: Int = 180): Pair<Int, Int> {
        val (screenW, screenH) = getScreenSize()
        val root = rootInActiveWindow ?: return Pair(screenW - avatarWidth - 32, screenH / 3)

        val occupiedRects = mutableListOf<Rect>()
        collectOccupiedBounds(root, occupiedRects, screenW, screenH)

        // Screen ke safe grid zones (edges ke paas zyada natural lagta hai)
        val topMargin = (screenH * 0.10f).toInt()
        val bottomMargin = (screenH * 0.85f).toInt()
        val stepX = (avatarWidth * 0.7f).toInt().coerceAtLeast(60)
        val stepY = (avatarHeight * 0.7f).toInt().coerceAtLeast(60)

        val candidate = Rect()
        // Right side se check karte hue clean empty jagah dhoondho
        var y = topMargin
        while (y + avatarHeight < bottomMargin) {
            var x = screenW - avatarWidth - 20
            while (x >= 20) {
                candidate.set(x, y, x + avatarWidth, y + avatarHeight)
                val collides = occupiedRects.any { Rect.intersects(it, candidate) }
                if (!collides) {
                    return Pair(x, y)
                }
                x -= stepX
            }
            y += stepY
        }

        // Agar screen poori bhari ho to safe corner default
        return Pair(screenW - avatarWidth - 24, (screenH * 0.22f).toInt())
    }

    private fun collectOccupiedBounds(
        node: AccessibilityNodeInfo?,
        out: MutableList<Rect>,
        screenW: Int,
        screenH: Int
    ) {
        if (node == null) return
        if (node.isVisibleToUser && (node.isClickable || !node.text.isNullOrBlank() || !node.contentDescription.isNullOrBlank())) {
            val r = Rect()
            node.getBoundsInScreen(r)
            // Poore screen ke background container ko ignore karo
            val tooLarge = r.width() > screenW * 0.85 && r.height() > screenH * 0.85
            if (!r.isEmpty && !tooLarge) {
                out.add(r)
            }
        }
        for (i in 0 until node.childCount) {
            collectOccupiedBounds(node.getChild(i), out, screenW, screenH)
        }
    }

    fun findNodeCenter(targetText: String): Pair<Int, Int>? {
        val root = rootInActiveWindow ?: return null
        val node = findNodeByTextOrDesc(root, targetText) ?: return null
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (rect.isEmpty) return null
        return Pair(rect.centerX(), rect.centerY())
    }

    fun performTap(x: Float, y: Float) {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, 60L)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        mainHandler.post {
            dispatchGesture(gesture, null, null)
        }
    }
}
