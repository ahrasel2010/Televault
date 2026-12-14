package app.televault.core

/**
 * Removes secrets from anything that might end up in diagnostics/logs/screenshots.
 * Diagnostics must never contain: api_hash, OTP codes, 2FA password, full phone number.
 */
object Redactor {
    // 32-char hex looks like an api_hash.
    private val hex32 = Regex("\\b[0-9a-fA-F]{32}\\b")
    // International phone numbers (must start with +) and Bangladeshi mobile numbers.
    // Deliberately NOT generic long digit runs: diagnostics must keep byte counts
    // and message ids readable for resume/speed evidence.
    private val phone = Regex("\\+\\d[\\d\\s\\-]{7,}\\d|\\b01[3-9]\\d{8}\\b")

    fun redact(text: String): String {
        var out = hex32.replace(text, "<api_hash hidden>")
        out = phone.replace(out) { m -> maskPhone(m.value) }
        return out
    }

    fun maskPhone(raw: String): String {
        val digits = raw.filter { it.isDigit() }
        if (digits.length < 7) return "***"
        return "+" + digits.take(3) + "****" + digits.takeLast(2)
    }
}
