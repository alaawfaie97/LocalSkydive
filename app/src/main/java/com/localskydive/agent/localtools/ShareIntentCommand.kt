package com.localskydive.agent.localtools

/**
 * Share to LocalSkydive (`ACTION_SEND` · `text/plain`) — pure JVM-testable logic.
 *
 * Any text or link shared from another app opens LocalSkydive and places the normalized
 * text into the command input field ready to review or edit — **never auto-executed**.
 * Shared text is treated as untrusted input and goes through the exact same pipeline
 * (`SafetyGuard` · prompt-injection sanitizer) when the user taps Run.
 */
object ShareIntentCommand {

    // Intent constants inlined so JVM unit tests don't touch android.jar stubs.
    const val ACTION_SEND = "android.intent.action.SEND"
    const val MIME_TEXT_PLAIN = "text/plain"
    const val MAX_COMMAND_LENGTH = 8000
    const val MAX_LINK_LENGTH = 2048

    data class SharedCommand(
        val text: String,
        val truncated: Boolean,
        val linkOnly: Boolean,
        val subjectIncluded: Boolean
    )

    private val LINK_ONLY = Regex("""^(?:https?://|www\.)\S+$""", RegexOption.IGNORE_CASE)

    /** Accepts only single plain-text share intents (`ACTION_SEND` + `text/plain`). */
    fun isValidShareRequest(action: String?, type: String?): Boolean =
        action == ACTION_SEND && type == MIME_TEXT_PLAIN

    /**
     * Normalizes text: strips ISO control characters and hidden bidi/zero-width marks,
     * and collapses all whitespace/newlines/tabs into single spaces with trimmed edges.
     */
    fun normalize(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        val out = StringBuilder(raw.length)
        var pendingSpace = false
        var i = 0
        while (i < raw.length) {
            val cp = raw.codePointAt(i)
            i += Character.charCount(cp)
            when {
                Character.isWhitespace(cp) || Character.isSpaceChar(cp) || isStrippedControl(cp) -> {
                    if (out.isNotEmpty()) pendingSpace = true
                }
                else -> {
                    if (pendingSpace) {
                        out.append(' ')
                        pendingSpace = false
                    }
                    out.appendCodePoint(cp)
                }
            }
        }
        return out.toString()
    }

    private fun isStrippedControl(cp: Int): Boolean {
        if (Character.isISOControl(cp)) return true
        return cp == 0x200B || cp == 0xFEFF ||
            cp == 0x200E || cp == 0x200F || cp == 0x061C ||
            cp in 0x202A..0x202E || cp in 0x2066..0x2069
    }

    /**
     * Builds a ready command from `EXTRA_TEXT` and optional `EXTRA_SUBJECT`, or `null` if blank.
     * Prepends subject before body unless both are identical.
     */
    fun build(text: String?, subject: String? = null): SharedCommand? {
        val body = normalize(text)
        val title = normalize(subject)
        val combined = when {
            title.isEmpty() -> body
            body.isEmpty() -> title
            title == body -> title
            else -> "$title $body"
        }
        if (combined.isEmpty()) return null
        val (cut, truncated) = truncate(combined)
        if (cut.isEmpty()) return null
        return SharedCommand(
            text = cut,
            truncated = truncated,
            linkOnly = isLinkOnly(cut),
            subjectIncluded = title.isNotEmpty()
        )
    }

    /** Truncates at [max] without splitting a UTF-16 surrogate pair (emoji). */
    fun truncate(command: String, max: Int = MAX_COMMAND_LENGTH): Pair<String, Boolean> {
        if (max <= 0) return "" to command.isNotEmpty()
        if (command.length <= max) return command to false
        var end = max
        if (end > 0 && Character.isHighSurrogate(command[end - 1]) &&
            end < command.length && Character.isLowSurrogate(command[end])
        ) {
            end -= 1
        }
        return command.substring(0, end).trimEnd() to true
    }

    /** True when the shared text is a single `http(s)://` or `www.` URL with no surrounding words. */
    fun isLinkOnly(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.length !in 1..MAX_LINK_LENGTH) return false
        if (trimmed.any { it.isWhitespace() }) return false
        return LINK_ONLY.matches(trimmed)
    }
}
