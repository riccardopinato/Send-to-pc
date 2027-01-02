package com.riccardopinato.inviaalpc

import com.riccardopinato.inviaalpc.ui.optionalContentsAreVisible
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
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
    fun securityCopyMatchesTlsTransport() {
        AppLanguage.entries.forEach {
            language ->
            assertFalse(
                "A plaintext HTTP claim remains in ${language.code}",
                Regex("\\bHTTP\\b", RegexOption.IGNORE_CASE)
                    .containsMatchIn(AppText.get(language, "unsafe_wifi"))
            )

            assertFalse(
                AppText.get(
                    language,
                    "browser_private_wifi"
                ).contains(
                    "HTTP",
                    ignoreCase = true
                )
            )
        }
    }

    @Test
    fun localNetworkAndStorageCopyMatchesRuntime() {
        AppLanguage.entries.forEach {
            language ->
            assertTrue(
                AppText.get(
                    language,
                    "onboarding_step1_body"
                ).contains(
                    "Ethernet",
                    ignoreCase = true
                )
            )

            assertTrue(
                AppText.get(
                    language,
                    "browser_save_path"
                ).contains(
                    "Download/Send to PC"
                )
            )

            assertFalse(
                AppText.get(
                    language,
                    "waiting_pc"
                ).contains(
                    "QR",
                    ignoreCase = true
                )
            )
        }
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
    fun pcBrowserFallbackInstructionsAreTranslated() {
        AppLanguage.entries.forEach { language ->
            val instructions = AppText.get(language, "pc_browser_steps")
            org.junit.Assert.assertTrue(
                instructions != "pc_browser_steps" && instructions.contains("HTTPS")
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
    fun reachableConnectionRecoveryCopyDoesNotPromiseQr() {
        val keys = listOf(
            "onboarding_step3_body",
            "end_ip_changed",
            "browser_session_expired_body"
        )

        AppLanguage.entries.forEach { language ->
            keys.forEach { key ->
                val instructions = AppText.get(language, key)
                assertTrue(
                    "Missing $key for ${language.code}",
                    instructions.isNotBlank() && instructions != key
                )
                assertFalse(
                    "Unreachable QR instruction in $key for ${language.code}",
                    instructions.contains("QR", ignoreCase = true)
                )
            }
        }

        assertEquals(
            "On the PC, type the short address and enter the connection code. You can also copy the full link.",
            AppText.get(AppLanguage.EN, "onboarding_step3_body")
        )
        assertEquals(
            "Create a new session on the phone.",
            AppText.get(AppLanguage.EN, "browser_session_expired_body")
        )
    }

    @Test
    fun optionalEditorNeverHidesRetainedDrafts() {
        assertFalse(optionalContentsAreVisible(false, "", ""))
        assertTrue(optionalContentsAreVisible(true, "", ""))
        assertTrue(optionalContentsAreVisible(false, "draft", ""))
        assertTrue(optionalContentsAreVisible(false, "", "https://example.test/"))
        assertTrue(optionalContentsAreVisible(false, " ", ""))
        assertTrue(optionalContentsAreVisible(false, "", " "))
    }

    @Test
    fun optionalEditorLabelsExistInEveryLocale() {
        AppLanguage.entries.forEach { language ->
            listOf("other_content", "hide_other_content").forEach { key ->
                val label = AppText.get(language, key)
                assertTrue("$key missing for ${language.code}", label.isNotBlank() && label != key)
            }
        }
        assertEquals("Altri contenuti (testo o link)", AppText.get(AppLanguage.IT, "other_content"))
        assertEquals("Nascondi altri contenuti", AppText.get(AppLanguage.IT, "hide_other_content"))
    }

    @Test
    fun settingsLegalKeysResolveInEverySupportedLanguage() {
        val keys = listOf(
            "legal_data_title", "legal_data_summary", "legal_data_open",
            "legal_support_note", "legal_support", "legal_browser_missing",
            "legal_copy_hint", "legal_close", "legal_disclosure", "legal_not_policy"
        )
        AppLanguage.entries.forEach { language ->
            keys.forEach { key ->
                val label = AppText.get(language, key)
                assertTrue(
                    "$key missing for ${language.code}",
                    label.isNotBlank() && label != key
                )
            }
        }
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
