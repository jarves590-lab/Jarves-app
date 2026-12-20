package com.jarvis.assistant.memory

/**
 * Deterministic pre-write & pre-log filter ensuring secrets (passwords, PINs, OTPs,
 * payment cards, bank account numbers, API keys, private keys, or content from
 * BlockedApps / password fields / lock screen / FLAG_SECURE windows) are NEVER stored.
 */
object SecretRedactor {

    data class RedactionResult(
        val allowed: Boolean,
        val cleanedText: String,
        val blockedReason: String? = null
    )

    private val API_KEY_PATTERNS = listOf(
        Regex("""AIza[0-9A-Za-z_-]{20,}"""),
        Regex("""\bsk-[A-Za-z0-9_-]{16,}\b"""),
        Regex("""\bgh[pousr]_[A-Za-z0-9]{20,}\b"""),
        Regex("""(?i)\bbearer\s+[A-Za-z0-9._\-]{16,}"""),
        Regex("""(?i)\b(api[_ -]?key|secret[_ -]?key|access[_ -]?token|private[_ -]?key)\b\s*[:=#-]?\s*\S{8,}"""),
        Regex("""-----BEGIN [A-Z ]*PRIVATE KEY-----""")
    )

    private val PASSWORD_PIN_PATTERNS = listOf(
        Regex("""(?iu)\b(password|passcode|passwd|pwd|cvv|cvc)\b\s*(is|হলো|হল|:|=|-)?\s*\S+"""),
        Regex("""(?iu)(পাসওয়ার্ড|পাসওয়ার্ড|গোপন\s*পিন|পিন\s*কোড|পিন\s*নম্বর)\s*(হলো|হল|:|=|-)?\s*\S+"""),
        Regex("""(?iu)\b(my\s+pin|atm\s+pin|bkash\s+pin|nagad\s+pin|rocket\s+pin|card\s+pin|upi\s+pin|phone\s+pin|lock\s+pin|pin\s+code|pin\s+number|pin\s+is)\b\s*[:=#-]?\s*\d{3,10}""")
    )

    private val OTP_PATTERNS = listOf(
        Regex("""(?iu)\b(otp|one[- ]time[- ]password|verification\s+code|security\s+code|auth\s+code|2fa\s+code|totp)\b[^\n]{0,24}\b\d{4,8}\b"""),
        Regex("""(?iu)\b\d{4,8}\b[^\n]{0,24}\b(otp|verification\s+code|is\s+your\s+code)\b"""),
        Regex("""(?iu)(ওটিপি|ভেরিফিকেশন\s*কোড)[^\n]{0,24}[0-9০-৯]{4,8}""")
    )

    private val BANK_AND_ID_PATTERNS = listOf(
        Regex("""(?iu)\b(bank\s*account|account\s*number|a/c\s*no|routing\s*number|iban|swift\s*code|aadhaar|ssn)\b\s*[:=#-]?\s*[A-Z0-9 -]{8,30}"""),
        Regex("""(?iu)(ব্যাংক\s*অ্যাকাউন্ট|হিসাব\s*নম্বর)\s*[:=#-]?\s*[0-9০-৯ -]{8,24}"""),
        Regex("""\b[A-Z]{2}\d{2}[A-Z0-9]{12,30}\b""")
    )

    /**
     * Inspects candidate memory text. Rejects outright (`allowed = false`) if any secret
     * pattern or blocked-screen flag is present so secrets never enter persistent storage.
     */
    fun inspectForMemoryWrite(
        rawText: String,
        fromRestrictedScreen: Boolean = false
    ): RedactionResult {
        if (fromRestrictedScreen) {
            return RedactionResult(false, "", "restricted_screen_source")
        }
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) {
            return RedactionResult(false, "", "empty_content")
        }
        val normalizedDigits = normalizeBengaliDigits(trimmed)

        if (API_KEY_PATTERNS.any { it.containsMatchIn(normalizedDigits) }) {
            return RedactionResult(false, "", "secret_api_key")
        }
        if (PASSWORD_PIN_PATTERNS.any { it.containsMatchIn(normalizedDigits) }) {
            return RedactionResult(false, "", "secret_password_or_pin")
        }
        if (OTP_PATTERNS.any { it.containsMatchIn(normalizedDigits) }) {
            return RedactionResult(false, "", "secret_otp_code")
        }
        if (containsLuhnCardNumber(normalizedDigits)) {
            return RedactionResult(false, "", "secret_payment_card")
        }
        if (BANK_AND_ID_PATTERNS.any { it.containsMatchIn(normalizedDigits) }) {
            return RedactionResult(false, "", "secret_bank_or_id")
        }
        return RedactionResult(true, trimmed, null)
    }

    /**
     * Scrubs sensitive patterns out of diagnostic log strings while preserving safe structure.
     */
    fun scrubForLog(rawText: String): String {
        var out = normalizeBengaliDigits(rawText)
        for (rx in API_KEY_PATTERNS) out = rx.replace(out, "[REDACTED_KEY]")
        for (rx in PASSWORD_PIN_PATTERNS) out = rx.replace(out, "[REDACTED_CREDENTIAL]")
        for (rx in OTP_PATTERNS) out = rx.replace(out, "[REDACTED_OTP]")
        for (rx in BANK_AND_ID_PATTERNS) out = rx.replace(out, "[REDACTED_ACCOUNT]")
        val cardCandidates = Regex("""[\d\s-]{13,25}""").findAll(out).toList()
        for (m in cardCandidates) {
            val digits = m.value.filter { it.isDigit() }
            if (digits.length in 13..19 && passesLuhn(digits)) {
                out = out.replace(m.value, "[REDACTED_CARD]")
            }
        }
        return out
    }

    private fun normalizeBengaliDigits(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            if (ch in '০'..'৯') {
                sb.append(('0'.code + (ch.code - '০'.code)).toChar())
            } else {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun containsLuhnCardNumber(input: String): Boolean {
        val candidates = Regex("""[\d\s-]{13,25}""").findAll(input)
        for (match in candidates) {
            // Skip E.164 international phone numbers immediately preceded by '+' (e.g. +8801711001100).
            val startIdx = match.range.first
            if (startIdx > 0 && input[startIdx - 1] == '+') continue
            val digits = match.value.filter { it.isDigit() }
            if (digits.startsWith("8801") && digits.length == 13) continue
            if (digits.length in 13..19 && passesLuhn(digits)) {
                return true
            }
        }
        return false
    }

    private fun passesLuhn(digits: String): Boolean {
        var sum = 0
        var alternate = false
        for (i in digits.length - 1 downTo 0) {
            var n = digits[i] - '0'
            if (alternate) {
                n *= 2
                if (n > 9) n -= 9
            }
            sum += n
            alternate = !alternate
        }
        return sum % 10 == 0
    }
}
