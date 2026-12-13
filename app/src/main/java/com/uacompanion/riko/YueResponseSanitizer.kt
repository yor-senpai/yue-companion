package com.uacompanion.riko

/**
 * Cleans accidental leaked tool-syntax blocks, legacy persona catchphrases ("senpai"),
 * and slips from first-person masculine Hindi forms into Yue's feminine voice before display.
 */
object YueResponseSanitizer {

    private val TOOL_LEAK_REGEX = Regex(
        """`[a-z_]+`\s*tool\s*query\s*:[^\n]*""",
        RegexOption.IGNORE_CASE
    )
    private val CODE_FENCE_TOOL_REGEX = Regex(
        """```(?:tool_code|json)?\s*[\s\S]*?```""",
        RegexOption.IGNORE_CASE
    )
    private val SENPAI_REGEX = Regex("""\bsenpai\b[,.!?]*""", RegexOption.IGNORE_CASE)

    // First-person self-reference masculine -> feminine Hindi replacements (safe context)
    private val FEMININE_FIXUPS = listOf(
        Regex("""\braha\s+(hoo?n|hu)\b""", RegexOption.IGNORE_CASE) to "rahi $1",
        Regex("""\bsakta\s+(hoo?n|hu)\b""", RegexOption.IGNORE_CASE) to "sakti $1",
        Regex("""\bkarta\s+(hoo?n|hu)\b""", RegexOption.IGNORE_CASE) to "karti $1",
        Regex("""\bgaya\s+(hoo?n|hu)\b""", RegexOption.IGNORE_CASE) to "gayi $1",
        Regex("""\bmain\s+karunga\b""", RegexOption.IGNORE_CASE) to "main karungi",
        Regex("""\bmain\s+dekh\s+lunga\b""", RegexOption.IGNORE_CASE) to "main dekh lungi",
        Regex("""\bmain\s+bata\s+dunga\b""", RegexOption.IGNORE_CASE) to "main bata dungi",
        Regex("""\bmain\s+samajh\s+gaya\b""", RegexOption.IGNORE_CASE) to "main samajh gayi",
        Regex("""\bkar\s+dunga\b""", RegexOption.IGNORE_CASE) to "kar dungi",
        Regex("""\bdekh\s+lunga\b""", RegexOption.IGNORE_CASE) to "dekh lungi"
    )

    fun enforceFeminineHinglishGrammar(text: String): String {
        var out = text
        for ((pattern, replacement) in FEMININE_FIXUPS) {
            out = pattern.replace(out, replacement)
        }
        return out
    }

    fun sanitizeOutputText(raw: String, userFirstName: String = ""): String {
        if (raw.isBlank()) return ""
        val replacementName = userFirstName.trim().ifBlank { "yaar" }
        var cleaned = TOOL_LEAK_REGEX.replace(raw, "")
        cleaned = CODE_FENCE_TOOL_REGEX.replace(cleaned, "")
        cleaned = SENPAI_REGEX.replace(cleaned, replacementName)
        cleaned = enforceFeminineHinglishGrammar(cleaned)
        cleaned = cleaned.replace(Regex("""[ \t]{2,}"""), " ")
            .replace(Regex("""\n{3,}"""), "\n\n")
            .trim()
        return cleaned
    }
}
