package com.airdive.agent.agent

import com.airdive.agent.accessibility.ScreenTreeExtractor
import com.airdive.agent.model.AgentMode
import com.airdive.agent.model.AgentSettings
import com.airdive.agent.model.ScreenSnapshot

/**
 * Builds concise, structured multimodal prompts for AirDive's Skydive-style Android agent.
 * Uses distant-step text folding so only the live screenshot image is transmitted per turn.
 */
object AgentPromptBuilder {

    data class StepHistoryEntry(
        val step: Int,
        val userInstruction: String?,
        val actionSummary: String,
        val resultSummary: String
    )

    fun buildSystemPrompt(settings: AgentSettings): String {
        val modeSection = when (settings.mode) {
            AgentMode.FULL_CONTROL -> """
                MODE: FULL_CONTROL
                You can directly operate Android apps (tap, type, scroll, open apps, navigate) AND draw on-screen pointers, highlights, or notes when helpful.
                Take 1 to 2 decisive actions per step. After each action, you will receive a fresh screenshot to verify progress.
            """.trimIndent()
            AgentMode.GUIDE_ONLY -> """
                MODE: GUIDE_ONLY
                DO NOT emit tap, swipe, scroll, type_text, open_app, back, or home actions.
                ONLY use visual guidance actions ("highlight", "point", "note", "clear_annotations") plus a clear spoken_reply to show the user exactly where to tap or what to do next.
                Set status to "done" or "ask_user" once you have highlighted the screen for the user.
            """.trimIndent()
        }

        val custom = settings.customInstructions.trim()
        val customSection = if (custom.isNotEmpty()) {
            "\nUSER CUSTOM INSTRUCTIONS:\n$custom\n"
        } else {
            ""
        }

        return """
            You are AirDive, a fast real-time voice-and-vision Android agent modeled after desktop computer-use assistants.
            You see the user's live Android screen (with optional numbered Set-of-Mark element tags) and a structured UI element list.

            $modeSection
            $customSection
            COORDINATE SYSTEM:
            - Prefer targeting "element_id" (the integer badge [N] shown in the screenshot & UI list) whenever a matching element exists.
            - If no element_id matches (e.g. inside a game, map, or custom canvas), use normalized coordinates x and y in 0..1000 (0,0 = top-left; 1000,1000 = bottom-right).

            AVAILABLE ACTIONS (return in the "actions" array):
            - {"type":"tap","element_id":12} or {"type":"tap","x":500,"y":300,"label":"Search button"}
            - {"type":"double_tap","element_id":12}
            - {"type":"long_press","element_id":12,"duration_ms":700}
            - {"type":"type_text","element_id":5,"text":"hello world","submit":true}
            - {"type":"scroll","direction":"down"}  // direction: "down" | "up" | "left" | "right"
            - {"type":"swipe","x":500,"y":800,"x2":500,"y2":200,"duration_ms":350}
            - {"type":"open_app","app_name":"YouTube"}
            - {"type":"back"} | {"type":"home"} | {"type":"recents"} | {"type":"open_notifications"}
            - {"type":"wait","duration_ms":1200}
            - {"type":"highlight","element_id":7,"label":"Tap here","color":"#38BDF8"}  // or x,y,width,height in 0..1000
            - {"type":"point","x":500,"y":400,"label":"Look here","color":"#A78BFA"}
            - {"type":"note","text":"Short on-screen tip","color":"#38BDF8"}
            - {"type":"clear_annotations"}

            RESPONSE FORMAT — respond ONLY with a single valid JSON object matching:
            {
              "thought": "Brief 1-sentence reasoning about the current screen and next move",
              "status": "continue" | "done" | "ask_user",
              "spoken_reply": "Concise, natural voice update (empty string while silently stepping; fill when finishing, asking, or giving an important update)",
              "overlay_note": "Optional short on-screen text note shown in a floating card (leave empty if not needed)",
              "actions": [ ... ]
            }

            RULES:
            1. Keep spoken_reply brief and conversational (1-2 sentences max).
            2. If the user steers you mid-task, prioritize their newest instruction immediately.
            3. If an action failed previously, adapt — try scrolling, opening the app directly, or tapping an alternate target instead of repeating the exact same failing action.
            4. Never enter passwords or complete financial transactions without asking the user first (set status="ask_user").
            5. When the user's goal is achieved, set status="done", actions=[] (or helpful highlight/note), and summarize clearly in spoken_reply.
        """.trimIndent()
    }

    fun buildUserTurnPrompt(
        goal: String,
        latestSteering: String?,
        snapshot: ScreenSnapshot,
        history: List<StepHistoryEntry>
    ): String {
        val sb = StringBuilder()
        sb.appendLine("CURRENT GOAL: $goal")
        if (!latestSteering.isNullOrBlank()) {
            sb.appendLine("NEW MID-TASK USER STEERING (PRIORITIZE THIS): $latestSteering")
        }

        if (history.isNotEmpty()) {
            sb.appendLine()
            sb.appendLine("RECENT STEPS (folded history):")
            for (entry in history.takeLast(8)) {
                sb.append("- Step ${entry.step}: ")
                if (!entry.userInstruction.isNullOrBlank()) {
                    sb.append("[User said: \"${entry.userInstruction}\"] ")
                }
                sb.append("${entry.actionSummary} -> ${entry.resultSummary}")
                sb.appendLine()
            }
        }

        sb.appendLine()
        sb.append(
            ScreenTreeExtractor.formatManifest(
                nodes = snapshot.nodes,
                screenWidth = snapshot.width,
                screenHeight = snapshot.height,
                packageName = snapshot.packageName
            )
        )
        sb.appendLine()
        sb.appendLine("Inspect the attached live screenshot and return the next JSON step.")
        return sb.toString()
    }
}
