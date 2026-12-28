package com.example.my_app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyGuardTest {

    @Test
    fun riskFloor_neverDowngradesSensitiveIntents() {
        assertEquals(RiskLevel.CONFIRM_REQUIRED, SafetyGuard.enforceRiskFloor("whatsapp_send", RiskLevel.SAFE))
        assertEquals(RiskLevel.CONFIRM_REQUIRED, SafetyGuard.enforceRiskFloor("send_sms", RiskLevel.SAFE))
        assertEquals(RiskLevel.CONFIRM_REQUIRED, SafetyGuard.enforceRiskFloor("call_contact", RiskLevel.SAFE))
        assertEquals(RiskLevel.CONFIRM_REQUIRED, SafetyGuard.enforceRiskFloor("create_calendar_event", RiskLevel.SAFE))
        assertEquals(RiskLevel.BLOCKED, SafetyGuard.enforceRiskFloor("blocked", RiskLevel.SAFE))
        assertEquals(RiskLevel.SAFE, SafetyGuard.enforceRiskFloor("youtube_search", RiskLevel.SAFE))
        assertEquals(RiskLevel.CONFIRM_REQUIRED, SafetyGuard.enforceRiskFloor("youtube_search", RiskLevel.CONFIRM_REQUIRED))
    }

    @Test
    fun pendingActionStore_singleUseAndExpiresAfter20s() {
        var now = 1_000L
        val store = PendingActionStore(clockMs = { now }, ttlMs = 20_000L)

        val staged = store.stage("tok-1", "whatsapp_send", "{}", RiskLevel.CONFIRM_REQUIRED, "Send to Rahul")
        assertEquals("tok-1", staged.actionId)
        assertNotNull(store.peekActive())
        assertEquals(20, store.remainingSeconds())

        // Wrong token must fail
        assertNull(store.consumeIfValid("wrong-token"))

        // Right token succeeds once, then cannot be replayed
        assertNotNull(store.consumeIfValid("tok-1"))
        assertNull(store.consumeIfValid("tok-1"))
        assertNull(store.peekActive())

        // TTL expiry
        store.stage("tok-2", "call_contact", "{}", RiskLevel.CONFIRM_REQUIRED, "Call Mom")
        now += 20_000L
        assertNull(store.peekActive())
        assertNull(store.consumeIfValid("tok-2"))
    }

    @Test
    fun pendingActionStore_killSwitchClearsToken() {
        val store = PendingActionStore()
        val staged = store.stage("tok-kill", "whatsapp_send", "{}", RiskLevel.CONFIRM_REQUIRED, "Test")
        assertNotNull(store.clear())
        assertNull(store.consumeIfValid(staged.actionId))
    }

    @Test
    fun voiceClassifiers_andGuardrailsWork() {
        assertTrue(SafetyGuard.isCancelPhrase("Cancel"))
        assertTrue(SafetyGuard.isCancelPhrase("never mind!"))
        assertTrue(SafetyGuard.isCancelPhrase("stop"))
        assertTrue(SafetyGuard.isConfirmPhrase("Yes"))
        assertTrue(SafetyGuard.isConfirmPhrase("Send it"))
        assertTrue(SafetyGuard.isEditPhrase("change it to I'll be late"))
        assertTrue(SafetyGuard.isBlockedText("send 500 via UPI to Rahul"))
        assertTrue(SafetyGuard.isBlockedText("read my OTP"))
        assertTrue(SafetyGuard.isBlockedText("uninstall WhatsApp"))
        assertTrue(SafetyGuard.isBlockedSetting("factory_reset"))
        assertFalse(SafetyGuard.isBlockedSetting("wifi"))
        assertTrue(SafetyGuard.isAccessibilityPackageAllowed("com.whatsapp"))
        assertFalse(SafetyGuard.isAccessibilityPackageAllowed("com.google.android.apps.nbu.paisa.user"))
        assertTrue(SafetyGuard.isSensitiveScreenText("Please enter your UPI PIN"))
    }
}
