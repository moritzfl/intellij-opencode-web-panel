package de.moritzf.opencodewebpanel.features

import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable

/** Read plain text, never the HTML/RTF that rich clipboard owners often advertise first. */
internal object OpenCodeClipboardText {
    const val MAX_CHARS = 2_000_000

    sealed interface ReadResult {
        data class Text(val value: String) : ReadResult

        data object TooLarge : ReadResult

        data object Unavailable : ReadResult
    }

    fun supports(transferable: Transferable): Boolean = flavors(transferable).isNotEmpty()

    fun read(transferable: Transferable): String? =
        (readResult(transferable) as? ReadResult.Text)?.value

    fun readResult(transferable: Transferable): ReadResult {
        for (flavor in flavors(transferable)) {
            val result = runCatching {
                flavor.getReaderForText(transferable).use { reader ->
                    val result = StringBuilder()
                    val chunk = CharArray(8_192)
                    while (true) {
                        val count = reader.read(chunk)
                        if (count < 0) break
                        if (result.length + count > MAX_CHARS) return@use ReadResult.TooLarge
                        result.append(chunk, 0, count)
                    }
                    ReadResult.Text(result.toString())
                }
            }
                .getOrElse { ReadResult.Unavailable }
            when (result) {
                is ReadResult.TooLarge -> return result
                is ReadResult.Text -> if (result.value.isNotEmpty()) return result
                else -> {}
            }
        }
        return ReadResult.Unavailable
    }

    private fun flavors(transferable: Transferable): List<DataFlavor> = runCatching {
        transferable.transferDataFlavors
            .filter {
                it == DataFlavor.stringFlavor ||
                    (it.isFlavorTextType && it.isMimeTypeEqual("text/plain"))
            }
            .sortedBy { if (it == DataFlavor.stringFlavor) 0 else 1 }
    }
        .getOrDefault(emptyList())
}
