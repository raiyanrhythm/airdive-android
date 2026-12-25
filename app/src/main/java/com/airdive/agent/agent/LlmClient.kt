package com.airdive.agent.agent

import com.airdive.agent.model.AgentSettings
import com.airdive.agent.model.AgentTurnResponse
import com.airdive.agent.model.ProviderType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Multimodal vision-action LLM client supporting:
 * 1) Google Gemini API (Free AI Studio & Paid tiers) with structured JSON output
 * 2) OpenAI-compatible Vision APIs (OpenRouter :free, Groq, OpenAI, local Ollama)
 */
class LlmClient {

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    suspend fun requestNextStep(
        settings: AgentSettings,
        systemPrompt: String,
        userPrompt: String,
        screenshotJpegBase64: String,
        onStatusUpdate: ((String) -> Unit)? = null
    ): Result<AgentTurnResponse> {
        if (settings.apiKey.isBlank() && !isLocalEndpoint(settings)) {
            return Result.failure(IllegalStateException("Missing API key. Open AirDive settings to add your free Gemini API key."))
        }

        var attempt = 0
        val maxRetries = 2
        while (true) {
            val rawResult = when (settings.provider) {
                ProviderType.GEMINI -> callGemini(settings, systemPrompt, userPrompt, screenshotJpegBase64)
                ProviderType.OPENAI_COMPATIBLE -> callOpenAiCompatible(settings, systemPrompt, userPrompt, screenshotJpegBase64)
            }

            if (rawResult.isSuccess) {
                val rawText = rawResult.getOrThrow()
                return ActionResponseParser.parse(rawText).recoverCatching { parseErr ->
                    throw IllegalStateException("Could not parse AI action JSON: ${parseErr.message}")
                }
            }

            val err = rawResult.exceptionOrNull()
            if (err is RateLimitException && attempt < maxRetries) {
                attempt++
                val waitMs = err.retryAfterMs.coerceIn(3000L, 18000L)
                onStatusUpdate?.invoke("Free-tier rate limit — retrying in ${waitMs / 1000}s…")
                delay(waitMs)
                continue
            }
            return Result.failure(err ?: IOException("Unknown API error"))
        }
    }

