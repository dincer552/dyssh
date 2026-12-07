package com.dincer552.dyssh

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiAgentHistoryTest {
    private val generatedContinuation =
        "Agent exceeded maximum tool iterations (8). Please provide your best answer based on the work completed so far. Summarize what you accomplished and what remains to be done."

    @Test
    fun hidesSyntheticAgentContinuationFromUserHistory() {
        assertTrue(isSyntheticAgentContinuationPrompt("user", generatedContinuation))
    }

    @Test
    fun preservesOrdinaryUserMessages() {
        assertFalse(isSyntheticAgentContinuationPrompt("user", "Please inspect the latest APK release."))
    }

    @Test
    fun doesNotHideAssistantMessages() {
        assertFalse(isSyntheticAgentContinuationPrompt("assistant", generatedContinuation))
    }

    @Test
    fun requiresWholeMessageMatch() {
        assertFalse(isSyntheticAgentContinuationPrompt("user", "$generatedContinuation Additional text"))
    }
}
