// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.assembly

import app.vauchi.contract.Command
import app.vauchi.contract.ContractJson
import app.vauchi.contract.Event
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Test

class ApplicationSessionOwnershipTest {
    @Test
    fun `construction cannot run native work before the host assigns its owner`() = runTest {
        val scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        val observed = mutableListOf<Boolean>()
        var constructed = false
        val core = object : ApplicationCore {
            override suspend fun initialCommands(): List<Command> {
                observed.add(constructed)
                return emptyList()
            }
            override suspend fun dispatch(eventJson: String): List<Command> = emptyList()
        }
        val session = ApplicationSession(scope, core, ports(), SessionLimits(4, 1024), UnconfinedTestDispatcher(testScheduler))
        constructed = true
        try {
            assertEquals(emptyList<Boolean>(), observed)
            assertEquals(true, session.start())
            assertEquals(false, session.start())
            assertEquals(listOf(true), observed)
        } finally {
            session.close()
            scope.cancel()
        }
    }

    @Test
    fun `cancellation inside an active native operation is a failure`() = runTest {
        val core = object : ApplicationCore {
            override suspend fun initialCommands() = listOf(Command.ReloadTheme)
            override suspend fun dispatch(eventJson: String): List<Command> = emptyList()
        }
        val native = ports { throw CancellationException("private internal timeout") }
        val session = startedSession(backgroundScope, core, native, SessionLimits(4, 1024))
        runCurrent()
        assertEquals(SessionStatus.Failed(SessionFailure.ExecutionFailed), session.status.value)
    }

