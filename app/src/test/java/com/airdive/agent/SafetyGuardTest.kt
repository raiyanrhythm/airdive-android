package com.airdive.agent

import com.airdive.agent.agent.SafetyGuard
import com.airdive.agent.model.AgentAction
import com.airdive.agent.model.ScreenSnapshot
import com.airdive.agent.model.UiNodeSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyGuardTest {

    private fun screen(vararg nodes: UiNodeSnapshot) = ScreenSnapshot(1000, 1000, "app", "", nodes.toList())

    private fun risk(label: String, type: String = "tap") =
        SafetyGuard.checkSensitiveAction(AgentAction(type = type, elementId = 1), screen(node(1, label)))

    @Test
    fun matchesWholeWordsOnly() {
        listOf("Information", "Occupied", "Display", "Payload", "Buyer guide", "Formatting").forEach { assertNull(it, risk(it)) }
        listOf("Pay", "Pay ₹500", "Buy now", "Delete", "UPI", "Uninstall").forEach { assertNotNull(it, risk(it)) }
    }

    @Test
    fun matchesOtherLanguages() {
        listOf("হটান", "সেটিংস", "सेटिंग्स").forEach { assertNull(it, risk(it)) }
        listOf("মুছে ফেলুন", "সেন্ড মানি", "हटाएं", "ادائیگی", "Eliminar").forEach { assertNotNull(it, risk(it)) }
    }

    @Test
    fun findsTheButtonUnderCoordinatesEvenInsideALargerBox() {
        val snapshot = screen(
            node(1, "Order summary", bounds = intArrayOf(0, 0, 1000, 1000)),
            node(2, "Pay now", bounds = intArrayOf(400, 400, 600, 600))
        )
        assertNotNull(SafetyGuard.checkSensitiveAction(AgentAction(type = "tap", x = 500, y = 500), snapshot))
        // A made-up element id falls back to the coordinates, so it must be checked there too.
        assertNotNull(SafetyGuard.checkSensitiveAction(AgentAction(type = "tap", elementId = 99, x = 500, y = 500), snapshot))
        assertNull(SafetyGuard.checkSensitiveAction(AgentAction(type = "tap", x = 100, y = 100), snapshot))
    }

    @Test
    fun checksSwipesIconButtonsAndPasswordFields() {
        assertNotNull(risk("Slide to pay", type = "swipe"))
        assertNotNull(
            SafetyGuard.checkSensitiveAction(
                AgentAction(type = "tap", elementId = 1), screen(node(1, "").copy(resourceId = "btnDelete"))
            )
        )
        assertNotNull(
            SafetyGuard.checkSensitiveAction(
                AgentAction(type = "type_text", elementId = 1, text = "x"), screen(node(1, "").copy(isPassword = true))
            )
        )
        assertNull(risk("Search what to buy", type = "type_text"))
    }

    @Test
    fun understandsStopYesAndNo() {
        listOf("Stop!", "please stop", "stop it now", "ruko", "থামো", "बंद करो।", "Stop, please.").forEach {
            assertTrue(it, SafetyGuard.isStopCommand(it))
        }
        listOf("stop the music", "don't stop", "open the bus stop app").forEach { assertFalse(it, SafetyGuard.isStopCommand(it)) }

        listOf("Yes", "yes please", "Go ahead.", "हाँ", "হ্যাঁ", "do it").forEach {
            assertEquals(it, SafetyGuard.Answer.YES, SafetyGuard.parseAnswer(it))
        }
        listOf("No", "don't do it", "না", "नहीं").forEach { assertEquals(it, SafetyGuard.Answer.NO, SafetyGuard.parseAnswer(it)) }
        listOf("yes but use the other card", "what is it", "ok wait").forEach { assertNull(it, SafetyGuard.parseAnswer(it)) }
    }
}

fun node(
    id: Int,
    text: String,
    editable: Boolean = false,
    bounds: IntArray = intArrayOf(0, id * 100, 200, id * 100 + 80)
) = UiNodeSnapshot(
    id = id, text = text, contentDescription = "", className = "View", resourceId = "",
    left = bounds[0], top = bounds[1], right = bounds[2], bottom = bounds[3],
    isClickable = true, isEditable = editable, isScrollable = false
)
