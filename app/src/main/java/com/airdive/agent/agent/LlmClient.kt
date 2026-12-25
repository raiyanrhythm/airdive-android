package com.airdive.agent.agent

import com.airdive.agent.model.AgentSettings
import com.airdive.agent.model.AgentTurnResponse
import com.airdive.agent.model.EndpointPolicy
import com.airdive.agent.model.ProviderType
import com.airdive.agent.voice.VoiceLanguages
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Multimodal vision-action LLM client supporting:
 * 1) Google Gemini API (Free AI Studio & Paid tiers) with structured JSON output
 * 2) OpenAI-compatible Vision APIs (OpenRouter :free, Groq, OpenAI, local Ollama)
 *
 * Every request is cancelled with its coroutine, so Stop takes effect at once.
 */
class LlmClient(
    private val geminiBaseUrl: String = "https://generativelanguage.googleapis.com/v1beta",
    private val pause: suspend (Long) -> Unit = { delay(it) }
) {
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(90, TimeUnit.SECONDS)
        .build()

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    @Volatile
    private var speechModelUnavailable = false

    /** Optional request fields a model has rejected, so they are not sent to it again. */
    private val rejectedOptions = ConcurrentHashMap<String, Set<String>>()

    suspend fun requestNextStep(
        settings: AgentSettings,
        systemPrompt: String,
        userPrompt: String,
        screenshotJpegBase64: String,
        onStatusUpdate: ((String) -> Unit)? = null
    ): Result<AgentTurnResponse> {
        configurationProblem(settings)?.let { return Result.failure(IllegalStateException(it)) }

        var retries = 0
        var unreadableReplies = 0
        while (true) {
            try {
                val raw = complete(settings, systemPrompt, userPrompt, screenshotJpegBase64)
                val parsed = ActionResponseParser.parse(raw)
                if (parsed.isSuccess) return parsed
                if (++unreadableReplies > MAX_UNREADABLE_REPLIES) {
                    return Result.failure(
                        IllegalStateException("The AI's answers could not be read. Try again or pick another model.")
                    )
                }
                onStatusUpdate?.invoke("Unclear AI reply. Asking again…")
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                val waitMs = e.retryAfterMs
                if (waitMs == null || retries >= MAX_RETRIES) return Result.failure(e)
                retries++
                // Back off further on each attempt unless the server said how long to wait.
                val backoff = if (e.serverSetDelay) waitMs else waitMs shl (retries - 1)
                onStatusUpdate?.invoke("${e.shortReason} Retrying in ${(backoff + 999) / 1000}s…")
                pause(backoff)
            } catch (e: Exception) {
                return Result.failure(IllegalStateException(e.message ?: "The AI request failed"))
            }
        }
    }

    suspend fun testConnection(settings: AgentSettings): Result<String> = catching {
        configurationProblem(settings)?.let { throw IllegalStateException(it) }
        complete(settings, systemPrompt = "You are a connection test.", userPrompt = "Reply with {\"ok\":true}", image = "")
        "Connected to ${settings.activeModel} successfully!"
    }

    /**
     * Fetches currently available generateContent-capable models directly from Gemini API
     * so users always have access to the newest free/paid models on their key.
     */
    suspend fun fetchGeminiModels(apiKey: String): Result<List<String>> = catching {
        if (apiKey.isBlank()) throw IllegalArgumentException("Enter your Gemini API key first.")
        val request = Request.Builder()
            .url("$geminiBaseUrl/models?pageSize=100")
            .header(GEMINI_KEY_HEADER, apiKey.trim())
            .build()
        val models = execute(request)["models"] as? JsonArray ?: JsonArray(emptyList())
        models.mapNotNull { item ->
            val obj = item as? JsonObject ?: return@mapNotNull null
            val methods = (obj["supportedGenerationMethods"] as? JsonArray).orEmpty().mapNotNull { it.asText() }
            if ("generateContent" !in methods) return@mapNotNull null
            obj["name"].asText()?.removePrefix("models/")
                ?.takeIf { id -> NON_CHAT_MODELS.none { id.contains(it, ignoreCase = true) } }
        }.distinct().sortedDescending()
    }

    /**
     * Writes down a WAV recording in which the speaker may mix [languages], even mid-sentence.
     * Tries Google's speech model first, then the user's own model if that one is unavailable.
     */
    suspend fun transcribe(settings: AgentSettings, wav: ByteArray, languages: List<String>): Result<String> = catching {
        val audio = Base64.getEncoder().encodeToString(wav)
        if (!speechModelUnavailable && languages.none { Locale.forLanguageTag(it).language in NOT_IN_SPEECH_MODEL }) {
            try {
                return@catching transcribeWithSpeechModel(settings, audio, languages)
            } catch (e: ApiException) {
                // No access or no such model will not change by itself. Limits and outages will.
                if (e.code in setOf(400, 403, 404)) speechModelUnavailable = true
            }
        }
        try {
            transcribeWithChatModel(settings, audio, languages)
        } catch (e: ApiException) {
            val waitMs = e.retryAfterMs?.takeIf { it <= MAX_SPEECH_WAIT_MS } ?: throw e
            pause(waitMs)
            transcribeWithChatModel(settings, audio, languages)
        }
    }

    private suspend fun transcribeWithSpeechModel(settings: AgentSettings, audio: String, languages: List<String>): String {
        val root = generate(settings, SPEECH_MODEL, buildJsonObject {
            put("contents", userTurn(audioPart(audio)))
            put("generationConfig", buildJsonObject {
                put("audioTranscriptionConfig", buildJsonObject {
                    put("languageCodes", buildJsonArray { languages.forEach { add(JsonPrimitive(it)) } })
                })
            })
        })
        return visibleText(root)
    }

    private suspend fun transcribeWithChatModel(settings: AgentSettings, audio: String, languages: List<String>): String {
        val prompt = "Write down exactly what is said in this recording. The speaker mixes these languages, " +
            "sometimes within one sentence: ${VoiceLanguages.englishNames(languages)}. Do not translate, answer or " +
            "correct anything. Write each word in the usual script of its own language. " +
            "Reply with JSON: {\"text\":\"...\"}. Use an empty text if nobody speaks."
        val text = droppingRejectedOptions(settings) { rejected ->
            visibleText(generate(settings, settings.activeModel, buildJsonObject {
                put("contents", userTurn(buildJsonObject { put("text", prompt) }, audioPart(audio)))
                put("generationConfig", buildJsonObject {
                    put("responseMimeType", "application/json")
                    thinkingConfig(settings, rejected)?.let { put("thinkingConfig", it) }
                })
            }))
        }
        val reply = ActionResponseParser.extractJsonObject(text)
            ?: throw ApiException(200, "Could not understand the recording. Please say it again.")
        return json.parseToJsonElement(reply).jsonObject["text"].asText().orEmpty()
    }

    private fun audioPart(audio: String) = buildJsonObject {
        put("inline_data", buildJsonObject {
            put("mime_type", "audio/wav")
            put("data", audio)
        })
    }

    private fun userTurn(vararg parts: JsonObject) = buildJsonArray {
        add(buildJsonObject {
            put("role", "user")
            put("parts", JsonArray(parts.toList()))
        })
    }

    private suspend fun generate(settings: AgentSettings, model: String, payload: JsonObject): JsonObject = execute(
        Request.Builder()
            .url("$geminiBaseUrl/models/$model:generateContent")
            .header(GEMINI_KEY_HEADER, settings.activeApiKey)
            .post(payload.toString().toRequestBody(jsonMediaType))
            .build()
    )

    /** The answer itself, without the model's reasoning. */
    private fun visibleText(root: JsonObject): String {
        val candidate = (root["candidates"] as? JsonArray)?.firstOrNull() as? JsonObject
        val parts = (candidate?.get("content") as? JsonObject)?.get("parts") as? JsonArray
        return parts.orEmpty()
            .mapNotNull { it as? JsonObject }
            .filterNot { (it["thought"] as? JsonPrimitive)?.booleanOrNull == true }
            .mapNotNull { it["text"].asText() }
            .joinToString("")
    }

    private fun configurationProblem(settings: AgentSettings): String? = when {
        settings.provider == ProviderType.OPENAI_COMPATIBLE &&
            EndpointPolicy.problemWith(settings.openAiBaseUrl) != null -> EndpointPolicy.problemWith(settings.openAiBaseUrl)
        !settings.hasUsableCredentials -> "Add your AI key in AirDive's AI & Key tab first."
        else -> null
    }

    /** The least thinking a model offers that still picks the right button. Null leaves it to the model. */
    private fun thinkingConfig(settings: AgentSettings, rejected: Set<String>): JsonObject? {
        val model = settings.activeModel
        if (OPTION_THINKING in rejected || model.startsWith("gemini-2")) return null
        // Flash-Lite is built for "minimal", its own default. Bigger models do not all accept it.
        return buildJsonObject { put("thinkingLevel", if (model.startsWith("gemini-3.5-flash-lite")) "minimal" else "low") }
    }

    /** Sends one request, dropping optional fields that this particular model does not accept. */
    private suspend fun complete(
        settings: AgentSettings,
        systemPrompt: String,
        userPrompt: String,
        image: String
    ): String {
        return droppingRejectedOptions(settings) { rejected ->
            when (settings.provider) {
                ProviderType.GEMINI -> callGemini(settings, systemPrompt, userPrompt, image, rejected)
                ProviderType.OPENAI_COMPATIBLE -> callOpenAi(settings, systemPrompt, userPrompt, image, rejected)
            }
        }
    }

    private suspend fun droppingRejectedOptions(
        settings: AgentSettings,
        call: suspend (rejected: Set<String>) -> String
    ): String {
        val key = "${settings.provider}|${settings.openAiBaseUrl}|${settings.activeModel}"
        while (true) {
            val rejected = rejectedOptions[key].orEmpty()
            try {
                return call(rejected)
            } catch (e: ApiException) {
                val option = OPTIONAL_FIELDS.entries.firstOrNull { (name, hints) ->
                    e.code == 400 && name !in rejected && hints.any { e.detail.contains(it, ignoreCase = true) }
                } ?: throw e
                rejectedOptions[key] = rejected + option.key
            }
        }
    }

    private suspend fun callGemini(
        settings: AgentSettings,
        systemPrompt: String,
        userPrompt: String,
        image: String,
        rejected: Set<String>
    ): String {
        val payload = buildJsonObject {
            put("system_instruction", buildJsonObject {
                put("parts", buildJsonArray { add(buildJsonObject { put("text", systemPrompt) }) })
            })
            put("contents", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("parts", buildJsonArray {
                        add(buildJsonObject { put("text", userPrompt) })
                        if (image.isNotBlank()) {
                            add(buildJsonObject {
                                put("inline_data", buildJsonObject {
                                    put("mime_type", "image/jpeg")
                                    put("data", image)
                                })
                            })
                        }
                    })
                })
            })
            put("generationConfig", buildJsonObject {
                // This limit includes the model's hidden thinking. Too low a value cuts the JSON off.
                put("maxOutputTokens", MAX_OUTPUT_TOKENS)
                put("responseMimeType", "application/json")
                thinkingConfig(settings, rejected)?.let { put("thinkingConfig", it) }
            })
        }
        val root = generate(settings, settings.activeModel, payload)
        val candidate = (root["candidates"] as? JsonArray)?.firstOrNull() as? JsonObject
        val text = visibleText(root)
        if (text.isNotBlank()) return text

        val reason = candidate?.get("finishReason").asText()
            ?: (root["promptFeedback"] as? JsonObject)?.get("blockReason").asText()
        throw when (reason) {
            "SAFETY", "PROHIBITED_CONTENT", "BLOCKLIST", "OTHER" ->
                ApiException(200, "Gemini declined to work with this screen.")
            else -> ApiException(200, "Gemini sent an empty reply.", retryAfterMs = 1000L)
        }
    }

    private suspend fun callOpenAi(
        settings: AgentSettings,
        systemPrompt: String,
        userPrompt: String,
        image: String,
        rejected: Set<String>
    ): String {
        val payload = buildJsonObject {
            put("model", settings.activeModel)
            if (OPTION_TEMPERATURE !in rejected) put("temperature", 0.2)
            // Newer OpenAI models only accept the second name, most other servers only the first.
            put(if (OPTION_MAX_TOKENS in rejected) "max_completion_tokens" else "max_tokens", MAX_OUTPUT_TOKENS)
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "system")
                    put("content", systemPrompt)
                })
                add(buildJsonObject {
                    put("role", "user")
                    put("content", buildJsonArray {
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", userPrompt)
                        })
                        if (image.isNotBlank()) {
                            add(buildJsonObject {
                                put("type", "image_url")
                                put("image_url", buildJsonObject { put("url", "data:image/jpeg;base64,$image") })
                            })
                        }
                    })
                })
            })
        }
        val request = Request.Builder()
            .url("${settings.openAiBaseUrl.trim().trimEnd('/')}/chat/completions")
            .header("X-Title", "AirDive Android Agent")
            .post(payload.toString().toRequestBody(jsonMediaType))
        if (settings.activeApiKey.isNotEmpty()) {
            request.header("Authorization", "Bearer ${settings.activeApiKey}")
        }
        val root = execute(request.build())
        // OpenRouter reports upstream failures inside a 200 response.
        (root["error"] as? JsonObject)?.let { err ->
            throw apiException(err["code"].asText()?.toIntOrNull() ?: 502, root.toString(), retryAfterHeader = null)
        }
        val message = ((root["choices"] as? JsonArray)?.firstOrNull() as? JsonObject)?.get("message") as? JsonObject
        val text = when (val content = message?.get("content")) {
            is JsonPrimitive -> content.contentOrNull.orEmpty()
            is JsonArray -> content.mapNotNull { (it as? JsonObject)?.get("text").asText() }.joinToString("\n")
            else -> ""
        }
        if (text.isBlank()) throw ApiException(200, "The AI sent an empty reply.", retryAfterMs = 1000L)
        return text
    }

    private suspend fun execute(request: Request): JsonObject {
        val (code, body, retryAfter) = try {
            httpClient.newCall(request).awaitBody()
        } catch (e: UnknownHostException) {
            throw ApiException(0, "No internet connection.", retryAfterMs = 2000L)
        } catch (e: SocketTimeoutException) {
            throw ApiException(0, "The AI took too long to answer.", retryAfterMs = 1000L)
        } catch (e: IOException) {
            throw ApiException(0, "Could not reach the AI (${e.message ?: "network error"}).", retryAfterMs = 2000L)
        }
        if (code !in 200..299) throw apiException(code, body, retryAfter)
        return runCatching { json.parseToJsonElement(body).jsonObject }.getOrElse {
            throw ApiException(code, "The server did not answer like an AI API. Check the base URL.")
        }
    }

    private suspend fun Call.awaitBody(): Triple<Int, String, String?> = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                val result = runCatching {
                    response.use { Triple(it.code, it.body?.string().orEmpty(), it.header("Retry-After")) }
                }
                if (!cont.isActive) return
                result.fold(onSuccess = { cont.resume(it) }, onFailure = { cont.resumeWithException(it) })
            }
        })
    }

    private fun apiException(code: Int, body: String, retryAfterHeader: String?): ApiException {
        val error = runCatching { json.parseToJsonElement(body).jsonObject["error"] }.getOrNull()
        val detail = when (error) {
            is JsonObject -> error["message"].asText()
            is JsonPrimitive -> error.contentOrNull
            else -> null
        }?.trim().orEmpty()
        val shown = detail.lineSequence().firstOrNull().orEmpty().take(200)

        return when (code) {
            429 -> {
                val details = ((error as? JsonObject)?.get("details") as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
                val dailyLimit = details.any { d ->
                    (d["violations"] as? JsonArray).orEmpty().any {
                        (it as? JsonObject)?.get("quotaId").asText()?.contains("PerDay", ignoreCase = true) == true
                    }
                } || detail.contains("per day", ignoreCase = true) || detail.contains("per-day", ignoreCase = true)
                if (dailyLimit) {
                    // Google still sends a short retry delay here, but the quota only returns the next day.
                    ApiException(code, "Today's free limit for this model is used up. Pick another model in the AI & Key tab, or try tomorrow.", detail)
                } else {
                    val seconds = retryAfterHeader?.trim()?.toDoubleOrNull()
                        ?: details.firstNotNullOfOrNull { it["retryDelay"].asText()?.removeSuffix("s")?.toDoubleOrNull() }
                    ApiException(
                        code = code,
                        message = "The AI's rate limit was reached. Wait a minute and try again.",
                        detail = detail,
                        retryAfterMs = seconds?.let { (it * 1000).toLong().coerceIn(1000L, 65_000L) } ?: 6000L,
                        serverSetDelay = seconds != null,
                        shortReason = "Rate limit."
                    )
                }
            }
            401, 403 -> ApiException(code, "The AI provider rejected your key. Check it in the AI & Key tab. $shown".trim(), detail)
            400 -> if (detail.contains("API key", ignoreCase = true)) {
                ApiException(code, "That API key is not valid. Check it in the AI & Key tab.", detail)
            } else {
                ApiException(code, "The AI rejected the request: ${shown.ifEmpty { "HTTP 400" }}", detail)
            }
            402 -> ApiException(code, "Your AI account is out of credit. $shown".trim(), detail)
            404 -> ApiException(code, "This model was not found. Pick another one in the AI & Key tab.", detail)
            408, in 500..599 ->
                ApiException(code, "The AI service is busy right now. Try again shortly.", detail, 2000L, shortReason = "AI is busy.")
            else -> ApiException(code, "HTTP $code: ${shown.ifEmpty { "request failed" }}", detail)
        }
    }

    private inline fun <T> catching(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

    private fun JsonElement?.asText(): String? = (this as? JsonPrimitive)?.jsonPrimitive?.contentOrNull

    /** [retryAfterMs] is null when trying again cannot help. */
    private class ApiException(
        val code: Int,
        message: String,
        val detail: String = message,
        val retryAfterMs: Long? = null,
        val serverSetDelay: Boolean = false,
        val shortReason: String = message
    ) : IOException(message)

    private companion object {
        const val MAX_RETRIES = 3
        const val MAX_UNREADABLE_REPLIES = 1
        const val MAX_OUTPUT_TOKENS = 8192
        const val GEMINI_KEY_HEADER = "x-goog-api-key"

        const val SPEECH_MODEL = "gemini-3.5-transcribe"
        const val MAX_SPEECH_WAIT_MS = 5000L

        /** Languages AirDive offers that are missing from the speech model's published list. */
        val NOT_IN_SPEECH_MODEL = setOf("ur")

        const val OPTION_THINKING = "thinking"
        const val OPTION_TEMPERATURE = "temperature"
        const val OPTION_MAX_TOKENS = "max_tokens"

        /** Optional request fields, with the words that show up in the error when one is refused. */
        val OPTIONAL_FIELDS = mapOf(
            OPTION_THINKING to listOf("thinking"),
            OPTION_MAX_TOKENS to listOf("max_completion_tokens"),
            OPTION_TEMPERATURE to listOf("temperature")
        )

        val NON_CHAT_MODELS = listOf(
            "embedding", "tts", "imagen", "veo", "lyria", "-image", "banana", "live", "audio", "transcribe",
            "translate", "omni", "robotics", "deep-research", "antigravity"
        )
    }
}