    @Test
    fun `parent cancellation fences native resources while Core has not returned`() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val gate = CompletableDeferred<Unit>()
        var nativeClosed = 0
        val core = object : ApplicationCore {
            override suspend fun initialCommands(): List<Command> = emptyList()
            override suspend fun dispatch(eventJson: String): List<Command> {
                withContext(NonCancellable) { gate.await() }
                return emptyList()
            }
        }
        val session = startedSession(scope, core, ports(onClose = { nativeClosed++ }), SessionLimits(4, 1024))
        runCurrent()
        assertEquals(true, session.offer(Event.PresentationInvalidated))
        runCurrent()
        scope.cancel()
        runCurrent()
        try {
            assertEquals(1, nativeClosed)
            assertEquals(SessionStatus.Closed, session.status.value)
        } finally {
            gate.complete(Unit)
            runCurrent()
        }
    }

    @Test
    fun `failed native cleanup preserves the original admission failure`() = runTest {
        val core = object : ApplicationCore {
            override suspend fun initialCommands(): List<Command> = emptyList()
            override suspend fun dispatch(eventJson: String): List<Command> = emptyList()
        }
        var attempts = 0
        val native = ports(onClose = { attempts++; error("private cleanup detail") })
        val session = startedSession(backgroundScope, core, native, SessionLimits(1, 1024))
        assertEquals(true, session.offer(Event.AppBackgrounded))
        assertEquals(false, session.offer(Event.AppBackgrounded))
        assertEquals(SessionFailure.InboxFull, (session.status.value as SessionStatus.Failed).reason)
        assertEquals(true, (session.status.value as SessionStatus.Failed).cleanupFailed)
        session.close()
        assertEquals(1, attempts)
    }

    @Test
    fun `close and join waits for an uncooperative Core call to return`() = runTest {
        val gate = CompletableDeferred<Unit>()
        val core = object : ApplicationCore {
            override suspend fun initialCommands(): List<Command> = emptyList()
            override suspend fun dispatch(eventJson: String): List<Command> {
                withContext(NonCancellable) { gate.await() }
                return listOf(Command.PerformNativeBack)
            }
        }
        val commands = mutableListOf<Command>()
        var nativeClosed = 0
        val session = startedSession(backgroundScope, core, ports({ nativeClosed++ }, { commands.add(it) }), SessionLimits(4, 1024))
        runCurrent()
        assertEquals(true, session.offer(Event.AppBackgrounded))
        runCurrent()
        var joined = false
        backgroundScope.launch { session.closeAndJoin(); joined = true }
        runCurrent()
        assertEquals(1, nativeClosed)
        assertEquals(false, joined)
        gate.complete(Unit)
        runCurrent()
        assertEquals(true, joined)
        assertEquals(emptyList<Command>(), commands)
    }

    @Test
    fun `one terminal result reports cleanup failure without an intermediate Closed`() = runTest {
        val core = emptyCore()
        val session = ApplicationSession(backgroundScope, core, ports(onClose = { error("cleanup detail") }), SessionLimits(4, 1024))
        val states = mutableListOf<SessionStatus>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { session.status.collect { states.add(it) } }
        session.close()
        assertEquals(listOf(SessionStatus.Starting, SessionStatus.Failed(SessionFailure.ExecutionFailed, true)), states)
        assertEquals(false, session.start())
    }

    @Test
    fun `exact UTF8 byte limit admits one complete event and rejects one byte less`() = runTest {
        val event = Event.QrScanned("😀")
        val bytes = ContractJson.encodeEvent(event).toByteArray(Charsets.UTF_8).size
        val exact = ApplicationSession(backgroundScope, emptyCore(), ports(), SessionLimits(2, bytes))
        assertEquals(true, exact.offer(event))
        exact.close()
        val smaller = ApplicationSession(backgroundScope, emptyCore(), ports(), SessionLimits(2, bytes - 1))
        assertEquals(false, smaller.offer(event))
        assertEquals(SessionStatus.Failed(SessionFailure.InboxFull), smaller.status.value)
    }

    @Test
    fun `FFI linkage failure is reported without escaping into the parent scope`() = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val core = object : ApplicationCore {
            override suspend fun initialCommands(): List<Command> = throw UnsatisfiedLinkError("private symbol detail")
            override suspend fun dispatch(eventJson: String): List<Command> = emptyList()
        }
        val session = startedSession(scope, core, ports(), SessionLimits(4, 1024))
        runCurrent()
        assertEquals(SessionStatus.Failed(SessionFailure.ExecutionFailed), session.status.value)
        assertEquals(true, scope.coroutineContext[kotlinx.coroutines.Job]!!.isActive)
        scope.cancel()
    }

    @Test
    fun `capacity stays reserved while a native command suspends`() = runTest {
        val bytes = ContractJson.encodeEvent(Event.AppBackgrounded).toByteArray(Charsets.UTF_8).size
        for (limits in listOf(SessionLimits(1, 1024), SessionLimits(2, bytes))) {
            val gate = CompletableDeferred<Unit>()
            val core = object : ApplicationCore {
                override suspend fun initialCommands(): List<Command> = emptyList()
                override suspend fun dispatch(eventJson: String) = listOf(Command.ReloadTheme)
            }
            var closed = 0
            val native = object : ApplicationPorts {
                override suspend fun execute(command: Command): Boolean { gate.await(); return true }
                override fun close() { closed++ }
            }
            val session = startedSession(backgroundScope, core, native, limits)
            runCurrent()
            assertEquals(true, session.offer(Event.AppBackgrounded))
            runCurrent()
            assertEquals(false, session.offer(Event.PresentationInvalidated))
            assertEquals(SessionStatus.Failed(SessionFailure.InboxFull), session.status.value)
            assertEquals(1, closed)
        }
    }

    @Test
    fun `public session dispatch never reenters Core on a native callback stack`() = runTest {
        val ready = CompletableDeferred<Unit>()
        val dispatchedThread = CompletableDeferred<Long>()
        val core = object : ApplicationCore {
            override suspend fun initialCommands(): List<Command> { ready.complete(Unit); return emptyList() }
            override suspend fun dispatch(eventJson: String): List<Command> {
                dispatchedThread.complete(Thread.currentThread().id)
                return emptyList()
            }
        }
        val session = ApplicationSession(backgroundScope, core, ports(), SessionLimits(4, 1024))
        assertEquals(true, session.start())
        ready.await()
        val nativeThread = Thread.currentThread().id
        assertEquals(true, session.offer(Event.AppBackgrounded))
        assertEquals(false, nativeThread == dispatchedThread.await())
        session.closeAndJoin()
    }

    @Test
    fun `reentrant close refuses callbacks and skips later commands in the batch`() = runTest {
        val core = object : ApplicationCore {
            override suspend fun initialCommands() = listOf(Command.ReloadTheme, Command.PerformNativeBack)
            override suspend fun dispatch(eventJson: String): List<Command> = error("Closed callbacks cannot reach Core")
        }
        lateinit var session: ApplicationSession
        val commands = mutableListOf<Command>()
        var closed = 0
        val native = ports({ closed++ }) { command ->
            commands.add(command)
            session.close()
            assertEquals(false, session.offer(Event.PresentationInvalidated))
        }
        session = startedSession(backgroundScope, core, native, SessionLimits(4, 1024))
        runCurrent()
        assertEquals(listOf(Command.ReloadTheme), commands)
        assertEquals(SessionStatus.Closed, session.status.value)
        assertEquals(1, closed)
    }

    private fun emptyCore() = object : ApplicationCore {
        override suspend fun initialCommands(): List<Command> = emptyList()
        override suspend fun dispatch(eventJson: String): List<Command> = emptyList()
    }

    private fun ports(
        onClose: () -> Unit = {},
        onExecute: (Command) -> Unit = {},
    ) = object : ApplicationPorts {
        override suspend fun execute(command: Command): Boolean {
            onExecute(command)
            return true
        }
        override fun close() = onClose()
    }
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