    suspend fun testConnection(settings: AgentSettings): Result<String> = withContext(Dispatchers.IO) {
        if (settings.apiKey.isBlank() && !isLocalEndpoint(settings)) {
            return@withContext Result.failure(IllegalArgumentException("Please enter an API key first."))
        }
        when (settings.provider) {
            ProviderType.GEMINI -> {
                val model = settings.activeModel
                val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=${settings.apiKey.trim()}"
                val bodyJson = buildJsonObject {
                    put("contents", buildJsonArray {
                        add(buildJsonObject {
                            put("role", "user")
                            put("parts", buildJsonArray {
                                add(buildJsonObject { put("text", "Reply with OK.") })
                            })
                        })
                    })
                }.toString()
                val req = Request.Builder()
                    .url(url)
                    .post(bodyJson.toRequestBody(jsonMediaType))
                    .build()
                runCatching {
                    httpClient.newCall(req).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) {
                            throw IOException(extractApiErrorMessage(resp.code, body))
                        }
                        "Connected to $model successfully!"
                    }
                }
            }
            ProviderType.OPENAI_COMPATIBLE -> {
                val base = settings.openAiBaseUrl.trim().trimEnd('/')
                val url = "$base/chat/completions"
                val bodyJson = buildJsonObject {
                    put("model", settings.activeModel)
                    put("max_tokens", 16)
                    put("messages", buildJsonArray {
                        add(buildJsonObject {
                            put("role", "user")
                            put("content", "Reply with OK.")
                        })
                    })
                }.toString()
                val reqBuilder = Request.Builder()
                    .url(url)
                    .post(bodyJson.toRequestBody(jsonMediaType))
                if (settings.apiKey.isNotBlank()) {
                    reqBuilder.header("Authorization", "Bearer ${settings.apiKey.trim()}")
                }
                runCatching {
                    httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                        val body = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) {
                            throw IOException(extractApiErrorMessage(resp.code, body))
                        }
                        "Connected to ${settings.activeModel} successfully!"
                    }
                }
            }
        }
    }

    /**
     * Fetches currently available generateContent-capable models directly from Gemini API
     * so users always have access to the newest free/paid models on their key.
     */
    suspend fun fetchGeminiModels(apiKey: String): Result<List<String>> = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Enter your Gemini API key first."))
        }
        val url = "https://generativelanguage.googleapis.com/v1beta/models?key=${apiKey.trim()}&pageSize=100"
        val req = Request.Builder().url(url).get().build()
        runCatching {
            httpClient.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IOException(extractApiErrorMessage(resp.code, body))
                }
                val root = json.parseToJsonElement(body).jsonObject
                val models = root["models"]?.jsonArray ?: JsonArray(emptyList())
                models.mapNotNull { item ->
                    val obj = item.jsonObject
                    val methods = obj["supportedGenerationMethods"]?.jsonArray
                        ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                        .orEmpty()
                    if ("generateContent" !in methods) return@mapNotNull null
                    val rawName = obj["name"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                    val clean = rawName.removePrefix("models/")
                    if (clean.contains("embedding", ignoreCase = true) ||
                        clean.contains("tts", ignoreCase = true) ||
                        clean.contains("imagen", ignoreCase = true) ||
                        clean.contains("veo", ignoreCase = true) ||
                        clean.contains("lyria", ignoreCase = true)
                    ) {
                        null
                    } else {
                        clean
                    }
                }.distinct().sortedDescending()
            }
        }
    }

    private suspend fun callGemini(
        settings: AgentSettings,
        systemPrompt: String,
        userPrompt: String,
        screenshotJpegBase64: String
    ): Result<String> = withContext(Dispatchers.IO) {
        val model = settings.activeModel
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=${settings.apiKey.trim()}"

        val payload = buildJsonObject {
            put("system_instruction", buildJsonObject {
                put("parts", buildJsonArray {
                    add(buildJsonObject { put("text", systemPrompt) })
                })
            })
            put("contents", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("parts", buildJsonArray {
                        add(buildJsonObject { put("text", userPrompt) })
                        if (screenshotJpegBase64.isNotBlank()) {
                            add(buildJsonObject {
                                put("inline_data", buildJsonObject {
                                    put("mime_type", "image/jpeg")
                                    put("data", screenshotJpegBase64)
                                })
                            })
                        }
                    })
                })
            })
            put("generationConfig", buildJsonObject {
                put("temperature", 0.2)
                put("maxOutputTokens", 1024)
                put("responseMimeType", "application/json")
            })
        }.toString()

        val request = Request.Builder()
            .url(url)
            .post(payload.toRequestBody(jsonMediaType))
            .build()

        runCatching {
            httpClient.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (response.code == 429) {
                    val retrySec = response.header("Retry-After")?.toLongOrNull() ?: 6L
                    throw RateLimitException(retrySec * 1000L, extractApiErrorMessage(429, body))
                }
                if (!response.isSuccessful) {
                    throw IOException(extractApiErrorMessage(response.code, body))
                }
                val root = json.parseToJsonElement(body).jsonObject
                val candidates = root["candidates"]?.jsonArray
                    ?: throw IOException("Gemini returned no candidates")
                val parts = candidates.firstOrNull()?.jsonObject
                    ?.get("content")?.jsonObject
                    ?.get("parts")?.jsonArray
                    ?: throw IOException("Gemini returned empty content")
                parts.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull }
                    .joinToString("\n")
                    .ifBlank { throw IOException("Gemini returned blank response") }
            }
        }
    }

    private suspend fun callOpenAiCompatible(
        settings: AgentSettings,
        systemPrompt: String,
        userPrompt: String,
        screenshotJpegBase64: String
    ): Result<String> = withContext(Dispatchers.IO) {
        val base = settings.openAiBaseUrl.trim().trimEnd('/')
        val url = "$base/chat/completions"

        val userContent = buildJsonArray {
            add(buildJsonObject {
                put("type", "text")
                put("text", userPrompt)
            })
            if (screenshotJpegBase64.isNotBlank()) {
                add(buildJsonObject {
                    put("type", "image_url")
                    put("image_url", buildJsonObject {
                        put("url", "data:image/jpeg;base64,$screenshotJpegBase64")
                    })
                })
            }
        }

        val payload = buildJsonObject {
            put("model", settings.activeModel)
            put("temperature", 0.2)
            put("max_tokens", 1024)
            put("messages", buildJsonArray {
                add(buildJsonObject {
                    put("role", "system")
                    put("content", systemPrompt)
                })
                add(buildJsonObject {
                    put("role", "user")
                    put("content", userContent)
                })
            })
        }.toString()

        val reqBuilder = Request.Builder()
            .url(url)
            .header("HTTP-Referer", "https://github.com/airdive-android")
            .header("X-Title", "AirDive Android Agent")
            .post(payload.toRequestBody(jsonMediaType))
        if (settings.apiKey.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${settings.apiKey.trim()}")
        }

        runCatching {
            httpClient.newCall(reqBuilder.build()).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (response.code == 429) {
                    val retrySec = response.header("Retry-After")?.toLongOrNull() ?: 6L
                    throw RateLimitException(retrySec * 1000L, extractApiErrorMessage(429, body))
                }
                if (!response.isSuccessful) {
                    throw IOException(extractApiErrorMessage(response.code, body))
                }
                val root = json.parseToJsonElement(body).jsonObject
                val choices = root["choices"]?.jsonArray
                    ?: throw IOException("Provider returned no choices")
                val content = choices.firstOrNull()?.jsonObject
                    ?.get("message")?.jsonObject
                    ?.get("content")
                when (content) {
                    is JsonPrimitive -> content.content
                    is JsonArray -> content.mapNotNull { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull }.joinToString("\n")
                    else -> throw IOException("Provider returned empty message")
                }
            }
        }
    }

    private fun isLocalEndpoint(settings: AgentSettings): Boolean {
        if (settings.provider != ProviderType.OPENAI_COMPATIBLE) return false
        val lower = settings.openAiBaseUrl.lowercase()
        return lower.contains("localhost") || lower.contains("127.0.0.1") || lower.contains("192.168.") || lower.contains("10.0.")
    }

    private fun extractApiErrorMessage(code: Int, body: String): String {
        val parsed = runCatching {
            val obj = json.parseToJsonElement(body).jsonObject
            val errObj = obj["error"]
            when (errObj) {
                is JsonObject -> errObj["message"]?.jsonPrimitive?.contentOrNull
                is JsonPrimitive -> errObj.contentOrNull
                else -> null
            }
        }.getOrNull()
        return if (!parsed.isNullOrBlank()) "HTTP $code: $parsed" else "HTTP $code error"
    }

    private class RateLimitException(val retryAfterMs: Long, message: String) : IOException(message)
}
