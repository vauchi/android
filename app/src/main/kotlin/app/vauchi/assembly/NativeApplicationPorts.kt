// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.assembly

import app.vauchi.contract.Command
import kotlinx.coroutines.CancellationException

/** Each adapter retains its own execution/closure fence from [ApplicationPorts]. */
class NativeApplicationPorts(ports: List<ApplicationPorts>) : ApplicationPorts {
    private val owners = ports.toList()
    private val guard = Any()
    private var closed = false

    override suspend fun execute(command: Command): Boolean {
        if (command == Command.ResetApplication) return reset(command)
        for (owner in owners) {
            if (isClosed()) return false
            if (owner.execute(command)) return true
        }
        return false
    }

    private suspend fun reset(command: Command): Boolean {
        var handled = false
        var failed = false
        for (owner in owners) {
            if (isClosed()) return false
            try {
                if (owner.execute(command)) handled = true
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                failed = true
            }
        }
        check(!failed) { "Native application reset failed" }
        return handled
    }

    override fun close() {
        synchronized(guard) {
            if (closed) return
            closed = true
        }
        var failed = false
        var fatal: Throwable? = null
        for (owner in owners.asReversed()) {
            try {
                owner.close()
            } catch (error: Throwable) {
                failed = true
                if (error !is Exception && fatal == null) fatal = error
            }
        }
        fatal?.let { throw it }
        check(!failed) { "Native application cleanup failed" }
    }

    override suspend fun awaitClosed() {
        for (owner in owners.asReversed()) owner.awaitClosed()
    }

    private fun isClosed(): Boolean = synchronized(guard) { closed }
}
