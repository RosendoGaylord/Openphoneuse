package com.phoneuse.security

import com.phoneuse.livevoice.LivePhoneTools
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalOtpVaultTest {

    @After
    fun tearDown() {
        LocalOtpVault.clear()
    }

    @Test
    fun extractsStandardEnglishAndBankOtpsIgnoringAmountsAndYears() {
        assertEquals("482913", LocalOtpVault.extractOtp("Your OTP for login is 482913. Valid for 5 minutes. Do not share."))
        assertEquals("7314", LocalOtpVault.extractOtp("Rs. 1,499 txn ref 99881122: Verification code is 7314 for 2027"))
        assertEquals("559012", LocalOtpVault.extractOtp("559012 is your One Time Password (OTP)."))
    }

    @Test
    fun extractsBengaliAndHindiOtpsWithLocalNumerals() {
        assertEquals("482913", LocalOtpVault.extractOtp("আপনার লগইন ওটিপি কোড হলো ৪৮২৯১৩।"))
        assertEquals("9034", LocalOtpVault.extractOtp("आपका ओटीपी कोड ९०३४ है। किसी को न बताएं।"))
    }

    @Test
    fun metadataExposesZeroDigitsAndRespectsTtl() {
        val t0 = 1_000_000L
        assertTrue(LocalOtpVault.storeFromNotification("Your OTP is 654321", "com.google.android.apps.messaging", t0))

        val meta = LocalOtpVault.peekMetadata(t0 + 10_000L)
        assertNotNull(meta)
        assertTrue(meta!!.available)
        assertEquals(6, meta.digits)
        assertEquals(10L, meta.ageSeconds)
        assertFalse(meta.toString().contains("654321"))

        assertNull(LocalOtpVault.peekMetadata(t0 + LocalOtpVault.TTL_MS + 1L))
        assertNull(LocalOtpVault.peekCode(t0 + LocalOtpVault.TTL_MS + 1L))
    }

    @Test
    fun distinguishesOtpFromPasswordField() {
        assertTrue(LocalOtpVault.isOtpField("Enter OTP"))
        assertTrue(LocalOtpVault.isOtpField("ভেরিফিকেশন কোড"))
        assertFalse(LocalOtpVault.isPasswordOnlyField(isPasswordFlag = true, label = "Enter OTP"))
        assertTrue(LocalOtpVault.isPasswordOnlyField(isPasswordFlag = true, label = "Password"))
        assertTrue(LocalOtpVault.isPasswordOnlyField(isPasswordFlag = false, label = "আপনার পাসওয়ার্ড"))
    }

    @Test
    fun passwordPromptsAreLocalized() {
        assertTrue(LocalOtpVault.passwordKeyboardPrompt("bn").contains("কীবোর্ড"))
        assertTrue(LocalOtpVault.passwordKeyboardPrompt("hi").contains("कीबोर्ड"))
        assertTrue(LocalOtpVault.passwordKeyboardPrompt("en").contains("keyboard"))
    }

    @Test
    fun livePhoneToolsExposeLocalOtpAndPasswordHandoff() {
        val names = LivePhoneTools.declarationsJson()
            .map { it.jsonObject["name"]!!.jsonPrimitive.content }
            .toSet()
        assertTrue("check_otp_status" in names)
        assertTrue("enter_otp_locally" in names)
        assertTrue("open_keyboard_for_password" in names)
    }
}
