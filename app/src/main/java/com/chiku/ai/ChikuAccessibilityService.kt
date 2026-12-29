package com.chiku.ai

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent

class ChikuAccessibilityService : AccessibilityService() {

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Screen events yahan milenge (future AI screen reading ke liye)
    }

    override fun onInterrupt() {
        // Service interrupt handle
    }
}
