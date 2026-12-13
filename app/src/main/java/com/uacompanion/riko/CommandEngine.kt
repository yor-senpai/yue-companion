package com.uacompanion.riko

import android.content.Context
import org.json.JSONObject
import java.util.Locale

/**
 * Rox-style modular Command Engine combining:
 * 1. Intent & Argument Validation (via ToolRegistry)
 * 2. Command Planning & Step Lifecycle (PENDING -> RUNNING -> WAITING_FOR_UI -> VERIFYING -> final status)
 * 3. Android Action Execution (via PhoneAgentExecutor + Accessibility + MediaProjection)
 * 4. Execution Verification (via ExecutionVerifier + ScreenContextProvider)
 * 5. Command History & Multi-Turn Follow-Up Recovery (via CommandHistoryStore)
 *
 * Completely decoupled from VRM / Orb UI rendering.
 */
class CommandEngine(
    private val context: Context,
    private val prefs: Prefs,
    val historyStore: CommandHistoryStore,
    val screenContextProvider: ScreenContextProvider,
    val executionVerifier: ExecutionVerifier,
    private val phoneAgentExecutor: PhoneAgentExecutor
) {
    @Volatile
    var onCommandUpdated: ((CommandRecord) -> Unit)? = null

    fun execute(rawName: String, args: JSONObject): AgentActionResult {
        val startMs = System.currentTimeMillis()
        val name = ToolRegistry.canonicalName(rawName)
        val (valid, validationErr) = ToolRegistry.validateArgs(name, args)
        val record = CommandRecord(
            intent = buildIntentSummary(name, args),
            actionName = name,
            targetApp = args.optString("app_name", args.optString("app_preference", "")),
            query = args.optString("query", args.optString("target", args.optString("target_name", args.optString("text", "")))),
            argsJson = args.toString(),
            currentStep = "Validating arguments",
            status = CommandStatus.PENDING
        )
        record.steps.add(CommandStep("Validate arguments", name, CommandStatus.RUNNING))
        publish(record)

        if (!valid) {
            record.status = CommandStatus.FAILED
            record.currentStep = "Validation failed"
            record.result = validationErr ?: "Invalid arguments"
            record.verificationStatus = "VALIDATION_FAILED"
            record.steps[0] = CommandStep("Validate arguments", record.result, CommandStatus.FAILED)
            publish(record)
            return AgentActionResult(false, "APPS", "Invalid args", record.result)
        }
        record.steps[0] = CommandStep("Validate arguments", "OK", CommandStatus.SUCCESS)

        record.status = CommandStatus.RUNNING
        record.currentStep = "Executing $name"
        record.steps.add(CommandStep("Execute $name", record.intent, CommandStatus.RUNNING))
        publish(record)

        val actionResult: AgentActionResult = when (name) {
            "check_app_status" -> handleCheckAppStatus(args.optString("app_name", ""))
            "search_screen" -> handleSearchScreen(args.optString("query", ""))
            "media_play" -> phoneAgentExecutor.executeTool("control_music", JSONObject().put("command", "play"))
            "media_pause" -> phoneAgentExecutor.executeTool("control_music", JSONObject().put("command", "pause"))
            "media_next" -> phoneAgentExecutor.executeTool("control_music", JSONObject().put("command", "next"))
            "media_previous" -> phoneAgentExecutor.executeTool("control_music", JSONObject().put("command", "previous"))
            "retry_last_command" -> handleRetryLastCommand(args.optString("reason", ""))
            "get_command_history" -> handleGetCommandHistory()
            "press_back" -> phoneAgentExecutor.executeTool(
                "press_system_button",
                JSONObject().put("action", args.optString("action", "back").ifBlank { "back" })
            )
            "tap_element" -> phoneAgentExecutor.executeTool("tap_screen_element", args)
            "type_text" -> phoneAgentExecutor.executeTool("type_text_on_screen", args)
            "capture_screen_context" -> phoneAgentExecutor.executeTool("analyze_screen_vision", args)
            "open_app" -> handleVerifiedOpenApp(args.optString("app_name", ""), record)
            "play_music", "play_next_result" -> {
                val res = if (name == "play_next_result") {
                    handlePlayNextResult(args.optString("new_query", ""))
                } else {
                    phoneAgentExecutor.executeTool(name, args)
                }
                historyStore.getPlaybackContext()?.let { pb ->
                    if (record.targetApp.isBlank()) record.targetApp = pb.targetAppLabel
                    if (record.targetPackage.isBlank()) record.targetPackage = pb.targetPackage
                }
                res
            }
            else -> phoneAgentExecutor.executeTool(name, args)
        }

        val finalStatus = classifyFinalStatus(actionResult)
        record.status = finalStatus
        record.currentStep = if (finalStatus == CommandStatus.SUCCESS) "Verified & completed" else finalStatus.name
        record.result = actionResult.toolResponse.take(360)
        if (record.verificationStatus == "UNVERIFIED") {
            record.verificationStatus = when (finalStatus) {
                CommandStatus.SUCCESS -> "VERIFIED"
                CommandStatus.NEEDS_PERMISSION -> "NEEDS_PERMISSION"
                CommandStatus.NEEDS_CONFIRMATION -> "NEEDS_CONFIRMATION"
                else -> "FAILED_OR_UNVERIFIED"
            }
        }
        val lastIdx = record.steps.lastIndex
        if (lastIdx >= 0) {
            record.steps[lastIdx] = record.steps[lastIdx].copy(status = finalStatus, detail = actionResult.badgeText)
        }
        PipelineMetricsTracker.recordStageLatency("tool_exec", System.currentTimeMillis() - startMs)
        publish(record)
        return actionResult
    }

    private fun handleVerifiedOpenApp(appName: String, record: CommandRecord): AgentActionResult {
        val launched = phoneAgentExecutor.executeTool("open_app", JSONObject().put("app_name", appName))
        if (!launched.success) {
            record.verificationStatus = "LAUNCH_FAILED"
            return launched
        }

        val pkgMatch = Regex("""\(([a-zA-Z0-9._]+)\)""").find(launched.toolResponse)?.groupValues?.getOrNull(1).orEmpty()
        if (record.targetPackage.isBlank() && pkgMatch.isNotBlank()) {
            record.targetPackage = pkgMatch
        }
        record.status = CommandStatus.VERIFYING
        record.currentStep = "Verifying $appName in foreground"
        record.steps.add(CommandStep("Verify foreground", pkgMatch.ifBlank { appName }, CommandStatus.VERIFYING))
        publish(record)

        if (pkgMatch.isBlank()) {
            record.verificationStatus = "LAUNCHED_PACKAGE_UNKNOWN"
            return launched
        }

        val verification = executionVerifier.verifyAppForegrounded(pkgMatch, appName)
        record.verificationStatus = verification.statusCode
        return when (verification.statusCode) {
            "VERIFIED_FOREGROUND" -> AgentActionResult(
                success = true,
                orbNodeKey = "APPS",
                badgeText = "Opened $appName",
                toolResponse = "${verification.detail} Call read_screen if you need to inspect elements inside $appName."
            )
            "UNVERIFIED_NO_ACCESSIBILITY" -> AgentActionResult(
                success = true,
                orbNodeKey = "APPS",
                badgeText = "Launched $appName",
                toolResponse = "Launch intent sent for $appName ($pkgMatch). ${verification.detail}"
            )
            else -> AgentActionResult(
                success = false,
                orbNodeKey = "APPS",
                badgeText = "Not foregrounded",
                toolResponse = "${verification.detail} Tell the user honestly and offer to retry."
            )
        }
    }

    private fun handleSearchScreen(query: String): AgentActionResult {
        val svc = YueAccessibilityService.instance
            ?: return AgentActionResult(
                success = false,
                orbNodeKey = "APPS",
                badgeText = "Accessibility Off",
                toolResponse = "NEED_ACCESSIBILITY: Screen Control Accessibility service is not active, so I cannot search inside the current screen."
            )
        val before = svc.inspectScreenSummary()
        YueAccessibilityService.notifyStep("Searching: $query")
        val (ok, msg) = svc.searchInForegroundApp(query)
        if (!ok) {
            return AgentActionResult(false, "APPS", "Search failed", msg)
        }
        android.os.SystemClock.sleep(850L)
        val after = svc.inspectScreenSummary()
        val uiCheck = executionVerifier.verifyUiChangedOrUpdated(before, after, "search_screen")
        return AgentActionResult(
            success = true,
            orbNodeKey = "APPS",
            badgeText = "Searched: ${query.take(18)}",
            toolResponse = "$msg [${uiCheck.statusCode}]\n\nUpdated screen:\n${after.take(1800)}"
        )
    }

    private fun handleCheckAppStatus(appName: String): AgentActionResult {
        val latest = historyStore.getLatestActionableCommand()
        val effectiveName = appName.ifBlank { latest?.targetApp.orEmpty() }
        val effectivePkg = latest?.targetPackage.orEmpty()
        val statusReport = screenContextProvider.formatStatusForApp(effectiveName, effectivePkg)
        return AgentActionResult(
            success = true,
            orbNodeKey = "APPS",
            badgeText = "App status checked",
            toolResponse = statusReport
        )
    }

    private fun handlePlayNextResult(newQuery: String): AgentActionResult {
        return phoneAgentExecutor.playNextAlternative(newQuery)
    }

    private fun handleRetryLastCommand(reason: String): AgentActionResult {
        val last = historyStore.getLatestActionableCommand()
            ?: return AgentActionResult(
                false,
                "APPS",
                "Nothing to retry",
                "No recent command in history to retry. Inspecting current screen:\n" +
                    screenContextProvider.formatStatusForApp("", "")
            )

        if (last.actionName == "retry_last_command") {
            return AgentActionResult(
                false,
                "APPS",
                "No actionable cmd",
                screenContextProvider.formatStatusForApp("", "")
            )
        }

        val parsedArgs = try {
            JSONObject(last.argsJson)
        } catch (_: Exception) {
            JSONObject()
        }

        // If the previous command was open_app or play_music and the user says "abhi nahi khula",
        // check current foreground first; if already foregrounded during play_music, tap result again!
        if (last.actionName == "play_music") {
            val acc = YueAccessibilityService.instance
            val playbackCtx = historyStore.getPlaybackContext()
            val fgPkg = acc?.getForegroundPackage().orEmpty()
            if (acc != null && playbackCtx != null && fgPkg.equals(playbackCtx.targetPackage, ignoreCase = true)) {
                val (clicked, tapMsg) = acc.clickMusicSearchResult(
                    songTitle = playbackCtx.title.ifBlank { playbackCtx.query },
                    artist = playbackCtx.artist,
                    expectedPackage = playbackCtx.targetPackage,
                    resultIndex = playbackCtx.selectedIndex
                )
                if (clicked) {
                    return AgentActionResult(
                        true,
                        "APPS",
                        "Retried tap",
                        "App was open in foreground; retried tapping result: $tapMsg. (${reason.ifBlank { "retry" }})"
                    )
                }
            }
        }
        return execute(last.actionName, parsedArgs)
    }

    private fun handleGetCommandHistory(): AgentActionResult {
        val block = historyStore.buildLiveContextBlock().ifBlank { "No commands executed yet." }
        return AgentActionResult(true, "BRAIN", "Command history", block)
    }

    private fun buildIntentSummary(name: String, args: JSONObject): String {
        val target = args.optString("app_name", args.optString("query", args.optString("target", "")))
        return if (target.isNotBlank()) "$name($target)" else name
    }

    private fun classifyFinalStatus(res: AgentActionResult): CommandStatus {
        val msg = res.toolResponse.lowercase(Locale.US)
        return when {
            res.success -> CommandStatus.SUCCESS
            msg.contains("declined") || msg.contains("confirmation") -> CommandStatus.NEEDS_CONFIRMATION
            msg.contains("permission") || msg.contains("accessibility") || msg.contains("re-authorize") ->
                CommandStatus.NEEDS_PERMISSION
            else -> CommandStatus.FAILED
        }
    }

    private fun publish(record: CommandRecord) {
        historyStore.record(record)
        onCommandUpdated?.invoke(record)
    }
}
