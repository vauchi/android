// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.assembly

import app.vauchi.contract.Command
import app.vauchi.contract.Event
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
        session.close()
        assertEquals(1, attempts)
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
