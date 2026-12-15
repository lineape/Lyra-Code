package com.yukisoffd.lyracode.ai

import com.yukisoffd.lyracode.data.ChatMessage
import com.yukisoffd.lyracode.data.SubAgentTaskRecord
import org.json.JSONObject

/** Marks an assistant message rewritten from a failed partial stream before the local error is saved. */
internal const val FAILED_PARTIAL_ASSISTANT_KEY = "_lyra_failed_partial_assistant"

/**
 * The sub-agent tool allowlists shared by the execution gate and the continuation retry policy.
 * A new allowed tool is not replay-safe until it is intentionally classified; unknown tools fail
 * closed as [SubAgentContinuation.ToolRetrySafety.UNKNOWN_TOOL].
 */
internal val SUB_AGENT_ALLOWED_TOOLS: Set<String> = setOf(
    "list_directory",
    "read_file",
    "read_file_lines",
    "write_file",
    "edit_file",
    "append_file",
    "create_folder",
    "delete_file_or_folder",
    "rename_move",
    "global_list_directory",
    "global_read_file",
    "global_read_file_lines",
    "search_files",
    "global_search_files",
    "get_file_info",
    "list_skill_files",
    "read_skill_file",
    "web_search",
    "read_web_page",
    "mark_web_sources",
    "get_current_time",
    "get_current_location",
    "get_device_hardware_info",
    "list_installed_apps",
    "get_mini_server_status",
    "read_mini_server_logs",
    "list_ssh_servers",
    "list_webdav_servers",
    "webdav_list",
    "webdav_search",
    "list_file_transfer_servers",
    "file_transfer_list",
    "file_transfer_search",
)

internal val SUB_AGENT_WORKSPACE_MUTATION_TOOLS: Set<String> = setOf(
    "write_file",
    "edit_file",
    "append_file",
    "create_folder",
    "delete_file_or_folder",
    "rename_move",
)

/**
 * The read-only sub-agent tool set. Explicitly enumerated so a newly allowed sub-agent tool is
 * not replay-safe until it is classified here; the unit test asserts it equals
 * [SUB_AGENT_ALLOWED_TOOLS] - [SUB_AGENT_WORKSPACE_MUTATION_TOOLS].
 */
internal val SUB_AGENT_READ_ONLY_TOOLS: Set<String> = setOf(
    "list_directory",
    "read_file",
    "read_file_lines",
    "global_list_directory",
    "global_read_file",
    "global_read_file_lines",
    "search_files",
    "global_search_files",
    "get_file_info",
    "list_skill_files",
    "read_skill_file",
    "web_search",
    "read_web_page",
    "mark_web_sources",
    "get_current_time",
    "get_current_location",
    "get_device_hardware_info",
    "list_installed_apps",
    "get_mini_server_status",
    "read_mini_server_logs",
    "list_ssh_servers",
    "list_webdav_servers",
    "webdav_list",
    "webdav_search",
    "list_file_transfer_servers",
    "file_transfer_list",
    "file_transfer_search",
)

internal fun ChatMessage.isFailedPartialAssistantMessage(): Boolean {
    if (role != "assistant") return false
    val raw = rawJson?.takeIf { it.isNotBlank() }?.let { runCatching { JSONObject(it) }.getOrNull() } ?: return false
    return raw.optBoolean(FAILED_PARTIAL_ASSISTANT_KEY, false)
}

/**
 * Rejects continuing an original child under a profile/model other than the one now assigned.
 * Returns an explicit restart decision on mismatch, or null when the identity still matches.
 */
internal fun continuationIdentityMismatch(
    existingProfileId: String,
    existingModel: String,
    assignedProfileId: String,
    assignedModel: String,
): SubAgentContinuation.Outcome.Restart? {
    if (existingProfileId == assignedProfileId && existingModel == assignedModel) return null
    return SubAgentContinuation.Outcome.Restart(
        SubAgentContinuation.Reason.AGENT_MISMATCH,
        "The original child used profile/model '$existingProfileId/$existingModel', but this task is assigned " +
            "to '$assignedProfileId/$assignedModel'; the task was restarted instead of continuing under a " +
            "different model assignment.",
    )
}

/** Assignment decision for continuing an original child under the freshly assigned profile/model. */
internal sealed interface ContinuationAssignment {
    data class Continue(val model: String) : ContinuationAssignment
    data class Restart(val outcome: SubAgentContinuation.Outcome.Restart) : ContinuationAssignment
}

