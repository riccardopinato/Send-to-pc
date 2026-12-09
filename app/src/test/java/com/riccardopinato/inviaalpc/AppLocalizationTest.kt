package com.riccardopinato.inviaalpc

import org.junit.Assert.assertEquals
import org.junit.Test

class AppLocalizationTest {

    @Test
    fun englishKeyResolves() {
        assertEquals(
            "Connect",
            AppText.get(
                AppLanguage.EN,
                "connect"
            )
        )
    }

    @Test
    fun spanishTranslationResolvesWithoutFallback() {
        assertEquals(
            "El enlace no es válido. Usa una dirección http:// o https://.",
            AppText.get(
                AppLanguage.ES,
                "err_invalid_link"
            )
        )
    }

    @Test
    fun allSupportedLanguagesHaveFullKeyParity() {
        AppLanguage.entries.forEach { language ->
            assertEquals(
                "Missing keys for ${language.code}",
                emptySet<String>(),
                AppText.missingKeys(language)
            )
        }
    }

    @Test
    fun formattedStringUsesArguments() {
        assertEquals(
            "3 elementos seleccionados",
            AppText.get(
                AppLanguage.ES,
                "selected_count",
                3
            )
        )
    }

    @Test
    fun pcBrowserInstructionsExistForEverySupportedLanguage() {
        AppLanguage.entries.forEach { language ->
            val instructions = AppText.get(language, "pc_browser_steps")
            org.junit.Assert.assertTrue(
                "Missing PC browser steps for ${language.code}",
                instructions.isNotBlank() && instructions != "pc_browser_steps"
            )
            org.junit.Assert.assertFalse(
                "Old QR hint remains in ${language.code}",
                AppText.get(language, "waiting_pc")
                    .contains("QR", ignoreCase = true)
            )
        }
    }

    @Test
    fun localNetworkSafetyWarningMatchesHttpsTlsTransport() {
        AppLanguage.entries.forEach { language ->
            val warning = AppText.get(language, "unsafe_wifi")
            org.junit.Assert.assertTrue(
                "HTTPS must be disclosed for ${language.code}",
                warning.contains("HTTPS", ignoreCase = true)
            )
            org.junit.Assert.assertFalse(
                "Legacy non-encrypted HTTP claim remains in ${language.code}",
                warning.contains("HTTP traffic", ignoreCase = true)
            )
        }
        assertEquals(
            "Use a trusted Wi-Fi network. HTTPS encrypts transfers after you verify that the browser certificate fingerprint matches the one shown on the phone.",
            AppText.get(AppLanguage.EN, "unsafe_wifi")
        )
    }

    @Test
    fun unknownKeyFallsBackToKey() {
        assertEquals(
            "unknown_key",
            AppText.get(
                AppLanguage.DE,
                "unknown_key"
            )
        )
    }
}
