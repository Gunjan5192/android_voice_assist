package com.example.my_app

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentLoopRunnerTest {

    private fun screenWith(pkg: String, vararg nodes: AgentUiNode): AgentScreenSnapshot {
        val list = nodes.toList()
        return AgentScreenSnapshot(
            packageName = pkg,
            activityName = "MainActivity",
            screenHash = ScreenSnapshotExtractor.computeScreenHash(pkg, list),
            nodes = list
        )
    }

    @Test
    fun screenHash_isDeterministicAndDetectsChanges() {
        val s1 = screenWith("com.ubercab", AgentUiNode(id = 0, text = "Where to?", clickable = true, bounds = listOf(10, 20, 300, 120)))
        val s2 = screenWith("com.ubercab", AgentUiNode(id = 0, text = "Where to?", clickable = true, bounds = listOf(10, 20, 300, 120)))
        val s3 = screenWith("com.ubercab", AgentUiNode(id = 0, text = "Airport", clickable = true, bounds = listOf(10, 20, 300, 120)))
        assertEquals(s1.screenHash, s2.screenHash)
        assertNotEquals(s1.screenHash, s3.screenHash)
    }

    @Test
    fun agentLoopRunner_haltsOnDone() = runBlocking {
        val screen1 = screenWith("com.ubercab", AgentUiNode(id = 0, text = "Where to?", clickable = true, bounds = listOf(10, 100, 500, 200)))
        val screen2 = screenWith("com.ubercab", AgentUiNode(id = 0, text = "Kanpur Central", clickable = true, bounds = listOf(10, 100, 500, 200)))
        var stepIdx = 0
        val screens = listOf(screen1, screen2, screen2)
        val loggedStatuses = mutableListOf<String>()

        val runner = AgentLoopRunner(
            observer = { screens.getOrElse(stepIdx) { screen2 } },
            planner = { req ->
                if (req.stepNumber == 1) {
                    AgentStepResponse(
                        previousStepVerified = true,
                        verificationNote = "Start",
                        status = "CONTINUE",
                        nextAction = AgentAction(type = "CLICK_NODE", targetNodeId = 0, bounds = listOf(10, 100, 500, 200), text = "Where to?")
                    )
                } else {
                    AgentStepResponse(
                        previousStepVerified = true,
                        verificationNote = "Goal achieved",
                        status = "DONE",
                        ttsReply = "Search ready"
                    )
                }
            },
            performer = {
                stepIdx++
                "SUCCESS"
            },
            onStepLogged = { _, _, _, _, _, status -> loggedStatuses.add(status) },
            delayFn = { }
        )

        val result = runner.start("s-done", "Search Kanpur Central on Uber")
        assertTrue(result is AgentLoopRunner.LoopResult.Done)
        assertEquals("Search ready", (result as AgentLoopRunner.LoopResult.Done).reply)
        assertEquals(listOf("CONTINUE", "DONE"), loggedStatuses)
    }

    @Test
    fun agentLoopRunner_pausesOnSafetyGuardFinancialKeywordEvenWhenGeminiSaysContinue() = runBlocking {
        val payScreen = screenWith(
            "com.zepto.consumer",
            AgentUiNode(id = 3, text = "Place Order ₹120", clickable = true, bounds = listOf(20, 1800, 1000, 1950))
        )
        var actionExecuted = false
        var calls = 0

        val runner = AgentLoopRunner(
            observer = { payScreen },
            planner = {
                calls++
                if (calls == 1) {
                    // Gemini mistakenly returns CONTINUE on a financial button!
                    AgentStepResponse(
                        previousStepVerified = true,
                        verificationNote = "Cart ready",
                        status = "CONTINUE",
                        nextAction = AgentAction(type = "CLICK_NODE", targetNodeId = 3, bounds = listOf(20, 1800, 1000, 1950), text = "Place Order ₹120")
                    )
                } else {
                    AgentStepResponse(
                        previousStepVerified = true,
                        verificationNote = "Order placed",
                        status = "DONE",
                        ttsReply = "Order placed"
                    )
                }
            },
            performer = {
                actionExecuted = true
                "SUCCESS"
            },
            delayFn = { }
        )

        val paused = runner.start("s-pay", "Order 1L milk on Zepto")
        assertTrue("Expected ConfirmRequired", paused is AgentLoopRunner.LoopResult.ConfirmRequired)
        assertFalse("Financial click must NOT execute before confirmation!", actionExecuted)
        assertTrue(runner.hasPausedAction())

        // After explicit user confirmation ("yes, confirm" / "haan kar do")
        val done = runner.resumeAfterConfirm()
        assertTrue(actionExecuted)
        assertTrue(done is AgentLoopRunner.LoopResult.Done)
        assertTrue(SafetyGuard.isConfirmPhrase("haan kar do"))
        assertTrue(SafetyGuard.isCancelPhrase("ruko"))
    }

    @Test
    fun agentLoopRunner_abortsAfter3ConsecutiveScreenUnchanged() = runBlocking {
        val frozen = screenWith("com.ubercab", AgentUiNode(id = 0, text = "Where to?", clickable = true, bounds = listOf(10, 100, 500, 200)))
        var seenUnchanged = 0
        var homePresses = 0
        var sawRetryFlag = false

        val runner = AgentLoopRunner(
            observer = { frozen },
            planner = { req ->
                if (req.isRetry) sawRetryFlag = true
                if (req.previousActionResult == "SCREEN_UNCHANGED") seenUnchanged++
                AgentStepResponse(
                    previousStepVerified = false,
                    verificationNote = "No change",
                    status = "CONTINUE",
                    nextAction = AgentAction(type = "TAP_COORDS", targetNodeId = 0, bounds = listOf(10, 100, 500, 200), text = "Where to?")
                )
            },
            performer = { action ->
                if (action.type == "PRESS_HOME") homePresses++
                "SUCCESS"
            },
            delayFn = { }
        )

        val result = runner.start("s-stuck", "Open search")
        assertTrue(result is AgentLoopRunner.LoopResult.Stuck)
        assertEquals(AgentLoopRunner.STUCK_MESSAGE, (result as AgentLoopRunner.LoopResult.Stuck).message)
        assertEquals("Must trigger exactly 1 clean retry via GLOBAL_ACTION_HOME", 1, homePresses)
        assertTrue("Retry must send is_retry=true to backend", sawRetryFlag)
        assertEquals(6, seenUnchanged) // 3 before retry + 3 on retry (4th unchanged breaks each attempt)
    }

    @Test
    fun agentLoopRunner_survivesOpenAppAndProceedsToStep2ClickNode() = runBlocking {
        val ownScreen = screenWith("com.example.my_app", AgentUiNode(id = 0, text = "Assistant", clickable = true))
        val splashScreen = screenWith("com.android.settings", AgentUiNode(id = 0, text = "Loading"))
        val readySettings = screenWith(
            "com.android.settings",
            AgentUiNode(id = 0, text = "Network & internet", clickable = true, bounds = listOf(10, 200, 900, 320)),
            AgentUiNode(id = 1, text = "Battery", clickable = true, bounds = listOf(10, 340, 900, 460)),
            AgentUiNode(id = 2, text = "Display", clickable = true, bounds = listOf(10, 480, 900, 600)),
            AgentUiNode(id = 3, text = "Sound", clickable = true, bounds = listOf(10, 620, 900, 740))
        )

        var obsCount = 0
        var openAppExecuted = false
        val executedActions = mutableListOf<String>()
        val logs = mutableListOf<String>()

        val runner = AgentLoopRunner(
            observer = {
                obsCount++
                when {
                    !openAppExecuted -> ownScreen
                    obsCount <= 3 -> null // Transient null rootInActiveWindow during transition
                    obsCount == 4 -> splashScreen // Only 1 node — must keep polling!
                    else -> readySettings // >=3 nodes in target package -> ready for Step 2!
                }
            },
            planner = { req ->
                when (req.stepNumber) {
                    1 -> AgentStepResponse(
                        previousStepVerified = true,
                        verificationNote = "Opening Settings",
                        status = "CONTINUE",
                        nextAction = AgentAction(type = "OPEN_APP", text = "Settings", waitMs = 1200L)
                    )
                    2 -> {
                        assertEquals("com.android.settings", req.currentScreen.packageName)
                        assertTrue(req.currentScreen.nodes.size >= 3)
                        AgentStepResponse(
                            previousStepVerified = true,
                            verificationNote = "Settings loaded",
                            status = "CONTINUE",
                            nextAction = AgentAction(type = "CLICK_NODE", targetNodeId = 1, bounds = listOf(10, 340, 900, 460), text = "Battery")
                        )
                    }
                    else -> AgentStepResponse(
                        previousStepVerified = true,
                        verificationNote = "Battery opened",
                        status = "DONE",
                        ttsReply = "Opened Battery"
                    )
                }
            },
            performer = { action ->
                executedActions.add(action.type)
                if (action.type == "OPEN_APP") openAppExecuted = true
                "SUCCESS"
            },
            ownPackageName = "com.example.my_app",
            logger = { msg -> logs.add(msg) },
            delayFn = { }
        )

        val res = runner.start("s-open-loop", "Open Settings and check Battery")
        assertTrue(res is AgentLoopRunner.LoopResult.Done)
        assertEquals(listOf("OPEN_APP", "CLICK_NODE", "TAP_COORDS"), executedActions)
        assertTrue(logs.any { it.contains("Step 2 | pkg=com.android.settings | nodes=4 | action=CLICK_NODE | result=SUCCESS") })
    }

    @Test
    fun agentLoopRunner_failsFastWhenAccessibilityOffOrScreenEmpty() = runBlocking {
        var plannerCalls = 0
        val offRunner = AgentLoopRunner(
            observer = { null },
            planner = {
                plannerCalls++
                AgentStepResponse(true, "ok", "DONE")
            },
            performer = { "SUCCESS" },
            accessibilityReadyCheck = { false },
            delayFn = { }
        )
        val offRes = offRunner.start("s-off", "Open Blinkit and add milk to cart")
        assertTrue(offRes is AgentLoopRunner.LoopResult.Failed)
        assertEquals(AgentLoopRunner.ACCESSIBILITY_OFF_MESSAGE, (offRes as AgentLoopRunner.LoopResult.Failed).message)
        assertEquals("Must not call LLM when Accessibility is off", 0, plannerCalls)

        // When Accessibility is connected at Step 1 (OPEN_APP succeeds), but Step 2 observes empty screen -> fail fast!
        // Note: auto-retry triggers once (PRESS_HOME + restart) -> 2 planner calls total, never looping endlessly.
        var stepCalls = 0
        val emptyRunner = AgentLoopRunner(
            observer = { null },
            planner = { req ->
                stepCalls++
                AgentStepResponse(
                    previousStepVerified = true,
                    verificationNote = "Opening Blinkit",
                    status = "CONTINUE",
                    nextAction = AgentAction(type = "OPEN_APP", text = "Blinkit")
                )
            },
            performer = { "SUCCESS" },
            accessibilityReadyCheck = { true },
            delayFn = { }
        )
        val emptyRes = emptyRunner.start("s-empty", "Open Blinkit and add milk to cart")
        assertTrue(emptyRes is AgentLoopRunner.LoopResult.Failed)
        assertEquals(AgentLoopRunner.SCREEN_UNREADABLE_MESSAGE, (emptyRes as AgentLoopRunner.LoopResult.Failed).message)
        assertEquals("Must not blindly reopen on unreadable screen failure", 1, stepCalls)
    }

    @Test
    fun appLauncherResolver_matchesBlinkitMishearingBlanket() {
        val apps = listOf(
            AppLauncherResolver.AppEntry("Blinkit", "blinkit", "com.grofers.customerapp"),
            AppLauncherResolver.AppEntry("Zepto", "zepto", "com.zeptoconsumerapp"),
            AppLauncherResolver.AppEntry("Uber", "uber", "com.ubercab")
        )
        assertEquals("com.grofers.customerapp", AppLauncherResolver.findBestMatch(apps, listOf("blanket"))?.packageName)
        assertEquals("com.grofers.customerapp", AppLauncherResolver.findBestMatch(apps, listOf("blink it"))?.packageName)
        assertEquals("com.zeptoconsumerapp", AppLauncherResolver.findBestMatch(apps, listOf("jepto"))?.packageName)
    }

    @Test
    fun agentLoopRunner_planFirstHappyPathSkipsOptionalPopupAndAvoidsStepLlmCalls() = runBlocking {
        var stepLlmCalls = 0
        val readyApp = screenWith(
            "com.grofers.customerapp",
            AgentUiNode(id = 0, text = "Search", clickable = true),
            AgentUiNode(id = 1, text = "Categories", clickable = true),
            AgentUiNode(id = 2, text = "Cart", clickable = true)
        )
        val executed = mutableListOf<String>()
        val runner = AgentLoopRunner(
            observer = { readyApp },
            planner = {
                stepLlmCalls++
                AgentStepResponse(true, "should not run", "DONE")
            },
            performer = { action ->
                executed.add(action.type)
                if (action.type == "DISMISS_POPUP") "NO_POPUP" else "SUCCESS"
            },
            goalPlanner = {
                AgentPlanResponse(
                    source = "playbook",
                    summary = "Open Blinkit and search milk",
                    plan = listOf(
                        PlannedStep(type = "OPEN_APP", text = "Blinkit", waitMs = 300L),
                        PlannedStep(type = "DISMISS_POPUP", optional = true, waitMs = 300L),
                        PlannedStep(type = "CLICK_TEXT", matchTexts = listOf("Search"), waitMs = 300L),
                        PlannedStep(type = "TYPE_TEXT", text = "milk", waitMs = 300L)
                    )
                )
            },
            delayFn = { }
        )

        val res = runner.start("s-plan-ok", "Open Blinkit and search milk")
        assertTrue(res is AgentLoopRunner.LoopResult.Done)
        assertEquals("Happy path must make zero /agent/step LLM calls", 0, stepLlmCalls)
        assertEquals(listOf("OPEN_APP", "DISMISS_POPUP", "CLICK_TEXT", "TYPE_TEXT"), executed)
    }

    @Test
    fun agentLoopRunner_planFailureFallsBackToReactiveScreenReadLoop() = runBlocking {
        var stepLlmCalls = 0
        val screen = screenWith(
            "com.grofers.customerapp",
            AgentUiNode(id = 0, text = "Amul Taaza Milk", clickable = true, bounds = listOf(10, 200, 900, 350))
        )
        val runner = AgentLoopRunner(
            observer = { screen },
            planner = { req ->
                stepLlmCalls++
                assertEquals("NODE_NOT_FOUND", req.previousActionResult)
                AgentStepResponse(true, "Recovered via screen read", "DONE", ttsReply = "Found milk")
            },
            performer = { action ->
                if (action.type == "CLICK_TEXT") "NODE_NOT_FOUND" else "SUCCESS"
            },
            goalPlanner = {
                AgentPlanResponse(
                    source = "playbook",
                    summary = "Plan",
                    plan = listOf(
                        PlannedStep(type = "OPEN_APP", text = "Blinkit", waitMs = 300L),
                        PlannedStep(type = "CLICK_TEXT", matchTexts = listOf("Search"), optional = false, waitMs = 300L)
                    )
                )
            },
            delayFn = { }
        )

        val res = runner.start("s-plan-fb", "Open Blinkit and search milk")
        assertTrue(res is AgentLoopRunner.LoopResult.Done)
        assertEquals("Found milk", (res as AgentLoopRunner.LoopResult.Done).reply)
        assertEquals(1, stepLlmCalls)
    }

    @Test
    fun screenSnapshotExtractor_detectsCloseButtonsAndPrioritizesGoalResults() {
        assertTrue(ScreenSnapshotExtractor.isCloseButtonLabel("", "Close", ""))
        assertTrue(ScreenSnapshotExtractor.isCloseButtonLabel("×", "", ""))
        assertTrue(ScreenSnapshotExtractor.isCloseButtonLabel("", "", "iv_close_btn"))
        assertTrue(
            ScreenSnapshotExtractor.isLikelyTopRightCloseIcon(
                clsShort = "ImageView",
                clickable = true,
                hasLabel = false,
                bounds = listOf(940, 120, 1020, 200),
                screenWidth = 1080,
                screenHeight = 2400
            )
        )
        val kws = ScreenSnapshotExtractor.extractGoalKeywords("Open BookMyShow and search king")
        assertTrue("king" in kws)
        val scrollNode = AgentUiNode(id = 0, cls = "RecyclerView", scrollable = true)
        val resultNode = AgentUiNode(id = 1, text = "King | Movie", clickable = true)
        val closeNode = AgentUiNode(id = 2, desc = "Close", clickable = true, isCloseButton = true)
        assertTrue(ScreenSnapshotExtractor.nodePriority(closeNode, kws) > ScreenSnapshotExtractor.nodePriority(resultNode, kws))
        assertTrue(ScreenSnapshotExtractor.nodePriority(resultNode, kws) > ScreenSnapshotExtractor.nodePriority(scrollNode, kws))
    }

    @Test
    fun routing_respectsTargetAppAndWhatsAppPlatforms() {
        // WhatsApp audio & video variants must NEVER hit normal phone dialer call_contact
        for (phrase in listOf("call Mom on WhatsApp", "call Mom in WhatsApp", "call Mom via WhatsApp", "WhatsApp call Mom")) {
            val r = LocalFastPathRouter.route(phrase, false, false)
            assertTrue("Expected LocalIntent for '$phrase'", r is LocalFastPathRouter.RouteResult.LocalIntent)
            assertEquals("WHATSAPP_AUDIO_CALL", (r as LocalFastPathRouter.RouteResult.LocalIntent).intent)
        }
        for (phrase in listOf("video call Mom on WhatsApp", "WhatsApp video call Mom", "make a video call to Mom on WhatsApp")) {
            val r = LocalFastPathRouter.route(phrase, false, false)
            assertTrue("Expected LocalIntent for '$phrase'", r is LocalFastPathRouter.RouteResult.LocalIntent)
            assertEquals("WHATSAPP_VIDEO_CALL", (r as LocalFastPathRouter.RouteResult.LocalIntent).intent)
        }
        val phoneCall = LocalFastPathRouter.route("call Mom", false, false) as LocalFastPathRouter.RouteResult.LocalIntent
        assertEquals("call_contact", phoneCall.intent)

        // Generalized "<action> <query> on/in <AppName>" routes to AgentGoal, NOT Google Search!
        val gpt = LocalFastPathRouter.route("search python tips on ChatGPT", false, false)
        assertTrue("Expected AgentGoal for ChatGPT search", gpt is LocalFastPathRouter.RouteResult.AgentGoal)
        gpt as LocalFastPathRouter.RouteResult.AgentGoal
        assertEquals("ChatGPT", gpt.targetApp)
        assertEquals("python tips", gpt.query)

        val google = LocalFastPathRouter.route("search weather on Google", false, false)
        assertTrue("Google should stay web_search", google is LocalFastPathRouter.RouteResult.LocalIntent)
        assertEquals("web_search", (google as LocalFastPathRouter.RouteResult.LocalIntent).intent)
    }

    @Test
    fun voiceCapture_usesTunedEndpointingAndAgentControllerCancelsPreviousJob() = runBlocking {
        // Restored snappy single-shot mic defaults for best Google Speech accuracy
        assertEquals(1200L, VoiceCaptureManager.DEFAULT_COMPLETE_SILENCE_MS)
        assertEquals(900L, VoiceCaptureManager.DEFAULT_POSSIBLY_COMPLETE_SILENCE_MS)
        assertEquals(600L, VoiceCaptureManager.DEFAULT_MINIMUM_LENGTH_MS)

        // Top search bar must massively outrank bottom navigation Search tab
        val topSearch = AgentUiNode(id = 0, desc = "Search for products", clickable = true, bounds = listOf(40, 140, 920, 250))
        val bottomTab = AgentUiNode(id = 1, text = "Search", clickable = true, bounds = listOf(540, 2220, 810, 2380))
        assertTrue(
            ScreenSnapshotExtractor.nodePriority(topSearch, emptyList(), screenHeight = 2400) >
                ScreenSnapshotExtractor.nodePriority(bottomTab, emptyList(), screenHeight = 2400)
        )
        val firstCancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val firstDone = java.util.concurrent.CountDownLatch(1)
        val secondDone = java.util.concurrent.CountDownLatch(1)

        val slowRunner = AgentLoopRunner(
            observer = { null },
            planner = {
                try {
                    kotlinx.coroutines.delay(5000L)
                } catch (_: kotlinx.coroutines.CancellationException) {
                    firstCancelled.set(true)
                    throw kotlinx.coroutines.CancellationException()
                }
                AgentStepResponse(true, "slow", "DONE")
            },
            performer = { "SUCCESS" },
            delayFn = { }
        )
        val fastRunner = AgentLoopRunner(
            observer = { screenWith("com.openai.chatgpt", AgentUiNode(id = 0, text = "Ask anything", editable = true)) },
            planner = { AgentStepResponse(true, "ok", "DONE", ttsReply = "Done") },
            performer = { "SUCCESS" },
            delayFn = { }
        )

        AgentController.start(slowRunner, "s1", "slow") { firstDone.countDown() }
        kotlinx.coroutines.delay(50L)
        AgentController.start(fastRunner, "s2", "fast") { secondDone.countDown() }

        assertTrue("Second task must finish cleanly", secondDone.await(2, java.util.concurrent.TimeUnit.SECONDS))
        assertTrue("First task must be cancelled", firstDone.await(2, java.util.concurrent.TimeUnit.SECONDS) || firstCancelled.get())
    }

    @Test
    fun screenSnapshotExtractor_differentiatesGmailFieldsAndPayButton() {
        assertEquals(
            "to_field",
            ScreenSnapshotExtractor.inferSemanticRole("", "", "To", "", "to", "MultiAutoCompleteTextView", editable = true, clickable = true, isClose = false)
        )
        assertEquals(
            "subject_field",
            ScreenSnapshotExtractor.inferSemanticRole("", "", "Subject", "", "subject", "EditText", editable = true, clickable = true, isClose = false)
        )
        assertEquals(
            "body_field",
            ScreenSnapshotExtractor.inferSemanticRole("", "", "Compose email", "", "body", "EditText", editable = true, clickable = true, isClose = false)
        )
        assertEquals(
            "pay_button",
            ScreenSnapshotExtractor.inferSemanticRole("Proceed to Pay ₹450", "", "", "", "btn_pay", "Button", editable = false, clickable = true, isClose = false)
        )
    }

    @Test
    fun agentLoopRunner_doesNotReopenAfterProgress_andResumesOnAskUserAnswer() = runBlocking {
        var homePresses = 0
        val screen1 = screenWith("com.ubercab", AgentUiNode(id = 0, text = "Where to?", clickable = true, bounds = listOf(10, 100, 500, 200)))
        val screen2 = screenWith("com.ubercab", AgentUiNode(id = 0, text = "Uber Go", clickable = true), AgentUiNode(id = 1, text = "Auto", clickable = true), AgentUiNode(id = 2, text = "Moto", clickable = true))
        var step = 0

        val runner = AgentLoopRunner(
            observer = { if (step <= 1) screen1 else screen2 },
            planner = { req ->
                step++
                when (step) {
                    1 -> AgentStepResponse(true, "Open search", "CONTINUE", AgentAction(type = "CLICK_NODE", targetNodeId = 0, text = "Where to?"))
                    2 -> AgentStepResponse(true, "Ride options visible", "ASK_USER", userPrompt = "Cab, auto, or bike?", ttsReply = "Cab, auto, or bike?")
                    else -> {
                        assertTrue("Goal must include user reply", req.goal.contains("auto", ignoreCase = true))
                        AgentStepResponse(true, "Selected auto", "DONE", ttsReply = "Task done")
                    }
                }
            },
            performer = { action ->
                if (action.type == "PRESS_HOME") homePresses++
                "SUCCESS"
            },
            delayFn = { }
        )

        val ask = runner.start("s-ride", "Book Uber to airport")
        assertTrue(ask is AgentLoopRunner.LoopResult.AskUser)
        assertEquals("Cab, auto, or bike?", (ask as AgentLoopRunner.LoopResult.AskUser).prompt)
        assertTrue(runner.hasPendingQuestion())

        val done = runner.resumeWithUserAnswer("auto")
        assertTrue(done is AgentLoopRunner.LoopResult.Done)
        assertEquals("Task done", (done as AgentLoopRunner.LoopResult.Done).reply)
        assertEquals("Must never reopen app when resuming ASK_USER", 0, homePresses)
    }

    @Test
    fun agentLoopRunner_doesNotRetryEmptyScreenFailureWhenNotStuckBeforeProgress() = runBlocking {
        // Empty screen failure is NOT LoopResult.Stuck -> must fail immediately (1 call, 0 PRESS_HOME reopens!)
        var stepCalls = 0
        var homePresses = 0
        val emptyRunner = AgentLoopRunner(
            observer = { null },
            planner = {
                stepCalls++
                AgentStepResponse(true, "Opening Blinkit", "CONTINUE", AgentAction(type = "OPEN_APP", text = "Blinkit"))
            },
            performer = { action ->
                if (action.type == "PRESS_HOME") homePresses++
                "SUCCESS"
            },
            accessibilityReadyCheck = { true },
            delayFn = { }
        )
        val res = emptyRunner.start("s-no-reopen", "Open Blinkit")
        assertTrue(res is AgentLoopRunner.LoopResult.Failed)
        assertEquals(1, stepCalls)
        assertEquals(0, homePresses)
    }

    @Test
    fun agentLoopRunner_chainsInstalledAppsAndNativePhoneTools() = runBlocking {
        val screen = screenWith("com.grofers.customerapp", AgentUiNode(id = 0, text = "Search", clickable = true, bounds = listOf(40, 140, 900, 250)))
        val toolsCalled = mutableListOf<String>()
        var sawApps = false
        var step = 0

        val runner = AgentLoopRunner(
            observer = { screen },
            planner = { req ->
                if (req.installedApps.contains("Blinkit")) sawApps = true
                step++
                when (step) {
                    1 -> AgentStepResponse(true, "Turn on torch", "CONTINUE", AgentAction(type = "TOGGLE_FLASHLIGHT", text = "on"))
                    2 -> AgentStepResponse(true, "Play song", "CONTINUE", AgentAction(type = "PLAY_MEDIA", text = "Kesariya"))
                    else -> AgentStepResponse(true, "All done", "DONE", ttsReply = "Task done")
                }
            },
            performer = { action ->
                toolsCalled.add("${action.type}:${action.text}")
                "SUCCESS"
            },
            installedAppsProvider = { listOf("Blinkit", "Uber", "WhatsApp", "Gmail") },
            delayFn = { }
        )

        val res = runner.start("s-tools", "Turn on flashlight and play Kesariya")
        assertTrue(res is AgentLoopRunner.LoopResult.Done)
        assertTrue("Must pass installed apps list to backend", sawApps)
        assertEquals(listOf("TOGGLE_FLASHLIGHT:on", "PLAY_MEDIA:Kesariya"), toolsCalled)
    }

    @Test
    fun shortTermMemory_preserves5RajContactsAndResolvesFirstIne() {
        var now = 1_000_000L
        ShortTermMemory.configureForTest(customClock = { now }, customTtlMs = 300_000L)
        ShortTermMemory.clearAll()

        val rajList = (1..5).map { i ->
            ContactCandidate("Raj $i", "987650000$i", "+91987650000$i", "91987650000$i")
        }
        ShortTermMemory.recordTurn("call raj", "Found 5 contacts", "call_contact")
        ShortTermMemory.setDisambiguation("call_contact", """{"contact_name":"raj"}""", rajList)

        val remembered = ShortTermMemory.peekDisambiguation()
        assertTrue(remembered != null && remembered.candidates.size == 5)
        val picked = ContactDisambiguator.matchChoice("first ine", remembered!!.candidates)
        assertEquals("Raj 1", picked?.displayName)
        assertTrue(ShortTermMemory.getRecentTurnSummaries().any { it.contains("call raj") })

        // Expires cleanly after TTL
        now += 310_000L
        assertEquals(null, ShortTermMemory.peekDisambiguation())
        ShortTermMemory.configureForTest()
        ShortTermMemory.clearAll()
    }
}
