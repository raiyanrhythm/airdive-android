package com.airdive.agent.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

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
    val stepDelayMs: Long,
    val minApiIntervalMs: Long,
    val jpegQuality: Int,
    val maxImageDimension: Int
) {
    TURBO(
        label = "Turbo (Paid / High RPM)",
        stepDelayMs = 600L,
        minApiIntervalMs = 500L,
        jpegQuality = 72,
        maxImageDimension = 1080
    ),
    BALANCED(
        label = "Balanced (Flash-Lite Free)",
        stepDelayMs = 1200L,
        minApiIntervalMs = 2800L,
        jpegQuality = 68,
        maxImageDimension = 960
    ),
    FREE_TIER_SAFE(
        label = "Free-Tier Safe (5 RPM)",
        stepDelayMs = 1500L,
        minApiIntervalMs = 8000L,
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
    val apiKey: String = "",
    val modelName: String = "gemini-3.5-flash-lite",
    val openAiBaseUrl: String = "https://openrouter.ai/api/v1",
    val openAiModelName: String = "google/gemma-3-27b-it:free",
    val mode: AgentMode = AgentMode.FULL_CONTROL,
    val speedPreset: SpeedPreset = SpeedPreset.BALANCED,
    val speakReplies: Boolean = true,
    val continuousListen: Boolean = false,
    val confirmSensitiveActions: Boolean = true,
    val useSetOfMark: Boolean = true,
    val customInstructions: String = "",
    val maxStepsPerTurn: Int = 15
) {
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
    val isChecked: Boolean? = null
) {
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)

    fun displayLabel(): String {
        val primary = text.ifBlank { contentDescription }.ifBlank { resourceId.substringAfterLast('/') }
        return primary.trim().take(60)
    }
}

data class ScreenSnapshot(
    val width: Int,
    val height: Int,
    val packageName: String,
    val jpegBase64: String,
    val nodes: List<UiNodeSnapshot>,
    val timestampMs: Long = System.currentTimeMillis()
)

@Serializable
data class AgentAction(
    val type: String,
    @SerialName("element_id") val elementId: Int? = null,
    val x: Int? = null,
    val y: Int? = null,
    val x2: Int? = null,
    val y2: Int? = null,
    val width: Int? = null,
    val height: Int? = null,
    val text: String? = null,
    val direction: String? = null,
    @SerialName("app_name") val appName: String? = null,
    @SerialName("duration_ms") val durationMs: Long? = null,
    val label: String? = null,
    val color: String? = null,
    val submit: Boolean? = null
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
    val statusLine: String = "Ready — tap mic or type",
    val partialTranscript: String = "",
    val currentStep: Int = 0,
    val maxSteps: Int = 15,
    val isOverlayRunning: Boolean = false,
    val isAccessibilityConnected: Boolean = false,
    val isMuted: Boolean = false,
    val mode: AgentMode = AgentMode.FULL_CONTROL,
    val pendingConfirmation: PendingConfirmation? = null,
    val annotations: List<OverlayAnnotation> = emptyList(),
    val messages: List<SessionMessage> = emptyList(),
    val lastError: String? = null
)
