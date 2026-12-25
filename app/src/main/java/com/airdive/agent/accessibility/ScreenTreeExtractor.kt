package com.airdive.agent.accessibility

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.airdive.agent.model.UiNodeSnapshot

/**
 * Extracts visible, meaningful UI elements from the Android Accessibility node tree
 * and formats them into a compact Set-of-Mark manifest for multimodal LLMs.
 */
object ScreenTreeExtractor {

    private const val MAX_NODES = 90
    private const val MAX_DEPTH = 60
    private const val MAX_ABSORBED_LABELS = 4
    private const val MAX_LABEL = 120

    fun extract(
        root: AccessibilityNodeInfo?,
        screenWidth: Int,
        screenHeight: Int
    ): List<UiNodeSnapshot> {
        if (root == null || screenWidth <= 0 || screenHeight <= 0) return emptyList()

        val candidates = mutableListOf<RawNode>()
        val seenBounds = HashSet<String>()

        fun traverse(node: AccessibilityNodeInfo?, depth: Int, labelAbsorbed: Boolean) {
            if (node == null || depth > MAX_DEPTH) return
            if (!node.isVisibleToUser) return

            val rect = Rect()
            node.getBoundsInScreen(rect)

            val clippedLeft = rect.left.coerceIn(0, screenWidth)
            val clippedTop = rect.top.coerceIn(0, screenHeight)
            val clippedRight = rect.right.coerceIn(0, screenWidth)
            val clippedBottom = rect.bottom.coerceIn(0, screenHeight)
            val w = clippedRight - clippedLeft
            val h = clippedBottom - clippedTop

            var text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val resId = node.viewIdResourceName?.substringAfterLast('/')?.trim().orEmpty()
            val cls = node.className?.toString()?.substringAfterLast('.')?.trim().orEmpty()

            val isInteractive = node.isClickable || node.isEditable || node.isLongClickable || node.isCheckable
            val isScrollable = node.isScrollable

            // Most rows and cards are a clickable box whose words live in child views. Give the box
            // its children's words, so the agent and the safety check both know what it does.
            var absorbsChildLabels = false
            if ((node.isClickable || node.isLongClickable) && text.isEmpty() && desc.isEmpty()) {
                val childLabels = collectPassiveLabels(node)
                val joined = childLabels.joinToString(" · ")
                if (childLabels.size in 1..MAX_ABSORBED_LABELS && joined.length <= MAX_LABEL) {
                    text = joined
                    absorbsChildLabels = true
                }
            }
            val hasLabel = text.isNotEmpty() || desc.isNotEmpty()
            val alreadyInParent = labelAbsorbed && !isInteractive && !isScrollable

            if (!alreadyInParent && w >= 14 && h >= 14 && (isInteractive || hasLabel || isScrollable)) {
                // Skip full-screen container wrappers unless they carry actual text/editability
                val coversWholeScreen = w > screenWidth * 0.94 && h > screenHeight * 0.88
                if (!coversWholeScreen || node.isEditable || (hasLabel && !isScrollable)) {
                    val dedupeKey = "${clippedLeft / 8},${clippedTop / 8},${clippedRight / 8},${clippedBottom / 8}|$text|$desc|$isInteractive"
                    if (seenBounds.add(dedupeKey)) {
                        candidates.add(
                            RawNode(
                                text = text.take(MAX_LABEL),
                                contentDescription = desc.take(MAX_LABEL),
                                className = cls,
                                resourceId = resId.take(40),
                                left = clippedLeft,
                                top = clippedTop,
                                right = clippedRight,
                                bottom = clippedBottom,
                                isClickable = node.isClickable || node.isLongClickable,
                                isEditable = node.isEditable,
                                isScrollable = isScrollable,
                                isChecked = if (node.isCheckable) node.isChecked else null,
                                isPassword = node.isPassword,
                                priority = computePriority(isInteractive, node.isEditable, hasLabel, isScrollable)
                            )
                        )
                    }
                }
            }

            val count = node.childCount
            for (i in 0 until count) {
                val child = node.getChild(i)
                if (child != null) {
                    try {
                        traverse(child, depth + 1, labelAbsorbed || absorbsChildLabels)
                    } finally {
                        child.recycle()
                    }
                }
            }
        }

        traverse(root, 0, labelAbsorbed = false)

        return candidates
            .sortedWith(compareByDescending<RawNode> { it.priority }.thenBy { it.top }.thenBy { it.left })
            .take(MAX_NODES)
            .sortedWith(compareBy<RawNode> { it.top / 40 }.thenBy { it.left })
            .mapIndexed { index, raw ->
                UiNodeSnapshot(
                    id = index + 1,
                    text = raw.text,
                    contentDescription = raw.contentDescription,
                    className = raw.className,
                    resourceId = raw.resourceId,
                    left = raw.left,
                    top = raw.top,
                    right = raw.right,
                    bottom = raw.bottom,
                    isClickable = raw.isClickable,
                    isEditable = raw.isEditable,
                    isScrollable = raw.isScrollable,
                    isChecked = raw.isChecked,
                    isPassword = raw.isPassword
                )
            }
    }