/**
 * Decides whether the original child can continue under the currently assigned sub-agent model.
 * Missing original profile, missing assigned profile, and profile/model mismatch all fail closed
 * with an explicit restart reason; both-missing reports the missing original profile first.
 */
internal fun decideContinuationAssignment(
    existingProfileId: String,
    existingModel: String,
    existingProfileExists: Boolean,
    assignedProfileId: String,
    assignedProfileSelectedModel: String?,
    assignedProfileExists: Boolean,
    assignedConfigModel: String,
): ContinuationAssignment {
    if (!existingProfileExists) {
        return ContinuationAssignment.Restart(
            SubAgentContinuation.Outcome.Restart(
                SubAgentContinuation.Reason.PROFILE_MISSING,
                "The original child's model profile '$existingProfileId' no longer exists.",
            ),
        )
    }
    if (!assignedProfileExists || assignedProfileSelectedModel == null) {
        return ContinuationAssignment.Restart(
            SubAgentContinuation.Outcome.Restart(
                SubAgentContinuation.Reason.PROFILE_MISSING,
                "The assigned sub-agent model profile '$assignedProfileId' no longer exists; " +
                    "the original child was not continued.",
            ),
        )
    }
    val assignedModel = assignedConfigModel.ifBlank { assignedProfileSelectedModel }
    val mismatch = continuationIdentityMismatch(existingProfileId, existingModel, assignedProfileId, assignedModel)
    if (mismatch != null) return ContinuationAssignment.Restart(mismatch)
    return ContinuationAssignment.Continue(existingModel.ifBlank { assignedConfigModel.ifBlank { assignedProfileSelectedModel } })
}

/** Restart provenance merged into the task result and parent payload, even after a later Continue. */
internal data class RestartProvenance(
    val previousChildConversationId: Long,
    val reasonCode: String,
    val reason: String,
)

/**
 * Prefers a restart decided in this run; otherwise returns the provenance already persisted on the
 * row. A replacement child that later continues or is reused therefore keeps the restart explicit.
 */
internal fun resolveRestartProvenance(
    local: SubAgentContinuation.Outcome.Restart?,
    localPreviousChildId: Long?,
    stored: SubAgentTaskRecord?,
): RestartProvenance? {
    if (local != null) {
        return RestartProvenance(
            previousChildConversationId = localPreviousChildId ?: 0L,
            reasonCode = local.reason.code,
            reason = local.detail,
        )
    }
    if (stored == null) return null
    if (stored.previousChildConversationId <= 0L &&
        stored.restartReasonCode.isBlank() &&
        stored.restartReason.isBlank()
    ) {
        return null
    }
    return RestartProvenance(
        previousChildConversationId = stored.previousChildConversationId,
        reasonCode = stored.restartReasonCode,
        reason = stored.restartReason,
    )
}

/**
 * The exact prompt a child conversation starts with. Kept beside the continuation seam so a
 * stored child's first message can be proven to belong to the task being resumed.
 */
internal fun buildSubAgentTaskPrompt(taskText: String, capabilityHint: String, expectedOutput: String): String {
    val payload = JSONObject()
        .put("task", taskText)
        .put("capability_hint", capabilityHint.ifBlank { "Determine automatically" })
        .put(
            "expected_output",
            expectedOutput.ifBlank {
                "Provide conclusions, evidence, risks, and relevant file results for the parent model to verify and integrate."
            },
        )
    return "LYRA_SUB_AGENT_TASK_JSON_V2\n${canonicalPromptJson(payload)}"
}

/**
 * Decides whether an unfinished read-only child can continue from its last saved conversation
 * boundary, and which saved tool calls may be safely retried when their result never landed.
 *
 * Pure by design: the caller supplies the child's stored messages, the task's read-only flag,
 * the prompt the child should have started with and the retry policy. A process death can leave
 * three kinds of damage at the tail of a child conversation:
 *
 * - an empty assistant placeholder or a partially streamed assistant message (`raw_json` is
 *   null or blank): no model turn completed, so the prefix before it is the safe boundary;
 * - a local request-error assistant message, possibly after the failed turn's partial text was
 *   given a `raw_json`: both are discarded, because the failed request never produced a usable
 *   assistant turn;
 * - an assistant tool-call message whose tool results were only partly saved: results already
 *   stored are kept unchanged, and only calls whose results are missing are replayed, and only
 *   when the explicit [ToolRetryPolicy] classifies each call as safe to retry. An unsafe or
 *   unknown missing call blocks continuation with a visible uncertain-call report instead of
 *   replaying it.
 *
 * Anything else — malformed saved JSON, tool-call structure, unmatched/duplicate tool results,
 * a different task prompt, a partial message in the middle of history — is not guessed at: the
 * outcome is an explicit [Outcome.Restart] (safe to start a fresh read-only child) or
 * [Outcome.Blocked] (a potentially side-effecting call may have run without a saved result, so
 * no replay or automatic restart happens). Every outcome names the reason.
 */
