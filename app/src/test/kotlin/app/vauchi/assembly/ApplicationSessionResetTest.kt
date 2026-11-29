// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.assembly

import app.vauchi.contract.Command
import app.vauchi.contract.Event
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Test

class ApplicationSessionResetTest {
    @Test
    fun `initial reset discards old callbacks and later native effects`() = runTest {
        val events = mutableListOf<String>()
        val commands = mutableListOf<Command>()
        var closed = 0
        val core = object : ApplicationCore {
            override suspend fun initialCommands() = listOf(Command.ResetApplication, Command.PerformNativeBack)
            override suspend fun dispatch(eventJson: String): List<Command> { events.add(eventJson); return emptyList() }
        }
        val native = native({ closed++ }) { commands.add(it) }
        val session = ApplicationSession(backgroundScope, core, native, SessionLimits(4, 1024), StandardTestDispatcher(testScheduler))
        assertEquals(true, session.offer(Event.QrScanned("old")))
        assertEquals(true, session.start())
        runCurrent()
        assertEquals(listOf(Command.ResetApplication), commands)
        assertEquals(emptyList<String>(), events)
        assertEquals(SessionStatus.ResetRequested, session.status.value)
        assertEquals(1, closed)
        assertEquals(false, session.offer(Event.QrScanned("late")))
    }

    @Test
    fun `reset fences a full inbox before executing native cleanup`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val core = object : ApplicationCore {
            override suspend fun initialCommands(): List<Command> = emptyList()
            override suspend fun dispatch(eventJson: String): List<Command> {
                events.add(eventJson)
                gate.await()
                return listOf(Command.ResetApplication)
            }
        }
        lateinit var session: ApplicationSession
        var closed = 0
        val native = native({ closed++ }) {
            assertEquals(Command.ResetApplication, it)
            assertEquals(false, session.offer(Event.QrScanned("late-native")))
        }
        session = ApplicationSession(backgroundScope, core, native, SessionLimits(2, 1024), StandardTestDispatcher(testScheduler))
        assertEquals(true, session.start())
        assertEquals(true, session.offer(Event.AppBackgrounded))
        runCurrent()
        assertEquals(true, session.offer(Event.QrScanned("queued-old")))
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf("\"AppBackgrounded\""), events)
        assertEquals(SessionStatus.ResetRequested, session.status.value)
        assertEquals(1, closed)
    }

    @Test
    fun `reset execution failure closes resources and reports a fixed outcome`() = runTest {
        val core = object : ApplicationCore {
            override suspend fun initialCommands() = listOf(Command.ResetApplication)
            override suspend fun dispatch(eventJson: String): List<Command> = emptyList()
        }
        var closed = 0
        val session = ApplicationSession(backgroundScope, core,
            native({ closed++ }) { error("private reset failure") }, SessionLimits(4, 1024), StandardTestDispatcher(testScheduler))
        assertEquals(true, session.start())
        runCurrent()
        assertEquals(SessionStatus.Failed(SessionFailure.ExecutionFailed), session.status.value)
        assertEquals(1, closed)
        assertEquals(false, session.offer(Event.AppBackgrounded))
    }

    @Test
    fun `host cancellation closes ports even while native reset cannot finish`() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val gate = CompletableDeferred<Unit>()
        val core = object : ApplicationCore {
            override suspend fun initialCommands() = listOf(Command.ResetApplication)
            override suspend fun dispatch(eventJson: String): List<Command> = emptyList()
        }
        var closed = 0
        val native = object : ApplicationPorts {
            override suspend fun execute(command: Command): Boolean {
                withContext(NonCancellable) { gate.await() }
                return true
            }
            override fun close() { closed++ }
        }
        val session = ApplicationSession(scope, core, native, SessionLimits(4, 1024), StandardTestDispatcher(testScheduler))
        assertEquals(true, session.start())
        runCurrent()
        scope.cancel()
        try {
            assertEquals(1, closed)
            assertEquals(SessionStatus.Closed, session.status.value)
        } finally {
            gate.complete(Unit)
            runCurrent()
        }
    }

    @Test
    fun `fresh session accepts its own events while old callback references remain retired`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val oldCore = object : ApplicationCore {
            override suspend fun initialCommands() = listOf(Command.ResetApplication)
            override suspend fun dispatch(eventJson: String): List<Command> = error("Retired event reached Core")
        }
        var oldClosed = 0
        val old = ApplicationSession(backgroundScope, oldCore, native({ oldClosed++ }) {}, SessionLimits(4, 1024), dispatcher)
        val oldCallback = old::offer
        assertEquals(true, old.start())
        runCurrent()
        old.closeAndJoin()
        val events = mutableListOf<String>()
        val freshCore = object : ApplicationCore {
            override suspend fun initialCommands(): List<Command> = emptyList()
            override suspend fun dispatch(eventJson: String): List<Command> { events.add(eventJson); return emptyList() }
        }
        var freshClosed = 0
        val fresh = ApplicationSession(backgroundScope, freshCore, native({ freshClosed++ }) {}, SessionLimits(4, 1024), dispatcher)
        assertEquals(true, fresh.start())
        assertEquals(false, oldCallback(Event.QrScanned("old")))
        assertEquals(true, fresh.offer(Event.QrScanned("fresh")))
        runCurrent()
        assertEquals(listOf("{\"QrScanned\":{\"data\":\"fresh\"}}"), events)
        assertEquals(1, oldClosed)
        assertEquals(0, freshClosed)
        fresh.closeAndJoin()
        assertEquals(1, freshClosed)
    }

    private fun native(onClose: () -> Unit, onExecute: (Command) -> Unit) = object : ApplicationPorts {
        override suspend fun execute(command: Command): Boolean { onExecute(command); return true }
        override fun close() = onClose()
    }
}
