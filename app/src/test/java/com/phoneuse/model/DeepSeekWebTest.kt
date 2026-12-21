package com.phoneuse.model

import androidx.datastore.preferences.core.mutablePreferencesOf
import com.phoneuse.app.AuthMode
import com.phoneuse.app.ModelProviders
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class DeepSeekWebTest {
    @Test fun recognizesOnlyTokenCredentials() {
        val token = "unit-test-token-1234567890"
        assertEquals(token, DeepSeekWeb.normalizeToken(" Authorization: Bearer $token\n"))
        assertEquals(token, DeepSeekWeb.normalizeToken("unit-test-token-\n1234567890"))
        assertNull(DeepSeekWeb.normalizeToken("short"))
        assertNull(DeepSeekWeb.normalizeToken("cookie=value; other=secret"))
    }

    @Test fun upstreamIsRestrictedToDeepSeekWeb() {
        fun allowed(url: String, method: String = "POST") =
            DeepSeekWeb.allowedUpstream(url.toHttpUrl(), method)
        assertTrue(allowed("https://chat.deepseek.com/api/v0/chat/completion"))
        assertTrue(allowed("https://chat.deepseek.com/api/v0/client/settings", "GET"))
        assertFalse(allowed("http://chat.deepseek.com/api/v0/chat/completion"))
        assertFalse(allowed("https://chat.deepseek.com:8443/api/v0/chat/completion"))
        assertFalse(allowed("https://chat.deepseek.com.example.org/api/v0/chat/completion"))
        assertFalse(allowed("https://chat.deepseek.com/api/v0/users/login"))
        assertFalse(allowed("https://chat.deepseek.com/api/v0/chat_session/delete_all"))
        assertFalse(allowed("https://chat.deepseek.com/api/v0/chat/completion", "GET"))
    }

    @Test fun providerKeepsSeparateModelAndSecret() {
        val mode = AuthMode.DEEPSEEK_WEB
        val prefs = mutablePreferencesOf()
        assertEquals("deepseek-chat", ModelProviders.chosenModel(prefs, mode))
        val other = ModelProviders.chosenModel(prefs, AuthMode.CHATGPT)
        prefs[ModelProviders.modelPref(mode)] = "deepseek-reasoner"
        assertEquals("deepseek-reasoner", ModelProviders.chosenModel(prefs, mode))
        assertEquals(other, ModelProviders.chosenModel(prefs, AuthMode.CHATGPT))
        assertFalse(ModelProviders.supportsFast(mode))
        assertTrue(AuthMode.entries.filter { it != mode }.none {
            ModelProviders.secretName(it) == ModelProviders.secretName(mode)
        })
    }
}
