package com.airdive.agent.agent

import com.airdive.agent.model.AgentAction
import com.airdive.agent.model.AgentTurnResponse
import com.airdive.agent.model.ScreenSnapshot
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/**
 * Parses LLM JSON responses cleanly (tolerating markdown fences or surrounding text)
 * and resolves normalized 0..1000 coordinates or Set-of-Mark element IDs to pixels.
 */
object ActionResponseParser {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    fun parse(rawText: String): Result<AgentTurnResponse> {
        val candidate = extractJsonObject(rawText)
            ?: return Result.failure(IllegalArgumentException("Model did not return valid JSON"))
        return runCatching {
            val root = json.parseToJsonElement(candidate).jsonObject
            // Decode actions one by one: a single malformed action must not discard the whole reply.
            val actions = (root["actions"] as? JsonArray).orEmpty().mapNotNull { element ->
                runCatching { json.decodeFromJsonElement(AgentAction.serializer(), element) }.getOrNull()
            }
            fun text(key: String): String = (root[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
            val turn = AgentTurnResponse(
                thought = text("thought"),
                status = text("status").lowercase().ifEmpty { "continue" },
                spokenReply = text("spoken_reply"),
                overlayNote = text("overlay_note"),
                actions = actions
            )
            require("status" in root || turn.actions.isNotEmpty() || turn.spokenReply.isNotEmpty()) {
                "Model reply had no status, action or answer"
            }
            turn
        }
    }

    /** Returns the first complete top-level JSON object, ignoring fences and any text around it. */
    internal fun extractJsonObject(raw: String): String? {
        var start = raw.indexOf('{')
        while (start >= 0) {
            var depth = 0
            var inString = false
            var escaped = false
            for (i in start until raw.length) {
                val c = raw[i]
                when {
                    escaped -> escaped = false
                    inString && c == '\\' -> escaped = true
                    c == '"' -> inString = !inString
                    inString -> Unit
                    c == '{' -> depth++
                    c == '}' -> if (--depth == 0) {
                        val candidate = raw.substring(start, i + 1)
                        if (runCatching { json.parseToJsonElement(candidate).jsonObject }.isSuccess) return candidate
                        break
                    }
                }
            }
            start = raw.indexOf('{', start + 1)
            // A reply that was cut off never closes its outer object. Do not mistake an inner
            // action object for the reply itself.
            if (depth > 0) return null
        }
        return null
    }

    fun resolvePointPx(
        action: AgentAction,
        snapshot: ScreenSnapshot
    ): Pair<Float, Float>? {
        if (action.elementId != null) {
            val node = snapshot.nodes.firstOrNull { it.id == action.elementId }
            if (node != null) {
                return node.centerX.toFloat() to node.centerY.toFloat()
            }
        }
        val nx = action.x ?: return null
        val ny = action.y ?: return null
        return normalizedToPx(nx, snapshot.width) to normalizedToPx(ny, snapshot.height)
    }

    fun resolveBoundsPx(
        action: AgentAction,
        snapshot: ScreenSnapshot
    ): FloatArray? {
        if (action.elementId != null) {
            val node = snapshot.nodes.firstOrNull { it.id == action.elementId }
            if (node != null) {
                return floatArrayOf(
                    node.left.toFloat(),
                    node.top.toFloat(),
                    node.right.toFloat(),
                    node.bottom.toFloat()
                )
            }
        }
        val nx = action.x ?: return null
        val ny = action.y ?: return null
        val nw = (action.width ?: 180).coerceIn(20, 1000)
        val nh = (action.height ?: 80).coerceIn(20, 1000)
        val cx = normalizedToPx(nx, snapshot.width)
        val cy = normalizedToPx(ny, snapshot.height)
        val halfW = normalizedToPx(nw, snapshot.width) / 2f
        val halfH = normalizedToPx(nh, snapshot.height) / 2f
        return floatArrayOf(
            (cx - halfW).coerceIn(0f, snapshot.width.toFloat()),
            (cy - halfH).coerceIn(0f, snapshot.height.toFloat()),
            (cx + halfW).coerceIn(0f, snapshot.width.toFloat()),
            (cy + halfH).coerceIn(0f, snapshot.height.toFloat())
        )
    }

    fun normalizedToPx(value: Int, dimensionPx: Int): Float {
        return (value.coerceIn(0, 1000) / 1000f) * dimensionPx.coerceAtLeast(1)
    }
}