internal object SubAgentContinuation {
    enum class DroppedKind(val code: String) {
        EMPTY_ASSISTANT_PLACEHOLDER("empty_assistant_placeholder"),
        PARTIAL_STREAM_ASSISTANT("partial_stream_assistant"),
        FAILED_PARTIAL_ASSISTANT("failed_partial_assistant"),
        LOCAL_REQUEST_ERROR("local_request_error"),
    }

    data class DroppedMessage(val id: Long, val kind: DroppedKind)

    enum class Reason(val code: String) {
        MISSING_CHILD_CONVERSATION("missing_child_conversation"),
        WRONG_CONVERSATION_MODE("wrong_conversation_mode"),
        PROFILE_MISSING("profile_missing"),
        MISSING_TASK_PROMPT("missing_task_prompt"),
        DIFFERENT_TASK_PROMPT("different_task_prompt"),
        UNEXPECTED_HISTORY_SHAPE("unexpected_history_shape"),
        PARTIAL_ASSISTANT_IN_HISTORY("partial_assistant_in_history"),
        MALFORMED_ASSISTANT_MESSAGE("malformed_assistant_message"),
        MALFORMED_TOOL_CALLS("malformed_tool_calls"),
        UNMATCHED_TOOL_RESULT("unmatched_tool_result"),
        DUPLICATE_TOOL_RESULT("duplicate_tool_result"),
        INCOMPLETE_EARLIER_TOOL_TURN("incomplete_earlier_tool_turn"),
        EMPTY_ASSISTANT_ANSWER("empty_assistant_answer"),
        UNSAFE_TOOL_RETRY("unsafe_tool_retry"),
        TASK_NOT_READ_ONLY("task_not_read_only"),
        AGENT_MISMATCH("agent_mismatch"),
        DUPLICATE_TOOL_CALL_ID("duplicate_tool_call_id"),
        ANALYSIS_FAILED("analysis_failed"),
    }

    enum class ToolRetrySafety(val code: String) {
        SAFE_RETRY("safe_retry"),
        SIDE_EFFECTING("side_effecting"),
        UNKNOWN_TOOL("unknown_tool"),
        TASK_NOT_READ_ONLY("task_not_read_only"),
    }

    /**
     * Declares whether an interrupted tool call is safe to execute again. A read-only task
     * declaration alone is not enough: only tool names explicitly listed as replay-safe reads
     * return [ToolRetrySafety.SAFE_RETRY]. Known mutating or externally side-effecting tools and
     * every unknown name fail closed.
     */
    internal fun interface ToolRetryPolicy {
        fun classify(toolName: String, taskReadOnly: Boolean): ToolRetrySafety
    }

    /**
     * The safe-retry policy for read-only sub-agent tools: local file/state reads, allowed
     * read-only remote listings/searches, and pure result builders. The safe set mirrors the
     * read-only sub-agent tool set (the allowed sub-agent tools minus workspace mutations).
     * Every mutation tool, shell/SSH/email/config action and unknown tool name is not replay-safe.
     */
    internal object ReadOnlyToolRetryPolicy : ToolRetryPolicy {
        val safeRetryTools: Set<String> = SUB_AGENT_READ_ONLY_TOOLS

