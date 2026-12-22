package com.example.chatbar.data.repository

import com.example.chatbar.data.local.entity.AppSettings
import com.example.chatbar.data.local.entity.DEFAULT_CHAT_BACKGROUND_IMAGE_OPACITY
import com.example.chatbar.data.local.entity.ModelConfigurationMode
import com.example.chatbar.data.local.entity.PlayerSetting
import com.example.chatbar.data.local.entity.withNormalizedAppearance
import com.example.chatbar.domain.appearance.DefaultThemeColorHsv
import com.example.chatbar.domain.appearance.ThemeColorHsv
import com.example.chatbar.domain.image.NovelAiImageModel
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AppSettingsSerializationTest {
    @Test
    fun oldPayload_defaultsAssistantSegmentedBubblesToEnabled() {
        val decoded = Json.decodeFromString(AppSettings.serializer(), """{"themeMode":"DARK"}""")

        assertTrue(decoded.assistantSegmentedBubblesEnabled)
        assertTrue(decoded.excludeAssistantStatusFromHistory)
        assertFalse(decoded.allowCleartextModelApi)
        assertFalse(decoded.automaticFormatCheckEnabled)
        assertEquals(null, decoded.formatRepairModelId)
        assertEquals("s3-pro-free", decoded.fishAudioTtsModelId)
        assertEquals(null, decoded.voiceTagModelId)
        assertFalse(decoded.audiobookModeEnabled)
        assertEquals(DEFAULT_CHAT_BACKGROUND_IMAGE_OPACITY, decoded.chatBackgroundImageOpacity)
        assertEquals(DefaultThemeColorHsv, decoded.themeColor)
        assertTrue(decoded.themeColorHistory.isEmpty())
        assertEquals(NovelAiImageModel.V4_5_FULL, decoded.novelAiImageModel)
    }

    @Test
    fun novelAiImageModel_roundTrips() {
        val encoded = Json.encodeToString(
            AppSettings.serializer(),
            AppSettings(novelAiImageModel = NovelAiImageModel.V5_FULL)
        )

        val decoded = Json.decodeFromString(AppSettings.serializer(), encoded)

        assertEquals(NovelAiImageModel.V5_FULL, decoded.novelAiImageModel)
    }

    @Test
    fun explicitLegacyFishChoicesAreNotSilentlyRewritten() {
        for (model in listOf("s1", "s2.1-pro-free", "s3-pro", "unknown-model", "")) {
            val raw = """{"fishAudioTtsModelId":"$model"}"""
            val decoded = Json.decodeFromString(AppSettings.serializer(), raw)
            assertEquals(model, decoded.fishAudioTtsModelId)
            assertEquals(model, Json.decodeFromString(AppSettings.serializer(),
                Json.encodeToString(AppSettings.serializer(), decoded)).fishAudioTtsModelId)
        }
    }

    @Test
    fun fishAudioModelAndVoiceTagModel_roundTrip() {
        val encoded = Json.encodeToString(
            AppSettings.serializer(),
            AppSettings(
                fishAudioTtsModelId = "s1",
                voiceTagModelId = "tag-model",
                audiobookModeEnabled = true
            )
        )

        val decoded = Json.decodeFromString(AppSettings.serializer(), encoded)

        assertEquals("s1", decoded.fishAudioTtsModelId)
        assertEquals("tag-model", decoded.voiceTagModelId)
        assertTrue(decoded.audiobookModeEnabled)
    }

    @Test
    fun formatRepairSettings_roundTrip() {
        val encoded = Json.encodeToString(
            AppSettings.serializer(),
            AppSettings(
                automaticFormatCheckEnabled = true,
                formatRepairModelId = "repair-model"
            )
        )

        val decoded = Json.decodeFromString(AppSettings.serializer(), encoded)

        assertTrue(decoded.automaticFormatCheckEnabled)
        assertEquals("repair-model", decoded.formatRepairModelId)
    }

    @Test
    fun enabledCleartextModelApi_roundTrips() {
        val encoded = Json.encodeToString(
            AppSettings.serializer(),
            AppSettings(allowCleartextModelApi = true)
        )

        val decoded = Json.decodeFromString(AppSettings.serializer(), encoded)

        assertTrue(decoded.allowCleartextModelApi)
    }

    @Test
    fun modelFieldsAndSiliconFlowKey_roundTrip() {
        val original = AppSettings(
            defaultModelId = "chat",
            defaultImageModelId = "image",
            modelConfigurationMode = ModelConfigurationMode.CUSTOM_API,
            presetDefaultModelKey = "preset-chat",
            siliconFlowApiKey = "fake-global-key",
            allowCleartextModelApi = true,
            defaultEmbeddingId = "embedding",
            formatRepairModelId = "repair"
        )

        val decoded = Json.decodeFromString(
            AppSettings.serializer(),
            Json.encodeToString(AppSettings.serializer(), original)
        )

        assertEquals(original, decoded)
    }

    @Test
    fun playerSetting_roundTrips() {
        val original = PlayerSetting(
            id = "default",
            playerName = "Player",
            globalPersona = "Persona",
            updatedAt = 42L
        )

        val decoded = Json.decodeFromString(
            PlayerSetting.serializer(),
            Json.encodeToString(PlayerSetting.serializer(), original)
        )

        assertEquals(original, decoded)
    }

    @Test
    fun disabledAssistantSegmentedBubbles_roundTrips() {
        val encoded = Json.encodeToString(
            AppSettings.serializer(),
            AppSettings(assistantSegmentedBubblesEnabled = false)
        )

        val decoded = Json.decodeFromString(AppSettings.serializer(), encoded)

        assertFalse(decoded.assistantSegmentedBubblesEnabled)
    }

    @Test
    fun disabledAssistantStatusHistoryExclusion_roundTrips() {
        val encoded = Json.encodeToString(
            AppSettings.serializer(),
            AppSettings(excludeAssistantStatusFromHistory = false)
        )

        val decoded = Json.decodeFromString(AppSettings.serializer(), encoded)

        assertFalse(decoded.excludeAssistantStatusFromHistory)
    }

    @Test
    fun backgroundImageOpacity_isNormalizedToSupportedRange() {
        assertEquals(1f, AppSettings(chatBackgroundImageOpacity = 2f).withNormalizedAppearance().chatBackgroundImageOpacity)
        assertEquals(0f, AppSettings(chatBackgroundImageOpacity = -1f).withNormalizedAppearance().chatBackgroundImageOpacity)
    }

    @Test
    fun themeColorAndHistory_roundTrip() {
        val current = ThemeColorHsv(220f, 0.7f, 0.8f)
        val previous = ThemeColorHsv(30f, 0.6f, 0.5f)
        val encoded = Json.encodeToString(
            AppSettings.serializer(),
            AppSettings(themeColor = current, themeColorHistory = listOf(previous))
        )

        val decoded = Json.decodeFromString(AppSettings.serializer(), encoded)

        assertEquals(current, decoded.themeColor)
        assertEquals(listOf(previous), decoded.themeColorHistory)
    }

    @Test
    fun appearanceNormalization_cleansThemeColorAndHistory() {
        val duplicate = ThemeColorHsv(30f, 0.6f, 0.5f)
        val normalized = AppSettings(
            themeColor = ThemeColorHsv(Float.NaN, 2f, -1f),
            themeColorHistory = listOf(
                duplicate,
                duplicate.copy(hueDegrees = 390f),
                DefaultThemeColorHsv
            )
        ).withNormalizedAppearance()

        assertEquals(DefaultThemeColorHsv.hueDegrees, normalized.themeColor.hueDegrees)
        assertEquals(1f, normalized.themeColor.saturation)
        assertEquals(0f, normalized.themeColor.value)
        assertEquals(1, normalized.themeColorHistory.size)
        assertEquals(duplicate.rgbKey(), normalized.themeColorHistory.single().rgbKey())
    }
}