    /** Labels of descendants that cannot be tapped themselves. */
    private fun collectPassiveLabels(parent: AccessibilityNodeInfo, depth: Int = 0): List<String> {
        if (depth > 6) return emptyList()
        val labels = mutableListOf<String>()
        for (i in 0 until parent.childCount) {
            val child = parent.getChild(i) ?: continue
            if (child.isVisibleToUser && !child.isClickable && !child.isEditable && !child.isCheckable) {
                val own = child.text?.toString()?.trim().orEmpty()
                    .ifEmpty { child.contentDescription?.toString()?.trim().orEmpty() }
                if (own.isNotEmpty()) labels.add(own)
                labels.addAll(collectPassiveLabels(child, depth + 1))
            }
            if (labels.size > MAX_ABSORBED_LABELS) return labels
        }
        return labels.distinct()
    }

    private fun computePriority(
        isInteractive: Boolean,
        isEditable: Boolean,
        hasLabel: Boolean,
        isScrollable: Boolean
    ): Int {
        var score = 0
        if (isEditable) score += 50
        if (isInteractive) score += 30
        if (hasLabel) score += 20
        if (isScrollable) score += 5
        return score
    }

    /**
     * Converts extracted UI nodes to a compact, token-efficient manifest with 0..1000 normalized coords.
     */
    fun formatManifest(
        nodes: List<UiNodeSnapshot>,
        screenWidth: Int,
        screenHeight: Int,
        packageName: String
    ): String {
        val sb = StringBuilder()
        sb.appendLine("Active app package: ${packageName.ifBlank { "unknown" }}")
        sb.appendLine("Screen: ${screenWidth}x${screenHeight} (coordinates normalized 0..1000)")
        if (nodes.isEmpty()) {
            sb.appendLine("UI elements: none exposed by accessibility tree — use visual coordinates (x, y in 0..1000).")
            return sb.toString()
        }
        sb.appendLine("Interactive & visible UI elements:")
        for (node in nodes) {
            val nx = ((node.centerX.toFloat() / screenWidth.coerceAtLeast(1)) * 1000f).toInt().coerceIn(0, 1000)
            val ny = ((node.centerY.toFloat() / screenHeight.coerceAtLeast(1)) * 1000f).toInt().coerceIn(0, 1000)
            val flags = buildList {
                if (node.isEditable) add("input")
                if (node.isPassword) add("password")
                if (node.isClickable) add("tap")
                if (node.isScrollable) add("scroll")
                if (node.isChecked != null) add(if (node.isChecked) "checked" else "unchecked")
            }.joinToString(",")
            val label = node.displayLabel().replace("\n", " ")
            sb.append("[${node.id}] ")
            if (label.isNotEmpty()) sb.append("\"$label\" ")
            if (node.className.isNotEmpty()) sb.append("(${node.className}) ")
            if (flags.isNotEmpty()) sb.append("{$flags} ")
            sb.append("@($nx,$ny)")
            sb.appendLine()
        }
        return sb.toString()
    }

    private data class RawNode(
        val text: String,
        val contentDescription: String,
        val className: String,
        val resourceId: String,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val isClickable: Boolean,
        val isEditable: Boolean,
        val isScrollable: Boolean,
        val isChecked: Boolean?,
        val isPassword: Boolean,
        val priority: Int
    )
}
