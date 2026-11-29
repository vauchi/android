// SPDX-FileCopyrightText: 2026 Mattia Egloff <mattia.egloff@pm.me>
// SPDX-License-Identifier: GPL-3.0-or-later

package app.vauchi.assembly

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import app.vauchi.contract.UserPresenceBinding
import app.vauchi.hardware.security.SharedPreferencesUserPresenceStore
import app.vauchi.hardware.security.WrappedPresenceSecret
import app.vauchi.ui.coreui.WrappedSecret
import app.vauchi.util.SharedPreferencesWrappedSecretStore
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import app.vauchi.ui.coreui.UserPresenceBinding as LegacyBinding

@RunWith(RobolectricTestRunner::class)
class HardwareStorageCompatibilityTest {
    private val application = ApplicationProvider.getApplicationContext<Application>()
    private val legacy = SharedPreferencesWrappedSecretStore(application)
    private val hardware = SharedPreferencesUserPresenceStore(application)
    private val bindings =
        listOf(
            null to null,
            LegacyBinding.BIOMETRY to UserPresenceBinding.Biometry,
            LegacyBinding.DEVICE_CREDENTIAL to UserPresenceBinding.DeviceCredential,
        )

    @Test
    fun publishedHardwareReadsExistingSealsWithoutRewritingLegacyData() {
        for ((oldBinding, newBinding) in bindings) {
            val iv = ByteArray(12) { it.toByte() }
            val ciphertext = ByteArray(48) { (it + 31).toByte() }
            legacy.save(WrappedSecret(iv, ciphertext, oldBinding))
            val loaded = checkNotNull(hardware.load())
            assertArrayEquals(iv, loaded.iv)
            assertArrayEquals(ciphertext, loaded.ciphertext)
            assertEquals(newBinding, loaded.binding)
            val retained = checkNotNull(legacy.load())
            assertArrayEquals(iv, retained.iv)
            assertArrayEquals(ciphertext, retained.ciphertext)
            assertEquals(oldBinding, retained.binding)
        }
    }

    @Test
    fun sealsSavedByPublishedHardwareRemainReadableByTheExistingBackend() {
        for ((oldBinding, newBinding) in bindings) {
            val iv = ByteArray(12) { (it + 17).toByte() }
            val ciphertext = ByteArray(48) { (it + 79).toByte() }
            hardware.save(WrappedPresenceSecret(iv, ciphertext, newBinding))
            val loaded = checkNotNull(legacy.load())
            assertArrayEquals(iv, loaded.iv)
            assertArrayEquals(ciphertext, loaded.ciphertext)
            assertEquals(oldBinding, loaded.binding)
            legacy.clear()
            assertNull(hardware.load())
        }
    }

    @Test
    fun malformedLegacySealIsRefusedWithoutDeletingTheExistingRecord() {
        val iv = byteArrayOf(1, 2, 3)
        val ciphertext = byteArrayOf(4, 5, 6)
        legacy.save(WrappedSecret(iv, ciphertext, LegacyBinding.BIOMETRY))
        assertNull(hardware.load())
        val retained = checkNotNull(legacy.load())
        assertArrayEquals(iv, retained.iv)
        assertArrayEquals(ciphertext, retained.ciphertext)
        assertEquals(LegacyBinding.BIOMETRY, retained.binding)
    }
}
