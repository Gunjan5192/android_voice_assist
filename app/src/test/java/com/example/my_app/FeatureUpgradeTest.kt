package com.example.my_app

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FeatureUpgradeTest {

    @Test
    fun contactDisambiguator_handlesHinglishEnglishOrdinalsAndNames() {
        val candidates = listOf(
            ContactCandidate("Rahul", "9876500001", "+919876500001", "919876500001"),
            ContactCandidate("Rahul Sharma", "9876500002", "+919876500002", "919876500002"),
            ContactCandidate("Rahul Mohan", "9876500003", "+919876500003", "919876500003"),
            ContactCandidate("Rahul Verma", "9876500004", "+919876500004", "919876500004"),
            ContactCandidate("Rahul Singh", "9876500005", "+919876500005", "919876500005")
        )

        // Concise prompt, never contains phone numbers
        val prompt = ContactDisambiguator.formatPrompt(candidates)
        assertEquals("Found 5 contacts. Which one?", prompt)
        assertFalse(prompt.contains("98765"))

        // 1st (Hinglish + English)
        for (p in listOf("1", "one", "first", "1st", "first one", "pehla", "pehle", "phle", "phle wala", "pehla wala", "pehle wala", "ek", "ek number")) {
            assertEquals("Failed for '$p'", 0, ContactDisambiguator.parseOrdinalIndex(p, candidates.size))
        }
        // 2nd
        for (p in listOf("2", "two", "second", "2nd", "second one", "dusra", "doosra", "dusra wala", "doosra wala", "do")) {
            assertEquals("Failed for '$p'", 1, ContactDisambiguator.parseOrdinalIndex(p, candidates.size))
        }
        // 3rd
        for (p in listOf("3", "three", "third", "3rd", "teesra", "tisra", "teesra wala", "teen")) {
            assertEquals("Failed for '$p'", 2, ContactDisambiguator.parseOrdinalIndex(p, candidates.size))
        }
        // 4th
        for (p in listOf("4", "four", "fourth", "4th", "chautha", "chautha wala", "char")) {
            assertEquals("Failed for '$p'", 3, ContactDisambiguator.parseOrdinalIndex(p, candidates.size))
        }
        // 5th
        for (p in listOf("5", "five", "fifth", "5th", "panchwa", "paanchwa", "panchwa wala", "paanch")) {
            assertEquals("Failed for '$p'", 4, ContactDisambiguator.parseOrdinalIndex(p, candidates.size))
        }
        // Last
        for (p in listOf("last", "last one", "last wala", "aakhri", "akhri", "aakhri wala")) {
            assertEquals("Failed for '$p'", 4, ContactDisambiguator.parseOrdinalIndex(p, candidates.size))
        }

        // Name-based follow-ups
        assertEquals("Rahul Sharma", ContactDisambiguator.matchChoice("call rahul sharma", candidates)?.displayName)
        assertEquals("Rahul Sharma", ContactDisambiguator.matchChoice("sharma wala", candidates)?.displayName)
        assertEquals("Rahul Sharma", ContactDisambiguator.matchChoice("sharma", candidates)?.displayName)
        assertEquals("Rahul Mohan", ContactDisambiguator.matchChoice("mohan", candidates)?.displayName)
        assertEquals("Rahul", ContactDisambiguator.matchChoice("phle wala", candidates)?.displayName)
        assertEquals("Rahul Sharma", ContactDisambiguator.matchChoice("dusra wala", candidates)?.displayName)
    }

    @Test
    fun singleContactCall_bypassesConfirmationOnlyWhenSingleMatch() {
        assertTrue(SafetyGuard.canBypassConfirmationForSingleCall("call_contact", 1))
        assertTrue(SafetyGuard.canBypassConfirmationForSingleCall("dial_contact", 1))
        assertTrue(SafetyGuard.canBypassConfirmationForSingleCall("WHATSAPP_AUDIO_CALL", 1))
        assertTrue(SafetyGuard.canBypassConfirmationForSingleCall("WHATSAPP_VIDEO_CALL", 1))

        assertFalse(SafetyGuard.canBypassConfirmationForSingleCall("call_contact", 2))
        assertFalse(SafetyGuard.canBypassConfirmationForSingleCall("call_contact", 0))
        assertFalse(SafetyGuard.canBypassConfirmationForSingleCall("whatsapp_send", 1))
    }

    @Test
    fun playMediaDefersOnlineForVideoId_andWorksOffline() {
        // Online: returns null so backend resolves direct YouTube video_id
        assertNull(LocalFastPathRouter.route("play Kesariya", false, false, offlineFallback = false))

        // Offline: falls back cleanly to local PLAY_MEDIA
        val playOffline = LocalFastPathRouter.route("play Kesariya", false, false, offlineFallback = true)
        assertTrue(playOffline is LocalFastPathRouter.RouteResult.LocalIntent)
        val playIntent = playOffline as LocalFastPathRouter.RouteResult.LocalIntent
        assertEquals("PLAY_MEDIA", playIntent.intent)
        assertEquals("Kesariya", playIntent.params.getString("query"))
        assertEquals("youtube", playIntent.params.getString("platform"))
        assertEquals(RiskLevel.SAFE, playIntent.riskLevel)

        val audioCall = LocalFastPathRouter.route("call Rahul on WhatsApp", false, false)
        assertTrue(audioCall is LocalFastPathRouter.RouteResult.LocalIntent)
        assertEquals("WHATSAPP_AUDIO_CALL", (audioCall as LocalFastPathRouter.RouteResult.LocalIntent).intent)

        val videoCall = LocalFastPathRouter.route("video call Mom on WhatsApp", false, false)
        assertTrue(videoCall is LocalFastPathRouter.RouteResult.LocalIntent)
        assertEquals("WHATSAPP_VIDEO_CALL", (videoCall as LocalFastPathRouter.RouteResult.LocalIntent).intent)
    }

    @Test
    fun taskQueueRunner_executesInOrderPausesAndResumes() = runBlocking {
        val executed = mutableListOf<String>()
        val delays = mutableListOf<Long>()
        val runner = TaskQueueRunner(delayFn = { ms -> delays.add(ms) })

        val steps = listOf(
            ActionStep("adjust_volume", JSONObject().put("direction", "up"), waitMs = 300L),
            ActionStep("WHATSAPP_AUDIO_CALL", JSONObject().put("contact_name", "Rahul")),
            ActionStep("PLAY_MEDIA", JSONObject().put("query", "Kesariya"))
        )

        val firstRun = runner.runAll(steps) { step ->
            executed.add(step.intent)
            if (step.intent == "WHATSAPP_AUDIO_CALL") TaskQueueRunner.StepOutcome.PausedForUser
            else TaskQueueRunner.StepOutcome.Completed()
        }
        assertEquals(TaskQueueRunner.RunResult.Paused, firstRun)
        assertEquals(listOf("adjust_volume", "WHATSAPP_AUDIO_CALL"), executed)
        assertEquals(listOf(300L), delays)
        assertTrue(runner.hasPending())

        val resumed = runner.resume { step ->
            executed.add(step.intent)
            TaskQueueRunner.StepOutcome.Completed()
        }
        assertEquals(TaskQueueRunner.RunResult.Finished, resumed)
        assertEquals(listOf("adjust_volume", "WHATSAPP_AUDIO_CALL", "PLAY_MEDIA"), executed)
        assertFalse(runner.hasPending())

        runner.replaceQueue(steps)
        runner.clear()
        assertFalse(runner.hasPending())
        assertNotNull(VoiceCaptureManager.errorCodeName(android.speech.SpeechRecognizer.ERROR_CLIENT))
    }

    @Test
    fun playThisVideo_routesToWhatsAppPlayVideo_notYouTube() {
        for (phrase in listOf("play this video", "play the video", "play first video", "play video", "start this video")) {
            val route = LocalFastPathRouter.route(phrase, false, false)
            assertTrue("Expected LocalIntent for '$phrase'", route is LocalFastPathRouter.RouteResult.LocalIntent)
            assertEquals("WHATSAPP_PLAY_VIDEO", (route as LocalFastPathRouter.RouteResult.LocalIntent).intent)
            assertEquals(RiskLevel.SAFE, route.riskLevel)
        }
    }

    @Test
    fun contactExactMatch_detectsExactAndBatchNormalizedNames() {
        val mohit = ContactCandidate("Mohit Yadav Y24", "9876500001", "+919876500001", "919876500001")
        assertTrue(ContactResolver.isExactNormalizedMatch(mohit, listOf("Mohit Yadav Y24")))
        assertTrue(ContactResolver.isExactNormalizedMatch(mohit, listOf("mohit yadav by 24")))
        assertFalse(ContactResolver.isExactNormalizedMatch(mohit, listOf("Mohit")))
        assertFalse(ContactResolver.isExactNormalizedMatch(mohit, listOf("Rohit Yadav Y23")))
    }
}
