package com.dincer552.dyssh

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiAgentHistoryTest {
    private val generatedContinuation =
        "Agent exceeded maximum tool iterations (8). Please provide your best answer based on the work completed so far. Summarize what you accomplished and what remains to be done."

    @Test
    fun hidesSyntheticAgentContinuationFromUserHistory() {
        assertTrue(isSyntheticHistoryMessage("user", generatedContinuation))
    }

    @Test
    fun hidesContextWindowPlaceholderFromUserHistory() {
        assertTrue(isSyntheticHistoryMessage("user", "[earlier turns omitted to fit the context window]"))
    }

    @Test
    fun preservesOrdinaryUserMessages() {
        assertFalse(isSyntheticHistoryMessage("user", "Please inspect the latest APK release."))
    }

    @Test
    fun doesNotHideAssistantMessages() {
        assertFalse(isSyntheticHistoryMessage("assistant", generatedContinuation))
    }

    @Test
    fun requiresWholeMessageMatch() {
        assertFalse(isSyntheticHistoryMessage("user", "$generatedContinuation Additional text"))
    }
}
