package app.waweb.local

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsAudioTest {
    @Test
    fun readAloudSettingsSurviveJsonRoundTrip() {
        val settings = AppSettings(
            alwaysReadAllMessages = true,
            audioReadDisabledChats = listOf("maya@c.us", "team@g.us"),
            audioReadEnabledChats = listOf("daniel@c.us"),
        )
        val parsed = AppSettings.fromJson(settings.toJson())
        assertTrue(parsed.alwaysReadAllMessages)
        assertEquals(listOf("maya@c.us", "team@g.us"), parsed.audioReadDisabledChats)
        assertEquals(listOf("daniel@c.us"), parsed.audioReadEnabledChats)
    }

    @Test
    fun readAloudDefaultsOffAndSanitizesChatLists() {
        val defaults = AppSettings.fromJson(JSONObject())
        assertFalse(defaults.alwaysReadAllMessages)
        assertTrue(defaults.audioReadDisabledChats.isEmpty())
        assertTrue(defaults.audioReadEnabledChats.isEmpty())

        val longId = "x".repeat(301)
        val parsed = AppSettings.fromJson(JSONObject()
            .put("audioReadDisabledChats", JSONArray(listOf("", "  ", "a@c.us", "a@c.us", longId)))
            .put("audioReadEnabledChats", JSONArray(listOf("b@c.us"))))
        assertEquals(listOf("a@c.us"), parsed.audioReadDisabledChats)
        assertEquals(listOf("b@c.us"), parsed.audioReadEnabledChats)
    }
}
