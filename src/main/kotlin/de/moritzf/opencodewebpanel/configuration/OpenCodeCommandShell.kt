package de.moritzf.opencodewebpanel.configuration

/**
 * OpenCode expands arguments before looking for shell blocks. Keep only delimiter and placeholder
 * metadata in menu snapshots. Never expand, evaluate, or cache a command body.
 */
@ConsistentCopyVisibility
internal data class OpenCodeCommandShell
private constructor(
    private val bang: Boolean,
    private val backtick: Boolean,
    private val adjoiningArguments: Boolean,
    private val positional: Boolean,
) {
    fun requiresConfirmation(arguments: String): Boolean {
        if (bang && backtick) return true
        // A position can supply just the '$' of a new $ARGUMENTS reference. Early 2.x expands
        // it against the original input, so either delimiter may end up against a new neighbour.
        if (positional && '$' in arguments && ('!' in arguments || '`' in arguments)) return true
        if (bang) return '`' in arguments
        if (backtick) return '!' in arguments
        return adjoiningArguments && '!' in arguments && '`' in arguments
    }

    companion object {
        private val position = Regex("""\$[0-9]+""")
        val NONE = OpenCodeCommandShell(false, false, false, false)

        fun inspect(template: String): OpenCodeCommandShell {
            if ("!`" in template) return OpenCodeCommandShell(true, true, false, false)
            if ('$' !in template) return NONE
            // Missing positions disappear and adjacent slots can join tokens after quote removal.
            // Early CLI 2.x expands $ARGUMENTS again after positional substitution. Treat split
            // markers conservatively, without trying to reproduce each CLI's argument parser.
            val positional = position.containsMatchIn(template)
            val slots = position.replace(template, "\u0000").replace("\$ARGUMENTS", "\u0000")
            if ('\u0000' !in slots) return NONE
            // A partial literal like $ARGU followed by a position can become $ARGUMENTS.
            // Otherwise punctuation separated from a placeholder cannot form a marker.
            val splitPlaceholder = positional && '$' in slots
            return OpenCodeCommandShell(
                bang = "!\u0000" in slots || splitPlaceholder && '!' in template,
                backtick = "\u0000`" in slots || splitPlaceholder && '`' in template,
                adjoiningArguments = "\u0000\u0000" in slots || splitPlaceholder,
                positional = positional,
            )
        }
    }
}
