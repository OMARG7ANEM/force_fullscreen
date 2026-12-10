package com.fullstage.tablet.engine

import com.fullstage.tablet.IShellService
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.system.exitProcess

/**
 * Runs inside a Shizuku UserService process with shell (UID 2000) privileges.
 * Used exclusively for safe `wm` and `settings` windowing commands.
 */
class ShellService : IShellService.Stub() {

    override fun exec(command: String?): String {
        if (command.isNullOrBlank()) return "ERR:-1:Empty command"
        return try {
            val process = ProcessBuilder("sh", "-c", command)
                .redirectErrorStream(true)
                .start()

            val output = StringBuilder()
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                var line: String? = reader.readLine()
                while (line != null) {
                    output.appendLine(line)
                    line = reader.readLine()
                }
            }
            val exitCode = process.waitFor()
            val text = output.toString().trim()
            if (exitCode == 0) {
                "OK:$text"
            } else {
                "ERR:$exitCode:$text"
            }
        } catch (t: Throwable) {
            "ERR:-2:${t.message ?: t.javaClass.simpleName}"
        }
    }

    override fun destroy() {
        exitProcess(0)
    }
}
