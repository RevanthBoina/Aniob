package com.aniob.app.ui.screens

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatInputRoutingTest {
    @Test fun `running task defaults to same-task instruction`() {
        assertFalse(shouldQueueChatInput(isRunning = true, hasActiveTask = true, queueAsNextTask = false))
    }

    @Test fun `user can explicitly queue a separate task`() {
        assertTrue(shouldQueueChatInput(isRunning = true, hasActiveTask = true, queueAsNextTask = true))
    }

    @Test fun `response without active task queues rather than inventing task input`() {
        assertTrue(shouldQueueChatInput(isRunning = true, hasActiveTask = false, queueAsNextTask = false))
    }

    @Test fun `idle chat always starts a normal task`() {
        assertFalse(shouldQueueChatInput(isRunning = false, hasActiveTask = false, queueAsNextTask = true))
    }
}
