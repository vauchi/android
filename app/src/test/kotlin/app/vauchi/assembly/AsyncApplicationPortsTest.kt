// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.assembly

import app.vauchi.contract.Command
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import kotlin.coroutines.ContinuationInterceptor

class AsyncApplicationPortsTest {
    @Test
    fun `waiting OS prompt does not block the next immediate command`() =
        runTest {
            val answer = CompletableDeferred<Boolean>()
            val received = mutableListOf<Command>()
            var failures = 0
            val port =
                adapter(
                    backgroundScope,
                    executeImmediate = {
                        received.add(it)
                        true
                    },
                    executeDeferred = { answer.await() },
                    onFailure = { failures++ },
                )
            assertEquals(true, port.execute(Command.RequestBiometricUnlock))
            assertEquals(true, port.execute(Command.ReloadTheme))
            assertEquals(listOf(Command.ReloadTheme), received)
            answer.complete(true)
            runCurrent()
            assertEquals(0, failures)
            port.close()
        }

    @Test
    fun `unsupported immediate command falls through to its next native owner`() =
        runTest {
            var deferred = 0
            val port =
                adapter(backgroundScope, executeImmediate = { false }, executeDeferred = {
                    deferred++
                    true
                })
            assertEquals(false, port.execute(Command.PerformNativeBack))
            assertEquals(0, deferred)
            port.close()
        }

    @Test
    fun `each native owner admits one unfinished asynchronous operation`() =
        runTest {
            val answer = CompletableDeferred<Boolean>()
            var failures = 0
            val port = adapter(backgroundScope, executeDeferred = { answer.await() }, onFailure = { failures++ })
            assertEquals(true, port.execute(Command.RequestBiometricUnlock))
            assertEquals(false, port.execute(Command.RequestBiometricUnlock))
            answer.complete(true)
            runCurrent()
            assertEquals(true, port.execute(Command.RequestBiometricUnlock))
            runCurrent()
            assertEquals(0, failures)
            port.close()
        }

    @Test
    fun `close cancels the OS operation and fences both command routes`() =
        runTest {
            val answer = CompletableDeferred<Boolean>()
            var cancelled = false
            var released = 0
            var failures = 0
            val port =
                adapter(
                    backgroundScope,
                    executeImmediate = { error("closed native owner executed") },
                    executeDeferred = {
                        try {
                            answer.await()
                        } finally {
                            cancelled = true
                        }
                    },
                    release = { released++ },
                    onFailure = { failures++ },
                )
            assertEquals(true, port.execute(Command.RequestBiometricUnlock))
            runCurrent()
            port.close()
            port.close()
            runCurrent()
            assertEquals(true, cancelled)
            assertEquals(1, released)
            assertEquals(0, failures)
            assertEquals(false, port.execute(Command.ReloadTheme))
            assertEquals(false, port.execute(Command.RequestBiometricUnlock))
        }

    @Test
    fun `deferred native refusal terminates the real application session`() =
        runTest {
            val answer = CompletableDeferred<Boolean>()
            lateinit var session: ApplicationSession
            var released = 0
            val native =
                adapter(
                    backgroundScope,
                    executeDeferred = { answer.await() },
                    release = { released++ },
                    onFailure = { session.failNativeOperation() },
                )
            val core =
                object : ApplicationCore {
                    override suspend fun initialCommands() = listOf(Command.RequestBiometricUnlock)

                    override suspend fun dispatch(eventJson: String): List<Command> = emptyList()
                }
            session = ApplicationSession(backgroundScope, core, native, SessionLimits(4, 1024), StandardTestDispatcher(testScheduler))
            session.start()
            runCurrent()
            assertEquals(SessionStatus.Running, session.status.value)
            answer.complete(false)
            runCurrent()
            assertEquals(SessionStatus.Failed(SessionFailure.ExecutionFailed), session.status.value)
            assertEquals(1, released)
        }

    @Test
    fun `internal cancellation from an active OS operation reports failure`() =
        runTest {
            var failures = 0
            val port =
                adapter(
                    backgroundScope,
                    executeDeferred = { throw CancellationException("private timeout") },
                    onFailure = { failures++ },
                )
            assertEquals(true, port.execute(Command.RequestBiometricUnlock))
            runCurrent()
            assertEquals(1, failures)
            port.close()
        }

    @Test
    fun `native exception reports one fixed failure and retires its owner`() =
        runTest {
            var failures = 0
            var released = 0
            lateinit var port: AsyncApplicationPorts
            port =
                adapter(
                    backgroundScope,
                    executeDeferred = { error("private OS detail") },
                    release = { released++ },
                    onFailure = {
                        failures++
                        port.close()
                    },
                )
            assertEquals(true, port.execute(Command.RequestBiometricUnlock))
            runCurrent()
            assertEquals(1, failures)
            assertEquals(1, released)
            assertEquals(false, port.execute(Command.RequestBiometricUnlock))
        }

    @Test
    fun `failed native cleanup still cancels the pending OS operation`() =
        runTest {
            val answer = CompletableDeferred<Boolean>()
            var cancelled = false
            var failures = 0
            var released = 0
            val port =
                adapter(
                    backgroundScope,
                    executeDeferred = {
                        try {
                            answer.await()
                        } finally {
                            cancelled = true
                        }
                    },
                    release = {
                        released++
                        error("private cleanup detail")
                    },
                    onFailure = { failures++ },
                )
            assertEquals(true, port.execute(Command.RequestBiometricUnlock))
            runCurrent()
            val error = assertThrows(IllegalStateException::class.java) { port.close() }
            assertEquals("private cleanup detail", error.message)
            runCurrent()
            assertEquals(true, cancelled)
            assertEquals(0, failures)
            port.close()
            assertEquals(1, released)
        }

    private fun adapter(
        scope: CoroutineScope,
        executeImmediate: (Command) -> Boolean = { true },
        executeDeferred: suspend (Command) -> Boolean = { true },
        release: () -> Unit = {},
        onFailure: () -> Unit = {},
    ) = AsyncApplicationPorts(
        scope,
        scope.coroutineContext[ContinuationInterceptor] as CoroutineDispatcher,
        isDeferred = { it == Command.RequestBiometricUnlock },
        executeImmediate,
        executeDeferred,
        release,
        onFailure,
    )
}
