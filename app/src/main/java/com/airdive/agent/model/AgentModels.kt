package com.airdive.agent.model

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.nullable
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.math.roundToInt

enum class ProviderType(val label: String) {
    GEMINI("Google Gemini (Free AI Studio / Pro)"),
    OPENAI_COMPATIBLE("OpenAI-Compatible (OpenRouter / Groq / Ollama)")
}

enum class AgentMode(val label: String, val shortLabel: String) {
    FULL_CONTROL("Full Skydive Control", "Auto-Act"),
    GUIDE_ONLY("On-Screen Guidance Only", "Guide Only")
}

enum class SpeedPreset(
    val label: String,
    /** Longest wait for the screen to settle after an action. */
    val stepDelayMs: Long,
    val maxCallsPerMinute: Int,
    val jpegQuality: Int,
    val maxImageDimension: Int
) {
    TURBO(
        label = "Turbo (Paid / High RPM)",
        stepDelayMs = 600L,
        maxCallsPerMinute = 120,
        jpegQuality = 72,
        maxImageDimension = 1080
    ),
    BALANCED(
        label = "Balanced (Flash-Lite Free)",
        stepDelayMs = 1200L,
        maxCallsPerMinute = 20,
        jpegQuality = 68,
        maxImageDimension = 960
    ),
    FREE_TIER_SAFE(
        label = "Free-Tier Safe (5 RPM)",
        stepDelayMs = 1500L,
        maxCallsPerMinute = 5,
        jpegQuality = 65,
        maxImageDimension = 860
    )
}

data class ModelPreset(
    val id: String,
    val displayName: String,
    val badge: String,
    val description: String
)

object GeminiPresets {
    val models = listOf(
        ModelPreset(
            id = "gemini-3.5-flash-lite",
            displayName = "Gemini 3.5 Flash-Lite",
            badge = "FREE · FASTEST",
            description = "Highest free-tier RPM (~15 RPM). Best for rapid multi-step tapping & steering."
        ),
        ModelPreset(
            id = "gemini-3.8-flash",
            displayName = "Gemini 3.8 Flash",
            badge = "FREE · SMART",
            description = "Stronger visual & multi-app reasoning on AI Studio free tier (~5 RPM)."
        ),
        ModelPreset(
            id = "gemini-3.6-flash",
            displayName = "Gemini 3.6 Flash",
            badge = "FREE",
            description = "Reliable free-tier fallback model for everyday screen tasks."
        ),
        ModelPreset(
            id = "gemini-helium",
            displayName = "Gemini Helium",
            badge = "GENERAL GA",
            description = "Default general-purpose multimodal Gemini model."
        ),
        ModelPreset(
            id = "gemini-4-neon",
            displayName = "Gemini 4 Neon",
            badge = "PAID FLAGSHIP",
            description = "Fast flagship reasoning for complex workflows (requires billed API key)."
        ),
        ModelPreset(
            id = "gemini-4-carbon",
            displayName = "Gemini 4 Carbon",
            badge = "PAID PRO",
            description = "Deepest reasoning flagship model (requires billed API key)."
        )
    )
}

data class AgentSettings(
    val provider: ProviderType = ProviderType.GEMINI,
    /** Google AI Studio key. Never sent to any other provider. */
    val apiKey: String = "",
    /** Key for the OpenAI-compatible endpoint. Never sent to Google. */
    val openAiApiKey: String = "",
    val modelName: String = "gemini-3.5-flash-lite",
    val openAiBaseUrl: String = "https://openrouter.ai/api/v1",
    val openAiModelName: String = "google/gemma-3-27b-it:free",
    val mode: AgentMode = AgentMode.FULL_CONTROL,
    val speedPreset: SpeedPreset = SpeedPreset.BALANCED,
    val speakReplies: Boolean = true,
    /** After a spoken command, reopen the mic by itself for the next one. */
    val continuousListen: Boolean = true,
    val confirmSensitiveActions: Boolean = true,
    val useSetOfMark: Boolean = true,
    val customInstructions: String = "",
    val maxStepsPerTurn: Int = 20,
    /** BCP-47 tags the user speaks, the main one first. Empty means the phone's own language. */
    val voiceLanguages: List<String> = emptyList(),
    /** Whether the phone may beep when the mic opens and closes. */
    val micSound: Boolean = true
) {
    val activeApiKey: String
        get() = when (provider) {
            ProviderType.GEMINI -> apiKey.trim()
            ProviderType.OPENAI_COMPATIBLE -> openAiApiKey.trim()
        }

    /** True when requests can be sent: a key is present, or the endpoint is a local server. */
    val hasUsableCredentials: Boolean
        get() = activeApiKey.isNotEmpty() ||
            (provider == ProviderType.OPENAI_COMPATIBLE && EndpointPolicy.isLocalNetwork(openAiBaseUrl))

    val activeModel: String
        get() = when (provider) {
            ProviderType.GEMINI -> modelName.trim().ifEmpty { "gemini-3.5-flash-lite" }
            ProviderType.OPENAI_COMPATIBLE -> openAiModelName.trim().ifEmpty { "google/gemma-3-27b-it:free" }
        }
}

data class UiNodeSnapshot(
    val id: Int,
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
    val isChecked: Boolean? = null,
    val isPassword: Boolean = false
) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)

    fun displayLabel(): String {
        val primary = text.ifBlank { contentDescription }.ifBlank { resourceId.substringAfterLast('/') }
        return primary.trim().take(120)
    }
}

