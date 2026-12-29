package com.example.my_app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantCoreTest {

    @Test
    fun phoneNumberNormalizer_handlesIndiaAndInternational() {
        val tenDigit = PhoneNumberNormalizer.normalize("9876543210", countryIso = "IN")
        assertNotNull(tenDigit)
        assertEquals("+919876543210", tenDigit!!.e164)
        assertEquals("919876543210", tenDigit.whatsappDigits)

        val withLeadingZero = PhoneNumberNormalizer.normalize("098765-43210", countryIso = "IN")
        assertEquals("+919876543210", withLeadingZero!!.e164)

        val intl = PhoneNumberNormalizer.normalize("+1 (415) 555-0199", countryIso = "IN")
        assertEquals("+14155550199", intl!!.e164)
        assertEquals("14155550199", intl.whatsappDigits)

        assertNull(PhoneNumberNormalizer.normalize("12345", countryIso = "IN"))
    }

    @Test
    fun appLauncherResolver_fuzzyMatchesInstalledApps() {
        val apps = listOf(
            AppLauncherResolver.AppEntry("Chrome", "chrome", "com.android.chrome"),
            AppLauncherResolver.AppEntry("Uber", "uber", "com.ubercab"),
            AppLauncherResolver.AppEntry("WhatsApp", "whatsapp", "com.whatsapp"),
            AppLauncherResolver.AppEntry("YouTube", "youtube", "com.google.android.youtube"),
            AppLauncherResolver.AppEntry("Instagram", "instagram", "com.instagram.android")
        )
        assertEquals("com.android.chrome", AppLauncherResolver.findBestMatch(apps, listOf("shrome"))?.packageName)
        assertEquals("com.android.chrome", AppLauncherResolver.findBestMatch(apps, listOf("krome"))?.packageName)
        assertEquals("com.android.chrome", AppLauncherResolver.findBestMatch(apps, listOf("crome"))?.packageName)
        assertEquals("com.ubercab", AppLauncherResolver.findBestMatch(apps, listOf("Uber"))?.packageName)
        assertEquals("com.ubercab", AppLauncherResolver.findBestMatch(apps, listOf("uberr"))?.packageName)
        assertEquals("com.whatsapp", AppLauncherResolver.findBestMatch(apps, listOf("whats app"))?.packageName)
        assertEquals("com.whatsapp", AppLauncherResolver.findBestMatch(apps, listOf("watsap"))?.packageName)
        assertEquals("com.google.android.youtube", AppLauncherResolver.findBestMatch(apps, listOf("you tube"))?.packageName)
        assertEquals("com.instagram.android", AppLauncherResolver.findBestMatch(apps, listOf("instagarm"))?.packageName)
    }

    @Test
    fun localFastPathRouter_mapsOpenTorchAndNaturalSynonyms() {
        val torchOn = LocalFastPathRouter.route("open torch", false, false)
        assertTrue(torchOn is LocalFastPathRouter.RouteResult.LocalIntent)
        assertEquals("toggle_flashlight", (torchOn as LocalFastPathRouter.RouteResult.LocalIntent).intent)
        assertTrue(torchOn.params.getBoolean("enabled"))

        val torchOff = LocalFastPathRouter.route("close torch", false, false)
        assertTrue(torchOff is LocalFastPathRouter.RouteResult.LocalIntent)
        assertEquals("toggle_flashlight", (torchOff as LocalFastPathRouter.RouteResult.LocalIntent).intent)
        assertFalse(torchOff.params.getBoolean("enabled"))

        val hinglish = LocalFastPathRouter.route("torch chalu karo", false, false)
        assertTrue(hinglish is LocalFastPathRouter.RouteResult.LocalIntent)
        assertEquals("toggle_flashlight", (hinglish as LocalFastPathRouter.RouteResult.LocalIntent).intent)
        assertTrue(hinglish.params.getBoolean("enabled"))

        // Even on launcher home screen, "open shrome" routes to open_app("shrome")
        val chrome = LocalFastPathRouter.route("open shrome", false, false, hasScreenContext = true, isOnLauncherHome = true)
        assertTrue(chrome is LocalFastPathRouter.RouteResult.LocalIntent)
        assertEquals("open_app", (chrome as LocalFastPathRouter.RouteResult.LocalIntent).intent)
        assertEquals("shrome", chrome.params.getString("app_name"))

        // Compound multi-step tasks must NOT be swallowed as a single open_app
        assertNull(LocalFastPathRouter.route("Open Uber and search airport", false, false, isOnLauncherHome = true))
        assertNull(LocalFastPathRouter.route("Open YouTube then play lofi", false, false))
    }

    @Test
    fun contactResolver_distinguishesMohitY24FromRohitY23() {
        val contacts = listOf(
            ContactCandidate("Mohit Yadav Y24", "9876500001", "+919876500001", "919876500001"),
            ContactCandidate("Rohit Yadav Y23", "9876500002", "+919876500002", "919876500002"),
            ContactCandidate("Mom", "9876500003", "+919876500003", "919876500003")
        )
        // STT mishearing "Y24" as "by 24"
        val mohitScored = ContactResolver.rankCandidatesWithScores(contacts, listOf("mohit yadav by 24"))
        assertEquals("Mohit Yadav Y24", mohitScored.first().candidate.displayName)
        assertTrue(mohitScored.size == 1 || mohitScored[0].score - mohitScored[1].score >= 50)

        // Calling Rohit Yadav Y23 must clearly pick Rohit, not Mohit
        val rohitScored = ContactResolver.rankCandidatesWithScores(contacts, listOf("rohit yadav y23"))
        assertEquals("Rohit Yadav Y23", rohitScored.first().candidate.displayName)
        assertTrue(rohitScored.size == 1 || rohitScored[0].score - rohitScored[1].score >= 50)
    }

    @Test
    fun contactResolver_ranksFuzzyMatchesAcrossHypotheses() {
        val contacts = listOf(
            ContactCandidate("Mohit Yadav", "9876500001", "+919876500001", "919876500001"),
            ContactCandidate("Mom", "9876500002", "+919876500002", "919876500002"),
            ContactCandidate("Rahul Sharma", "9876500003", "+919876500003", "919876500003")
        )
        val ranked = ContactResolver.rankCandidates(contacts, listOf("mohit yadov", "Mohit Yadav"))
        assertEquals("Mohit Yadav", ranked.first().displayName)
    }

    @Test
    fun ordinalParser_handlesFirstOnePhoneticAndHinglish() {
        assertEquals(0, LocalFastPathRouter.parseOrdinalIndex("1", 5))
        assertEquals(0, LocalFastPathRouter.parseOrdinalIndex("one", 5))
        assertEquals(0, LocalFastPathRouter.parseOrdinalIndex("first", 5))
        assertEquals(0, LocalFastPathRouter.parseOrdinalIndex("first one", 5))
        assertEquals(0, LocalFastPathRouter.parseOrdinalIndex("the first one", 5))
        assertEquals(0, LocalFastPathRouter.parseOrdinalIndex("1st one", 5))
        assertEquals(0, LocalFastPathRouter.parseOrdinalIndex("fast one", 5))
        assertEquals(0, LocalFastPathRouter.parseOrdinalIndex("pehla", 5))
        assertEquals(1, LocalFastPathRouter.parseOrdinalIndex("2nd", 5))
        assertEquals(1, LocalFastPathRouter.parseOrdinalIndex("second one please", 5))
        assertEquals(1, LocalFastPathRouter.parseOrdinalIndex("dusra", 5))
        assertEquals(3, LocalFastPathRouter.parseOrdinalIndex("fourth", 5))
        assertEquals(3, LocalFastPathRouter.parseOrdinalIndex("call 4th", 5))
        assertEquals(3, LocalFastPathRouter.parseOrdinalIndex("call the fourth one", 5))
        assertEquals(3, LocalFastPathRouter.parseOrdinalIndex("chautha", 5))
        assertEquals(4, LocalFastPathRouter.parseOrdinalIndex("last", 5))
        assertNull(LocalFastPathRouter.parseOrdinalIndex("9th", 5))
    }

    @Test
    fun localFastPathRouter_routesControlPhrasesAndMetaFeedback() {
        assertTrue(LocalFastPathRouter.route("stop", false, false) is LocalFastPathRouter.RouteResult.Cancel)
        assertTrue(LocalFastPathRouter.route("yes send it", true, false) is LocalFastPathRouter.RouteResult.Confirm)
        assertNull(LocalFastPathRouter.route("yes send it", false, false))
        assertTrue(LocalFastPathRouter.isMetaFeedback("don't repeat the number"))
        assertFalse(LocalFastPathRouter.isMetaFeedback("I'll be home at 8"))

        val edit = LocalFastPathRouter.route("change it to 8:30", true, true)
        assertTrue(edit is LocalFastPathRouter.RouteResult.EditDraft)
        assertEquals("8:30", (edit as LocalFastPathRouter.RouteResult.EditDraft).newMessageValue)
    }

    @Test
    fun safetyGuard_blocksDestructiveUiClicks() {
        assertTrue(SafetyGuard.isDestructiveClickLabel("Confirm Ride"))
        assertTrue(SafetyGuard.isDestructiveClickLabel("Pay Now"))
        assertTrue(SafetyGuard.isDestructiveClickLabel("Book"))
        assertTrue(SafetyGuard.isDestructiveClickLabel("Send"))
        assertTrue(SafetyGuard.isDestructiveClickLabel("Delete"))
        assertFalse(SafetyGuard.isDestructiveClickLabel("Where to?"))
        assertFalse(SafetyGuard.isDestructiveClickLabel("Airport Terminal 3"))
    }

    @Test
    fun backendConfig_normalizesUrlsSafely() {
        assertEquals("http://127.0.0.1:8000", AssistantConfig.normalizeBaseUrl("http://127.0.0.1:8000/"))
        assertEquals("http://192.168.1.25:8000", AssistantConfig.normalizeBaseUrl("192.168.1.25:8000"))
        assertNull(AssistantConfig.normalizeBaseUrl("   "))
        assertNull(AssistantConfig.normalizeBaseUrl("http://bad host:8000"))
    }
}
