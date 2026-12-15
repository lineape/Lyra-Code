package com.yukisoffd.lyracode.ai

import com.yukisoffd.lyracode.data.ChatMessage
import com.yukisoffd.lyracode.data.SubAgentTaskRecord
import com.yukisoffd.lyracode.data.SubAgentTaskStatus
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SubAgentContinuationTest {
    private fun message(
        id: Long,
        role: String,
        content: String = "",
        rawJson: String? = null,
        toolCallId: String? = null,
        thinking: String = "",
    ) = ChatMessage(id, 1, role, content, thinking, "", "", toolCallId, rawJson, createdAt = 0)

    private fun rawAssistant(content: String = "", vararg calls: Triple<String, String, String>): String {
        val raw = JSONObject().put("role", "assistant").put("content", content)
        if (calls.isNotEmpty()) {
            val array = JSONArray()
            calls.forEach { (id, name, arguments) ->
                array.put(
                    JSONObject()
                        .put("id", id)
                        .put("type", "function")
                        .put("function", JSONObject().put("name", name).put("arguments", arguments)),
                )
            }
            raw.put("tool_calls", array)
        }
        return raw.toString()
    }

    private fun assistantToolCalls(id: Long, vararg calls: Triple<String, String, String>) =
        message(id, "assistant", rawJson = rawAssistant("", *calls))

    private fun assistantAnswer(id: Long, answer: String) =
        message(id, "assistant", answer, rawAssistant(answer))

    private fun toolResult(id: Long, callId: String, output: String = "saved tool result") =
        message(id, "tool", output, toolCallId = callId)

    private fun localError(id: Long) = message(
        id,
        "assistant",
        "Request interrupted: network error",
        JSONObject()
            .put("role", "assistant")
            .put("content", "Request interrupted: network error")
            .put(LOCAL_REQUEST_ERROR_KEY, true)
            .toString(),
    )

    private fun analyze(
        messages: List<ChatMessage>,
        taskReadOnly: Boolean = true,
        expectedPrompt: String = "task prompt",
    ) = SubAgentContinuation.analyze(messages, taskReadOnly, expectedPrompt)

    private fun row(
        index: Int,
        text: String,
        child: Long = 0L,
        readOnly: Boolean = true,
        status: String = SubAgentTaskStatus.RUNNING,
    ) = SubAgentTaskRecord(
        index = index,
        taskText = text,
        writePaths = emptyList(),
        readOnly = readOnly,
        expectedOutput = "",
        capabilityHint = "",
        childConversationId = child,
        status = status,
    )

    private fun requested(vararg tasks: Pair<String, Boolean>) =
        tasks.mapIndexed { index, (text, readOnly) ->
            SubAgentResume.RequestedTask(index, text, readOnly)
        }

    private fun plan(
        stored: List<SubAgentTaskRecord>,
        requested: List<SubAgentResume.RequestedTask>,
        continuations: Map<Int, SubAgentContinuation.Outcome> = emptyMap(),
        reusable: Set<Long> = emptySet(),
        storedUserId: Long = 10L,
        currentUserId: Long = 10L,
    ) = SubAgentResume.plan(
        batchId = "batch",
        storedUserMessageId = storedUserId,
        currentUserMessageId = currentUserId,
        stored = stored,
        requested = requested,
        reusableChildIds = reusable,
        continuations = continuations,
    )

    @Test
    fun `an empty child conversation continues in the original child and adds the prompt`() {
        val outcome = analyze(emptyList()) as SubAgentContinuation.Outcome.Resume
        assertEquals(0L, outcome.boundaryMessageId)
        assertTrue(outcome.needsTaskPrompt)
        assertTrue(outcome.pendingToolCalls.isEmpty())
        assertEquals(0, outcome.retainedToolResults)
        assertTrue(outcome.droppedMessages.isEmpty())
    }

    @Test
    fun `death during streaming resumes from the previous saved boundary`() {
        val messages = listOf(
            message(1, "user", "task prompt"),
            message(2, RUNTIME_CONTEXT_ROLE, "context snapshot"),
            message(3, "assistant", "half an answer"),
        )
        val outcome = analyze(messages) as SubAgentContinuation.Outcome.Resume
        assertEquals(2L, outcome.boundaryMessageId)
        assertFalse(outcome.needsTaskPrompt)
        assertTrue(outcome.pendingToolCalls.isEmpty())
        assertEquals(
            listOf(SubAgentContinuation.DroppedMessage(3, SubAgentContinuation.DroppedKind.PARTIAL_STREAM_ASSISTANT)),
            outcome.droppedMessages,
        )
    }

    @Test
    fun `an empty assistant placeholder and a failed partial turn are dropped with the local error`() {
        val placeholder = listOf(
            message(1, "user", "task prompt"),
            message(2, "assistant"),
        )
        val empty = analyze(placeholder) as SubAgentContinuation.Outcome.Resume
        assertEquals(1L, empty.boundaryMessageId)
        assertEquals(SubAgentContinuation.DroppedKind.EMPTY_ASSISTANT_PLACEHOLDER, empty.droppedMessages.single().kind)

        val failedStream = listOf(
            message(1, "user", "task prompt"),
            message(2, RUNTIME_CONTEXT_ROLE, "context snapshot"),
            message(3, "assistant", "partial text", rawAssistant("partial text")),
            localError(4),
        )
        val recovered = analyze(failedStream) as SubAgentContinuation.Outcome.Resume
        assertEquals(2L, recovered.boundaryMessageId)
        assertEquals(
            listOf(
                SubAgentContinuation.DroppedMessage(3, SubAgentContinuation.DroppedKind.FAILED_PARTIAL_ASSISTANT),
                SubAgentContinuation.DroppedMessage(4, SubAgentContinuation.DroppedKind.LOCAL_REQUEST_ERROR),
            ),
            recovered.droppedMessages,
        )
    }

    @Test
    fun `death during streaming preserves earlier completed tool results`() {
        val messages = listOf(
            message(1, "user", "task prompt"),
            assistantToolCalls(
                2,
                Triple("a", "read_file", "{}"),
                Triple("b", "search_files", "{}"),
            ),
            toolResult(3, "a"),
            message(4, "assistant", "streaming the next turn"),
        )
        val outcome = analyze(messages) as SubAgentContinuation.Outcome.Resume
        assertEquals(3L, outcome.boundaryMessageId)
        assertEquals(listOf("b"), outcome.pendingToolCalls.map { it.id })
        assertEquals(1, outcome.retainedToolResults)
        assertEquals(1, outcome.retainedAssistantToolCallTurns)
        assertEquals(4L, outcome.droppedMessages.single().id)
    }

    @Test
    fun `death before tool execution leaves every read-only call pending`() {
        val messages = listOf(
            message(1, "user", "task prompt"),
            assistantToolCalls(
                2,
                Triple("a", "read_file", "{}"),
                Triple("b", "search_files", "{}"),
            ),
        )
        val outcome = analyze(messages) as SubAgentContinuation.Outcome.Resume
        assertEquals(2L, outcome.boundaryMessageId)
        assertEquals(listOf("a", "b"), outcome.pendingToolCalls.map { it.id })
        assertEquals(0, outcome.retainedToolResults)
        assertEquals(1, outcome.retainedAssistantToolCallTurns)
    }

    @Test
    fun `death between tool results replays only the missing replay-safe call`() {
        val messages = listOf(
            message(1, "user", "task prompt"),
            assistantToolCalls(
                2,
                Triple("a", "read_file", "{}"),
                Triple("b", "web_search", "{}"),
                Triple("c", "get_current_time", "{}"),
            ),
            toolResult(3, "a"),
            toolResult(4, "b"),
        )
        val outcome = analyze(messages) as SubAgentContinuation.Outcome.Resume
        assertEquals(4L, outcome.boundaryMessageId)
        assertEquals(listOf("c"), outcome.pendingToolCalls.map { it.id })
        assertEquals(2, outcome.retainedToolResults)
        assertEquals(1, outcome.retainedAssistantToolCallTurns)
    }

    @Test
    fun `a missing side-effecting call blocks continuation instead of replaying or restarting`() {
        val messages = listOf(
            message(1, "user", "task prompt"),
            assistantToolCalls(
                2,
                Triple("a", "read_file", "{}"),
                Triple("b", "write_file", "{}"),
            ),
            toolResult(3, "a"),
        )
        val outcome = analyze(messages) as SubAgentContinuation.Outcome.Blocked
        assertEquals(SubAgentContinuation.Reason.UNSAFE_TOOL_RETRY, outcome.reason)
        assertEquals(1, outcome.uncertainToolCalls.size)
        val uncertain = outcome.uncertainToolCalls.single()
        assertEquals("b", uncertain.id)
        assertEquals("write_file", uncertain.name)
        assertEquals(SubAgentContinuation.ToolRetrySafety.SIDE_EFFECTING, uncertain.safety)
        assertTrue(outcome.detail.contains("NOT restarted"))
    }

    @Test
    fun `an unknown missing tool and a non-read-only task both fail closed`() {
        val unknown = listOf(
            message(1, "user", "task prompt"),
            assistantToolCalls(2, Triple("a", "future_tool", "{}")),
        )
        val blockedUnknown = analyze(unknown) as SubAgentContinuation.Outcome.Blocked
        val unknownCall = blockedUnknown.uncertainToolCalls.single()
        assertEquals(SubAgentContinuation.ToolRetrySafety.UNKNOWN_TOOL, unknownCall.safety)
        assertEquals("future_tool", unknownCall.name)

        val writable = analyze(unknown, taskReadOnly = false) as SubAgentContinuation.Outcome.Blocked
        assertEquals(
            SubAgentContinuation.ToolRetrySafety.TASK_NOT_READ_ONLY,
            writable.uncertainToolCalls.single().safety,
        )
    }

    @Test
    fun `a local request error after a saved tool-call turn keeps that turn for analysis`() {
        val messages = listOf(
            message(1, "user", "task prompt"),
            assistantToolCalls(2, Triple("a", "read_file", "{}")),
            localError(3),
        )
        val outcome = analyze(messages) as SubAgentContinuation.Outcome.Resume
        assertEquals(2L, outcome.boundaryMessageId)
        assertEquals(listOf("a"), outcome.pendingToolCalls.map { it.id })
        assertEquals(
            listOf(SubAgentContinuation.DroppedMessage(3, SubAgentContinuation.DroppedKind.LOCAL_REQUEST_ERROR)),
            outcome.droppedMessages,
        )
    }

    @Test
    fun `malformed unmatched or reordered tool history always restarts instead of reaching the provider`() {
        val unmatched = listOf(
            message(1, "user", "task prompt"),
            assistantToolCalls(2, Triple("a", "read_file", "{}"), Triple("b", "read_file", "{}")),
            toolResult(3, "b"),
        )
        assertEquals(
            SubAgentContinuation.Reason.UNMATCHED_TOOL_RESULT,
            (analyze(unmatched) as SubAgentContinuation.Outcome.Restart).reason,
        )

        val orphan = listOf(
            message(1, "user", "task prompt"),
            toolResult(2, "a"),
        )
        assertEquals(
            SubAgentContinuation.Reason.UNMATCHED_TOOL_RESULT,
            (analyze(orphan) as SubAgentContinuation.Outcome.Restart).reason,
        )

        val duplicate = listOf(
            message(1, "user", "task prompt"),
            assistantToolCalls(2, Triple("a", "read_file", "{}")),
            toolResult(3, "a"),
            toolResult(4, "a"),
        )
        assertEquals(
            SubAgentContinuation.Reason.DUPLICATE_TOOL_RESULT,
            (analyze(duplicate) as SubAgentContinuation.Outcome.Restart).reason,
        )

        val incompleteEarlierTurn = listOf(
            message(1, "user", "task prompt"),
            assistantToolCalls(2, Triple("a", "read_file", "{}")),
            assistantAnswer(3, "answer before the tool result was saved"),
        )
        assertEquals(
            SubAgentContinuation.Reason.INCOMPLETE_EARLIER_TOOL_TURN,
            (analyze(incompleteEarlierTurn) as SubAgentContinuation.Outcome.Restart).reason,
        )
    }

    @Test
    fun `malformed saved assistant messages and partial messages in the middle restart explicitly`() {
        fun reason(messages: List<ChatMessage>): SubAgentContinuation.Reason =
            (analyze(messages) as SubAgentContinuation.Outcome.Restart).reason

        val prompt = message(1, "user", "task prompt")
        assertEquals(
            SubAgentContinuation.Reason.MALFORMED_ASSISTANT_MESSAGE,
            reason(listOf(prompt, message(2, "assistant", "{broken", "{broken"))),
        )
        assertEquals(
            SubAgentContinuation.Reason.MALFORMED_ASSISTANT_MESSAGE,
            reason(
                listOf(
                    prompt,
                    message(2, "assistant", rawJson = JSONObject().put("role", "user").put("content", "x").toString()),
                ),
            ),
        )
        assertEquals(
            SubAgentContinuation.Reason.MALFORMED_TOOL_CALLS,
            reason(listOf(prompt, message(2, "assistant", rawJson = "{\"tool_calls\":{}}"))),
        )
        assertEquals(
            SubAgentContinuation.Reason.MALFORMED_TOOL_CALLS,
            reason(
                listOf(
                    prompt,
                    assistantToolCalls(2, Triple("a", "read_file", "{}"), Triple("a", "search_files", "{}")),
                ),
            ),
        )
        assertEquals(
            SubAgentContinuation.Reason.PARTIAL_ASSISTANT_IN_HISTORY,
            reason(
                listOf(
                    prompt,
                    message(2, "assistant", "half"),
                    assistantAnswer(3, "later answer"),
                ),
            ),
        )
    }

    @Test
    fun `a prompt mismatch missing prompt or extra assistant turn restarts explicitly`() {
        fun reason(messages: List<ChatMessage>, expected: String = "task prompt"): SubAgentContinuation.Reason =
            (analyze(messages, expectedPrompt = expected) as SubAgentContinuation.Outcome.Restart).reason

        assertEquals(
            SubAgentContinuation.Reason.DIFFERENT_TASK_PROMPT,
            reason(listOf(message(1, "user", "another task"), assistantAnswer(2, "answer"))),
        )
        assertEquals(
            SubAgentContinuation.Reason.MISSING_TASK_PROMPT,
            reason(listOf(assistantAnswer(1, "answer"))),
        )
        assertEquals(
            SubAgentContinuation.Reason.UNEXPECTED_HISTORY_SHAPE,
            reason(
                listOf(
                    message(1, "user", "task prompt"),
                    assistantAnswer(2, "first answer"),
                    assistantAnswer(3, "second answer without a user turn"),
                ),
            ),
        )
        assertEquals(
            SubAgentContinuation.Reason.EMPTY_ASSISTANT_ANSWER,
            reason(listOf(message(1, "user", "task prompt"), assistantAnswer(2, ""))),
        )
    }

    @Test
    fun `a completed final child answer is finished even when the idle status was never saved`() {
        val messages = listOf(
            message(1, "user", "task prompt"),
            assistantToolCalls(2, Triple("a", "read_file", "{}")),
            toolResult(3, "a"),
            assistantAnswer(4, "final child answer"),
        )
        val outcome = analyze(messages) as SubAgentContinuation.Outcome.Finished
        assertEquals(4L, outcome.assistantMessageId)
        assertEquals(1, outcome.retainedToolResults)
        assertTrue(outcome.droppedMessages.isEmpty())
    }

    @Test
    fun `the retry policy is explicit and only replay-safe read-only tools are safe`() {
        val policy = SubAgentContinuation.ReadOnlyToolRetryPolicy
        assertTrue(policy.safeRetryTools.isNotEmpty())
        assertTrue((policy.safeRetryTools intersect policy.sideEffectingTools).isEmpty())
        policy.safeRetryTools.forEach { name ->
            assertEquals(
                name,
                SubAgentContinuation.ToolRetrySafety.SAFE_RETRY,
                policy.classify(name, taskReadOnly = true),
            )
            assertEquals(
                name,
                SubAgentContinuation.ToolRetrySafety.TASK_NOT_READ_ONLY,
                policy.classify(name, taskReadOnly = false),
            )
        }
        policy.sideEffectingTools.forEach { name ->
            assertEquals(
                name,
                SubAgentContinuation.ToolRetrySafety.SIDE_EFFECTING,
                policy.classify(name, taskReadOnly = true),
            )
        }
        assertEquals(
            SubAgentContinuation.ToolRetrySafety.UNKNOWN_TOOL,
            policy.classify("future_tool", taskReadOnly = true),
        )
    }

    @Test
    fun `the sub-agent prompt builder is stable and belongs to the continuation seam`() {
        val first = buildSubAgentTaskPrompt("research files", "", "")
        val second = buildSubAgentTaskPrompt("research files", "", "")
        assertEquals(first, second)
        assertTrue(first.startsWith("LYRA_SUB_AGENT_TASK_JSON_V2\n"))
        assertTrue(first.contains("\"capability_hint\":\"Determine automatically\""))
        assertTrue(first.contains("\"task\":\"research files\""))
        assertFalse(first.contains("null"))
    }

    @Test
    fun `planner continues the unfinished child while reusing completed siblings unchanged`() {
        val stored = listOf(
            row(0, "done", child = 100, status = SubAgentTaskStatus.COMPLETED),
            row(1, "research", child = 200, status = SubAgentTaskStatus.RUNNING),
        )
        val resume = SubAgentContinuation.Outcome.Resume(
            boundaryMessageId = 12,
            needsTaskPrompt = false,
            pendingToolCalls = listOf(ToolCall("c1", "read_file", JSONObject(), "{}")),
            retainedToolResults = 1,
            retainedAssistantToolCallTurns = 1,
            droppedMessages = emptyList(),
        )
        val planned = plan(
            stored = stored,
            requested = requested("done" to true, "research" to true),
            continuations = mapOf(1 to resume),
            reusable = setOf(100L),
        )!!
        assertEquals(SubAgentResume.Action.Reuse(100), planned.actions[0])
        assertEquals(SubAgentResume.Action.Continue(200, resume), planned.actions[1])
        assertEquals(listOf(0), planned.reusedIndices)
        assertEquals(listOf(1), planned.continuedIndices)
        assertEquals(listOf(1), planned.runIndices)
    }

    @Test
    fun `planner turns a finished child answer into cleanup reuse`() {
        val stored = listOf(row(0, "research", child = 200, status = SubAgentTaskStatus.RUNNING))
        val finished = SubAgentContinuation.Outcome.Finished(
            assistantMessageId = 50,
            retainedToolResults = 2,
            droppedMessages = listOf(
                SubAgentContinuation.DroppedMessage(51, SubAgentContinuation.DroppedKind.PARTIAL_STREAM_ASSISTANT),
            ),
        )
        val planned = plan(
            stored = stored,
            requested = requested("research" to true),
            continuations = mapOf(0 to finished),
        )!!
        assertEquals(
            SubAgentResume.Action.Reuse(200, cleanupAfterMessageId = 50),
            planned.actions[0],
        )
        assertEquals(listOf(0), planned.reusedIndices)
        assertTrue(planned.runIndices.isEmpty())
    }

    @Test
    fun `planner makes restarts explicit and never runs a blocked continuation`() {
        val stored = listOf(
            row(0, "research", child = 200),
            row(1, "inspect", child = 201),
        )
        val restart = SubAgentContinuation.Outcome.Restart(
            SubAgentContinuation.Reason.DIFFERENT_TASK_PROMPT,
            "Saved history belongs to a different task.",
        )
        val blocked = SubAgentContinuation.Outcome.Blocked(
            SubAgentContinuation.Reason.UNSAFE_TOOL_RETRY,
            "A write call has no saved result.",
            listOf(
                SubAgentContinuation.UncertainToolCall(
                    "w1",
                    "write_file",
                    SubAgentContinuation.ToolRetrySafety.SIDE_EFFECTING,
                    "Tool write_file may change state.",
                ),
            ),
        )
        val planned = plan(
            stored = stored,
            requested = requested("research" to true, "inspect" to true),
            continuations = mapOf(0 to restart, 1 to blocked),
        )!!
        assertEquals(SubAgentResume.Action.Restart(200, restart), planned.actions[0])
        assertEquals(SubAgentResume.Action.ContinuationBlocked(201, blocked), planned.actions[1])
        assertEquals(listOf(0), planned.restartedIndices)
        assertEquals(listOf(1), planned.blockedIndices)
        assertEquals(listOf(0), planned.runIndices)
    }

    @Test
    fun `repeated death and continue never duplicates saved results or attaches to another turn`() {
        val prompt = buildSubAgentTaskPrompt("research", "", "")
        val stored = listOf(
            row(0, "done", child = 100, status = SubAgentTaskStatus.COMPLETED),
            row(1, "research", child = 200, status = SubAgentTaskStatus.RUNNING),
        )
        val requested = requested("done" to true, "research" to true)
        val messages = mutableListOf(
            message(1, "user", prompt),
            assistantToolCalls(
                2,
                Triple("a", "read_file", "{}"),
                Triple("b", "search_files", "{}"),
            ),
        )
        fun analyzeChild() = analyze(messages.toList(), expectedPrompt = prompt)
        fun planWith(outcome: SubAgentContinuation.Outcome, currentUserId: Long = 10L) = plan(
            stored = stored,
            requested = requested,
            continuations = mapOf(1 to outcome),
            reusable = setOf(100L),
            currentUserId = currentUserId,
        )

        val first = analyzeChild() as SubAgentContinuation.Outcome.Resume
        assertEquals(listOf("a", "b"), first.pendingToolCalls.map { it.id })

        // The first tool ran but the process died before its result row was saved: no row exists yet.
        val beforePersist = analyzeChild() as SubAgentContinuation.Outcome.Resume
        assertEquals(listOf("a", "b"), beforePersist.pendingToolCalls.map { it.id })
        assertTrue(messages.none { it.role == "tool" })

        // Saving the first result survives a second death; only the second call remains pending.
        messages += toolResult(3, "a")
        val second = analyzeChild() as SubAgentContinuation.Outcome.Resume
        assertEquals(listOf("b"), second.pendingToolCalls.map { it.id })
        assertEquals(1, second.retainedToolResults)
        val secondPlan = planWith(second)!!
        assertEquals(SubAgentResume.Action.Reuse(100), secondPlan.actions[0])
        val continued = secondPlan.actions[1] as SubAgentResume.Action.Continue
        assertEquals(200L, continued.childConversationId)
        assertNull(planWith(second, currentUserId = 11L))

        // Saving the second result leaves a valid completed tool turn, ready for the model.
        messages += toolResult(4, "b")
        val third = analyzeChild() as SubAgentContinuation.Outcome.Resume
        assertTrue(third.pendingToolCalls.isEmpty())
        assertEquals(2, third.retainedToolResults)
        assertEquals(4L, third.boundaryMessageId)

        // The final answer landed, then the process died before parent delivery.
        messages += assistantAnswer(5, "final child answer")
        val finished = analyzeChild() as SubAgentContinuation.Outcome.Finished
        assertEquals(5L, finished.assistantMessageId)
        val finishedPlan = planWith(finished)!!
        assertEquals(SubAgentResume.Action.Reuse(100), finishedPlan.actions[0])
        assertEquals(SubAgentResume.Action.Reuse(200, cleanupAfterMessageId = 5), finishedPlan.actions[1])
        assertTrue(finishedPlan.runIndices.isEmpty())
        assertNull(planWith(finished, currentUserId = 11L))

        assertEquals(1, messages.count { it.role == "tool" && it.toolCallId == "a" })
        assertEquals(1, messages.count { it.role == "tool" && it.toolCallId == "b" })
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), messages.map { it.id })
    }
}
