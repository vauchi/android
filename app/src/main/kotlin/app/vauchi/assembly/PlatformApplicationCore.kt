// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.assembly

import app.vauchi.contract.Command
import app.vauchi.contract.ContractJson
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import uniffi.vauchi_platform.PlatformAppEngine

data class CoreResponseLimits(val maxBytes: Int, val maxCommands: Int) {
    init { require(maxBytes > 0 && maxCommands > 0) }
}

/** Adapts Core's private FFI envelope; the SDK owns every command's vocabulary and codec. */
class PlatformApplicationCore internal constructor(
    private val initialJson: () -> String,
    private val dispatchJson: (String) -> String,
    private val limits: CoreResponseLimits,
    private val dispatcher: CoroutineDispatcher,
) : ApplicationCore {
    constructor(engine: PlatformAppEngine, limits: CoreResponseLimits) : this(
        { engine.initialCommandsJson() },
        { event -> engine.dispatchJson(eventJson = event) },
        limits,
        Dispatchers.IO,
    )

    override suspend fun initialCommands(): List<Command> = invokeNative(initialJson)

    override suspend fun dispatch(eventJson: String): List<Command> = invokeNative { dispatchJson(eventJson) }

    private suspend fun invokeNative(call: () -> String): List<Command> = try {
        withContext(dispatcher) { decode(call()) }
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        throw IllegalStateException("Core command batch refused")
    }

    private fun decode(value: String): List<Command> {
        check(value.length <= limits.maxBytes && value.toByteArray(Charsets.UTF_8).size <= limits.maxBytes)
        val root = Json.parseToJsonElement(value) as? JsonObject ?: error("Invalid Core envelope")
        check(root.keys.all { it == "commands" || it == "hardware" })
        val commands = root["commands"] as? JsonArray ?: error("Missing Core commands")
        val hardware = root["hardware"]?.let { it as? JsonArray ?: error("Invalid Core hardware commands") }
            ?: JsonArray(emptyList())
        check(commands.size.toLong() + hardware.size <= limits.maxCommands)
        return (commands.asSequence() + hardware.asSequence()).map { ContractJson.decodeCommand(it.toString()) }.toList()
    }
}
