package de.moritzf.opencodewebpanel.configuration

import org.yaml.snakeyaml.LoaderOptions
import org.yaml.snakeyaml.Yaml
import org.yaml.snakeyaml.constructor.SafeConstructor
import org.yaml.snakeyaml.nodes.Node
import org.yaml.snakeyaml.nodes.ScalarNode
import org.yaml.snakeyaml.nodes.Tag

/**
 * One interpretation of a command for offline review, registry checks and shell confirmation. The
 * CLI can silently skip a malformed file and register a different source under the same name.
 */
internal class OpenCodeCommandMarkdown
private constructor(val template: String, val description: String?) {
    companion object {
        private val provider = Regex("[^/#]+")
        private val part = Regex("[^#]+")
        private val model = Regex("$provider/$part(?:#$part)?")
        private val taggedDescription =
            Regex("""(?:\[[^\[\]{}#'"]++\]|\{[^\[\]{}#'"]++\})\s++([^\s#?].*)""")
        private val mappingSeparator = Regex(""":(?:\s|$)""")

        fun parse(source: String): OpenCodeCommandMarkdown? {
            val text = source.removePrefix("\uFEFF")
            if (text.isBlank()) return null
            // gray-matter treats four or more dashes as ordinary Markdown. A suffix on exactly
            // three dashes selects a parser. Only the YAML forms are reviewable here.
            if (!text.startsWith("---") || text.startsWith("----"))
                return OpenCodeCommandMarkdown(text, null)
            val start = text.indexOf('\n')
            if (start < 0) return null
            when (text.substring(3, start).trim().lowercase()) {
                "",
                "yaml",
                "yml" -> Unit
                else -> return null
            }
            val end = text.indexOf("\n---", start)
            if (end < 0) return null
            val template = text.substring(end + 4)
            if (template.isBlank()) return null
            val header = text.substring(start, end) + "\n"
            if (header.lineSequence().all { it.isBlank() || it.trimStart().startsWith('#') })
                return OpenCodeCommandMarkdown(template, null)
            val plainOpener = text.startsWith("---\n") || text.startsWith("---\r\n")
            val fields = fields(header, plainOpener) ?: return null
            if ("description" in fields && fields["description"] !is String) return null
            if ("agent" in fields && fields["agent"] !is String) return null
            if ("subtask" in fields && fields["subtask"] !is Boolean) return null
            if ("subagent" in fields && fields["subagent"] !is Boolean) return null
            if ("model" in fields && !validModel(fields["model"])) return null
            return OpenCodeCommandMarkdown(template, fields["description"] as? String)
        }

        private fun validModel(value: Any?): Boolean =
            when (value) {
                is String -> model.matches(value)
                is Map<*, *> ->
                    (value["providerID"] as? String)?.matches(provider) == true &&
                        (value["model"] as? String)?.matches(part) == true &&
                        ("variant" !in value ||
                            (value["variant"] as? String)?.matches(part) == true)
                else -> false
            }

        private fun fields(header: String, plainOpener: Boolean): Map<*, *>? {
            // Keep parse errors (which can include command text) out of diagnostics.
            val options =
                LoaderOptions().apply {
                    isAllowDuplicateKeys = false
                    maxAliasesForCollections = 0
                    nestingDepthLimit = 12
                }
            fun load(text: String) = runCatching {
                Yaml(CommandConstructor(options)).load<Any?>(text) as? Map<*, *>
            }
                .getOrNull()
            load(header)?.let {
                return it
            }

            // OpenCode retries simple unquoted descriptions only for a bare opening delimiter.
            // Never repair an unclosed flow collection or an explicitly tagged document.
            if (!plainOpener) return null
            val line =
                header.lineSequence().singleOrNull { it.startsWith("description: ") } ?: return null
            val value = line.removePrefix("description: ").trim()
            when (value.firstOrNull()) {
                null,
                '#',
                '"',
                '\'' -> return null
                '[',
                '{' -> {
                    // js-yaml accepts "[Team] Review: code" as a sequence and a second key.
                    // OpenCode then skips the definition without retrying it as a string.
                    val title =
                        taggedDescription.matchEntire(value)?.groupValues?.get(1) ?: return null
                    if (mappingSeparator.containsMatchIn(title)) return null
                }
                else -> if (": " !in value) return null
            }
            return load(
                header.lineSequence().joinToString("\n") {
                    if (it == line) "description: |-\n  $value" else it
                },
            )
        }
    }

    private class CommandConstructor(options: LoaderOptions) : SafeConstructor(options) {
        override fun constructObject(node: Node): Any? {
            if (node !is ScalarNode) return super.constructObject(node)
            val value = node.value
            val bare = node.isPlain && node.endMark.index - node.startMark.index == value.length
            when (node.tag) {
                // OpenCode treats plain yes/no/on/off as strings and rejects explicit !!bool
                // for those spellings. SnakeYAML otherwise accepts even !!bool tRuE.
                Tag.BOOL ->
                    return when (value) {
                        "true",
                        "True",
                        "TRUE" -> true
                        "false",
                        "False",
                        "FALSE" -> false
                        else -> {
                            require(bare)
                            value
                        }
                    }
                // SnakeYAML stops resolving implicit numbers after 1,024 characters. OpenCode
                // still sees a number and can skip the command. Quoted strings are unambiguous.
                Tag.STR ->
                    require(!bare || value.length <= 1_024 || value.first() !in "-+.0123456789")
                // Other explicit tags can silently coerce invalid input (e.g. !!null invalid).
                else -> require(bare)
            }
            return super.constructObject(node)
        }
    }
}
