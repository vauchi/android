// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.assembly

import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class NativeServiceAssemblyTest {
    @Test
    fun mergedApplicationRegistersExactlyOneContactNfcService() {
        val relative = "build/intermediates/merged_manifests/debug/processDebugManifest/AndroidManifest.xml"
        val manifest = listOf(File(relative), File("app", relative)).single { it.isFile }
        val factory =
            DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                setFeature("http://xml.org/sax/features/external-general-entities", false)
                setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            }
        val document = factory.newDocumentBuilder().parse(manifest)
        val services = document.getElementsByTagName("service")
        val contactOwners =
            (0 until services.length)
                .map { services.item(it) as Element }
                .filter { service ->
                    val actions = service.getElementsByTagName("action")
                    (0 until actions.length).map { actions.item(it) as Element }.any {
                        it.android("name") == "android.nfc.cardemulation.action.HOST_APDU_SERVICE"
                    }
                }.map { it.android("name") }
                // The debug diagnostic service has its own AID (nfc_diagnostic_aid_list.xml).
                .filterNot { it == "app.vauchi.diagnostic.NfcDiagnosticHceService" }
        assertEquals("Contact AID owners in the merged application: $contactOwners", 1, contactOwners.size)
    }

    private fun Element.android(name: String): String = getAttributeNS("http://schemas.android.com/apk/res/android", name)
}
