// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.assembly

import app.vauchi.contract.Command
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Native prompts must not hold the Core command pump (#773). Each native
 * owner gets one unfinished operation; its own close fences OS execution
 * and callbacks immediately, even when coroutine cancellation is delayed.
 */
internal class AsyncApplicationPorts(
    scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
    private val isDeferred: (Command) -> Boolean,
    private val executeImmediate: (Command) -> Boolean,
    private val executeDeferred: suspend (Command) -> Boolean,
    private val release: () -> Unit,
    private val onFailure: () -> Unit,
) : ApplicationPorts {
    private val guard = Any()
    private val owner = SupervisorJob(scope.coroutineContext[Job])
    private val operations = CoroutineScope(scope.coroutineContext + owner + dispatcher)
    private var pending: Job? = null
    private var closed = false
    private var failed = false

    override suspend fun execute(command: Command): Boolean =
        withContext(dispatcher) {
            if (!isDeferred(command)) {
                if (synchronized(guard) { closed || !owner.isActive }) false else executeImmediate(command)
            } else {
                val task =
                    synchronized(guard) {
                        if (closed || !owner.isActive || pending != null) {
                            null
                        } else {
                            operations.launch(start = CoroutineStart.LAZY) { runDeferred(command) }.also { pending = it }
                        }
                    }
                if (task == null) {
                    false
                } else {
                    task.start()
                    true
                }
            }
        }

    private suspend fun runDeferred(command: Command) {
        val task = currentCoroutineContext()[Job]
        try {
            currentCoroutineContext().ensureActive()
            if (!executeDeferred(command)) reportFailure()
        } catch (error: CancellationException) {
            if (owner.isActive) reportFailure()
        } catch (_: LinkageError) {
            reportFailure()
        } catch (_: Exception) {
            reportFailure()
        } catch (error: Throwable) {
            reportFailure()
            throw error
        } finally {
            synchronized(guard) { if (pending === task) pending = null }
        }
    }

    private fun reportFailure() {
        val notify =
            synchronized(guard) {
                if (closed || failed) {
                    false
                } else {
                    failed = true
                    true
                }
            }
        if (notify) onFailure()
    }

    override fun close() {
        synchronized(guard) {
            if (closed) return
            closed = true
        }
        try {
            release()
        } finally {
            owner.cancel()
        }
    }
}
