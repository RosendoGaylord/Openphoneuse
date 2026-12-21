package com.phoneuse.agent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextEntryPolicyTest {
    @Test fun documentTypingIsNotPrivateHandoff() {
        for (reason in listOf("Please type your email in the Word document using the keyboard.",
            "Paste the draft", "নিজে টাইপ করুন", "ईमेल टाइप करें")) {
            assertTrue(reason, TextEntryPolicy.ordinaryTyping(reason))
        }
    }

    @Test fun protectAuthenticationAndPayment() {
        for (reason in listOf("Enter your PIN", "Type your OTP", "Enter your password",
            "Please type the CAPTCHA", "Type the payment code", "ওটিপি লিখুন", "ओटीपी टाइप करें")) {
            assertFalse(reason, TextEntryPolicy.ordinaryTyping(reason))
        }
    }

    @Test fun protectedFieldsRecognizedByMetadata() {
        for (name in listOf("verification_code", "enter_OTP", "one-time password", "pin",
            "카드번호", "card_number", "CVV", "ওটিপি", "पासवर्ड")) {
            assertTrue(name, TextEntryPolicy.isProtected(name))
        }
        for (name in listOf("Search", "Email body", "Document", "shopping", "암호화폐")) {
            assertFalse(name, TextEntryPolicy.isProtected(name))
        }
    }
}
