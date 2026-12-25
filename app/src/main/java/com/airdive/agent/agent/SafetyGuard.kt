package com.airdive.agent.agent

import com.airdive.agent.model.AgentAction
import com.airdive.agent.model.ScreenSnapshot

/**
 * Evaluates agent actions for high-risk financial, destructive, or outbound actions,
 * and recognizes verbal mid-task stop commands.
 */
object SafetyGuard {

    private val stopPhrases = setOf(
        "stop",
        "cancel",
        "abort",
        "stop now",
        "cancel that",
        "pause",
        "hold on",
        "never mind",
        "nevermind",
        "quit"
    )

    private val sensitiveKeywords = listOf(
        "pay now",
        "pay ",
        "checkout",
        "place order",
        "confirm order",
        "buy now",
        "purchase",
        "transfer",
        "send money",
        "upi",
        "submit payment",
        "delete",
        "remove account",
        "erase",
        "factory reset",
        "uninstall",
        "format"
    )

    fun isStopCommand(utterance: String): Boolean {
        val clean = utterance.trim().lowercase().replace(Regex("[.!?]+$"), "")
        return clean in stopPhrases
    }

    /**
     * Returns a human-readable safety reason if the action should be confirmed before execution,
     * or null if it is safe to run automatically.
     */
    fun checkSensitiveAction(action: AgentAction, snapshot: ScreenSnapshot): String? {
        val type = action.type.lowercase()
        if (type !in setOf("tap", "tap_element", "double_tap", "long_press", "type_text")) {
            return null
        }

        val targetNode = when {
            action.elementId != null -> snapshot.nodes.firstOrNull { it.id == action.elementId }
            action.x != null && action.y != null -> {
                val px = (action.x / 1000f * snapshot.width).toInt()
                val py = (action.y / 1000f * snapshot.height).toInt()
                snapshot.nodes.firstOrNull { px in it.left..it.right && py in it.top..it.bottom }
            }
            else -> null
        }

        val haystack = buildString {
            append(targetNode?.text.orEmpty())
            append(' ')
            append(targetNode?.contentDescription.orEmpty())
            append(' ')
            append(action.label.orEmpty())
        }.lowercase()

        val matched = sensitiveKeywords.firstOrNull { keyword ->
            haystack.contains(keyword)
        }
        if (matched != null) {
            return "Matches sensitive action: \"${matched.trim()}\""
        }

        // Exact "pay" button check
        if (targetNode?.displayLabel()?.trim()?.equals("pay", ignoreCase = true) == true) {
            return "Payment button detected"
        }

        return null
    }
}
