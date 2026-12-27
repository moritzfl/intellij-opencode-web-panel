package de.moritzf.opencodewebpanel.configuration

/** Value normalization shared by persisted legacy settings and current sandbox forms/specs. */
internal object SbxSettingsValues {
    const val DEFAULT_EXECUTABLE = "sbx"
    const val DEFAULT_MEMORY = "4g"
    const val DEFAULT_CPUS = "2"

    fun parseMemory(value: String?): String? {
        val trimmed = value?.trim()?.lowercase().orEmpty()
        if (!trimmed.matches(Regex("""[1-9]\d*[gm]"""))) return null
        val amount = trimmed.dropLast(1).toLongOrNull() ?: return null
        // sbx requires at least 512 MiB. Check the byte count without multiplying untrusted input.
        return trimmed.takeIf {
            if (it.endsWith('g')) amount <= Long.MAX_VALUE.shr(30)
            else amount in 512..Long.MAX_VALUE.shr(20)
        }
    }

    fun positiveDecimal(value: String?): Int? {
        val digits = value?.trim()?.removePrefix("+") ?: return null
        if (digits.any { it !in '0'..'9' }) return null
        return digits.toIntOrNull()?.takeIf { it > 0 }
    }

    fun parseCpus(value: String?): String? {
        val parsed = positiveDecimal(value) ?: return null
        return parsed.takeIf { it in 1..32 }?.toString()
    }

    fun sanitizeMemory(value: String?): String = parseMemory(value) ?: DEFAULT_MEMORY

    fun sanitizeCpus(value: String?): String = parseCpus(value) ?: DEFAULT_CPUS

    fun normalizeLineList(text: String?): String = parseLineList(text).joinToString("\n")

    fun parseLineList(text: String?): List<String> =
        text
            .orEmpty()
            .lineSequence()
            .map(::posixPath)
            .filter { it.isNotBlank() && !it.startsWith("#") }
            .distinct()
            .toList()

    fun normalizeExtraMountText(text: String?): String =
        serializeExtraMountRows(parseExtraMountRows(text))

    fun parseExtraMountRows(text: String?): List<Pair<String, String>> {
        val rows = ArrayList<Pair<String, String>>()
        val seen = HashSet<Pair<String, String>>()
        for (rawLine in text.orEmpty().lineSequence()) {
            // A `#` starts a comment only at the start or after whitespace (`C#Proj` is a path).
            val line = COMMENT_AFTER_SPACE.replace(rawLine, "").trim()
            if (line.isBlank()) continue
            val parts = line.split('|', limit = 2).map { it.trim() }
            val host = posixPath(parts[0])
            if (host.isBlank()) continue
            val sandbox = posixPath(parts.getOrElse(1) { host }.ifBlank { host })
            val row = host to sandbox
            if (seen.add(row)) rows += row
        }
        return rows
    }

    private val COMMENT_AFTER_SPACE = Regex("(^|\\s)#.*$")

    fun serializeExtraMountRows(rows: List<Pair<String, String>>): String =
        rows
            .map { posixPath(it.first) to posixPath(it.second) }
            .filter { it.first.isNotBlank() }
            .map { (host, sandbox) ->
                if (sandbox.isBlank() || sandbox == host) host else "$host | $sandbox"
            }
            .distinct()
            .joinToString("\n")

    private fun posixPath(path: String): String = portablePathSeparators(path.trim())
}
