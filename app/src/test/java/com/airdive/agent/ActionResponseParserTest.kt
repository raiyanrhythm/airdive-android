package com.airdive.agent

import com.airdive.agent.agent.ActionResponseParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ActionResponseParserTest {

    @Test
    fun acceptsDecimalAndQuotedNumbers() {
        val turn = ActionResponseParser.parse(
            """{"status":"continue","actions":[{"type":"tap","element_id":"4"},{"type":"tap","x":500.0,"y":"249.6"}]}"""
        ).getOrThrow()
        assertEquals(4, turn.actions[0].elementId)
        assertEquals(500, turn.actions[1].x)
        assertEquals(250, turn.actions[1].y)
    }

    @Test
    fun oneBrokenActionDoesNotDiscardTheReply() {
        val turn = ActionResponseParser.parse(
            """{"status":"continue","spoken_reply":null,"actions":[{"element_id":1},"tap",{"type":"back"}]}"""
        ).getOrThrow()
        assertEquals(listOf("back"), turn.actions.map { it.type })
        assertEquals("", turn.spokenReply)
    }

    @Test
    fun ignoresTextAndBracesAroundTheObject() {
        val turn = ActionResponseParser.parse(
            """I will use {the search box}. {"status":"done","spoken_reply":"Use } and { freely"} Hope {that} helps"""
        ).getOrThrow()
        assertEquals("done", turn.status)
        assertEquals("Use } and { freely", turn.spokenReply)
    }

    @Test
    fun cutOffReplyIsAnErrorAndNeverAPartialAction() {
        val raw = """{"status":"continue","actions":[{"type":"tap","element_id":3},{"type":"ta"""
        assertNull(ActionResponseParser.extractJsonObject(raw))
        assertTrue(ActionResponseParser.parse(raw).isFailure)
    }
}
