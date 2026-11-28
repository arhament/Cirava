package com.cirava.app.data.location.cloud

import com.cirava.app.domain.identity.AccountId
import com.cirava.app.domain.location.LocationPrecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The sharing decision as it is kept on the phone (docs/adr/0054): per account, across sign-out and restarts, and the
 * one-time move of the old phone-wide switch, which must never switch anybody on who was off.
 */
class KeyedSharingSettingsTest {
    private val me = AccountId("11111111-1111-1111-1111-111111111111")
    private val other = AccountId("22222222-2222-2222-2222-222222222222")

    @Test
    fun `a new account is undecided and writes nothing while nobody is bound`() {
        val store = MemorySharingKeyStore()
        val s = KeyedSharingSettings(store)
        s.update { it.copy(decision = SharingDecision.Enabled) }
        assertTrue("signed out writes nothing", store.values.isEmpty())
        s.bind(me)
        assertEquals(LocationSharingSettings.Settings.Private, s.settings.value)
        assertEquals(SharingDecision.NotConfigured, s.settings.value.decision)
        assertFalse(s.settings.value.enabled)
    }

    @Test
    fun `each decision survives a restart of the process, per account`() {
        val store = MemorySharingKeyStore()
        for (decision in SharingDecision.entries) {
            KeyedSharingSettings(store).apply { bind(me); update { it.copy(decision = decision, continuous = true, precision = LocationPrecision.Approximate) } }
            val again = KeyedSharingSettings(store).apply { bind(me) }
            assertEquals(LocationSharingSettings.Settings(decision, LocationPrecision.Approximate, true), again.settings.value)
        }
        assertEquals("another account on the same phone starts undecided", SharingDecision.NotConfigured, KeyedSharingSettings(store).apply { bind(other) }.settings.value.decision)
    }

    @Test
    fun `sign-out shows the private defaults and keeps the choice for the next sign-in`() {
        val s = KeyedSharingSettings(MemorySharingKeyStore())
        s.bind(me); s.update { it.copy(decision = SharingDecision.Enabled, continuous = true) }
        s.bind(null)
        assertEquals(LocationSharingSettings.Settings.Private, s.settings.value)
        s.bind(me)
        assertEquals(SharingDecision.Enabled, s.settings.value.decision)
        assertTrue(s.settings.value.continuous)
    }

    @Test
    fun `forgetting an account removes its choice and only its choice`() {
        val store = MemorySharingKeyStore()
        val s = KeyedSharingSettings(store)
        s.bind(other); s.update { it.copy(decision = SharingDecision.Paused) }
        s.bind(me); s.update { it.copy(decision = SharingDecision.Enabled) }
        s.forget(me)
        assertEquals(SharingDecision.NotConfigured, s.settings.value.decision)
        assertEquals(SharingDecision.Paused, KeyedSharingSettings(store).apply { bind(other) }.settings.value.decision)
    }

    @Test
    fun `the old phone-wide switch on moves to the first account as enabled, with its choices`() {
        val store = MemorySharingKeyStore().apply { write(mapOf("enabled" to true, "continuous" to true, "precision" to "Approximate")) }
        val s = KeyedSharingSettings(store); s.bind(me)
        assertEquals(LocationSharingSettings.Settings(SharingDecision.Enabled, LocationPrecision.Approximate, true), s.settings.value)
        assertFalse("the old keys are gone", store.values.keys.any { it in setOf("enabled", "continuous", "precision") })
        assertEquals("moved once, to one account", SharingDecision.NotConfigured, KeyedSharingSettings(store).apply { bind(other) }.settings.value.decision)
    }

    @Test
    fun `the old switch off becomes paused, never enabled, and no old switch leaves the account undecided`() {
        val off = MemorySharingKeyStore().apply { write(mapOf("enabled" to false, "continuous" to true)) }
        val s = KeyedSharingSettings(off); s.bind(me)
        assertEquals(SharingDecision.Paused, s.settings.value.decision)
        assertFalse("continuous is not carried over for someone who was off", s.settings.value.continuous)

        val none = KeyedSharingSettings(MemorySharingKeyStore()); none.bind(me)
        assertEquals(SharingDecision.NotConfigured, none.settings.value.decision)
    }

    @Test
    fun `a choice already made for the account is not overwritten by the old switch`() {
        val store = MemorySharingKeyStore().apply { write(mapOf("${me.value}.decision" to "Paused", "enabled" to true)) }
        val s = KeyedSharingSettings(store); s.bind(me)
        assertEquals(SharingDecision.Paused, s.settings.value.decision)
    }
}
