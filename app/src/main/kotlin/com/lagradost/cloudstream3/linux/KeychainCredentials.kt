package com.lagradost.cloudstream3.linux

import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/** macOS Keychain-backed storage for OAuth credentials. */
internal object KeychainCredentials {
    private const val SERVICE = "com.aman.roarstream.google-drive"
    val available: Boolean get() = System.getProperty("os.name").startsWith("Mac", ignoreCase = true)

    fun read(name: String): String? {
        if (!available) return null
        val result = runSecurity(listOf("find-generic-password", "-s", SERVICE, "-a", name, "-w"))
        if (result.first != 0) return null
        return result.second.trimEnd('\r', '\n').takeIf { it.isNotEmpty() }
    }

    /** Password is supplied over stdin, never as a process argument. */
    fun write(name: String, value: String) {
        check(available) { "macOS Keychain is unavailable" }
        val process = ProcessBuilder("/usr/bin/security", "add-generic-password", "-U", "-s", SERVICE, "-a", name, "-w")
            .redirectErrorStream(true).start()
        process.outputStream.bufferedWriter(Charsets.UTF_8).use { it.write(value); it.newLine() }
        if (!process.waitFor(15, TimeUnit.SECONDS)) { process.destroyForcibly(); error("Timed out while saving a credential to macOS Keychain") }
        val output = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        check(process.exitValue() == 0) { "macOS Keychain couldn't save the credential: ${output.trim()}" }
    }

    fun delete(name: String) {
        if (!available) return
        val result = runSecurity(listOf("delete-generic-password", "-s", SERVICE, "-a", name))
        check(result.first == 0 || result.second.contains("could not be found", true)) { "macOS Keychain couldn't remove a credential" }
    }

    private fun runSecurity(arguments: List<String>): Pair<Int, String> {
        val process = ProcessBuilder(listOf("/usr/bin/security") + arguments).redirectErrorStream(true).start()
        val output = ByteArrayOutputStream()
        val reader = Thread { process.inputStream.use { it.copyTo(output) } }.apply { isDaemon = true; start() }
        if (!process.waitFor(10, TimeUnit.SECONDS)) { process.destroyForcibly(); error("Timed out while accessing macOS Keychain") }
        reader.join(1000)
        return process.exitValue() to output.toString(Charsets.UTF_8)
    }
}