data class ScreenSnapshot(
    val width: Int,
    val height: Int,
    val packageName: String,
    val jpegBase64: String,
    val nodes: List<UiNodeSnapshot>,
    val timestampMs: Long = System.currentTimeMillis()
) {
    /** The element an action refers to: by badge id, else the smallest element under its coordinates. */
    fun targetOf(action: AgentAction): UiNodeSnapshot? {
        action.elementId?.let { id -> nodes.firstOrNull { it.id == id }?.let { return it } }
        val nx = action.x ?: return null
        val ny = action.y ?: return null
        val px = nx.coerceIn(0, 1000) * width / 1000
        val py = ny.coerceIn(0, 1000) * height / 1000
        return nodes
            .filter { px in it.left..it.right && py in it.top..it.bottom }
            .minByOrNull { it.width.toLong() * it.height }
    }

    /** Identifies what is on screen, so the agent can tell when an action changed nothing. */
    val fingerprint: Int?
        get() = if (nodes.isEmpty()) null else {
            nodes.fold(packageName.hashCode()) { acc, n ->
                31 * acc + listOf(n.text, n.contentDescription, n.left, n.top, n.right, n.bottom, n.isChecked).hashCode()
            }
        }
}

/**
 * Accepts the number shapes models really return for integer fields: 500, 500.0 and "500".
 * Anything else becomes null instead of failing the whole reply.
 */
object LenientIntSerializer : KSerializer<Int?> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("LenientInt", PrimitiveKind.STRING).nullable

    override fun deserialize(decoder: Decoder): Int? {
        val element = (decoder as JsonDecoder).decodeJsonElement()
        val value = (element as? JsonPrimitive)?.contentOrNull?.trim()?.toDoubleOrNull()
        return value?.takeIf { it.isFinite() }?.roundToInt()
    }

    @OptIn(ExperimentalSerializationApi::class)
    override fun serialize(encoder: Encoder, value: Int?) {
        if (value == null) encoder.encodeNull() else encoder.encodeInt(value)
    }
}

private typealias LenientInt = @Serializable(with = LenientIntSerializer::class) Int?

@Serializable
data class AgentAction(
    val type: String,
    @SerialName("element_id") val elementId: LenientInt = null,
    val x: LenientInt = null,
    val y: LenientInt = null,
    val x2: LenientInt = null,
    val y2: LenientInt = null,
    val width: LenientInt = null,
    val height: LenientInt = null,
    val text: String? = null,
    val direction: String? = null,
    @SerialName("app_name") val appName: String? = null,
    @SerialName("duration_ms") val durationMs: LenientInt = null,
    val label: String? = null,
    val color: String? = null,
    val submit: Boolean? = null,
    val url: String? = null,
    val query: String? = null,
    val phone: String? = null,
    val hour: LenientInt = null,
    val minute: LenientInt = null,
    val seconds: LenientInt = null,
    val command: String? = null
)

@Serializable
data class AgentTurnResponse(
    val thought: String = "",
    val status: String = "continue", // "continue" | "done" | "ask_user"
    @SerialName("spoken_reply") val spokenReply: String = "",
    @SerialName("overlay_note") val overlayNote: String = "",
    val actions: List<AgentAction> = emptyList()
)

enum class AgentPhase {
    IDLE,
    LISTENING,
    THINKING,
    ACTING,
    WAITING_CONFIRMATION,
    ERROR
}

sealed class OverlayAnnotation {
    abstract val id: String

    data class HighlightBox(
        override val id: String,
        val leftPx: Float,
        val topPx: Float,
        val rightPx: Float,
        val bottomPx: Float,
        val label: String,
        val colorHex: String = "#38BDF8"
    ) : OverlayAnnotation()

    data class PointerCallout(
        override val id: String,
        val xPx: Float,
        val yPx: Float,
        val label: String,
        val colorHex: String = "#A78BFA"
    ) : OverlayAnnotation()

    data class FloatingNote(
        override val id: String,
        val xPx: Float?,
        val yPx: Float?,
        val text: String,
        val colorHex: String = "#38BDF8"
    ) : OverlayAnnotation()

    data class TapRipple(
        override val id: String,
        val xPx: Float,
        val yPx: Float,
        val createdAtMs: Long = System.currentTimeMillis()
    ) : OverlayAnnotation()
}

data class PendingConfirmation(
    val action: AgentAction,
    val summary: String,
    val reason: String
)

enum class MessageRole {
    USER,
    AGENT,
    SYSTEM
}

data class SessionMessage(
    val id: String = java.util.UUID.randomUUID().toString(),
    val role: MessageRole,
    val text: String,
    val actionSummary: String? = null,
    val timestampMs: Long = System.currentTimeMillis()
)

data class AgentUiState(
    val phase: AgentPhase = AgentPhase.IDLE,
    val statusLine: String = "Tap the mic or type",
    val partialTranscript: String = "",
    val currentStep: Int = 0,
    val maxSteps: Int = 20,
    val isOverlayRunning: Boolean = false,
    val isAccessibilityConnected: Boolean = false,
    val mode: AgentMode = AgentMode.FULL_CONTROL,
    val pendingConfirmation: PendingConfirmation? = null,
    val annotations: List<OverlayAnnotation> = emptyList(),
    val messages: List<SessionMessage> = emptyList(),
    val lastError: String? = null
)
