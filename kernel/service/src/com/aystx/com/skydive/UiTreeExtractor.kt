package com.aystx.com.skydive

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Extracts visible clickable/editable/scrollable UI elements from AccessibilityService
 * into a compact numbered list + exact screen Rect map so the LLM picks IDs instead of guessing pixels.
 */
internal object UiTreeExtractor {
    data class Snapshot(
        val appPackage: String,
        val summary: String,
        val boundsById: Map<Int, Rect>,
        val interactiveCount: Int,
    )

    private const val MAX_ELEMENTS = 60

    fun capture(ax: SkydiveWindows, screen: Rect): Snapshot {
        val root = runCatching { ax.rootInActiveWindow }.getOrNull()
            ?: return Snapshot("unknown", "(No accessible UI tree - use screenshot)", emptyMap(), 0)

        val pkg = root.packageName?.toString().orEmpty()
        val lines = StringBuilder()
        val boundsMap = LinkedHashMap<Int, Rect>()
        var nextId = 1

        fun walk(node: AccessibilityNodeInfo?, depth: Int) {
            if (node == null || nextId > MAX_ELEMENTS || depth > 24) return
            if (!node.isVisibleToUser) return

            val rect = Rect()
            node.getBoundsInScreen(rect)
            val inside = rect.width() > 8 && rect.height() > 8 && Rect.intersects(rect, screen)

            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val label = when {
                text.isNotEmpty() && desc.isNotEmpty() && text != desc -> "$text ($desc)"
                text.isNotEmpty() -> text
                desc.isNotEmpty() -> desc
                else -> ""
            }.replace('\n', ' ').take(60)

            val interactive = node.isClickable || node.isEditable || node.isCheckable || node.isScrollable
            if (inside && (interactive || (label.isNotEmpty() && node.childCount == 0))) {
                val role = when {
                    node.isEditable -> "edit"
                    node.isCheckable -> if (node.isChecked) "checked" else "unchecked"
                    node.isClickable -> "btn"
                    node.isScrollable -> "scroll"
                    else -> "text"
                }
                if (interactive || label.isNotEmpty()) {
                    val id = nextId++
                    boundsMap[id] = Rect(rect)
                    val shown = if (label.isNotEmpty()) "\"$label\"" else node.className?.toString()?.substringAfterLast('.').orEmpty()
                    lines.append("[$id] $role $shown (${rect.centerX()},${rect.centerY()})\n")
                }
            }

            for (i in 0 until node.childCount) {
                val child = node.getChild(i)
                if (child != null) walk(child, depth + 1)
            }
        }

        walk(root, 0)
        val count = boundsMap.size
        val summary = if (count == 0) "(Empty UI tree)" else "App: $pkg\n$lines"
        return Snapshot(pkg, summary, boundsMap, count)
    }
}
