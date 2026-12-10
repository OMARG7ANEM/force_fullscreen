package com.fullstage.tablet.engine

import android.annotation.SuppressLint
import android.os.IBinder
import com.fullstage.tablet.IShellService
import java.io.BufferedReader
import java.io.InputStreamReader
import kotlin.system.exitProcess

/**
 * Runs inside a Shizuku UserService process with shell (UID 2000) privileges.
 * Exposes both direct Android 14+ IPackageManager.setUserMinAspectRatio() calls
 * (zero overlay, 120Hz native) and safe batched `am compat` / `wm` shell commands.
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

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    override fun setUserMinAspectRatio(packageName: String?, aspectRatio: Int): String {
        if (packageName.isNullOrBlank()) return "ERR:Empty package"
        return try {
            val ipm = getPackageManagerInterface()
                ?: return "ERR:IPackageManager unavailable"
            val userId = getCurrentUserId()
            val method = ipm.javaClass.getMethod(
                "setUserMinAspectRatio",
                String::class.java,
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            )
            method.invoke(ipm, packageName, userId, aspectRatio)
            "OK:setUserMinAspectRatio($packageName, user=$userId, ratio=$aspectRatio)"
        } catch (t: Throwable) {
            val root = t.cause ?: t
            "ERR:${root.javaClass.simpleName}:${root.message}"
        }
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    override fun getUserMinAspectRatio(packageName: String?): Int {
        if (packageName.isNullOrBlank()) return -1
        return try {
            val ipm = getPackageManagerInterface() ?: return -1
            val userId = getCurrentUserId()
            val method = ipm.javaClass.getMethod(
                "getUserMinAspectRatio",
                String::class.java,
                Int::class.javaPrimitiveType
            )
            (method.invoke(ipm, packageName, userId) as? Int) ?: -1
        } catch (_: Throwable) {
            -1
        }
    }

    @SuppressLint("PrivateApi")
    private fun getPackageManagerInterface(): Any? {
        val smClass = Class.forName("android.os.ServiceManager")
        val getService = smClass.getMethod("getService", String::class.java)
        val binder = getService.invoke(null, "package") as? IBinder ?: return null
        val stubClass = Class.forName("android.content.pm.IPackageManager\$Stub")
        val asInterface = stubClass.getMethod("asInterface", IBinder::class.java)
        return asInterface.invoke(null, binder)
    }

    @SuppressLint("PrivateApi")
    private fun getCurrentUserId(): Int {
        return try {
            val uhClass = Class.forName("android.os.UserHandle")
            val method = uhClass.getMethod("myUserId")
            (method.invoke(null) as? Int) ?: 0
        } catch (_: Throwable) {
            0
        }
    }

    override fun destroy() {
        exitProcess(0)
    }
}
