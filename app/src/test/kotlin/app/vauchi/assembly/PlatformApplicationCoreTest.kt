// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.assembly

import app.vauchi.contract.Command
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class PlatformApplicationCoreTest {
    @Test
    fun `initial commands decode through the SDK with hardware commands retained`() = runTest {
        val core = bridge("""{"commands":["ReloadTheme"],"hardware":["PerformNativeBack"]}""")
        assertEquals(listOf(Command.ReloadTheme, Command.PerformNativeBack), core.initialCommands())
    }

    @Test
    fun `dispatch forwards the canonical event without interpreting it`() = runTest {
        val observed = mutableListOf<String>()
        val core = PlatformApplicationCore({ """{"commands":[]}""" }, { event ->
            observed.add(event)
            """{"commands":["ReloadTheme"]}"""
        }, CoreResponseLimits(1024, 4), StandardTestDispatcher(testScheduler))
        assertEquals(listOf(Command.ReloadTheme), core.dispatch("\"PresentationInvalidated\""))
        assertEquals(listOf("\"PresentationInvalidated\""), observed)
    }

    @Test
    fun `malformed batches are refused with fixed text and no payload cause`() = runTest {
        val values = listOf("42", "[]", "{}", """{"commands":null}""",
            """{"commands":[],"hardware":null}""", """{"commands":[],"private":"hidden"}""",
            """{"commands":[{"UnknownCommand":{"private":"hidden"}}]}""")
        for (value in values) {
            val failure = refusal { bridge(value).initialCommands() }
            assertEquals("Core command batch refused", failure.message)
            assertEquals(null, failure.cause)
        }
    }

    @Test
    fun `response limit uses UTF8 bytes and admits its exact boundary`() = runTest {
        val value = """{"commands":[{"OpenExternalUrl":{"url":"https://example.org/😀"}}]}"""
        val failure = refusal { bridge(value, CoreResponseLimits(value.length, 4)).initialCommands() }
        assertEquals("Core command batch refused", failure.message)
        val exact = value.toByteArray(Charsets.UTF_8).size
        assertEquals(listOf(Command.OpenExternalUrl("https://example.org/😀")),
            bridge(value, CoreResponseLimits(exact, 4)).initialCommands())
    }

    @Test
    fun `command count limit includes both display and hardware arrays`() = runTest {
        val value = """{"commands":["ReloadTheme"],"hardware":["PerformNativeBack"]}"""
        assertEquals("Core command batch refused", refusal { bridge(value, CoreResponseLimits(1024, 1)).initialCommands() }.message)
        assertEquals(listOf(Command.ReloadTheme, Command.PerformNativeBack), bridge(value, CoreResponseLimits(1024, 2)).initialCommands())
    }

    @Test
    fun `invalid later command prevents every native effect in the batch`() = runTest {
        val core = bridge("""{"commands":["ReloadTheme",{"UnknownCommand":{}}]}""")
        val commands = mutableListOf<Command>()
        var closed = 0
        val native = object : ApplicationPorts {
            override suspend fun execute(command: Command): Boolean { commands.add(command); return true }
            override fun close() { closed++ }
        }
        val session = ApplicationSession(backgroundScope, core, native, SessionLimits(4, 1024), StandardTestDispatcher(testScheduler))
        assertEquals(true, session.start())
        runCurrent()
        assertEquals(emptyList<Command>(), commands)
        assertEquals(SessionStatus.Failed(SessionFailure.ExecutionFailed), session.status.value)
        assertEquals(1, closed)
    }

    @Test
    fun `native errors are refused without including their private details`() = runTest {
        val core = PlatformApplicationCore({ error("private native detail") }, { error("private dispatch detail") },
            CoreResponseLimits(1024, 4), StandardTestDispatcher(testScheduler))
        assertEquals("Core command batch refused", refusal { core.initialCommands() }.message)
        assertEquals("Core command batch refused", refusal { core.dispatch("\"PresentationInvalidated\"") }.message)
    }

    @Test
    fun `native cancellation remains cancellation for the session owner to classify`() = runTest {
        val core = PlatformApplicationCore({ throw CancellationException("cancelled native call") }, { """{"commands":[]}""" },
            CoreResponseLimits(1024, 4), StandardTestDispatcher(testScheduler))
        var cancelled = false
        try {
            core.initialCommands()
        } catch (error: CancellationException) {
            assertEquals("cancelled native call", error.message)
            cancelled = true
        }
        assertEquals(true, cancelled)
    }

    private fun TestScope.bridge(value: String, limits: CoreResponseLimits = CoreResponseLimits(1024, 4)) =
        PlatformApplicationCore({ value }, { value }, limits, StandardTestDispatcher(testScheduler))

    private suspend fun refusal(block: suspend () -> Unit): IllegalStateException {
        try { block() } catch (error: IllegalStateException) { return error }
        throw AssertionError("Expected Core command batch refusal")
    }
}