        val sideEffectingTools: Set<String> = setOf(
            "write_file",
            "edit_file",
            "append_file",
            "create_folder",
            "delete_file_or_folder",
            "rename_move",
            "global_write_file",
            "global_edit_file",
            "global_append_file",
            "global_create_folder",
            "global_delete_file_or_folder",
            "global_rename_move",
            "run_sub_agents",
            "execute_shell_command",
            "execute_root_command",
            "run_command",
            "proot_command",
            "linux_gui",
            "download_file",
            "import_backup",
            "export_backup",
            "send_email",
            "save_email_draft",
            "set_email_flags",
            "record_email_attachment_scan",
            "download_email_attachment",
            "ssh_exec",
            "webdav_download_to_workspace",
            "webdav_upload_from_workspace",
            "file_transfer_download_to_workspace",
            "file_transfer_upload_from_workspace",
            "manage_scheduled_tasks",
            "manage_mini_server",
            "manage_app_config",
            "save_memory",
            "update_memory",
            "delete_memory",
            "create_chart",
            "get_circuit_symbols",
            "generate_image",
            "generate_video",
            "generate_music",
            "generate_audio",
        )

        override fun classify(toolName: String, taskReadOnly: Boolean): ToolRetrySafety = when {
            !taskReadOnly -> ToolRetrySafety.TASK_NOT_READ_ONLY
            toolName in sideEffectingTools -> ToolRetrySafety.SIDE_EFFECTING
            toolName in safeRetryTools -> ToolRetrySafety.SAFE_RETRY
            else -> ToolRetrySafety.UNKNOWN_TOOL
        }
    }

    data class UncertainToolCall(
        val id: String,
        val name: String,
        val safety: ToolRetrySafety,
        val detail: String,
    )

    sealed interface Outcome {
        /**
         * Continue the original child. Messages after [boundaryMessageId] have been removed from
         * the safe history (see [droppedMessages]); if [needsTaskPrompt] is true the child has no
         * saved prompt yet and the caller adds the task prompt before the loop. Any
         * [pendingToolCalls] must be executed and their results persisted before the model loop
         * starts; all earlier saved messages, including completed tool results, stay unchanged.
         */
        data class Resume(
            val boundaryMessageId: Long,
            val needsTaskPrompt: Boolean,
            val pendingToolCalls: List<ToolCall>,
            val retainedToolResults: Int,
            val retainedAssistantToolCallTurns: Int,
            val droppedMessages: List<DroppedMessage>,
        ) : Outcome

        /**
         * The saved child history already ends in a completed assistant answer (the process
         * died before the task row or parent delivery was marked). No model or tool needs to run.
         */
        data class Finished(
            val assistantMessageId: Long,
            val retainedToolResults: Int,
            val droppedMessages: List<DroppedMessage>,
        ) : Outcome

        /**
         * Continuation is unsafe, but no unresolved potentially side-effecting tool call was
         * found, so an explicit fresh child may be started with [detail] reported in the result.
         */
        data class Restart(
            val reason: Reason,
            val detail: String,
            val droppedMessages: List<DroppedMessage> = emptyList(),
        ) : Outcome

        /**
         * One or more tool calls may have run without a saved result and are not replay-safe.
         * They must not be replayed or silently restarted; the caller reports the uncertainty
         * and asks for confirmation.
         */
        data class Blocked(
            val reason: Reason,
            val detail: String,
            val uncertainToolCalls: List<UncertainToolCall>,
            val droppedMessages: List<DroppedMessage> = emptyList(),
        ) : Outcome
    }

    private class PendingGroup(val calls: List<ToolCall>) {
        val answered = mutableSetOf<String>()
        val answerOrder = mutableListOf<String>()
    }

    private data class Cleaned(
        val messages: List<ChatMessage>,
        val dropped: List<DroppedMessage>,
    )

