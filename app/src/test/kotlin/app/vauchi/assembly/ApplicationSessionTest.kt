// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.assembly

import app.vauchi.contract.Command
import app.vauchi.contract.Event
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class ApplicationSessionTest {
    @Test
    fun `native callbacks wait until the current command batch finishes`() = runTest {
        val order = mutableListOf<String>()
        val core = RecordingCore(order, listOf(Command.ReloadTheme, Command.PerformNativeBack))
        lateinit var session: ApplicationSession
        val ports = RecordingPorts(order) { command ->
            if (command == Command.ReloadTheme) {
                assertEquals(true, session.offer(Event.PresentationInvalidated))
                assertEquals(emptyList<String>(), core.events)
            }
        }
        session = startedSession(backgroundScope, core, ports, SessionLimits(4, 1024))
        runCurrent()
        assertEquals(listOf("initial", "ReloadTheme", "PerformNativeBack", "dispatch"), order)
        assertEquals(listOf("\"PresentationInvalidated\""), core.events)
        session.close()
        assertEquals(1, ports.closed)
    }

    @Test
    fun `overflow includes the event currently being dispatched and closes native resources`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val core = RecordingCore(onDispatch = { gate.await() })
        val ports = RecordingPorts()
        val session = startedSession(backgroundScope, core, ports, SessionLimits(2, 1024))
        runCurrent()
        assertEquals(true, session.offer(Event.PresentationInvalidated))
        runCurrent()
        assertEquals(true, session.offer(Event.AppBackgrounded))
        assertEquals(false, session.offer(Event.PresentationInvalidated))
        assertEquals(SessionStatus.Failed(SessionFailure.InboxFull), session.status.value)
        assertEquals(1, ports.closed)
        assertEquals(false, session.offer(Event.AppBackgrounded))
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf("\"PresentationInvalidated\""), core.events)
        session.close()
        assertEquals(1, ports.closed)
    }

    @Test
    fun `byte budget counts encoded UTF8 rather than UTF16 characters`() = runTest {
        val ports = RecordingPorts()
        val session = startedSession(backgroundScope, RecordingCore(), ports, SessionLimits(4, 32))
        runCurrent()
        assertEquals(false, session.offer(Event.QrScanned("😀😀")))
        assertEquals(SessionStatus.Failed(SessionFailure.InboxFull), session.status.value)
        assertEquals(1, ports.closed)
    }

    @Test
    fun `close discards queued events and is idempotent`() = runTest {
        val core = RecordingCore()
        val ports = RecordingPorts()
        val session = startedSession(backgroundScope, core, ports, SessionLimits(4, 1024))
        assertEquals(true, session.offer(Event.PresentationInvalidated))
        session.close()
        session.close()
        runCurrent()
        assertEquals(SessionStatus.Closed, session.status.value)
        assertEquals(emptyList<String>(), core.events)
        assertEquals(1, ports.closed)
        assertEquals(false, session.offer(Event.PresentationInvalidated))
    }

    @Test
    fun `unhandled command terminates the batch before later native effects`() = runTest {
        val core = RecordingCore(initial = listOf(Command.ReloadTheme, Command.PerformNativeBack))
        val ports = RecordingPorts(handled = false)
        val session = startedSession(backgroundScope, core, ports, SessionLimits(4, 1024))
        runCurrent()
        assertEquals(listOf(Command.ReloadTheme), ports.commands)
        assertEquals(SessionStatus.Failed(SessionFailure.UnhandledCommand), session.status.value)
        assertEquals(1, ports.closed)
    }

    @Test
    fun `engine failure exposes a fixed outcome and closes native resources`() = runTest {
        val core = RecordingCore(onDispatch = { error("private payload must not escape") })
        val ports = RecordingPorts()
        val session = startedSession(backgroundScope, core, ports, SessionLimits(4, 1024))
        runCurrent()
        assertEquals(true, session.offer(Event.AppBackgrounded))
        runCurrent()
        assertEquals(SessionStatus.Failed(SessionFailure.ExecutionFailed), session.status.value)
        assertEquals(1, ports.closed)
    }

    @Test
    fun `parent cancellation closes ports and refuses further callbacks`() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val ports = RecordingPorts()
        val session = startedSession(scope, RecordingCore(), ports, SessionLimits(4, 1024))
        runCurrent()
        scope.cancel()
        advanceUntilIdle()
        assertEquals(SessionStatus.Closed, session.status.value)
        assertEquals(1, ports.closed)
        assertEquals(false, session.offer(Event.PresentationInvalidated))
    }

    @Test
    fun `completed dispatch releases count and byte reservations`() = runTest {
        val core = RecordingCore()
        val ports = RecordingPorts()
        val session = startedSession(backgroundScope, core, ports, SessionLimits(1, 32))
        runCurrent()
        repeat(10) {
            assertEquals(true, session.offer(Event.PresentationInvalidated))
            runCurrent()
        }
        assertEquals(List(10) { "\"PresentationInvalidated\"" }, core.events)
        assertEquals(SessionStatus.Running, session.status.value)
        session.close()
    }

    @Test
    fun `byte budget includes the event waiting for Core`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val core = RecordingCore(onDispatch = { gate.await() })
        val ports = RecordingPorts()
        val session = startedSession(backgroundScope, core, ports, SessionLimits(4, 50))
        runCurrent()
        assertEquals(true, session.offer(Event.PresentationInvalidated))
        runCurrent()
        assertEquals(false, session.offer(Event.QrScanned("a")))
        assertEquals(SessionStatus.Failed(SessionFailure.InboxFull), session.status.value)
        assertEquals(1, ports.closed)
    }

    @Test
    fun `admitted wire snapshot survives later mutation of the supplied event`() = runTest {
        val core = RecordingCore()
        val session = startedSession(backgroundScope, core, RecordingPorts(), SessionLimits(4, 1024))
        val bytes = mutableListOf(1u.toUByte())
        assertEquals(true, session.offer(Event.BleDeviceDiscovered(bytes, "peer", -60)))
        bytes[0] = 2u.toUByte()
        runCurrent()
        assertEquals(listOf("{\"BleDeviceDiscovered\":{\"adv_data\":[1],\"id\":\"peer\",\"rssi\":-60}}"), core.events)
        session.close()
    }

    @Test
    fun `invalid native event terminates with a fixed codec outcome`() = runTest {
        val core = RecordingCore()
        val ports = RecordingPorts()
        val session = startedSession(backgroundScope, core, ports, SessionLimits(4, 1024))
        runCurrent()
        assertEquals(false, session.offer(Event.QrScanned("\uD800")))
        assertEquals(SessionStatus.Failed(SessionFailure.InvalidEvent), session.status.value)
        assertEquals(emptyList<String>(), core.events)
        assertEquals(1, ports.closed)
    }

    @Test
    fun `callback during parent cancellation reports normal closure rather than overflow`() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val ports = RecordingPorts()
        val session = startedSession(scope, RecordingCore(), ports, SessionLimits(4, 1024))
        runCurrent()
        scope.cancel()
        assertEquals(false, session.offer(Event.PresentationInvalidated))
        assertEquals(SessionStatus.Closed, session.status.value)
        assertEquals(1, ports.closed)
        runCurrent()
    }
}

