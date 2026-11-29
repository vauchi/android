// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.assembly

import app.vauchi.contract.Command
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class NativeApplicationPortsTest {
    @Test
    fun `ordinary command reaches its first accepting native owner only`() = runTest {
        val calls = mutableListOf<String>()
        val ports = NativeApplicationPorts(listOf(port("hardware", calls, false), port("display", calls, true), port("app", calls, true)))
        assertEquals(true, ports.execute(Command.ReloadTheme))
        assertEquals(listOf("hardware:ReloadTheme", "display:ReloadTheme"), calls)
        ports.close()
    }

    @Test
    fun `unsupported command is reported as unhandled`() = runTest {
        val calls = mutableListOf<String>()
        val ports = NativeApplicationPorts(listOf(port("hardware", calls, false), port("display", calls, false)))
        assertEquals(false, ports.execute(Command.PerformNativeBack))
        assertEquals(listOf("hardware:PerformNativeBack", "display:PerformNativeBack"), calls)
        ports.close()
    }

    @Test
    fun `reset reaches every native owner even after the first accepts`() = runTest {
        val calls = mutableListOf<String>()
        val ports = NativeApplicationPorts(listOf(port("app", calls, true), port("display", calls, true), port("hardware", calls, false)))
        assertEquals(true, ports.execute(Command.ResetApplication))
        assertEquals(listOf("app:ResetApplication", "display:ResetApplication", "hardware:ResetApplication"), calls)
        ports.close()
    }

    @Test
    fun `closure attempts all resources once despite an intermediate failure`() {
        val calls = mutableListOf<String>()
        val first = port("first", calls, false)
        val broken = port("broken", calls, false, closeFailure = true)
        val last = port("last", calls, false)
        val ports = NativeApplicationPorts(listOf(first, broken, last))
        val error = assertThrows(IllegalStateException::class.java) { ports.close() }
        assertEquals("Native application cleanup failed", error.message)
        assertEquals(null, error.cause)
        assertEquals(listOf("last:close", "broken:close", "first:close"), calls)
        ports.close()
        assertEquals(listOf("last:close", "broken:close", "first:close"), calls)
    }

    @Test
    fun `closed aggregate refuses execution before any native handler runs`() = runTest {
        val calls = mutableListOf<String>()
        val ports = NativeApplicationPorts(listOf(port("native", calls, true)))
        ports.close()
        assertEquals(false, ports.execute(Command.ReloadTheme))
        assertEquals(listOf("native:close"), calls)
    }

    @Test
    fun `ordinary execution failure does not fall through to another owner`() = runTest {
        val calls = mutableListOf<String>()
        val broken = object : ApplicationPorts {
            override suspend fun execute(command: Command): Boolean { calls.add("broken"); error("native failure") }
            override fun close() {}
        }
        val ports = NativeApplicationPorts(listOf(broken, port("later", calls, true)))
        var failed = false
        try {
            ports.execute(Command.ReloadTheme)
        } catch (error: IllegalStateException) {
            assertEquals("native failure", error.message)
            failed = true
        }
        assertEquals(true, failed)
        assertEquals(listOf("broken"), calls)
        ports.close()
    }

    @Test
    fun `reset failure still attempts every native reset owner`() = runTest {
        val calls = mutableListOf<String>()
        val broken = object : ApplicationPorts {
            override suspend fun execute(command: Command): Boolean { calls.add("broken"); error("private detail") }
            override fun close() {}
        }
        val ports = NativeApplicationPorts(listOf(broken, port("later", calls, true)))
        var failed = false
        try {
            ports.execute(Command.ResetApplication)
        } catch (error: IllegalStateException) {
            assertEquals("Native application reset failed", error.message)
            assertEquals(null, error.cause)
            failed = true
        }
        assertEquals(true, failed)
        assertEquals(listOf("broken", "later:ResetApplication"), calls)
        ports.close()
    }

    @Test
    fun `caller list mutation cannot replace the retained native owners`() = runTest {
        val calls = mutableListOf<String>()
        val original = mutableListOf(port("original", calls, true))
        val ports = NativeApplicationPorts(original)
        original.clear()
        original.add(port("replacement", calls, true))
        assertEquals(true, ports.execute(Command.ReloadTheme))
        ports.close()
        assertEquals(listOf("original:ReloadTheme", "original:close"), calls)
    }

    private fun port(name: String, calls: MutableList<String>, handled: Boolean, closeFailure: Boolean = false) =
        object : ApplicationPorts {
            override suspend fun execute(command: Command): Boolean { calls.add("$name:$command"); return handled }
            override fun close() {
                calls.add("$name:close")
                if (closeFailure) error("private cleanup detail")
            }
        }
}
