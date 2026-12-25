package com.airdive.agent

import com.airdive.agent.accessibility.AppLauncher
import com.airdive.agent.accessibility.ScreenTreeExtractor
import com.airdive.agent.agent.ActionResponseParser
import com.airdive.agent.agent.AgentPromptBuilder
import com.airdive.agent.agent.SafetyGuard
import com.airdive.agent.model.AgentAction
import com.airdive.agent.model.AgentMode
import com.airdive.agent.model.AgentSettings
import com.airdive.agent.model.ScreenSnapshot
import com.airdive.agent.model.UiNodeSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AirDiveCoreTest {

    private fun sampleSnapshot(): ScreenSnapshot = ScreenSnapshot(
        width = 1080,
        height = 2400,
        packageName = "com.example.shop",
        jpegBase64 = "",
        nodes = listOf(
            UiNodeSnapshot(
                id = 1,
                text = "Search products",
                contentDescription = "",
                className = "EditText",
                resourceId = "search_input",
                left = 80,
                top = 120,
                right = 1000,
                bottom = 220,
                isClickable = true,
                isEditable = true,
                isScrollable = false
            ),
            UiNodeSnapshot(
                id = 2,
                text = "Pay Now",
                contentDescription = "Complete checkout payment",
                className = "Button",
                resourceId = "pay_btn",
                left = 100,
                top = 2000,
                right = 980,
                bottom = 2160,
                isClickable = true,
                isEditable = false,
                isScrollable = false
            )
        )
    )

    @Test
    fun parsesFencedJsonResponseAccurately() {
        val raw = """
            Here is the next step:
            ```json
            {
              "thought": "Tap the search bar and type headphones",
              "status": "continue",
              "spoken_reply": "Searching for headphones.",
              "overlay_note": "Typing search query",
              "actions": [
                {"type": "type_text", "element_id": 1, "text": "headphones", "submit": true}
              ]
            }
            ```
        """.trimIndent()

        val parsed = ActionResponseParser.parse(raw).getOrThrow()
        assertEquals("continue", parsed.status)
        assertEquals("Searching for headphones.", parsed.spokenReply)
        assertEquals(1, parsed.actions.size)
        assertEquals("type_text", parsed.actions[0].type)
        assertEquals(1, parsed.actions[0].elementId)
        assertEquals("headphones", parsed.actions[0].text)
        assertEquals(true, parsed.actions[0].submit)
    }

    @Test
    fun resolvesElementIdAndNormalizedCoordinates() {
        val snap = sampleSnapshot()
        val byElement = ActionResponseParser.resolvePointPx(
            AgentAction(type = "tap", elementId = 1),
            snap
        )
        assertNotNull(byElement)
        assertEquals(540f, byElement!!.first, 0.5f)
        assertEquals(170f, byElement.second, 0.5f)

        val byCoords = ActionResponseParser.resolvePointPx(
            AgentAction(type = "tap", x = 500, y = 250),
            snap
        )
        assertNotNull(byCoords)
        assertEquals(540f, byCoords!!.first, 0.5f)
        assertEquals(600f, byCoords.second, 0.5f)
    }

    @Test
    fun detectsSensitiveActionsAndVerbalStopCommands() {
        val snap = sampleSnapshot()

        val payRisk = SafetyGuard.checkSensitiveAction(
            AgentAction(type = "tap", elementId = 2),
            snap
        )
        assertNotNull(payRisk)

        val searchRisk = SafetyGuard.checkSensitiveAction(
            AgentAction(type = "tap", elementId = 1),
            snap
        )
        assertNull(searchRisk)

        assertTrue(SafetyGuard.isStopCommand("Stop!"))
        assertTrue(SafetyGuard.isStopCommand("cancel that"))
        assertFalse(SafetyGuard.isStopCommand("open spotify and play jazz"))
    }

    @Test
    fun fuzzyMatchesInstalledApps() {
        val apps = listOf(
            AppLauncher.LaunchableApp("YouTube", "com.google.android.youtube"),
            AppLauncher.LaunchableApp("WhatsApp", "com.whatsapp"),
            AppLauncher.LaunchableApp("Maps", "com.google.android.apps.maps")
        )
        assertEquals("com.google.android.youtube", AppLauncher.findBestMatch(apps, "youtube")?.packageName)
        assertEquals("com.whatsapp", AppLauncher.findBestMatch(apps, "whats")?.packageName)
        assertEquals("com.google.android.apps.maps", AppLauncher.findBestMatch(apps, "Google Maps")?.packageName)
    }

    @Test
    fun buildsGuideOnlyPromptAndManifest() {
        val snap = sampleSnapshot()
        val manifest = ScreenTreeExtractor.formatManifest(snap.nodes, snap.width, snap.height, snap.packageName)
        assertTrue(manifest.contains("[1] \"Search products\""))
        assertTrue(manifest.contains("[2] \"Pay Now\""))

        val sysPrompt = AgentPromptBuilder.buildSystemPrompt(AgentSettings(mode = AgentMode.GUIDE_ONLY))
        assertTrue(sysPrompt.contains("MODE: GUIDE_ONLY"))
    }
}
