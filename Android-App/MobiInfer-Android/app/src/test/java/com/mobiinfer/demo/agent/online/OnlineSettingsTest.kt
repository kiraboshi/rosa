package com.mobiinfer.demo.agent.online

import com.mobiinfer.demo.ModelPrefsStore
import com.mobiinfer.demo.agent.device.FakePreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What is set for the online model, and which conversations go there. */
class OnlineSettingsTest {

    private val prefs = FakePreferences()

    @Test
    fun nothingSetIsTheDefault() {
        assertEquals(OnlineSettings(), OnlineSettings.from(prefs))
        // A field left blank is the default too, not an empty address.
        prefs.edit().putString(OnlineSettings.KEY_ENDPOINT, "  ").putString(OnlineSettings.KEY_MODEL, "").commit()
        assertEquals(OnlineSettings(), OnlineSettings.from(prefs))
    }

    @Test
    fun whatIsSetIsKeptAndTrimmed() {
        OnlineSettings(
            endpoint = " https://example.net/v1 ",
            model = " other-model ",
            thinking = Thinking.MAX,
            maxTokens = 4_096,
            contextWindow = 262_144,
        ).save(prefs)

        assertEquals(
            OnlineSettings("https://example.net/v1", "other-model", Thinking.MAX, 4_096, 262_144),
            OnlineSettings.from(prefs),
        )
        // A level that is not one, and a budget of nothing, fall back to the defaults rather than break a turn.
        prefs.edit().putString(OnlineSettings.KEY_THINKING, "SOME_DAY").putInt(OnlineSettings.KEY_MAX_TOKENS, 0).commit()
        assertEquals(Thinking.LOW, OnlineSettings.from(prefs).thinking)
        assertEquals(OnlineSettings.DEFAULT_MAX_TOKENS, OnlineSettings.from(prefs).maxTokens)
    }

    @Test
    fun theLevelsAreWhatTheModelIsAskedFor() {
        assertEquals(null, Thinking.OFF.effort)
        assertEquals("low", Thinking.LOW.effort)
        assertEquals("high", Thinking.HIGH.effort)
        assertEquals("max", Thinking.MAX.effort)
    }

    @Test
    fun picturesGoOnlyToAModelThatTakesThem() {
        assertTrue(OnlineSettings().takesPictures)
        assertFalse(OnlineSettings(model = "deepseek-v4-pro").takesPictures)
        // Another provider's model is assumed to, until it says otherwise by failing.
        assertTrue(OnlineSettings(model = "some-vision-model").takesPictures)
    }

    @Test
    fun aConversationKeepsItsRouteUntilItIsSwitched() {
        assertEquals(ChatRoute.ON_DEVICE, ModelRoute.of(prefs, "chat-1"))
        assertEquals(ChatRoute.ON_DEVICE, ModelRoute.of(prefs, null))

        ModelRoute.set(prefs, "chat-1", ChatRoute.ONLINE)

        assertEquals(ChatRoute.ONLINE, ModelRoute.of(prefs, "chat-1"))
        // Only that conversation; a new one stays on the phone.
        assertEquals(ChatRoute.ON_DEVICE, ModelRoute.of(prefs, "chat-2"))
        assertEquals(setOf("chat-1"), ModelRoute.online(prefs))

        ModelRoute.set(prefs, "chat-2", ChatRoute.ONLINE)
        ModelRoute.set(prefs, "chat-1", ChatRoute.ON_DEVICE)

        assertEquals(setOf("chat-2"), ModelRoute.online(prefs))
        assertEquals(ChatRoute.ON_DEVICE, ModelRoute.of(prefs, "chat-1"))
        // Reading changes nothing.
        assertEquals(setOf("chat-2"), ModelRoute.online(prefs))
    }

    @Test
    fun removingTheKeyEndsEveryConversationsWayOnline() {
        ModelPrefsStore.setOnlineApiKey(prefs, "  sk-test  ")
        assertEquals("sk-test", ModelPrefsStore.getOnlineApiKey(prefs))
        ModelRoute.set(prefs, "chat-1", ChatRoute.ONLINE)
        assertEquals(ChatRoute.ONLINE, ModelRoute.of(prefs, "chat-1"))

        ModelPrefsStore.setOnlineApiKey(prefs, "   ")

        assertEquals(null, ModelPrefsStore.getOnlineApiKey(prefs))
        // Without a key no conversation can go there, so none is left marked as if it did.
        assertEquals(emptySet<String>(), ModelRoute.online(prefs))
        assertEquals(ChatRoute.ON_DEVICE, ModelRoute.of(prefs, "chat-1"))
    }
}
