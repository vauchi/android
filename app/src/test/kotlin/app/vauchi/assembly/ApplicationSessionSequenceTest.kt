// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.assembly

import app.vauchi.contract.Command
import app.vauchi.contract.ContractJson
import app.vauchi.contract.Event
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.random.Random

class ApplicationSessionSequenceTest {
    @Test
    fun `generated offer start drain and close sequences preserve FIFO and terminal ownership`() = runTest {
        repeat(128) { seed ->
            val random = Random(seed)
            val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
            val admitted = mutableListOf<String>()
            val delivered = mutableListOf<String>()
            var closed = 0
            val core = object : ApplicationCore {
                override suspend fun initialCommands(): List<Command> = emptyList()
                override suspend fun dispatch(eventJson: String): List<Command> {
                    delivered.add(eventJson)
                    return emptyList()
                }
            }
            val ports = object : ApplicationPorts {
                override suspend fun execute(command: Command): Boolean = error("No native effect was prepared")
                override fun close() { closed++ }
            }
            val session = ApplicationSession(scope, core, ports, SessionLimits(random.nextInt(1, 6), random.nextInt(40, 160)),
                StandardTestDispatcher(testScheduler))
            var started = false
            var terminal: SessionStatus? = null
            try {
                repeat(64) { step ->
                    when (random.nextInt(8)) {
                        0 -> session.close()
                        1 -> {
                            val accepted = session.start()
                            assertEquals("seed=$seed step=$step", terminal == null && !started, accepted)
                            if (accepted) started = true
                        }
                        2, 3, 4 -> {
                            val event = Event.QrScanned("$seed:$step")
                            val accepted = session.offer(event)
                            if (accepted) admitted.add(ContractJson.encodeEvent(event))
                            if (terminal != null) assertEquals(false, accepted)
                        }
                        else -> {
                            runCurrent()
                            if (terminal == null && started) assertEquals(admitted, delivered)
                        }
                    }
                    val status = session.status.value
                    if (status is SessionStatus.Failed) {
                        assertEquals(SessionStatus.Failed(SessionFailure.InboxFull), status)
                    }
                    if (status == SessionStatus.Closed || status is SessionStatus.Failed) {
                        if (terminal == null) terminal = status
                        assertEquals(terminal, status)
                        assertEquals(1, closed)
                    }
                    assertEquals(delivered, admitted.take(delivered.size))
                }
            } finally {
                session.close()
                scope.cancel()
                runCurrent()
            }
            assertEquals(1, closed)
            assertEquals(false, session.offer(Event.AppBackgrounded))
        }
    }
}
