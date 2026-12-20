package de.moritzf.opencodewebpanel.browser

import com.google.gson.Gson
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue

internal fun nodeExecutable(): String? {
    val names = if (File.separatorChar == '\\') listOf("node.exe", "node") else listOf("node")
    return System.getenv("PATH")
        .orEmpty()
        .splitToSequence(File.pathSeparator)
        .flatMap { dir -> names.asSequence().map { File(dir, it) } }
        .firstOrNull { it.isFile && it.canExecute() }
        ?.absolutePath
}

/** Small Node fixture for script policy tests. Real page behavior runs in the browser gate. */
internal fun runJavaScript(scripts: Map<String, String?>, scenario: String) {
    scripts.forEach { (name, script) -> requireNotNull(script) { "Missing enabled script: $name" } }
    val node = nodeExecutable()
    assumeTrue("node is not on PATH", node != null)
    val directory = Files.createTempDirectory("opencode-js-behavior-")
    try {
        val source = directory.resolve("scenario.cjs")
        Files.writeString(
            source,
            "const scripts = ${Gson().toJson(scripts)};\n" +
                """
                const assert = require('node:assert/strict');
                class Storage {
                  constructor() { this.entries = new Map(); }
                  get length() { return this.entries.size; }
                  key(index) { return [...this.entries.keys()][index] ?? null; }
                  getItem(key) { return this.entries.get(key) ?? null; }
                  setItem(key, value) { this.entries.set(String(key), String(value)); }
                  removeItem(key) { this.entries.delete(key); }
                  clear() { this.entries.clear(); }
                }
                global.Storage = Storage;
                global.window = new EventTarget();
                global.document = new EventTarget();
                document.visibilityState = 'visible';
                global.localStorage = window.localStorage = new Storage();
                window.location = { origin: 'http://127.0.0.1:4096' };
                const timers = new Map();
                let timerID = 0;
                window.setTimeout = callback => { timers.set(++timerID, callback); return timerID; };
                window.clearTimeout = id => timers.delete(id);
                const flushTimers = () => { const pending = [...timers.values()]; timers.clear(); pending.forEach(fn => fn()); };
                """
                    .trimIndent() +
                "\n" +
                scenario.trimIndent(),
        )
        val output = directory.resolve("output.txt").toFile()
        val process =
            ProcessBuilder(node, source.toString())
                .redirectErrorStream(true)
                .redirectOutput(output)
                .start()
        try {
            assertTrue("JavaScript timed out", process.waitFor(15, TimeUnit.SECONDS))
            assertEquals(output.readText(), 0, process.exitValue())
        } finally {
            if (process.isAlive) {
                process.destroyForcibly()
                process.waitFor(5, TimeUnit.SECONDS)
            }
        }
    } finally {
        directory.toFile().deleteRecursively()
    }
}
