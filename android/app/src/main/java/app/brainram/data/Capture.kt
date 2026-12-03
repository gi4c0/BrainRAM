package app.brainram.data

/** What the composer's text means: the item text, the group it files into, a link. */
data class Capture(val text: String, val groupName: String?, val url: String?)

object CaptureParser {
    // A #tag starts at a word boundary, so "C#" or "a#b" stay plain text.
    private val TAG = Regex("""(?<![\p{L}\p{N}_#])#([\p{L}\p{N}_][\p{L}\p{N}_-]*)""")
    private val URL = Regex("""https?://[^\s<>"]+""", RegexOption.IGNORE_CASE)

    /**
     * The first #name files the item and is removed from the text; any later
     * #names stay as plain text. Shared content passes [fileByTag] = false: its
     * hashtags aren't filing commands.
     */
    fun parse(input: String, fileByTag: Boolean = true): Capture {
        val tag = if (fileByTag) TAG.find(input) else null
        val text = if (tag == null) input else input.removeRange(tag.range)
        val cleaned = text.lines().joinToString("\n") { it.replace(Regex(" {2,}"), " ").trim() }.trim()
        val url = URL.find(cleaned)?.value?.trimEnd('.', ',', ')', ';', '!', '?')
        return Capture(cleaned, tag?.groupValues?.get(1), url)
    }

    /**
     * The #prefix being typed at [cursor], for autocomplete: its start index and the
     * text after '#'. Null when the cursor isn't inside a tag.
     */
    fun tagAt(input: String, cursor: Int): Pair<Int, String>? {
        if (cursor < 0 || cursor > input.length) return null
        return TAG.findAll(input).firstOrNull { it.range.first < cursor && cursor <= it.range.last + 1 }
            ?.let { it.range.first to input.substring(it.range.first + 1, cursor) }
            ?: run {
                // A bare '#' just typed.
                val i = cursor - 1
                if (i >= 0 && input[i] == '#' && (i == 0 || !input[i - 1].isLetterOrDigit())) i to "" else null
            }
    }

    fun normalize(name: String) = name.trim().lowercase()
}
