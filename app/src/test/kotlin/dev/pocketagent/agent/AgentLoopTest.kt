package dev.pocketagent.agent

import dev.pocketagent.device.ActionResult
import dev.pocketagent.device.DeviceAction
import dev.pocketagent.device.DeviceUnavailable
import dev.pocketagent.device.NotificationPort
import dev.pocketagent.device.PhoneNotification
import dev.pocketagent.device.ScreenSerializer
import dev.pocketagent.device.node
import dev.pocketagent.device.screenOf
import dev.pocketagent.fakes.FakeDevice
import dev.pocketagent.fakes.FakeLlm
import dev.pocketagent.fakes.FakeNotifications
import dev.pocketagent.fakes.FakeUi
import dev.pocketagent.llm.FailureKind
import dev.pocketagent.llm.LlmResult
import dev.pocketagent.llm.TokenUsage
import dev.pocketagent.playbook.PlaybookStore
import dev.pocketagent.safety.BlockedApps
import dev.pocketagent.safety.NotificationFilter
import dev.pocketagent.safety.SafetyGate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class AgentLoopTest {
    private val own = "dev.pocketagent"

    /** The wall clock notification ages are measured against; any fixed instant will do. */
    private val WALL = 1_800_000_000_000L
    private var ids = 0

    private fun call(name: String, vararg args: Pair<String, Any>): LlmResult.Call =
        LlmResult.Call(
            "call${ids++}",
            name,
            JsonObject(
                args.associate { (k, v) ->
                    k to when (v) {
                        is String -> JsonPrimitive(v)
                        is Int -> JsonPrimitive(v)
                        is Boolean -> JsonPrimitive(v)
                        else -> error("unsupported $v")
                    }
                },
            ),
        )

    private fun done(summary: String = "finished", success: Boolean = true) =
        call("done", "summary" to summary, "success" to success)

    private fun scroll() = call("scroll", "direction" to "down")

    private fun tap(id: String) = call("tap", "node_id" to id)

    private fun typeInto(id: String, text: String) = call("type", "node_id" to id, "text" to text)

    private val noPlaybooks = PlaybookStore.load(emptyMap(), BlockedApps())

    private fun playbookFor(pkg: String, body: String) =
        PlaybookStore.load(mapOf("$pkg.md" to "---\napp: Some App\npackage: $pkg\ntested_version: 1.0\n---\n\n$body"), BlockedApps())

    private fun loop(
        llm: FakeLlm,
        device: FakeDevice,
        ui: FakeUi = FakeUi(),
        playbooks: PlaybookStore = noPlaybooks,
        maxSteps: Int = 25,
        confirmTimeoutMs: Long = 120_000,
        nowMs: () -> Long = { 0L },
        notifications: NotificationPort? = null,
        wallMs: () -> Long = { WALL },
        gateBlocks: BlockedApps = BlockedApps(),
        filterBlocks: BlockedApps = BlockedApps(),
        shortenScreens: Boolean = false,
        conversation: TaskConversation? = null,
    ) = AgentLoop(
        llm, device, SafetyGate(gateBlocks, own), playbooks, ScreenSerializer(own), ui, maxSteps, confirmTimeoutMs, nowMs,
        notifications = notifications,
        notificationFilter = notifications?.let { NotificationFilter(filterBlocks, own) },
        wallMs = wallMs,
        shortenScreens = shortenScreens,
        autoVision = false,
        taskConversation = conversation,
    )

    /** Timing depends on the clock, so outcomes are compared without it unless a test is about timing. */
    private fun TaskOutcome.withoutStats() = copy(stats = TaskStats())

    /** A screen whose text differs per [tag], so no two are equal. */
    private fun distinctScreen(tag: String, pkg: String = "com.app") =
        screenOf(node("b1", role = "button", text = "Item $tag", clickable = true), packageName = pkg)

    private fun manyScreens(n: Int) = List(n) { distinctScreen("s$it") }

    private val start = screenOf(node("a1", role = "button", text = "Next", clickable = true))

    // ---- the happy path and its limits ----

    @Test fun completesWhenModelCallsDone() = runTest {
        val llm = FakeLlm(listOf(done("bought milk")))
        val outcome = loop(llm, FakeDevice(listOf(start))).run("buy milk", start)
        assertEquals(TaskOutcome(EndReason.DONE, true, "bought milk"), outcome.withoutStats())
    }

    @Test fun quizCanRunPastTheOldDecisionLimitAndUsesSmallScrolls() = runTest {
        val calls = List(100) { call("checkpoint", "goal" to "按顺序做题", "completed" to "${it + 1}", "next" to "看下一题", "expected" to "题号递增") }
        val llm = FakeLlm(calls + listOf(scroll(), done()))
        val device = FakeDevice(listOf(start, distinctScreen("next")))
        val outcome = loop(llm, device).run("做题", start)
        assertTrue(outcome.success)
        assertEquals(102, outcome.stats.steps)
        assertEquals(DeviceAction.Scroll(dev.pocketagent.device.Direction.DOWN, null, smallStep = true), device.actions.single())
    }

    @Test fun supplementIsDeliveredToTheSameTaskAndReceivesAVisibleReply() = runTest {
        val conversation = TaskConversation()
        val llm = FakeLlm(listOf(call("task_reply", "text" to "先核对第 8 题"), done()))
        val device = FakeDevice(listOf(start))
        assertTrue(conversation.submit("先看第 8 题"))
        assertTrue(loop(llm, device, conversation = conversation).run("原来的答题任务", start).success)
        assertEquals(1, llm.sessions)
        assertTrue(llm.turns.first().text.contains("先看第 8 题"))
        assertTrue(llm.turns.first().text.contains("任务：原来的答题任务"))
        assertEquals(TaskConversation.Line(false, "先核对第 8 题"), conversation.messages().last())
        assertTrue(device.actions.isEmpty())
    }

    @Test fun blockedForegroundAppRefusedBeforeAnyModelCall() = runTest {
        val llm = FakeLlm(listOf(done()))
        val bank = screenOf(node("a1", text = "Balance"), packageName = "com.phonepe.app", appLabel = "PhonePe")
        val outcome = loop(llm, FakeDevice(listOf(bank))).run("check balance", bank)
        assertEquals(EndReason.BLOCKED_APP, outcome.reason)
        assertFalse(outcome.success)
        assertEquals(0, llm.sessions)
    }

    @Test fun stopsAtStepLimit() = runTest {
        val llm = FakeLlm(List(30) { scroll() })
        val outcome = loop(llm, FakeDevice(manyScreens(30))).run("scroll forever", start)
        assertEquals(EndReason.STEP_LIMIT, outcome.reason)
        assertFalse(outcome.success)
        assertEquals(25, llm.turns.size)
    }

    @Test fun stuckScreenStopsTask() = runTest {
        // The same content every time, but each observation gets new node ids, as on a real phone.
        fun same(letter: Char) = screenOf(node("${letter}1", role = "button", text = "Next", clickable = true))
        // The local post-action probes advance observations through e; the model must use that fresh id.
        val llm = FakeLlm(listOf(tap("a1")) + List(4) { tap("e1") })
        val device = FakeDevice(listOf(same('b'), same('c'), same('d'), same('e'), same('f')))
        val outcome = loop(llm, device).run("tap", same('a'))
        assertEquals(EndReason.STUCK, outcome.reason)
        assertEquals(1, device.actions.size)
    }

    @Test fun stuckOnAnUnreadableScreenSaysASystemDialogMayBeBlocking() = runTest {
        // A system dialog (such as an app's first notification prompt) can come back as an empty screen with no
        // package, so the model can only tap positions. The user needs to hear that, not "the screen did not change".
        fun unreadable() = screenOf(packageName = "", appLabel = null)
        val llm = FakeLlm(List(5) { call("tap", "x" to 540, "y" to 1300) })
        val device = FakeDevice(List(5) { unreadable() })
        val outcome = loop(llm, device).run("open an app", unreadable())
        assertEquals(EndReason.STUCK, outcome.reason)
        assertEquals(
            "可能有系统对话框正在遮挡屏幕。请在手机上处理它，然后重新运行任务。",
            outcome.summary,
        )
    }

    @Test fun stuckOnAReadableScreenKeepsTheGenericMessage() = runTest {
        fun same(letter: Char) = screenOf(node("${letter}1", role = "button", text = "Next", clickable = true))
        val llm = FakeLlm(listOf(tap("a1")) + List(4) { tap("e1") })
        val device = FakeDevice(listOf(same('b'), same('c'), same('d'), same('e'), same('f')))
        val outcome = loop(llm, device).run("tap", same('a'))
        assertEquals("执行 3 次操作后屏幕仍无变化。", outcome.summary)
    }

    @Test fun aScrollThatChangesNothingTellsTheModelItIsTheEnd() = runTest {
        // A short chat or list: scrolling leaves the screen as it was. The model must be told, or it keeps scrolling until STUCK.
        fun same(letter: Char) = screenOf(node("${letter}1", role = "button", text = "Next", clickable = true))
        val llm = FakeLlm(listOf(scroll(), done()))
        val outcome = loop(llm, FakeDevice(listOf(same('b'), same('c')))).run("read", same('a'))
        assertEquals(EndReason.DONE, outcome.reason)
        val result = llm.turns[1].toolResult!!
        assertFalse(result.isError)
        assertTrue(result.text.contains("屏幕没有变化"), result.text)
        assertTrue(result.text.contains("末尾"), result.text)
    }

    @Test fun aScrollThatMovesTheScreenStillJustSaysOk() = runTest {
        val llm = FakeLlm(listOf(scroll(), done()))
        loop(llm, FakeDevice(manyScreens(3))).run("scroll", start)
        assertEquals("已观察到页面或控件状态变化，请核对是否达到目标。", llm.turns[1].toolResult!!.text)
    }

    @Test fun aChangingScreenIsNotStuck() = runTest {
        val llm = FakeLlm(List(4) { scroll() } + done())
        val outcome = loop(llm, FakeDevice(manyScreens(6))).run("scroll", start)
        assertEquals(EndReason.DONE, outcome.reason)
    }

    // ---- invalid calls ----

    @Test fun twoInvalidCallsInARowStop() = runTest {
        val llm = FakeLlm(listOf(call("tap"), call("tap"), done()))
        val outcome = loop(llm, FakeDevice(listOf(start))).run("t", start)
        assertEquals(EndReason.INVALID_CALLS, outcome.reason)
        assertEquals(2, llm.turns.size)
    }

    @Test fun oneInvalidCallThenValidContinues() = runTest {
        val bad = call("tap")
        val llm = FakeLlm(listOf(bad, tap("a1"), done()))
        val outcome = loop(llm, FakeDevice(manyScreens(3))).run("t", start)
        assertEquals(EndReason.DONE, outcome.reason)
        val result = llm.turns[1].toolResult!!
        assertTrue(result.isError)
        assertEquals(bad.callId, result.callId)
        assertTrue(result.text.contains("node_id"), result.text)
    }

    @Test fun invalidCounterResetsAfterAValidCall() = runTest {
        val llm = FakeLlm(listOf(call("tap"), tap("a1"), call("tap"), done()))
        val outcome = loop(llm, FakeDevice(manyScreens(4))).run("t", start)
        assertEquals(EndReason.DONE, outcome.reason)
    }

    @Test fun replyWithoutAToolCallGetsAReminderAndTwoStop() = runTest {
        val llm = FakeLlm(listOf(LlmResult.NoCall("I will help"), LlmResult.NoCall("really")))
        val outcome = loop(llm, FakeDevice(listOf(start))).run("t", start)
        assertEquals(EndReason.INVALID_CALLS, outcome.reason)
        assertEquals("请准确回复一个工具调用。", llm.turns[1].text)
        assertNull(llm.turns[1].toolResult)
    }

    @Test fun staleNodeIdFromPreviousObservationIsRejected() = runTest {
        val a = screenOf(node("a5", role = "button", text = "Send", clickable = true))
        val b = screenOf(node("b5", role = "button", text = "Other", clickable = true))
        val llm = FakeLlm(listOf(scroll(), tap("a5"), done()))
        val device = FakeDevice(listOf(b))
        val outcome = loop(llm, device).run("t", a)
        assertEquals(EndReason.DONE, outcome.reason)
        assertEquals(1, device.actions.size) // only the scroll
        val result = llm.turns[2].toolResult!!
        assertTrue(result.isError)
        assertTrue(result.text.contains("不在当前屏幕上"), result.text)
    }

    // ---- confirmation ----

    private val payScreen = screenOf(node("a1", role = "button", text = "Pay now", clickable = true))

    @Test fun riskyTapWaitsForConfirmationAndRunsOnYes() = runTest {
        val ui = FakeUi()
        val device = FakeDevice(manyScreens(2))
        val llm = FakeLlm(listOf(tap("a1"), done()))
        loop(llm, device, ui).run("pay", payScreen)
        assertEquals(1, ui.confirmRequests.size)
        assertIs<DeviceAction.Tap>(device.actions.single())
        assertEquals(listOf(true, false), ui.waiting)
        assertTrue(ui.captions.contains("正在点击 Pay now"), ui.captions.toString())
    }

    // ---- answering a quiz ----

    private val submitScreen = screenOf(node("a1", role = "button", text = "提交", clickable = true))

    @Test fun quizTaskDoesNotAskBeforeEachAnswer() = runTest {
        val ui = FakeUi()
        val device = FakeDevice(manyScreens(2))
        val llm = FakeLlm(listOf(tap("a1"), done()))
        loop(llm, device, ui).run("把这份卷子答完，一题一题来", submitScreen)
        assertTrue(ui.confirmRequests.isEmpty(), ui.confirmRequests.toString())
        assertIs<DeviceAction.Tap>(device.actions.single())
    }

    @Test fun quizTaskStillAsksBeforeHandingInThePaper() = runTest {
        val ui = FakeUi()
        val paper = screenOf(node("a1", role = "button", text = "提交答卷", clickable = true))
        val device = FakeDevice(manyScreens(2))
        val llm = FakeLlm(listOf(tap("a1"), done()))
        loop(llm, device, ui).run("答题：把卷子做完", paper)
        assertEquals(1, ui.confirmRequests.size)
    }

    @Test fun wechatQuestionnaireOnlySkipsConfirmationForExplicitQuestionSubmit() = runTest {
        val first = screenOf(
            node("a1", role = "button", text = "提交本题", clickable = true),
            packageName = "com.tencent.mm",
        )
        val finish = screenOf(
            node("a2", role = "button", text = "完成", clickable = true),
            packageName = "com.tencent.mm",
        )
        val device = FakeDevice(listOf(finish))
        val ui = FakeUi().apply { onConfirm = { false } }
        val llm = FakeLlm(listOf(tap("a1"), tap("a2"), done()))
        loop(llm, device, ui, playbooks = playbookFor("com.tencent.mm", "聊天指引")).run("把微信问卷填完", first)
        assertEquals(listOf("完成"), ui.confirmRequests.map { it.target })
        assertEquals("a1", assertIs<DeviceAction.Tap>(device.actions.single()).node.id)
        assertTrue(llm.turns.first().systemNote.orEmpty().contains("小程序"))
        assertFalse(llm.turns.first().systemNote.orEmpty().contains("聊天指引"))
    }

    @Test fun wechatQuizRequiresReadingOverlappingContentBeforeTappingAHiddenOption() = runTest {
        val paper = screenOf(node("a1", text = "第 7 题"), packageName = "com.tencent.mm")
        val device = FakeDevice(listOf(paper))
        val llm = FakeLlm(listOf(call("tap_text", "text" to "选项 B", "scrolls" to 3), scroll(), done()))
        loop(llm, device).run("做题", paper)
        assertTrue(llm.turns[1].toolResult?.text.orEmpty().contains("重叠题号"))
        assertTrue(assertIs<DeviceAction.Scroll>(device.actions.single()).smallStep)
    }

    @Test fun quizTaskNeverAutoApprovesPaying() = runTest {
        val ui = FakeUi()
        val buy = screenOf(node("a1", role = "button", text = "立即购买", clickable = true))
        val device = FakeDevice(manyScreens(2))
        val llm = FakeLlm(listOf(tap("a1"), done()))
        loop(llm, device, ui).run("答题：把卷子做完", buy)
        assertEquals(1, ui.confirmRequests.size)
    }

    @Test fun ordinaryTaskStillAsksBeforeSubmitting() = runTest {
        val ui = FakeUi()
        val device = FakeDevice(manyScreens(2))
        val llm = FakeLlm(listOf(tap("a1"), done()))
        loop(llm, device, ui).run("帮我把这个表提交了", submitScreen)
        assertEquals(1, ui.confirmRequests.size)
    }

    @Test fun declinedConfirmationReturnsToolErrorAndSkipsAction() = runTest {
        val ui = FakeUi().apply { onConfirm = { false } }
        val device = FakeDevice(listOf(payScreen))
        val llm = FakeLlm(listOf(tap("a1"), done()))
        loop(llm, device, ui).run("pay", payScreen)
        assertTrue(device.actions.isEmpty())
        val result = llm.turns[1].toolResult!!
        assertTrue(result.isError)
        assertEquals("用户拒绝", result.text)
        assertEquals(listOf(true, false), ui.waiting)
    }

    @Test fun unansweredConfirmationTimesOutAfter120Seconds() = runTest {
        val ui = FakeUi().apply { onConfirm = { awaitCancellation() } }
        val device = FakeDevice(listOf(payScreen))
        val llm = FakeLlm(listOf(tap("a1"), done()))
        loop(llm, device, ui).run("pay", payScreen)
        assertEquals(120_000L, testScheduler.currentTime)
        assertTrue(device.actions.isEmpty())
        assertEquals("用户拒绝", llm.turns[1].toolResult!!.text)
        assertEquals(listOf(true, false), ui.waiting)
    }

    @Test fun blockedActionReturnsTheGateReasonAsToolError() = runTest {
        val screen = screenOf(node("a1", role = "field", text = "Search", editable = true, isPassword = true))
        val llm = FakeLlm(listOf(typeInto("a1", "hello"), done()))
        val device = FakeDevice(listOf(screen))
        loop(llm, device).run("t", screen)
        assertTrue(device.actions.isEmpty())
        assertTrue(llm.turns[1].toolResult!!.isError)
    }

    private val bankScreen = screenOf(node("b1", text = "Balance"), packageName = "com.phonepe.app", appLabel = "PhonePe")

    @Test fun declinedConfirmationEndsTheTaskIfABlockedAppIsNowInTheForeground() = runTest {
        val ui = FakeUi().apply { onConfirm = { false } }
        val llm = FakeLlm(listOf(tap("a1"), scroll(), done()))
        val outcome = loop(llm, FakeDevice(listOf(bankScreen)), ui).run("pay", payScreen)
        assertEquals(EndReason.BLOCKED_APP, outcome.reason)
        assertEquals(1, llm.turns.size)
    }

    @Test fun timedOutConfirmationEndsTheTaskIfABlockedAppIsNowInTheForeground() = runTest {
        val ui = FakeUi().apply { onConfirm = { awaitCancellation() } }
        val llm = FakeLlm(listOf(tap("a1"), scroll(), done()))
        val outcome = loop(llm, FakeDevice(listOf(bankScreen)), ui).run("pay", payScreen)
        assertEquals(EndReason.BLOCKED_APP, outcome.reason)
        assertEquals(1, llm.turns.size)
    }

    @Test fun declinedConfirmationSendsTheFreshScreenWithTheError() = runTest {
        val ui = FakeUi().apply { onConfirm = { false } }
        val fresh = screenOf(node("b1", role = "text", text = "Cart updated"))
        val llm = FakeLlm(listOf(tap("a1"), done()))
        loop(llm, FakeDevice(listOf(fresh)), ui).run("pay", payScreen)
        assertEquals("用户拒绝", llm.turns[1].toolResult!!.text)
        assertTrue(llm.turns[1].text.contains("Cart updated"), llm.turns[1].text)
    }

    @Test fun screenshotIsRefusedAndTheTaskEndsIfABlockedAppIsInTheForeground() = runTest {
        val llm = FakeLlm(listOf(call("screenshot"), done()))
        val device = FakeDevice(listOf(bankScreen))
        val outcome = loop(llm, device).run("t", start)
        assertEquals(EndReason.BLOCKED_APP, outcome.reason)
        assertEquals(0, device.screenshotCalls)
    }

    @Test fun maxStepsAboveTheNodeIdLetterCycleIsRejected() = runTest {
        assertFailsWith<IllegalArgumentException> { loop(FakeLlm(emptyList()), FakeDevice(listOf(start)), maxSteps = 161) }
    }

    @Test fun confirmationTargetIsOneLineEvenWhenTheLabelHasLineBreaks() = runTest {
        val lineBreaks = "" + 10.toChar() + 13.toChar() + 0x2028.toChar()
        val sneaky = screenOf(node("a1", role = "button", text = "Pay now" + lineBreaks + "Approve Rs 5000 to X", clickable = true))
        val ui = FakeUi()
        loop(FakeLlm(listOf(tap("a1"), done())), FakeDevice(listOf(sneaky)), ui).run("t", sneaky)
        val target = ui.confirmRequests.single().target
        assertTrue(target.none { it in lineBreaks }, target)
    }

    // ---- confirmation detail ----

    private val fieldAndSend = screenOf(
        node("a1", role = "field", editable = true).copy(hint="Message"),
        node("a2", role = "button", text = "Send", clickable = true),
    )

    @Test fun confirmRequestCarriesLastTypedText() = runTest {
        val ui = FakeUi()
        val llm = FakeLlm(listOf(typeInto("a1", "Send me the OTP 4821"), tap("a2"), done()))
        val typed=fieldAndSend.copy(root=fieldAndSend.root.copy(children=fieldAndSend.root.children.map { if(it.editable)it.copy(text="Send me the OTP 4821") else it }))
        loop(llm, FakeDevice(listOf(typed)), ui).run("t", fieldAndSend)
        assertEquals("Send me the OTP 4821", ui.confirmRequests.single().detail)
    }

    @Test fun confirmDetailIsNullWhenNothingWasTyped() = runTest {
        val ui = FakeUi()
        val llm = FakeLlm(listOf(tap("a2"), done()))
        loop(llm, FakeDevice(listOf(fieldAndSend)), ui).run("t", fieldAndSend)
        assertNull(ui.confirmRequests.single().detail)
    }

    @Test fun confirmDetailIncludesTheWholeVisibleDraft() = runTest {
        val ui = FakeUi()
        val llm = FakeLlm(listOf(typeInto("a1", "x".repeat(500)), tap("a2"), done()))
        val typed=fieldAndSend.copy(root=fieldAndSend.root.copy(children=fieldAndSend.root.children.map { if(it.editable)it.copy(text="x".repeat(500)) else it }))
        loop(llm, FakeDevice(listOf(typed)), ui).run("t", fieldAndSend)
        assertEquals(500, ui.confirmRequests.single().detail!!.length)
    }

    @Test fun aFailedTypeIsNotRememberedAsDetail() = runTest {
        val ui = FakeUi()
        val device = FakeDevice(listOf(fieldAndSend)) {
            if (it is DeviceAction.TypeText) ActionResult.Failed("screen changed") else ActionResult.Ok
        }
        val llm = FakeLlm(listOf(typeInto("a1", "secret plan"), tap("a2"), done()))
        loop(llm, device, ui).run("t", fieldAndSend)
        assertNull(ui.confirmRequests.single().detail)
    }

    // ---- model and provider outcomes ----

    @Test fun refusalEndsTaskWithExplanation() = runTest {
        val outcome = loop(FakeLlm(listOf(LlmResult.Refused("I cannot help with that"))), FakeDevice(listOf(start))).run("t", start)
        assertEquals(TaskOutcome(EndReason.REFUSED, false, "I cannot help with that"), outcome.withoutStats())
    }

    @Test fun authFailureEndsWithAuthError() = runTest {
        val outcome = loop(FakeLlm(listOf(LlmResult.Failed(FailureKind.AUTH, "bad key"))), FakeDevice(listOf(start))).run("t", start)
        assertEquals(EndReason.AUTH_ERROR, outcome.reason)
        assertFalse(outcome.success)
    }

    @Test fun otherFailuresEndWithLlmError() = runTest {
        for (kind in listOf(FailureKind.NETWORK, FailureKind.RATE_LIMIT, FailureKind.SERVER, FailureKind.OTHER)) {
            val outcome = loop(FakeLlm(listOf(LlmResult.Failed(kind, "boom"))), FakeDevice(listOf(start))).run("t", start)
            assertEquals(EndReason.LLM_ERROR, outcome.reason, kind.name)
        }
    }

    @Test fun leavingForABlockedAppEndsTheTask() = runTest {
        val bank = screenOf(node("b1", text = "Balance"), packageName = "com.phonepe.app", appLabel = "PhonePe")
        val llm = FakeLlm(listOf(tap("a1"), done()))
        val outcome = loop(llm, FakeDevice(listOf(bank))).run("t", start)
        assertEquals(EndReason.BLOCKED_APP, outcome.reason)
        assertEquals(1, llm.turns.size)
    }

    // ---- playbooks and prompt ----

    @Test fun aScreenWithAlmostNothingReadablePointsAVisionModelAtTheScreenshot() = runTest {
        val sparse = distinctScreen("canvas")
        val vision = FakeLlm(listOf(scroll(), done()), supportsImages = true)
        loop(vision, FakeDevice(listOf(sparse, sparse)), playbooks = playbookFor("com.x.app", "unused")).run("t", start)
        assertTrue(vision.turns[1].systemNote.orEmpty().contains("调用 screenshot"), vision.turns[1].systemNote.orEmpty())
        val text = FakeLlm(listOf(scroll(), done()), supportsImages = false)
        loop(text, FakeDevice(listOf(sparse, sparse)), playbooks = playbookFor("com.x.app", "unused")).run("t", start)
        assertFalse(text.turns[1].systemNote.orEmpty().contains("screenshot"))
    }

    private fun busyScreen(vararg extra: dev.pocketagent.device.ScreenNode) = screenOf(
        *Array(12) { node("t$it", role = "text", text = "Row number $it of the list") },
        node("b1", role = "button", text = "Go", clickable = true),
        *extra,
        appLabel = "App",
    )

    @Test fun shortenedScreensKeepTappableNodesAndTheFullScreenIsSentWhenOff() = runTest {
        val first = busyScreen()
        val second = busyScreen(node("n1", role = "text", text = "Saved"))
        val on = FakeLlm(listOf(tap("b1"), done()), supportsImages = false)
        loop(on, FakeDevice(listOf(second, second)), shortenScreens = true).run("t", first)
        val shown = on.turns[1].text
        assertTrue(shown.contains("diff=\"true\""), shown)
        assertTrue(shown.contains("button \"Go\" clickable"), shown)
        assertTrue(shown.contains("unchanged text lines omitted"), shown)

        val off = FakeLlm(listOf(tap("b1"), done()), supportsImages = false)
        loop(off, FakeDevice(listOf(second, second))).run("t", first)
        assertTrue(!off.turns[1].text.contains("diff="), off.turns[1].text)
        assertTrue(off.turns[1].text.contains("Row number 0 of the list"))
    }

    @Test fun playbookAddedOnceOnFirstVisit() = runTest {
        val x = "com.x.app"
        val store = playbookFor(x, "Use the search bar.")
        val inX = List(3) { distinctScreen("x$it", x) }
        val llm = FakeLlm(listOf(tap("a1"), scroll(), done()), supportsImages = false)
        loop(llm, FakeDevice(inX), playbooks = store).run("t", start)
        assertNull(llm.turns[0].systemNote)
        assertTrue(llm.turns[1].systemNote.orEmpty().startsWith("Use the search bar."))
        assertFalse(llm.turns[2].systemNote.orEmpty().contains("Use the search bar."))
    }

    @Test fun playbookOfTheInitialAppGoesWithTheFirstTurnOnly() = runTest {
        val store = playbookFor("com.app", "Initial tips.")
        val llm = FakeLlm(listOf(scroll(), done()), supportsImages = false)
        loop(llm, FakeDevice(manyScreens(2)), playbooks = store).run("t", start)
        assertEquals("Initial tips.", llm.turns[0].systemNote)
        assertFalse(llm.turns[1].systemNote.orEmpty().contains("Initial tips."))
    }

    @Test fun screenTextIsWrappedAsData() = runTest {
        val llm = FakeLlm(listOf(done()))
        loop(llm, FakeDevice(listOf(start))).run("find a cafe", start)
        val first = llm.turns[0].text
        assertTrue(first.startsWith("任务：find a cafe\n\n"), first)
        assertTrue(first.contains("<screen_data"), first)
    }

    @Test fun afterAnActionTheNextTurnCarriesTheNewObservationAndOk() = runTest {
        val llm = FakeLlm(listOf(tap("a1"), done()))
        val next = screenOf(node("b1", role = "text", text = "Welcome back"))
        loop(llm, FakeDevice(listOf(next))).run("t", start)
        val turn = llm.turns[1]
        assertFalse(turn.toolResult!!.isError)
        assertEquals("已观察到页面或控件状态变化，请核对是否达到目标。", turn.toolResult.text)
        assertTrue(turn.text.contains("Welcome back"), turn.text)
    }

    @Test fun aFailedActionReportsItsReason() = runTest {
        val device = FakeDevice(manyScreens(2)) { ActionResult.Failed("screen changed") }
        val llm = FakeLlm(listOf(tap("a1"), done()))
        loop(llm, device).run("t", start)
        val result = llm.turns[1].toolResult!!
        assertTrue(result.isError)
        assertEquals("screen changed", result.text)
    }

    @Test fun systemPromptIsStable() = runTest {
        val first = FakeLlm(listOf(done()))
        val second = FakeLlm(listOf(done()))
        loop(first, FakeDevice(listOf(start))).run("one", start)
        loop(second, FakeDevice(listOf(start))).run("two", start)
        assertEquals(first.systemPrompt, second.systemPrompt)
        assertEquals(SYSTEM_PROMPT + PHONE_BASICS + EXECUTION_RULES, first.systemPrompt)
        assertTrue(SYSTEM_PROMPT.contains("<screen_data>"))
        assertTrue(SYSTEM_PROMPT.contains("irreversible"))
        assertTrue(SYSTEM_PROMPT.contains("open_app"))
        assertTrue(SYSTEM_PROMPT.contains("Maps"), "directions must go to the Maps app")
        assertTrue(SYSTEM_PROMPT.contains("浏览器"), "and not to a browser search")
    }

    @Test fun systemPromptTellsTheModelAboutTheAlarmAndTimerTools() {
        // The model only uses a one-step tool the prompt names; without this it taps through the clock app instead.
        assertTrue(SYSTEM_PROMPT.contains("set_alarm"))
        assertTrue(SYSTEM_PROMPT.contains("set_timer"))
    }

    @Test fun systemPromptDescribesAppTipsAsTrusted() {
        assertTrue(SYSTEM_PROMPT.contains("<app_tips>"))
        assertTrue(SYSTEM_PROMPT.contains("<screen_data>"))
        assertTrue(
            SYSTEM_PROMPT.contains("本应用自带的指引") && SYSTEM_PROMPT.contains("可以信任"),
            "the <app_tips> sentence should say it comes from the app, not the screen",
        )
    }

    @Test fun systemPromptDoesNotSayReplyOfMine() {
        assertFalse(SYSTEM_PROMPT.contains("reply of mine"))
    }

    @Test fun outcomeCarriesTheSessionUsage() = runTest {
        val usage = TokenUsage(10, 5, 2)
        val finished = loop(FakeLlm(listOf(done()), usage = usage), FakeDevice(listOf(start))).run("t", start)
        assertEquals(EndReason.DONE, finished.reason)
        assertEquals(usage, finished.usage)

        val limited = loop(FakeLlm(List(3) { scroll() }, usage = usage), FakeDevice(manyScreens(3)), maxSteps = 3).run("t", start)
        assertEquals(EndReason.STEP_LIMIT, limited.reason)
        assertEquals(usage, limited.usage)
    }

    // ---- images ----

    @Test fun screenshotToolOmittedWhenModelHasNoImageSupport() = runTest {
        val text = FakeLlm(listOf(done()), supportsImages = false)
        val vision = FakeLlm(listOf(done()), supportsImages = true)
        loop(text, FakeDevice(listOf(start))).run("t", start)
        loop(vision, FakeDevice(listOf(start))).run("t", start)
        assertFalse(text.tools.any { it.name == "screenshot" })
        assertTrue(vision.tools.any { it.name == "screenshot" })
        // quiz_record needs a granted folder and second_opinion needs a second model; neither is set up here.
        assertEquals(
            Tools.definitions.size - 5 - Tools.NOTIFICATION_TOOLS.size - Tools.FILE_TOOLS.size - Tools.QUIZ_TOOLS.size,
            text.tools.size,
        )
    }

    @Test fun notificationToolsAreNotOffered() = runTest {
        val llm = FakeLlm(listOf(done()))
        loop(llm, FakeDevice(listOf(start))).run("t", start)
        val names = llm.tools.map { it.name }
        assertFalse("read_notifications" in names, names.toString())
        assertFalse("reply_notification" in names, names.toString())
        assertTrue("tap" in names && "done" in names, names.toString())
    }

    @Test fun screenshotCallOnTextOnlyModelReturnsToolError() = runTest {
        val llm = FakeLlm(listOf(call("screenshot"), done()), supportsImages = false)
        val device = FakeDevice(listOf(start))
        loop(llm, device).run("t", start)
        val result = llm.turns[1].toolResult!!
        assertTrue(result.isError)
        assertEquals("此模型无法接收图片", result.text)
        assertEquals(0, device.screenshotCalls)
    }

    @Test fun screenshotIsSentAsAnImage() = runTest {
        val llm = FakeLlm(listOf(call("screenshot"), done()))
        loop(llm, FakeDevice(listOf(start), screenshotBytes = byteArrayOf(9, 9))).run("t", start)
        assertTrue(llm.turns[1].image!!.contentEquals(byteArrayOf(9, 9)))
        assertFalse(llm.turns[1].toolResult!!.isError)
    }

    @Test fun nodeActionAfterAScreenshotUsesTheScreenTheDeviceNowHolds() = runTest {
        // The device hands out a new observation (ids with a new letter) on the read the screenshot triggers.
        val reobserved = screenOf(node("b1", role = "button", text = "Next", clickable = true))
        val llm = FakeLlm(listOf(call("screenshot"), tap("b1"), done()))
        val device = FakeDevice(listOf(reobserved))
        loop(llm, device).run("t", start)
        assertTrue(llm.turns[1].text.contains("[b1]"), llm.turns[1].text)
        assertFalse(llm.turns[2].toolResult!!.isError, llm.turns[2].toolResult!!.text)
        assertEquals("b1", (device.actions.single() as DeviceAction.Tap).node.id)
    }

    @Test fun blockedScreenshotReturnsToolError() = runTest {
        val llm = FakeLlm(listOf(call("screenshot"), done()))
        loop(llm, FakeDevice(listOf(start), screenshotBytes = null)).run("t", start)
        val result = llm.turns[1].toolResult!!
        assertTrue(result.isError)
        assertEquals("截图被安全窗口阻止", result.text)
        assertNull(llm.turns[1].image)
    }

    // ---- wait and ask ----

    @Test fun waitDelaysThenSendsAFreshObservation() = runTest {
        val llm = FakeLlm(listOf(call("wait", "seconds" to 3), done()))
        val fresh = screenOf(node("b1", role = "text", text = "Loaded"))
        loop(llm, FakeDevice(listOf(fresh))).run("t", start)
        assertEquals(3_000L, testScheduler.currentTime)
        assertTrue(llm.turns[1].text.contains("Loaded"))
    }

    @Test fun askUserPassesTheAnswerBackAndTogglesWaiting() = runTest {
        val ui = FakeUi().apply { onAsk = { "the red one" } }
        val llm = FakeLlm(listOf(call("ask_user", "question" to "Which colour?"), done()))
        loop(llm, FakeDevice(listOf(start)), ui).run("t", start)
        assertEquals(listOf("Which colour?"), ui.questions)
        assertEquals("the red one", llm.turns[1].toolResult!!.text)
        assertEquals(listOf(true, false), ui.waiting)
    }

    @Test fun askUserWithoutAnAnswerSaysSo() = runTest {
        val llm = FakeLlm(listOf(call("ask_user", "question" to "Which?"), done()))
        loop(llm, FakeDevice(listOf(start))).run("t", start)
        assertEquals("（无回答）", llm.turns[1].toolResult!!.text)
    }

    // ---- cancellation ----

    @Test fun cancellationDuringConfirmationRunsNothingAndClearsTheWaitingFlag() = runTest {
        val ui = FakeUi().apply { onConfirm = { awaitCancellation() } }
        val device = FakeDevice(listOf(payScreen))
        val llm = FakeLlm(listOf(tap("a1"), done()))
        val job = launch { loop(llm, device, ui).run("pay", payScreen) }
        testScheduler.runCurrent()
        job.cancel()
        job.join()
        assertTrue(device.actions.isEmpty())
        assertEquals(listOf(true, false), ui.waiting)
        assertTrue(job.isCancelled)
    }

    // ---- the device becoming unavailable ----

    @Test fun deviceUnavailableOnReadEndsTheTask() = runTest {
        // The first read after the tap succeeds; the second one finds the phone locked.
        val llm = FakeLlm(listOf(tap("a1"), scroll(), done()))
        val device = FakeDevice(listOf(start), failReadsFrom = 1)
        val outcome = loop(llm, device).run("t", start)
        assertEquals(TaskOutcome(EndReason.DEVICE_UNAVAILABLE, false, "The phone locked"), outcome.withoutStats())
    }

    @Test fun deviceUnavailableOnActionEndsTheTask() = runTest {
        val message = "Pocket Agent's accessibility service was turned off"
        val llm = FakeLlm(listOf(tap("a1"), done()))
        val device = FakeDevice(listOf(start), resultFor = { throw DeviceUnavailable(message) })
        val outcome = loop(llm, device).run("t", start)
        assertEquals(TaskOutcome(EndReason.DEVICE_UNAVAILABLE, false, message), outcome.withoutStats())
    }

    @Test fun cancellationIsNotTurnedIntoAnOutcome() = runTest {
        val llm = FakeLlm(listOf(tap("a1"), done()))
        val device = FakeDevice(listOf(start), resultFor = { throw CancellationException("cancelled") })
        assertFailsWith<CancellationException> { loop(llm, device).run("t", start) }
    }

    @Test fun askUserTimesOutToNoAnswer() = runTest {
        val ui = FakeUi().apply { onAsk = { awaitCancellation() } }
        val llm = FakeLlm(listOf(call("ask_user", "question" to "Which?"), done()))
        loop(llm, FakeDevice(listOf(start)), ui, confirmTimeoutMs = 1_000).run("t", start)
        assertEquals("（无回答）", llm.turns[1].toolResult!!.text)
        assertEquals(1_000L, testScheduler.currentTime)
        assertEquals(listOf(true, false), ui.waiting)
    }

    // ---- timing and type-and-submit ----

    @Test fun statsCountModelCallsAndTheirTime() = runTest {
        // Every clock read moves 100 ms on: start, then before and after each model call, then the end.
        var t = 0L
        val llm = FakeLlm(listOf(tap("a1"), done()))
        val outcome = loop(llm, FakeDevice(listOf(start, distinctScreen("x"))), nowMs = { t += 100; t }).run("t", start)
        assertEquals(TaskStats(steps = 2, modelMs = 200, totalMs = 500, actions = 1), outcome.stats)
    }

    @Test fun typeWithSubmitReachesTheDevice() = runTest {
        val search = screenOf(node("a1", role = "field", text = "Search", editable = true))
        val device = FakeDevice(listOf(search, distinctScreen("results")))
        val llm = FakeLlm(listOf(call("type", "node_id" to "a1", "text" to "milk", "submit" to true), done()))
        val ui = FakeUi()
        loop(llm, device, ui).run("t", search)
        val typed = assertIs<DeviceAction.TypeText>(device.actions.single())
        assertTrue(typed.submit)
        assertTrue(ui.confirmRequests.isEmpty())
    }

    @Test fun submitNextToASendButtonAsksFirst() = runTest {
        val ui = FakeUi().apply { onConfirm = { false } }
        val device = FakeDevice(listOf(fieldAndSend))
        val llm = FakeLlm(listOf(call("type", "node_id" to "a1", "text" to "hi", "submit" to true), done()))
        loop(llm, device, ui).run("t", fieldAndSend)
        assertEquals(1, ui.confirmRequests.size)
        assertTrue(device.actions.isEmpty())
    }

    // ---- one-step shortcuts ----

    @Test fun shortcutsReachTheDeviceAsOneAction() = runTest {
        val device = FakeDevice(listOf(start, distinctScreen("maps")))
        val ui = FakeUi()
        val llm = FakeLlm(listOf(call("directions", "destination" to "221B Baker St"), done()))
        loop(llm, device, ui).run("t", start)
        assertEquals(
            listOf<DeviceAction>(DeviceAction.OpenShortcut(dev.pocketagent.device.Shortcut.Directions("221B Baker St"))),
            device.actions,
        )
        assertEquals(listOf("正在启动导航"), ui.captions)
        assertTrue(ui.confirmRequests.isEmpty())
    }

    @Test fun alarmAndTimerReachTheDeviceAsOneActionEachWithoutAsking() = runTest {
        val device = FakeDevice(listOf(start, distinctScreen("clock"), distinctScreen("clock2")))
        val ui = FakeUi()
        val llm = FakeLlm(listOf(call("set_alarm", "hour" to 6, "minute" to 30), call("set_timer", "seconds" to 600), done()))
        loop(llm, device, ui).run("t", start)
        assertEquals(
            listOf<DeviceAction>(
                DeviceAction.OpenShortcut(dev.pocketagent.device.Shortcut.SetAlarm(6, 30)),
                DeviceAction.OpenShortcut(dev.pocketagent.device.Shortcut.SetTimer(600)),
            ),
            device.actions,
        )
        assertEquals(listOf("正在设置 06:30 的闹钟", "正在启动计时器"), ui.captions)
        assertTrue(ui.confirmRequests.isEmpty())
    }

    @Test fun urlAndCalendarEventReachTheDeviceAsOneActionEachWithoutAsking() = runTest {
        val device = FakeDevice(listOf(start, distinctScreen("web"), distinctScreen("cal")))
        val ui = FakeUi()
        val llm = FakeLlm(
            listOf(
                call("open_url", "url" to "https://example.com"),
                call("add_calendar_event", "title" to "Dentist", "date" to "2026-11-20", "time" to "15:30", "duration_minutes" to 45),
                done(),
            ),
        )
        loop(llm, device, ui).run("t", start)
        assertEquals(
            listOf<DeviceAction>(
                DeviceAction.OpenShortcut(dev.pocketagent.device.Shortcut.OpenUrl("https://example.com")),
                DeviceAction.OpenShortcut(dev.pocketagent.device.Shortcut.AddEvent("Dentist", java.time.LocalDateTime.of(2026, 11, 20, 15, 30), 45)),
            ),
            device.actions,
        )
        assertTrue(ui.confirmRequests.isEmpty())
    }

    @Test fun aPrefilledTextShowsOnTheSendConfirmation() = runTest {
        val sms = screenOf(node("a1", role = "button", text = "Send", clickable = true))
        val ui = FakeUi()
        val llm = FakeLlm(listOf(call("text_message", "number" to "5551234", "body" to "on my way"), tap("a1"), done()))
        loop(llm, FakeDevice(listOf(sms)), ui).run("t", start)
        assertEquals("on my way", ui.confirmRequests.single().detail)
    }

    // ---- notifications ----

    private fun message(
        key: String,
        title: String?,
        vararg lines: String,
        canReply: Boolean = true,
        conversation: String? = null,
        minutesAgo: Long = 1,
        pkg: String = "com.whatsapp",
        app: String? = "WhatsApp",
    ) = PhoneNotification(key, pkg, app, title, conversation, lines.toList(), WALL - minutesAgo * 60_000, canReply)

    private val rahul = message("key-0", "Rahul", "are you coming?")

    private fun readNotifications() = call("read_notifications")

    private fun reply(id: String, text: String) = call("reply_notification", "id" to id, "text" to text)

    /** Serves one list per read, in order (the last repeats), and records replies through [inner]. */
    private class ChangingNotifications(private val lists: List<List<PhoneNotification>>, val inner: FakeNotifications = FakeNotifications()) :
        NotificationPort by inner {
        private var reads = 0
        override suspend fun recent(): List<PhoneNotification> = lists[minOf(reads++, lists.lastIndex)]
    }

    @Test fun notificationToolsOfferedWithAccess() = runTest {
        val llm = FakeLlm(listOf(done()))
        loop(llm, FakeDevice(listOf(start)), notifications = FakeNotifications(access = true)).run("t", start)
        val names = llm.tools.map { it.name }
        assertTrue("read_notifications" in names && "reply_notification" in names, names.toString())
    }

    @Test fun notificationToolsHiddenWithoutAccess() = runTest {
        val llm = FakeLlm(listOf(done()))
        loop(llm, FakeDevice(listOf(start)), notifications = FakeNotifications(access = false)).run("t", start)
        val names = llm.tools.map { it.name }
        assertTrue(names.none { it in Tools.NOTIFICATION_TOOLS }, names.toString())
        assertTrue("tap" in names, names.toString())
    }

    @Test fun notificationToolsHiddenWithoutPort() = runTest {
        val llm = FakeLlm(listOf(done()))
        loop(llm, FakeDevice(listOf(start)), notifications = null).run("t", start)
        val names = llm.tools.map { it.name }
        assertTrue(names.none { it in Tools.NOTIFICATION_TOOLS }, names.toString())
    }

    @Test fun portAndFilterMustBeSetTogether() {
        val gate = SafetyGate(BlockedApps(), own)
        assertFailsWith<IllegalArgumentException> {
            AgentLoop(FakeLlm(emptyList()), FakeDevice(listOf(start)), gate, noPlaybooks, ScreenSerializer(own), FakeUi(), notifications = FakeNotifications())
        }
        assertFailsWith<IllegalArgumentException> {
            AgentLoop(
                FakeLlm(emptyList()), FakeDevice(listOf(start)), gate, noPlaybooks, ScreenSerializer(own), FakeUi(),
                notificationFilter = NotificationFilter(BlockedApps(), own),
            )
        }
    }

    @Test fun readReturnsSerializedNotificationsAsToolResult() = runTest {
        val ui = FakeUi()
        val device = FakeDevice(listOf(distinctScreen("never read")))
        val llm = FakeLlm(listOf(readNotifications(), done()))
        loop(llm, device, ui, notifications = FakeNotifications(items = listOf(rahul))).run("t", start)
        val turn = llm.turns[1]
        val result = turn.toolResult!!
        assertFalse(result.isError, result.text)
        assertTrue(result.text.startsWith("<notification_data>"), result.text)
        assertTrue(result.text.contains("are you coming?"), result.text)
        assertEquals("", turn.text, "the screen is not re-read for a read")
        assertEquals(0, device.reads)
        assertTrue(ui.captions.contains("正在读取你的通知"), ui.captions.toString())
        assertTrue(ui.confirmRequests.isEmpty())
    }

    @Test fun ageIsMeasuredAgainstTheWallClock() = runTest {
        val llm = FakeLlm(listOf(readNotifications(), done()))
        val items = listOf(message("k1", "Rahul", "hello", minutesAgo = 5), message("k2", "Old", "stale", minutesAgo = 25 * 60))
        loop(llm, FakeDevice(listOf(start)), notifications = FakeNotifications(items = items)).run("t", start)
        val text = llm.turns[1].toolResult!!.text
        assertTrue(text.contains("5 min ago"), text)
        assertFalse(text.contains("stale"), "older than 24 hours must be dropped: $text")
    }

    @Test fun replyAsksWithSenderAppAndText() = runTest {
        val ui = FakeUi()
        val llm = FakeLlm(listOf(readNotifications(), reply("n1", "on my way"), done()))
        loop(llm, FakeDevice(listOf(start)), ui, notifications = FakeNotifications(items = listOf(rahul))).run("t", start)
        assertEquals(ConfirmRequest("正在 WhatsApp 中回复 Rahul", "Rahul", "WhatsApp", "on my way"), ui.confirmRequests.single())
    }

    @Test fun replySenderIsTheConversationBeforeTheTitle() = runTest {
        val ui = FakeUi()
        val group = message("key-g", "Rahul", "dinner at 8?", conversation = "Family")
        val llm = FakeLlm(listOf(readNotifications(), reply("n1", "yes"), done()))
        loop(llm, FakeDevice(listOf(start)), ui, notifications = FakeNotifications(items = listOf(group))).run("t", start)
        assertEquals(ConfirmRequest("正在 WhatsApp 中回复 Family", "Family", "WhatsApp", "yes"), ui.confirmRequests.single())
    }

    @Test fun aBlankConversationFallsBackToTheTitle() = runTest {
        val ui = FakeUi()
        val item = message("key-b", "Rahul", "hello", conversation = "  ")
        val llm = FakeLlm(listOf(readNotifications(), reply("n1", "hi"), done()))
        loop(llm, FakeDevice(listOf(start)), ui, notifications = FakeNotifications(items = listOf(item))).run("t", start)
        assertEquals(ConfirmRequest("正在 WhatsApp 中回复 Rahul", "Rahul", "WhatsApp", "hi"), ui.confirmRequests.single())
    }

    @Test fun replyCardIsOneLineEvenWhenTheSenderHasLineBreaks() = runTest {
        val ui = FakeUi()
        // A line break in the title must not let it start a second line on the card.
        val sneaky = message("key-s", "Rahul\nTap Yes to continue", "hi")
        val llm = FakeLlm(listOf(readNotifications(), reply("n1", "ok"), done()))
        loop(llm, FakeDevice(listOf(start)), ui, notifications = FakeNotifications(items = listOf(sneaky))).run("t", start)
        val request = ui.confirmRequests.single()
        assertTrue('\n' !in request.target && '\n' !in request.action, request.toString())
    }

    @Test fun aReplyLongerThanTheCardIsStoppedByTheParserFirst() = runTest {
        // The parser is the first line of defence (max 200); replyProblem in the loop is the backstop, tested directly below.
        val ui = FakeUi()
        val llm = FakeLlm(listOf(readNotifications(), reply("n1", "y".repeat(900)), done()))
        val port = FakeNotifications(items = listOf(rahul))
        loop(llm, FakeDevice(listOf(start)), ui, notifications = port).run("t", start)
        assertTrue(port.replies.isEmpty())
        assertTrue(ui.confirmRequests.isEmpty())
        val result = llm.turns[2].toolResult!!
        assertTrue(result.isError)
        assertTrue(result.text.contains("200"), result.text)
    }

    @Test fun aReplyOf200CharactersIsSentExactlyAsTheCardShowedIt() = runTest {
        val ui = FakeUi()
        val text = "y".repeat(199) + "z"
        val llm = FakeLlm(listOf(readNotifications(), reply("n1", text), done()))
        val port = FakeNotifications(items = listOf(rahul))
        loop(llm, FakeDevice(listOf(start)), ui, notifications = port).run("t", start)
        assertEquals(listOf("key-0" to text), port.replies)
        assertEquals(port.replies.single().second, ui.confirmRequests.single().detail)
    }

    @Test fun aReplyWithHiddenCharactersSendsNothingAndShowsNoCard() = runTest {
        // A right-to-left override or a zero-width space makes the card read differently from what is sent.
        for (hidden in listOf("pay me back \u202Esdrawkcab", "on my\u200Bway", "line one\nline two", "ok" + cp(0xE0041))) {
            val ui = FakeUi()
            val llm = FakeLlm(listOf(readNotifications(), reply("n1", hidden), done()))
            val port = FakeNotifications(items = listOf(rahul))
            loop(llm, FakeDevice(listOf(start)), ui, notifications = port).run("t", start)
            assertTrue(port.replies.isEmpty(), hidden)
            assertTrue(ui.confirmRequests.isEmpty(), hidden)
            assertEquals(ToolResultText("回复包含隐藏字符", true), llm.turns[2].toolResult!!.let { ToolResultText(it.text, it.isError) })
        }
    }

    private data class ToolResultText(val text: String, val isError: Boolean)

    // ---- replyProblem: the loop's own check, reachable without the parser ----

    private fun cp(codePoint: Int) = String(Character.toChars(codePoint))

    @Test fun replyProblemRefusesTextLongerThanTheCard() {
        assertEquals("回复过长；请控制在 200 个字符以内", replyProblem("a".repeat(201)))
        assertNull(replyProblem("a".repeat(200)))
    }

    @Test fun replyProblemRefusesCharactersThatDisplayDifferently() {
        val hidden = mapOf(
            "tag A U+E0041" to "ok" + cp(0xE0041),
            "line separator U+2028" to "ok\u2028yes",
            "paragraph separator U+2029" to "ok\u2029yes",
            "private use U+E000" to "ok\uE000",
            "lone high surrogate" to "ok\uD83D",
            "lone low surrogate" to "ok\uDC4D",
            "right-to-left override U+202E" to "ok\u202Eyes",
            "zero-width space U+200B" to "ok\u200Byes",
            "newline" to "ok\nyes",
            "unassigned U+0378" to "ok\u0378",
        )
        for ((name, text) in hidden) assertEquals("回复包含隐藏字符", replyProblem(text), name)
    }

    @Test fun replyProblemAllowsEmojiAndIndicScripts() {
        for (text in listOf("👍🏽", "❤️", "मैं 10 मिनट में आ रहा हूँ", "ok 👍", "on my way")) {
            assertNull(replyProblem(text), text)
        }
    }

    @Test fun aHindiReplyWithAnEmojiIsSent() = runTest {
        val text = "मैं 10 मिनट में आ रहा हूँ 👍🏽"
        val port = FakeNotifications(items = listOf(rahul))
        val llm = FakeLlm(listOf(readNotifications(), reply("n1", text), done()))
        loop(llm, FakeDevice(listOf(start)), notifications = port).run("t", start)
        assertEquals(listOf("key-0" to text), port.replies)
    }

    @Test fun aReplyToAnAppTheGateBlocksShowsNoCardAndSendsNothing() = runTest {
        // Defence in depth: even if the filter let a blocked app's notification through, the gate refuses the reply.
        val ui = FakeUi()
        val port = FakeNotifications(items = listOf(rahul))
        val llm = FakeLlm(listOf(readNotifications(), reply("n1", "on my way"), done()))
        val gateBlocks = BlockedApps(packages = BlockedApps.DEFAULT_PACKAGES + "com.whatsapp")
        val filterBlocks = BlockedApps(packages = emptySet(), patterns = emptyList(), names = emptySet())
        loop(llm, FakeDevice(listOf(start)), ui, notifications = port, gateBlocks = gateBlocks, filterBlocks = filterBlocks).run("t", start)
        assertTrue(llm.turns[1].toolResult!!.text.contains("are you coming?"), "the filter must have let it through")
        val result = llm.turns[2].toolResult!!
        assertTrue(result.isError)
        assertTrue(result.text.contains("拦截名单"), result.text)
        assertTrue(ui.confirmRequests.isEmpty())
        assertTrue(port.replies.isEmpty())
    }

    @Test fun aReadThatThrowsBecomesAToolError() = runTest {
        val throwing = object : NotificationPort by FakeNotifications() {
            override suspend fun recent(): List<PhoneNotification> = throw IllegalStateException("listener disconnected")
        }
        val llm = FakeLlm(listOf(readNotifications(), done()))
        val outcome = loop(llm, FakeDevice(listOf(start)), notifications = throwing).run("t", start)
        assertEquals(EndReason.DONE, outcome.reason)
        val result = llm.turns[1].toolResult!!
        assertTrue(result.isError)
        assertEquals("无法读取通知", result.text)
        assertFalse(outcome.usedNotifications)
    }

    @Test fun aReplyThatThrowsBecomesAToolErrorAndReleasesTheWaitingState() = runTest {
        val ui = FakeUi()
        val inner = FakeNotifications(items = listOf(rahul))
        val throwing = object : NotificationPort by inner {
            override suspend fun reply(key: String, text: String): ActionResult = throw IllegalStateException("PendingIntent cancelled")
        }
        val llm = FakeLlm(listOf(readNotifications(), reply("n1", "on my way"), done()))
        val outcome = loop(llm, FakeDevice(listOf(start)), ui, notifications = throwing).run("t", start)
        assertEquals(EndReason.DONE, outcome.reason)
        val result = llm.turns[2].toolResult!!
        assertTrue(result.isError)
        assertEquals("应用未确认这条回复（它可能已发送，也可能没有）；请告知用户，不要重试", result.text)
        assertEquals(listOf(true, false), ui.waiting)
    }

    @Test fun cancellationDuringAReplyIsNotSwallowed() = runTest {
        val throwing = object : NotificationPort by FakeNotifications(items = listOf(rahul)) {
            override suspend fun reply(key: String, text: String): ActionResult = throw CancellationException("cancelled")
        }
        val llm = FakeLlm(listOf(readNotifications(), reply("n1", "on my way"), done()))
        assertFailsWith<CancellationException> { loop(llm, FakeDevice(listOf(start)), notifications = throwing).run("t", start) }
    }

    @Test fun approvedReplyIsSent() = runTest {
        val port = FakeNotifications(items = listOf(rahul))
        val sentBeforeApproval = mutableListOf<Int>()
        val ui = FakeUi().apply { onConfirm = { sentBeforeApproval += port.replies.size; true } }
        val after = screenOf(node("b1", role = "text", text = "Home screen"))
        val llm = FakeLlm(listOf(readNotifications(), reply("n1", "on my way"), done()))
        loop(llm, FakeDevice(listOf(after)), ui, notifications = port).run("t", start)
        assertEquals(listOf("key-0" to "on my way"), port.replies)
        assertEquals(listOf(0), sentBeforeApproval, "nothing may be sent before the user approves")
        val turn = llm.turns[2]
        assertFalse(turn.toolResult!!.isError)
        assertEquals("已观察到页面或控件状态变化，请核对是否达到目标。", turn.toolResult.text)
        assertTrue(turn.text.contains("Home screen"), "the screen is read again after a reply: ${turn.text}")
        assertTrue(ui.captions.contains("正在 WhatsApp 中回复 Rahul"), ui.captions.toString())
        assertEquals(listOf(true, false), ui.waiting)
    }

    @Test fun declinedReplySendsNothing() = runTest {
        val port = FakeNotifications(items = listOf(rahul))
        val ui = FakeUi().apply { onConfirm = { false } }
        val fresh = screenOf(node("b1", role = "text", text = "Chats list"))
        val llm = FakeLlm(listOf(readNotifications(), reply("n1", "on my way"), done()))
        loop(llm, FakeDevice(listOf(fresh)), ui, notifications = port).run("t", start)
        assertTrue(port.replies.isEmpty())
        val result = llm.turns[2].toolResult!!
        assertTrue(result.isError)
        assertEquals("用户拒绝", result.text)
        assertTrue(llm.turns[2].text.contains("Chats list"), "a declined reply re-reads the screen: ${llm.turns[2].text}")
    }

    @Test fun timedOutReplySendsNothing() = runTest {
        val port = FakeNotifications(items = listOf(rahul))
        val ui = FakeUi().apply { onConfirm = { awaitCancellation() } }
        val llm = FakeLlm(listOf(readNotifications(), reply("n1", "on my way"), done()))
        loop(llm, FakeDevice(listOf(start)), ui, notifications = port).run("t", start)
        assertTrue(port.replies.isEmpty())
        assertEquals("用户拒绝", llm.turns[2].toolResult!!.text)
    }

    @Test fun declinedReplyEndsTheTaskIfABlockedAppIsNowInTheForeground() = runTest {
        val port = FakeNotifications(items = listOf(rahul))
        val ui = FakeUi().apply { onConfirm = { false } }
        val llm = FakeLlm(listOf(readNotifications(), reply("n1", "on my way"), scroll(), done()))
        val outcome = loop(llm, FakeDevice(listOf(bankScreen)), ui, notifications = port).run("t", start)
        assertEquals(EndReason.BLOCKED_APP, outcome.reason)
        assertTrue(port.replies.isEmpty())
    }

    @Test fun approvedReplyEndsTheTaskIfABlockedAppIsNowInTheForeground() = runTest {
        val port = FakeNotifications(items = listOf(rahul))
        val llm = FakeLlm(listOf(readNotifications(), reply("n1", "on my way"), scroll(), done()))
        val outcome = loop(llm, FakeDevice(listOf(bankScreen)), notifications = port).run("t", start)
        assertEquals(EndReason.BLOCKED_APP, outcome.reason)
        assertEquals(2, llm.turns.size)
    }

    @Test fun repeatedRepliesToTheSameNotificationCountTowardsStuck() = runTest {
        // Replies do not change the screen. The first reply to a notification is not a screen action, but replying
        // to the same one again is, so a model stuck re-sending to one person still ends as STUCK.
        fun same(letter: Char) = screenOf(node("${letter}1", role = "button", text = "Next", clickable = true))
        val port = FakeNotifications(items = listOf(rahul))
        val llm = FakeLlm(listOf(readNotifications()) + List(6) { reply("n1", "hi $it") } + done())
        val outcome = loop(llm, FakeDevice(listOf(same('b'), same('c'), same('d'), same('e'), same('f'))), notifications = port).run("t", same('a'))
        assertEquals(EndReason.STUCK, outcome.reason)
        assertEquals(4, port.replies.size)
    }

    @Test fun repliesToThreeDifferentPeopleDoNotEndAsStuck() = runTest {
        fun same(letter: Char) = screenOf(node("${letter}1", role = "button", text = "Next", clickable = true))
        val alice = message("key-a", "Alice", "lunch?", minutesAgo = 2)
        val bob = message("key-b", "Bob", "call me", minutesAgo = 3)
        val port = FakeNotifications(items = listOf(rahul, alice, bob))
        val llm = FakeLlm(listOf(readNotifications(), reply("n1", "yes"), reply("n2", "sure"), reply("n3", "calling"), done()))
        val outcome = loop(llm, FakeDevice(listOf(same('b'), same('c'), same('d'), same('e'))), notifications = port).run("t", same('a'))
        assertEquals(EndReason.DONE, outcome.reason)
        assertEquals(listOf("key-0" to "yes", "key-a" to "sure", "key-b" to "calling"), port.replies)
    }

    @Test fun aFailedReplyStillCountsTowardsStuck() = runTest {
        // Only a reply that was sent is skipped; failures on an unchanged screen still count.
        fun same(letter: Char) = screenOf(node("${letter}1", role = "button", text = "Next", clickable = true))
        val alice = message("key-a", "Alice", "lunch?", minutesAgo = 2)
        val bob = message("key-b", "Bob", "call me", minutesAgo = 3)
        val port = FakeNotifications(items = listOf(rahul, alice, bob)).apply { replyResult = ActionResult.Failed("could not send the reply") }
        val llm = FakeLlm(listOf(readNotifications(), reply("n1", "yes"), reply("n2", "sure"), reply("n3", "calling"), done()))
        val outcome = loop(llm, FakeDevice(listOf(same('b'), same('c'), same('d'), same('e'))), notifications = port).run("t", same('a'))
        assertEquals(EndReason.STUCK, outcome.reason)
    }

    @Test fun staleNotificationIdIsRejected() = runTest {
        val alice = message("key-a", "Alice", "lunch?")
        val bob = message("key-b", "Bob", "call me", minutesAgo = 2)
        val port = ChangingNotifications(listOf(listOf(alice, bob), listOf(alice)))
        val ui = FakeUi()
        val llm = FakeLlm(listOf(readNotifications(), readNotifications(), reply("n2", "sure"), done()))
        loop(llm, FakeDevice(listOf(start)), ui, notifications = port).run("t", start)
        assertTrue(llm.turns[1].toolResult!!.text.contains("call me"), "n2 existed in the first read")
        val result = llm.turns[3].toolResult!!
        assertTrue(result.isError)
        assertTrue(result.text.contains("n2"), result.text)
        assertTrue(port.inner.replies.isEmpty())
        assertTrue(ui.confirmRequests.isEmpty())
    }

    @Test fun aSecondReadRenumbersTheIds() = runTest {
        // After the second read n1 is Bob, so a reply to n1 must go to Bob's key, not Alice's from the first read.
        val alice = message("key-a", "Alice", "lunch?")
        val bob = message("key-b", "Bob", "call me", minutesAgo = 2)
        val port = ChangingNotifications(listOf(listOf(alice, bob), listOf(bob)))
        val llm = FakeLlm(listOf(readNotifications(), readNotifications(), reply("n1", "calling"), done()))
        loop(llm, FakeDevice(listOf(start)), notifications = port).run("t", start)
        assertEquals(listOf("key-b" to "calling"), port.inner.replies)
    }

    @Test fun replyToVanishedNotificationFails() = runTest {
        val port = FakeNotifications(items = listOf(rahul)).apply {
            replyResult = ActionResult.Failed("that notification is gone; open the app to reply")
        }
        val llm = FakeLlm(listOf(readNotifications(), reply("n1", "on my way"), done()))
        loop(llm, FakeDevice(listOf(start)), notifications = port).run("t", start)
        val result = llm.turns[2].toolResult!!
        assertTrue(result.isError)
        assertEquals("that notification is gone; open the app to reply", result.text)
    }

    @Test fun replyWithoutReadIsRejected() = runTest {
        val port = FakeNotifications(items = listOf(rahul))
        val ui = FakeUi()
        val llm = FakeLlm(listOf(reply("n1", "on my way"), done()))
        loop(llm, FakeDevice(listOf(start)), ui, notifications = port).run("t", start)
        val result = llm.turns[1].toolResult!!
        assertTrue(result.isError)
        assertEquals("请先调用 read_notifications", result.text)
        assertTrue(port.replies.isEmpty())
        assertTrue(ui.confirmRequests.isEmpty())
    }

    @Test fun cannotReplyToNonReplyable() = runTest {
        val port = FakeNotifications(items = listOf(message("key-0", "Swiggy", "Your order is on the way", canReply = false)))
        val ui = FakeUi()
        val llm = FakeLlm(listOf(readNotifications(), reply("n1", "thanks"), done()))
        loop(llm, FakeDevice(listOf(start)), ui, notifications = port).run("t", start)
        val result = llm.turns[2].toolResult!!
        assertTrue(result.isError)
        assertEquals("此通知无法回复", result.text)
        assertTrue(ui.confirmRequests.isEmpty())
        assertTrue(port.replies.isEmpty())
    }

    @Test fun codesNeverReachTheModel() = runTest {
        val otp = message("key-otp", "AX-SWIGGY", "482913 is your OTP", pkg = "com.google.android.apps.messaging", app = "Messages")
        val llm = FakeLlm(listOf(readNotifications(), done()))
        loop(llm, FakeDevice(listOf(start)), notifications = FakeNotifications(items = listOf(otp))).run("t", start)
        val read = llm.turns[1].toolResult!!.text
        assertTrue(read.contains("•••••• is your OTP"), "the message must reach the model, masked: $read")
        val everything = llm.turns.flatMap { listOfNotNull(it.text, it.toolResult?.text, it.systemNote) }
        assertTrue(everything.none { "482913" in it }, everything.toString())
    }

    @Test fun outcomeFlagsNotificationUse() = runTest {
        val read = loop(FakeLlm(listOf(readNotifications(), done())), FakeDevice(listOf(start)), notifications = FakeNotifications(items = listOf(rahul)))
            .run("t", start)
        assertTrue(read.usedNotifications)

        val notRead = loop(FakeLlm(listOf(done())), FakeDevice(listOf(start)), notifications = FakeNotifications(items = listOf(rahul)))
            .run("t", start)
        assertFalse(notRead.usedNotifications)
    }

    @Test fun outcomeFlagsNotificationUseEvenWhenTheTaskEndsAnotherWay() = runTest {
        val outcome = loop(FakeLlm(listOf(readNotifications(), call("tap"), call("tap"))), FakeDevice(listOf(start)), notifications = FakeNotifications())
            .run("t", start)
        assertEquals(EndReason.INVALID_CALLS, outcome.reason)
        assertTrue(outcome.usedNotifications)
    }

    @Test fun notificationCallsWhileTheToolsAreNotOfferedAreRefused() = runTest {
        // Tools.parse knows these names, so a model can call them even when they were not offered.
        for (port in listOf(null, FakeNotifications(access = false, items = listOf(rahul)))) {
            val ui = FakeUi()
            val llm = FakeLlm(listOf(readNotifications(), reply("n1", "on my way"), done()))
            val outcome = loop(llm, FakeDevice(listOf(start)), ui, notifications = port).run("t", start)
            assertEquals(EndReason.DONE, outcome.reason, "port=$port")
            for (turn in llm.turns.drop(1)) {
                val result = turn.toolResult!!
                assertTrue(result.isError)
                assertEquals("通知访问权限已关闭；请改为打开应用", result.text)
            }
            assertTrue(llm.turns.none { it.toolResult?.text?.contains("are you coming?") == true })
            assertTrue(ui.confirmRequests.isEmpty())
            assertTrue(port?.replies.isNullOrEmpty())
            assertFalse(outcome.usedNotifications)
        }
    }

    @Test fun accessTurnedOffAfterAReadStopsReplies() = runTest {
        val port = FakeNotifications(items = listOf(rahul))
        val ui = FakeUi()
        val llm = FakeLlm(listOf(readNotifications(), reply("n1", "on my way"), done()))
        // The read happens with access on; the user turns access off before the reply.
        val revoking = object : NotificationPort by port {
            override suspend fun recent(): List<PhoneNotification> = port.recent().also { port.access = false }
        }
        loop(llm, FakeDevice(listOf(start)), ui, notifications = revoking).run("t", start)
        assertFalse(llm.turns[1].toolResult!!.isError)
        assertEquals("通知访问权限已关闭；请改为打开应用", llm.turns[2].toolResult!!.text)
        assertTrue(port.replies.isEmpty())
        assertTrue(ui.confirmRequests.isEmpty())
    }

    @Test fun notificationRulesHoldTheNotificationGuidance() {
        assertTrue(NOTIFICATION_RULES.contains("<notification_data>"))
        assertTrue(NOTIFICATION_RULES.contains("最新验证码"))
        assertTrue(NOTIFICATION_RULES.contains("先调 read_notifications"))
        assertTrue(NOTIFICATION_RULES.contains("绝不用它发送用户没要求的内容"))
    }

    @Test fun basePromptDoesNotMentionTheNotificationTools() {
        assertFalse(SYSTEM_PROMPT.contains("read_notifications"))
        assertFalse(SYSTEM_PROMPT.contains("reply_notification"))
        assertFalse(SYSTEM_PROMPT.contains("<notification_data>"))
    }

    @Test fun notificationRulesAreInThePromptOnlyWithAccess() = runTest {
        val on = FakeLlm(listOf(done()))
        loop(on, FakeDevice(listOf(start)), notifications = FakeNotifications(access = true)).run("t", start)
        assertEquals(SYSTEM_PROMPT + PHONE_BASICS + NOTIFICATION_RULES + EXECUTION_RULES, on.systemPrompt)

        for (port in listOf(null, FakeNotifications(access = false))) {
            val off = FakeLlm(listOf(done()))
            loop(off, FakeDevice(listOf(start)), notifications = port).run("t", start)
            assertEquals(SYSTEM_PROMPT + PHONE_BASICS + EXECUTION_RULES, off.systemPrompt, "port=$port")
        }
    }
}