private class RecordingCore(
    private val order: MutableList<String> = mutableListOf(),
    private val initial: List<Command> = emptyList(),
    private val onDispatch: suspend () -> Unit = {},
) : ApplicationCore {
    val events = mutableListOf<String>()

    override suspend fun initialCommands(): List<Command> {
        order.add("initial")
        return initial
    }

    override suspend fun dispatch(eventJson: String): List<Command> {
        order.add("dispatch")
        events.add(eventJson)
        onDispatch()
        return emptyList()
    }
}

private class RecordingPorts(
    private val order: MutableList<String> = mutableListOf(),
    private val handled: Boolean = true,
    private val onExecute: (Command) -> Unit = {},
) : ApplicationPorts {
    val commands = mutableListOf<Command>()
    var closed = 0

    override suspend fun execute(command: Command): Boolean {
        order.add(command.toString())
        commands.add(command)
        onExecute(command)
        return handled
    }

    override fun close() { closed++ }
}

private fun kotlinx.coroutines.test.TestScope.startedSession(
    scope: CoroutineScope,
    core: ApplicationCore,
    ports: ApplicationPorts,
    limits: SessionLimits,
): ApplicationSession =
    ApplicationSession(scope, core, ports, limits, StandardTestDispatcher(testScheduler)).also {
        assertEquals(true, it.start())
    }