    fun analyze(
        messages: List<ChatMessage>,
        taskReadOnly: Boolean,
        expectedPrompt: String = "",
        policy: ToolRetryPolicy = ReadOnlyToolRetryPolicy,
    ): Outcome {
        if (!taskReadOnly) {
            return Outcome.Blocked(
                reason = Reason.TASK_NOT_READ_ONLY,
                detail = "Only read-only tasks can continue from saved child history. A non-read-only task " +
                    "was NOT replayed or restarted; interrupted writes stay in the interrupted-write report.",
                uncertainToolCalls = emptyList(),
            )
        }
        val cleaned = stripTrailingArtifacts(messages)
        val kept = cleaned.messages
        if (kept.isEmpty()) {
            return Outcome.Resume(
                boundaryMessageId = 0L,
                needsTaskPrompt = true,
                pendingToolCalls = emptyList(),
                retainedToolResults = 0,
                retainedAssistantToolCallTurns = 0,
                droppedMessages = cleaned.dropped,
            )
        }
        val first = kept.first()
        if (first.role != "user") {
            return Outcome.Restart(
                Reason.MISSING_TASK_PROMPT,
                "Saved child history does not begin with the task prompt (found role '${first.role}').",
                cleaned.dropped,
            )
        }
        if (expectedPrompt.isNotBlank() && first.content != expectedPrompt) {
            return Outcome.Restart(
                Reason.DIFFERENT_TASK_PROMPT,
                "Saved child history begins with a different task prompt; it does not belong to this task.",
                cleaned.dropped,
            )
        }

        var pending: PendingGroup? = null
        var retainedToolResults = 0
        var retainedToolCallTurns = 0
        var previousAssistantCompleted = false
        var completedAssistantId: Long? = null
        val seenToolCallIds = mutableSetOf<String>()

        fun uncertainFor(calls: List<ToolCall>): List<UncertainToolCall> = calls.mapNotNull { call ->
            val safety = policy.classify(call.name, taskReadOnly)
            if (safety == ToolRetrySafety.SAFE_RETRY) {
                null
            } else {
                UncertainToolCall(
                    id = call.id,
                    name = call.name,
                    safety = safety,
                    detail = uncertaintyDetail(call.name, safety, taskReadOnly),
                )
            }
        }

        fun blocked(uncertain: List<UncertainToolCall>): Outcome.Blocked = Outcome.Blocked(
            reason = Reason.UNSAFE_TOOL_RETRY,
            detail = "Continuation would replay ${uncertain.size} interrupted tool call(s) whose results were " +
                "never saved, but the read-only retry policy classified them as unsafe to retry: " +
                uncertain.joinToString { "${it.name} (${it.safety.code})" } +
                ". They were NOT replayed and the task was NOT restarted. Confirm how to proceed before retrying.",
            uncertainToolCalls = uncertain,
            droppedMessages = cleaned.dropped,
        )

        fun resolvePendingBeforeLaterMessage(group: PendingGroup): Outcome? {
            val expectedPrefix = group.calls.take(group.answerOrder.size).map { it.id }
            val missing = group.calls.filter { it.id !in group.answered }
            if (group.answerOrder != expectedPrefix) {
                val uncertain = uncertainFor(missing)
                return if (uncertain.isNotEmpty()) {
                    blocked(uncertain)
                } else {
                    Outcome.Restart(
                        Reason.UNMATCHED_TOOL_RESULT,
                        "Saved tool results for an assistant tool-call turn are out of order or do not match " +
                            "its calls; refusing to send malformed history.",
                        cleaned.dropped,
                    )
                }
            }
            if (missing.isNotEmpty()) {
                val uncertain = uncertainFor(missing)
                return if (uncertain.isNotEmpty()) {
                    blocked(uncertain)
                } else {
                    Outcome.Restart(
                        Reason.INCOMPLETE_EARLIER_TOOL_TURN,
                        "An earlier assistant tool-call turn is missing tool results before a later message; " +
                            "the saved history cannot be continued without reordering it.",
                        cleaned.dropped,
                    )
                }
            }
            return null
        }

        for (message in kept) {
            when (message.role) {
                "user", RUNTIME_CONTEXT_ROLE -> {
                    pending?.let { group ->
                        resolvePendingBeforeLaterMessage(group)?.let { return it }
                        pending = null
                    }
                    previousAssistantCompleted = false
                    completedAssistantId = null
                }

                "tool" -> {
                    previousAssistantCompleted = false
                    completedAssistantId = null
                    val group = pending ?: return Outcome.Restart(
                        Reason.UNMATCHED_TOOL_RESULT,
                        "Saved child history contains a tool result with no preceding assistant tool call.",
                        cleaned.dropped,
                    )
                    val id = message.toolCallId
                    if (id.isNullOrBlank() || group.calls.none { it.id == id }) {
                        return Outcome.Restart(
                            Reason.UNMATCHED_TOOL_RESULT,
                            "Saved child history contains a tool result for an unknown tool call id '$id'.",
                            cleaned.dropped,
                        )
                    }
                    if (!group.answered.add(id)) {
                        return Outcome.Restart(
                            Reason.DUPLICATE_TOOL_RESULT,
                            "Saved child history contains more than one tool result for call '$id'.",
                            cleaned.dropped,
                        )
                    }
                    group.answerOrder += id
                    retainedToolResults++
                }

                "assistant" -> {
                    pending?.let { group ->
                        resolvePendingBeforeLaterMessage(group)?.let { return it }
                        pending = null
                    }
                    if (previousAssistantCompleted) {
                        return Outcome.Restart(
                            Reason.UNEXPECTED_HISTORY_SHAPE,
                            "An assistant message follows a completed assistant answer without a user turn.",
                            cleaned.dropped,
                        )
                    }
                    if (message.isLocalRequestErrorMessage()) {
                        return Outcome.Restart(
                            Reason.UNEXPECTED_HISTORY_SHAPE,
                            "Saved child history contains a local request error in the middle of the conversation.",
                            cleaned.dropped,
                        )
                    }
                    if (message.rawJson.isNullOrBlank()) {
                        return Outcome.Restart(
                            Reason.PARTIAL_ASSISTANT_IN_HISTORY,
                            "Saved child history contains a partially streamed assistant message before later " +
                                "messages; only a trailing partial message can be discarded safely.",
                            cleaned.dropped,
                        )
                    }
                    val raw = try {
                        JSONObject(message.rawJson)
                    } catch (error: Exception) {
                        return Outcome.Restart(
                            Reason.MALFORMED_ASSISTANT_MESSAGE,
                            "A saved assistant message is not valid JSON: ${error.message.orEmpty()}",
                            cleaned.dropped,
                        )
                    }
                    if (raw.optBoolean(LOCAL_REQUEST_ERROR_KEY, false)) {
                        return Outcome.Restart(
                            Reason.UNEXPECTED_HISTORY_SHAPE,
                            "Saved child history contains a local request error in the middle of the conversation.",
                            cleaned.dropped,
                        )
                    }
                    if (raw.optBoolean(FAILED_PARTIAL_ASSISTANT_KEY, false)) {
                        return Outcome.Restart(
                            Reason.PARTIAL_ASSISTANT_IN_HISTORY,
                            "Saved child history contains a failed partial assistant message in the middle; " +
                                "only a trailing failed partial can be discarded safely.",
                            cleaned.dropped,
                        )
                    }
                    val role = raw.optString("role")
                    if (role != "assistant") {
                        return Outcome.Restart(
                            Reason.MALFORMED_ASSISTANT_MESSAGE,
                            "A saved assistant message declares role '$role' instead of 'assistant'.",
                            cleaned.dropped,
                        )
                    }
                    val calls = try {
                        PendingToolCallReplay.parseToolCalls(raw)
                    } catch (error: Exception) {
                        return Outcome.Restart(
                            Reason.MALFORMED_TOOL_CALLS,
                            "Saved assistant tool calls are malformed: ${error.message.orEmpty()}",
                            cleaned.dropped,
                        )
                    }
                    if (calls == null) {
                        previousAssistantCompleted = true
                        completedAssistantId = message.id
                    } else {
                        val duplicate = calls.firstOrNull { it.id in seenToolCallIds }
                        if (duplicate != null) {
                            return Outcome.Restart(
                                Reason.DUPLICATE_TOOL_CALL_ID,
                                "Saved child history reuses tool call id '${duplicate.id}' in a later assistant turn; " +
                                    "refusing to send ambiguous tool history.",
                                cleaned.dropped,
                            )
                        }
                        seenToolCallIds += calls.map { it.id }
                        previousAssistantCompleted = false
                        completedAssistantId = null
                        pending = PendingGroup(calls)
                        retainedToolCallTurns++
                    }
                }

                else -> return Outcome.Restart(
                    Reason.UNEXPECTED_HISTORY_SHAPE,
                    "Saved child history contains unexpected message role '${message.role}'.",
                    cleaned.dropped,
                )
            }
        }

        pending?.let { group ->
            val expectedPrefix = group.calls.take(group.answerOrder.size).map { it.id }
            val missing = group.calls.filter { it.id !in group.answered }
            if (group.answerOrder != expectedPrefix) {
                val uncertain = uncertainFor(missing)
                return if (uncertain.isNotEmpty()) {
                    blocked(uncertain)
                } else {
                    Outcome.Restart(
                        Reason.UNMATCHED_TOOL_RESULT,
                        "Saved tool results for the final assistant tool-call turn are out of order or do not " +
                            "match its calls; refusing to send malformed history.",
                        cleaned.dropped,
                    )
                }
            }
            if (missing.isNotEmpty()) {
                val uncertain = uncertainFor(missing)
                if (uncertain.isNotEmpty()) return blocked(uncertain)
                return Outcome.Resume(
                    boundaryMessageId = kept.last().id,
                    needsTaskPrompt = false,
                    pendingToolCalls = missing,
                    retainedToolResults = retainedToolResults,
                    retainedAssistantToolCallTurns = retainedToolCallTurns,
                    droppedMessages = cleaned.dropped,
                )
            }
        }

        val last = kept.last()
        if (completedAssistantId != null && last.id == completedAssistantId) {
            if (last.content.isNotBlank()) {
                return Outcome.Finished(
                    assistantMessageId = last.id,
                    retainedToolResults = retainedToolResults,
                    droppedMessages = cleaned.dropped,
                )
            }
            return Outcome.Restart(
                Reason.EMPTY_ASSISTANT_ANSWER,
                "Saved child history ends with a completed empty assistant answer; it is not a usable task result.",
                cleaned.dropped,
            )
        }
        return Outcome.Resume(
            boundaryMessageId = last.id,
            needsTaskPrompt = false,
            pendingToolCalls = emptyList(),
            retainedToolResults = retainedToolResults,
            retainedAssistantToolCallTurns = retainedToolCallTurns,
            droppedMessages = cleaned.dropped,
        )
    }

