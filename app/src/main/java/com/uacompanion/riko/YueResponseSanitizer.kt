package com.uacompanion.riko

/**
 * Cleans accidental leaked tool-syntax blocks, legacy persona catchphrases ("senpai"),
 * or noisy script artifacts from generated replies before displaying or speaking.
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

    fun sanitizeOutputText(raw: String, userFirstName: String = ""): String {
        if (raw.isBlank()) return ""
        val replacementName = userFirstName.trim().ifBlank { "yaar" }
        var cleaned = TOOL_LEAK_REGEX.replace(raw, "")
        cleaned = CODE_FENCE_TOOL_REGEX.replace(cleaned, "")
        cleaned = SENPAI_REGEX.replace(cleaned, replacementName)
        cleaned = cleaned.replace(Regex("""[ \t]{2,}"""), " ")
            .replace(Regex("""\n{3,}"""), "\n\n")
            .trim()
        return cleaned
    }
}
