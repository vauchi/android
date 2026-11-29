// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
//
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.ui.presentation

import app.vauchi.util.qrEccLevel
import uniffi.vauchi_platform.MobileQrEccLevel
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Core may send a display code's `placement`: its side and the offset of
 * its top-left corner, in permille of the node's square. Absent means the
 * code fills the square. The shell only draws where it is told, and never
 * outside its own square.
 *
 * Traces to: features/generic_presentation_protocol.feature
 */
class QrPlacementTest {
    private fun decodeQr(
        placement: String?,
        errorCorrection: String? = null,
    ): PresentationNode.Qr {
        val json =
            """
            {"commands":[{"ReplaceSurface":{"surface":{
              "surface_id":"exchange",
              "revision":1,
              "title":"Exchange",
              "subtitle":null,
              "accessibility_label":"Exchange",
              "layout":"fixed",
              "tokens":{"spacing_small":8,"spacing_medium":16,"spacing_large":24,
                        "corner_radius":12,"minimum_target_size":48},
              "nodes":[{"Qr":{
                "id":"surface.1.own_qr",
                "payloads":["FRAME"],
                "purpose":"display",
                "label":null,
                ${placement?.let { "\"placement\":$it," }.orEmpty()}
                ${errorCorrection?.let { "\"error_correction\":\"$it\"," }.orEmpty()}
                "accessibility":{"label":"Your code","hint":null,"role":null}
              }}]
            }}}]}
            """.trimIndent()
        val command =
            PresentationProtocol.decodeEnvelope(json).commands.single()
                as PresentationCommand.ReplaceSurface
        return command.surface.nodes.single() as PresentationNode.Qr
    }

    @Test
    fun `a placement is decoded in permille`() {
        assertEquals(
            QrPlacement(size = 650, x = 350, y = 175),
            decodeQr("""{"size":650,"x":350,"y":175}""").placement,
        )
    }

    @Test
    fun `an absent placement leaves the code filling its square`() {
        assertEquals(null, decodeQr(null).placement)
    }

    @Test
    fun `a low error-correction level is decoded and drawn as such`() {
        assertEquals(
            MobileQrEccLevel.LOW,
            qrEccLevel(decodeQr(null, errorCorrection = "low").errorCorrection),
        )
    }

    @Test
    fun `an absent or unrecognised level draws at medium`() {
        assertEquals(null, decodeQr(null).errorCorrection)
        assertEquals(MobileQrEccLevel.MEDIUM, qrEccLevel(null))
        assertEquals(MobileQrEccLevel.MEDIUM, qrEccLevel("medium"))
        assertEquals(MobileQrEccLevel.MEDIUM, qrEccLevel("ultra"))
    }
}
