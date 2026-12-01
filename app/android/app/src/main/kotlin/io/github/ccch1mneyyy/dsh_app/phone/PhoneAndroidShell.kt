package io.github.ccch1mneyyy.dsh_app.phone

/** Executes through the native backend with the requested identity subject to its authorization. */
fun interface PhoneShellExecutor {
    fun execute(ownerId: Long, command: String, timeoutMs: Long, identity: String?, stillWanted: () -> Boolean,
                confirm: (String, Int) -> Decision): Map<String, Any?>
}

/** A separate grant: UI app/task waivers deliberately have no effect here. */
object PhoneAndroidShell {
    const val MAX_COMMAND_BYTES = 2048
    const val DEFAULT_TIMEOUT_MS = 30_000L
    const val MAX_TIMEOUT_MS = 60_000L

    /** 本轮允许 key for shell commands (they have no target app). */
    const val GRANT = "android-shell"
    sealed interface Input
    data class Request(val command: String, val timeoutMs: Long, val identity: String? = null) : Input
    data class Rejected(val field: String, val reason: String) : Input {
        fun receipt(): Map<String, Any?> = failure("invalidArguments") + mapOf(
            "rejectedStage" to "arguments", "field" to field, "reason" to reason,
        )
    }

    fun parse(args: Args): Input {
        if (!args.onlyKeys("command", "timeout_ms", "identity")) return Rejected("arguments", "unknownKey")
        if (!args.provided("command")) return Rejected("command", "required")
        val command = args.strictText("command") ?: return Rejected("command", "expectedString")
        if (command.isBlank()) return Rejected("command", "blank")
        if (command.toByteArray(Charsets.UTF_8).size > MAX_COMMAND_BYTES) return Rejected("command", "tooLong")
        if (command.any {
            (it.code < 32 && it !in "\n\r\t") || it.code in 0x7f..0x9f ||
                it.code == 0x061c || it.code in 0x200e..0x200f || it.code in 0x202a..0x202e || it.code in 0x2066..0x2069
        }) return Rejected("command", "forbiddenCharacter")
        val timeout = if (args.provided("timeout_ms")) {
            args.strictInt("timeout_ms")?.toLong() ?: return Rejected("timeout_ms", "expectedBoundedInteger")
        } else DEFAULT_TIMEOUT_MS
        if (timeout !in 100L..MAX_TIMEOUT_MS) return Rejected("timeout_ms", "outOfRange")
        val identity = if (args.provided("identity")) {
            args.strictText("identity")?.takeIf { it == "shizuku" || it == "root" }
                ?: return Rejected("identity", "unsupportedValue")
        } else null
        return Request(command, timeout, identity)
    }

    fun failure(code: String): Map<String, Any?> = linkedMapOf(
        "started" to false, "backend" to null, "uid" to null, "exitCode" to null,
        "stdout" to "", "stderr" to "", "timedOut" to false, "cancelled" to (code == "cancelled"),
        "truncated" to false, "errorCode" to code,
    )

    /** Shell grants are per command; unavailable UI is not a user denial. */
    fun confirmationError(decision: Decision): String? = when (decision) {
        Decision.ALLOW_ONCE, Decision.ALLOW_APP_FOR_TASK -> null
        Decision.UNAVAILABLE -> "confirmationUnavailable"
        Decision.STOP -> "cancelled"
        else -> "confirmationDenied"
    }

    fun run(request: Request, owner: PhoneTasks.Owner, tasks: PhoneTasks, scope: SerialWorker.Scope,
            executor: PhoneShellExecutor?, enabled: () -> Boolean, locked: () -> Boolean,
            gate: () -> UserGate?, ui: PhoneUiText, approvalMode: () -> String = { "ask" }): Map<String, Any?> {
        fun live() = tasks.isCurrent(owner) && !tasks.isPaused && enabled() && !locked() &&
            !Thread.currentThread().isInterrupted
        // 通道未开启 / 锁屏 / 本轮已结束 refuse this one command; they never end the turn.
        if (!enabled()) return failure("disabled")
        if (locked()) return failure("locked")
        if (!tasks.isCurrent(owner) || tasks.isPaused || Thread.currentThread().isInterrupted) return failure("stopped")
        if (executor == null) return failure("unsupported")
        return executor.execute(owner.taskId, request.command, request.timeoutMs, request.identity, ::live) { backend, uid ->
            if (!live()) Decision.STOP
            else if (!(backend == "adb" && uid == 2000 || backend == "shizuku" && uid in setOf(0, 2000) || backend == "root" && uid == 0)) Decision.DENY
            else if (tasks.hasGrant(null, GRANT)) Decision.ALLOW_ONCE
            // 授权方式为「本轮自动」或「始终信任」：在 live()/backend/UID 校验通过后直接放行，不再逐条确认。
            else if (approvalMode() != "ask") Decision.ALLOW_ONCE
            else {
                val prompt = ConfirmRequest(
                    ui.get("phone_shell_confirm",
                        "执行 Android 系统命令（%1\$s，UID %2\$s）。这可能修改系统或应用数据；屏幕操作的免确认不适用：\n\n%3\$s",
                        backend, uid.toString(), request.command), // l10n:keep test default
                    appLabel = null, packageName = null, firstInApp = false, owner = owner,
                )
                val decision = scope.userWait { if (live()) gate()?.confirm(prompt) ?: Decision.UNAVAILABLE else Decision.STOP }
                if (decision == Decision.ALLOW_APP_FOR_TASK) tasks.confirmIfCurrent(owner, grant = PhoneTasks.grantKey(null, GRANT))
                if (live()) decision else Decision.STOP
            }
        }
    }
}
