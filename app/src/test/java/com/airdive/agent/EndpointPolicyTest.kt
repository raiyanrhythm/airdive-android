package com.airdive.agent

import com.airdive.agent.model.AgentSettings
import com.airdive.agent.model.EndpointPolicy
import com.airdive.agent.model.ProviderType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EndpointPolicyTest {

    @Test
    fun allowsPlainHttpOnlyOnTheLocalNetwork() {
        listOf("http://localhost:11434/v1", "http://192.168.1.20:11434/v1", "http://10.0.0.5/v1", "http://172.20.1.1/v1", "http://mac.local:1234/v1")
            .forEach { assertNull(it, EndpointPolicy.problemWith(it)) }
        listOf("http://api.example.com/v1", "http://192.168.1.20.evil.com/v1", "http://172.40.1.1/v1", "openrouter.ai/api", "")
            .forEach { assertNotNull(it, EndpointPolicy.problemWith(it)) }
        assertFalse(EndpointPolicy.isLocalNetwork("https://api10.0.example.com/v1"))
    }

    @Test
    fun eachProviderOnlySeesItsOwnKey() {
        val settings = AgentSettings(apiKey = "google", openAiApiKey = "")
        assertEquals("google", settings.activeApiKey)
        val openRouter = settings.copy(provider = ProviderType.OPENAI_COMPATIBLE)
        assertEquals("", openRouter.activeApiKey)
        assertFalse(openRouter.hasUsableCredentials)
        assertTrue(openRouter.copy(openAiBaseUrl = "http://192.168.0.2:11434/v1").hasUsableCredentials)
    }
}