    private fun stripTrailingArtifacts(messages: List<ChatMessage>): Cleaned {
        val droppedRev = mutableListOf<DroppedMessage>()
        var end = messages.size
        while (end > 0) {
            val message = messages[end - 1]
            if (message.role != "assistant") break
            if (message.isLocalRequestErrorMessage()) {
                droppedRev += DroppedMessage(message.id, DroppedKind.LOCAL_REQUEST_ERROR)
                end--
                // The failure path rewrote a streamed partial assistant turn into a raw JSON
                // assistant message with no tool calls before appending the local error. Drop
                // that partial turn too; a saved assistant tool-call turn stays for its pending
                // tool-call analysis.
                val previous = messages.getOrNull(end - 1)
                if (previous != null &&
                    previous.role == "assistant" &&
                    assistantHasNoToolCalls(previous.rawJson)
                ) {
                    droppedRev += DroppedMessage(previous.id, DroppedKind.FAILED_PARTIAL_ASSISTANT)
                    end--
                }
                continue
            }
            if (message.isFailedPartialAssistantMessage()) {
                droppedRev += DroppedMessage(message.id, DroppedKind.FAILED_PARTIAL_ASSISTANT)
                end--
                continue
            }
            if (message.rawJson.isNullOrBlank()) {
                val kind = if (message.content.isBlank() && message.thinking.isBlank()) {
                    DroppedKind.EMPTY_ASSISTANT_PLACEHOLDER
                } else {
                    DroppedKind.PARTIAL_STREAM_ASSISTANT
                }
                droppedRev += DroppedMessage(message.id, kind)
                end--
                continue
            }
            break
        }
        return Cleaned(messages.take(end), droppedRev.asReversed())
    }

    private fun assistantHasNoToolCalls(rawJson: String?): Boolean {
        val text = rawJson?.takeIf { it.isNotBlank() } ?: return false
        return try {
            val raw = JSONObject(text)
            if (raw.optBoolean(LOCAL_REQUEST_ERROR_KEY, false)) return false
            if (raw.optBoolean(FAILED_PARTIAL_ASSISTANT_KEY, false)) return false
            if (raw.optString("role") != "assistant") return false
            PendingToolCallReplay.parseToolCalls(raw) == null
        } catch (_: Exception) {
            false
        }
    }

    private fun uncertaintyDetail(toolName: String, safety: ToolRetrySafety, taskReadOnly: Boolean): String =
        when (safety) {
            ToolRetrySafety.SAFE_RETRY -> "Safe read-only retry."
            ToolRetrySafety.SIDE_EFFECTING ->
                "Tool '$toolName' may change external or workspace state and is not safe to replay."
            ToolRetrySafety.UNKNOWN_TOOL ->
                "Tool '$toolName' is not in the explicit safe-retry policy and may have side effects."
            ToolRetrySafety.TASK_NOT_READ_ONLY ->
                "The task is not read-only (declared readOnly=$taskReadOnly), so its interrupted tool calls are not replayed."
        }
}
