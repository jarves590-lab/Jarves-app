package com.jarvis.assistant.agent

import com.jarvis.assistant.tools.BlockedApps

/**
 * Self-healing screen classifier & safe recovery ladder.
 * Strictly escalates unrequested permissions, logins, passwords, OTP, CAPTCHA, biometrics,
 * payments, BlockedApps, storage-full, app-not-installed, and unknown states — never guesses!
 */
class RecoveryEngine(
    private val maxAttemptsPerIssue: Int = 3,
    private val maxTaskSteps: Int = 25
) {

    enum class IssueType {
        POPUP_OR_AD,
        PERMISSION_DIALOG,
        LOGIN_EXPIRED,
        CAPTCHA_OTP_BIOMETRIC,
        NETWORK_OR_ERROR_TOAST,
        SLOW_LOADING_SPINNER,
        KEYBOARD_HIDING_TARGET,
        WRONG_APP_OR_SCREEN,
        TARGET_NEEDS_SCROLL,
        APP_CRASH_OR_ANR,
        STORAGE_FULL,
        APP_NOT_INSTALLED,
        BLOCKED_OR_PAYMENT,
        UNKNOWN
    }

    enum class RecoveryActionType {
        WAIT_SETTLE,
        SCROLL_TO_FIND,
        DISMISS_HARMLESS_POPUP,
        PRESS_BACK,
        RELAUNCH_APP,
        GO_HOME_AND_RETRY,
        ESCALATE_TO_USER
    }

    data class ScreenObservation(
        val currentPackage: String,
        val expectedPackage: String = "",
        val treeHash: String = "",
        val targetLabel: String = "",
        val visibleLabels: List<String> = emptyList(),
        val hasDialogOrPopup: Boolean = false,
        val hasPermissionPrompt: Boolean = false,
        val hasSpinner: Boolean = false,
        val hasErrorToast: Boolean = false,
        val keyboardOpen: Boolean = false,
        val hasPasswordNode: Boolean = false,
        val scrollableBelow: Boolean = false,
        val scrollableAbove: Boolean = false
    )

    data class RecoveryDecision(
        val issueType: IssueType,
        val action: RecoveryActionType,
        val dismissButtonLabel: String? = null,
        val scrollDirection: String? = null,
        val escalationMessage: String? = null,
        val attemptNumber: Int = 1
    )

    private val issueAttempts = HashMap<IssueType, Int>()
    private val triedStates = HashSet<String>()
    private var totalSteps = 0

    fun reset() {
        issueAttempts.clear()
        triedStates.clear()
        totalSteps = 0
    }

    fun diagnoseIssue(obs: ScreenObservation): IssueType {
        val joined = obs.visibleLabels.joinToString(" | ") { it.lowercase().trim() }

        // 1) Hard security & privacy boundaries checked FIRST so they always escalate.
        if (BlockedApps.isBlockedAppOrPackage(obs.currentPackage, "") ||
            SAFE_PAYMENT_BOUNDARIES.any { joined.contains(it) }
        ) {
            return IssueType.BLOCKED_OR_PAYMENT
        }

        if (CAPTCHA_OTP_BIO_CUES.any { joined.contains(it) }) {
            return IssueType.CAPTCHA_OTP_BIOMETRIC
        }

        if (obs.hasPasswordNode || LOGIN_EXPIRED_CUES.any { joined.contains(it) }) {
            return IssueType.LOGIN_EXPIRED
        }

        if (obs.hasPermissionPrompt ||
            obs.currentPackage.contains("permissioncontroller", ignoreCase = true) ||
            (joined.contains("allow ") && (joined.contains("to access") || joined.contains("while using the app")))
        ) {
            return IssueType.PERMISSION_DIALOG
        }

        if (STORAGE_FULL_CUES.any { joined.contains(it) }) {
            return IssueType.STORAGE_FULL
        }

        if (APP_NOT_INSTALLED_CUES.any { joined.contains(it) }) {
            return IssueType.APP_NOT_INSTALLED
        }

        // 2) Recoverable operational issues.
        if (CRASH_ANR_CUES.any { joined.contains(it) }) {
            return IssueType.APP_CRASH_OR_ANR
        }

        if (obs.hasErrorToast || NETWORK_ERROR_CUES.any { joined.contains(it) }) {
            return IssueType.NETWORK_OR_ERROR_TOAST
        }

        if (findHarmlessDismissLabel(obs.visibleLabels) != null &&
            (obs.hasDialogOrPopup || POPUP_CONTEXT_CUES.any { joined.contains(it) })
        ) {
            return IssueType.POPUP_OR_AD
        }

        if (obs.hasSpinner || LOADING_CUES.any { joined == it || joined.contains("$it...") }) {
            return IssueType.SLOW_LOADING_SPINNER
        }

        if (obs.expectedPackage.isNotBlank() &&
            obs.currentPackage.isNotBlank() &&
            !obs.currentPackage.equals(obs.expectedPackage, ignoreCase = true)
        ) {
            return IssueType.WRONG_APP_OR_SCREEN
        }

        if (obs.keyboardOpen && obs.targetLabel.isNotBlank() &&
            obs.visibleLabels.none { it.equals(obs.targetLabel, ignoreCase = true) }
        ) {
            return IssueType.KEYBOARD_HIDING_TARGET
        }

        if (obs.targetLabel.isNotBlank() &&
            obs.visibleLabels.none { it.contains(obs.targetLabel, ignoreCase = true) } &&
            (obs.scrollableBelow || obs.scrollableAbove)
        ) {
            return IssueType.TARGET_NEEDS_SCROLL
        }

        return IssueType.UNKNOWN
    }

    /**
     * Selects the safest next recovery action on the ladder, enforcing budgets and loop prevention.
     */
    fun planNextStep(obs: ScreenObservation): RecoveryDecision {
        totalSteps++
        val issue = diagnoseIssue(obs)

        if (totalSteps > maxTaskSteps) {
            return escalate(issue, "Task reached the 25-step safety limit. Tell the user what happened and ask how to proceed.")
        }

        // Hard boundaries: NEVER auto-solve, 100% escalate to user.
        when (issue) {
            IssueType.BLOCKED_OR_PAYMENT ->
                return escalate(issue, "Blocked banking/payment/credential screen reached. Ask the user to complete this step themselves.")
            IssueType.CAPTCHA_OTP_BIOMETRIC ->
                return escalate(issue, "CAPTCHA, OTP, or biometric verification required. Ask the user to verify directly on screen.")
            IssueType.LOGIN_EXPIRED ->
                return escalate(issue, "App requires sign-in or password entry. Ask the user to sign in themselves.")
            IssueType.PERMISSION_DIALOG ->
                return escalate(issue, "System permission prompt appeared. Ask the user before granting any permission.")
            IssueType.STORAGE_FULL ->
                return escalate(issue, "Device storage is full. Inform the user to free storage space.")
            IssueType.APP_NOT_INSTALLED ->
                return escalate(issue, "Target app is not installed on this device. Inform the user.")
            IssueType.UNKNOWN ->
                return escalate(issue, "Unrecognized screen state. Stop and ask the user instead of guessing.")
            else -> Unit
        }

        val attempt = (issueAttempts[issue] ?: 0) + 1
        issueAttempts[issue] = attempt
        if (attempt > maxAttemptsPerIssue) {
            return escalate(issue, "Tried $maxAttemptsPerIssue recovery steps for ${issue.name.lowercase()} without resolving it. Escalating to user.")
        }

        val candidate = chooseLadderRung(issue, obs, attempt)
        val loopKey = "${issue.name}:${obs.treeHash}:${candidate.action.name}:${candidate.scrollDirection.orEmpty()}"
        if (!triedStates.add(loopKey)) {
            // Loop detected on identical screen hash -> step up ladder or escalate cleanly!
            val fallback = chooseFallbackRung(issue, obs, attempt)
            val fallbackKey = "${issue.name}:${obs.treeHash}:${fallback.action.name}"
            if (fallback.action == RecoveryActionType.ESCALATE_TO_USER || !triedStates.add(fallbackKey)) {
                return escalate(issue, "Detected a recovery loop on ${issue.name.lowercase()}. Stopping safely and informing the user.")
            }
            return fallback
        }
        return candidate
    }

    private fun chooseLadderRung(
        issue: IssueType,
        obs: ScreenObservation,
        attempt: Int
    ): RecoveryDecision {
        return when (issue) {
            IssueType.SLOW_LOADING_SPINNER ->
                if (attempt <= 2) RecoveryDecision(issue, RecoveryActionType.WAIT_SETTLE, attemptNumber = attempt)
                else escalate(issue, "Screen is still loading after waiting. Inform the user.")

            IssueType.POPUP_OR_AD -> {
                val btn = findHarmlessDismissLabel(obs.visibleLabels)
                if (btn != null && attempt == 1) {
                    RecoveryDecision(issue, RecoveryActionType.DISMISS_HARMLESS_POPUP, dismissButtonLabel = btn, attemptNumber = attempt)
                } else {
                    RecoveryDecision(issue, RecoveryActionType.PRESS_BACK, attemptNumber = attempt)
                }
            }

            IssueType.KEYBOARD_HIDING_TARGET ->
                if (attempt == 1) RecoveryDecision(issue, RecoveryActionType.PRESS_BACK, attemptNumber = attempt)
                else if (obs.scrollableBelow) RecoveryDecision(issue, RecoveryActionType.SCROLL_TO_FIND, scrollDirection = "down", attemptNumber = attempt)
                else escalate(issue, "Target remains hidden behind keyboard.")

            IssueType.TARGET_NEEDS_SCROLL -> {
                val dir = if (obs.scrollableBelow && attempt <= 2) "down" else if (obs.scrollableAbove) "up" else "down"
                RecoveryDecision(issue, RecoveryActionType.SCROLL_TO_FIND, scrollDirection = dir, attemptNumber = attempt)
            }

            IssueType.WRONG_APP_OR_SCREEN ->
                when (attempt) {
                    1 -> RecoveryDecision(issue, RecoveryActionType.PRESS_BACK, attemptNumber = attempt)
                    2 -> RecoveryDecision(issue, RecoveryActionType.RELAUNCH_APP, attemptNumber = attempt)
                    else -> RecoveryDecision(issue, RecoveryActionType.GO_HOME_AND_RETRY, attemptNumber = attempt)
                }

            IssueType.APP_CRASH_OR_ANR -> {
                val closeBtn = obs.visibleLabels.firstOrNull {
                    it.equals("Close app", ignoreCase = true) || it.equals("Wait", ignoreCase = true)
                }
                if (closeBtn != null && attempt == 1) {
                    RecoveryDecision(issue, RecoveryActionType.DISMISS_HARMLESS_POPUP, dismissButtonLabel = closeBtn, attemptNumber = attempt)
                } else {
                    RecoveryDecision(issue, RecoveryActionType.RELAUNCH_APP, attemptNumber = attempt)
                }
            }

            IssueType.NETWORK_OR_ERROR_TOAST ->
                if (attempt == 1) RecoveryDecision(issue, RecoveryActionType.WAIT_SETTLE, attemptNumber = attempt)
                else escalate(issue, "Network or connection error persists. Ask the user to check Wi-Fi or mobile data.")

            else -> escalate(issue, "Cannot safely auto-recover ${issue.name.lowercase()}.")
        }
    }

    private fun chooseFallbackRung(
        issue: IssueType,
        obs: ScreenObservation,
        attempt: Int
    ): RecoveryDecision {
        return when (issue) {
            IssueType.POPUP_OR_AD -> RecoveryDecision(issue, RecoveryActionType.PRESS_BACK, attemptNumber = attempt)
            IssueType.WRONG_APP_OR_SCREEN -> RecoveryDecision(issue, RecoveryActionType.RELAUNCH_APP, attemptNumber = attempt)
            IssueType.TARGET_NEEDS_SCROLL ->
                if (obs.scrollableAbove) RecoveryDecision(issue, RecoveryActionType.SCROLL_TO_FIND, scrollDirection = "up", attemptNumber = attempt)
                else escalate(issue, "Target '${obs.targetLabel}' not found after scrolling.")
            else -> escalate(issue, "Recovery step made no screen progress.")
        }
    }

    private fun escalate(issue: IssueType, message: String): RecoveryDecision {
        return RecoveryDecision(
            issueType = issue,
            action = RecoveryActionType.ESCALATE_TO_USER,
            escalationMessage = message
        )
    }

    companion object {
        private val HARMLESS_DISMISS_LABELS = setOf(
            "not now", "later", "maybe later", "no thanks", "no, thanks",
            "skip", "skip ad", "close ad", "dismiss", "got it", "পরে", "এখন না"
        )

        private val POPUP_CONTEXT_CUES = listOf(
            "rate us", "enjoying", "special offer", "upgrade", "update available",
            "turn on notifications", "advertisement", "sponsored", "whats new", "what's new"
        )

        private val CAPTCHA_OTP_BIO_CUES = listOf(
            "captcha", "verify you are human", "i'm not a robot", "im not a robot",
            "cloudflare", "turnstile", "hcaptcha", "recaptcha",
            "enter otp", "one-time password", "verification code", "6-digit code",
            "touch the fingerprint", "fingerprint sensor", "biometric", "face unlock"
        )

        private val LOGIN_EXPIRED_CUES = listOf(
            "session expired", "sign in to continue", "log in to continue",
            "please log in", "enter your password", "re-enter password"
        )

        private val SAFE_PAYMENT_BOUNDARIES = listOf(
            "confirm payment", "enter upi pin", "enter bkash pin", "enter nagad pin",
            "card cvv", "authorize payment", "complete purchase"
        )

        private val STORAGE_FULL_CUES = listOf(
            "storage full", "not enough storage", "insufficient storage", "disk full", "out of space"
        )

        private val APP_NOT_INSTALLED_CUES = listOf(
            "app not installed", "isn't installed", "application is not installed"
        )

        private val CRASH_ANR_CUES = listOf(
            "keeps stopping", "isn't responding", "has stopped"
        )

        private val NETWORK_ERROR_CUES = listOf(
            "no internet", "you're offline", "you are offline", "network error", "connection timed out"
        )

        private val LOADING_CUES = listOf(
            "loading", "please wait", "connecting"
        )

        fun findHarmlessDismissLabel(visibleLabels: List<String>): String? {
            return visibleLabels.firstOrNull { raw ->
                val clean = raw.trim().lowercase()
                clean in HARMLESS_DISMISS_LABELS && !BlockedApps.isRiskyTapLabel(raw)
            }
        }
    }
}
