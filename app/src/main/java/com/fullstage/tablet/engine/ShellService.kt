package com.fullstage.tablet.engine

import android.annotation.SuppressLint
import android.os.IBinder
import com.fullstage.tablet.IShellService
import java.io.BufferedReader
import java.io.InputStreamReader
import java.lang.reflect.Method
import kotlin.system.exitProcess

/**
 * Runs inside a Shizuku UserService process with shell (UID 2000) privileges.
 * Exposes ultra-fast (~1ms) direct IWindowManager binder rotation methods plus
 * safe shell execution for `cmd miui_embedding_window`, `am compat`, and `wm`.
 */
class ShellService : IShellService.Stub() {

    @Volatile
    private var cachedWindowManager: Any? = null
    @Volatile
    private var cachedFreeze3: Method? = null
    @Volatile
    private var cachedFreeze2: Method? = null
    @Volatile
    private var cachedThaw2: Method? = null
    @Volatile
    private var cachedThaw1: Method? = null
    @Volatile
    private var cachedSetFixed: Method? = null
    @Volatile
    private var cachedSetDensity3: Method? = null
    @Volatile
    private var cachedSetDensity2: Method? = null
    @Volatile
    private var cachedClearDensity2: Method? = null
    @Volatile
    private var cachedClearDensity1: Method? = null
    @Volatile
    private var wmResolved = false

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

    @SuppressLint("PrivateApi")
    override fun lockRotationFast(rotation: Int): String {
        return try {
            val wm = ensureWindowManager() ?: return "ERR:IWindowManager unavailable"
            val freeze3 = cachedFreeze3
            val freeze2 = cachedFreeze2
            when {
                freeze3 != null -> freeze3.invoke(wm, 0, rotation, "FullStage")
                freeze2 != null -> freeze2.invoke(wm, 0, rotation)
                else -> return "ERR:freezeDisplayRotation not found"
            }
            val setFixed = cachedSetFixed ?: return "ERR:setFixedToUserRotation not found"
            // 2 = IWindowManager.FIXED_TO_USER_ROTATION_ENABLED
            setFixed.invoke(wm, 0, 2)
            "OK:locked($rotation)"
        } catch (t: Throwable) {
            val root = t.cause ?: t
            "ERR:${root.javaClass.simpleName}:${root.message}"
        }
    }

    @SuppressLint("PrivateApi")
    override fun unlockRotationFast(): String {
        return try {
            val wm = ensureWindowManager() ?: return "ERR:IWindowManager unavailable"
            val setFixed = cachedSetFixed ?: return "ERR:setFixedToUserRotation not found"
            // 0 = IWindowManager.FIXED_TO_USER_ROTATION_DEFAULT
            setFixed.invoke(wm, 0, 0)
            val thaw2 = cachedThaw2
            val thaw1 = cachedThaw1
            when {
                thaw2 != null -> thaw2.invoke(wm, 0, "FullStage")
                thaw1 != null -> thaw1.invoke(wm, 0)
                else -> return "ERR:thawDisplayRotation not found"
            }
            "OK:unlocked"
        } catch (t: Throwable) {
            val root = t.cause ?: t
            "ERR:${root.javaClass.simpleName}:${root.message}"
        }
    }

    @SuppressLint("PrivateApi")
    override fun setDensityFast(density: Int): String {
        return try {
            val wm = ensureWindowManager() ?: return "ERR:IWindowManager unavailable"
            val set3 = cachedSetDensity3
            val set2 = cachedSetDensity2
            when {
                set3 != null -> {
                    // UserHandle.USER_CURRENT = -2 (same value used by `wm density`)
                    val firstTry = runCatching { set3.invoke(wm, 0, density, -2) }
                    if (firstTry.isFailure) {
                        set3.invoke(wm, 0, density, getCurrentUserId())
                    }
                }
                set2 != null -> set2.invoke(wm, 0, density)
                else -> return "ERR:setForcedDisplayDensity not found"
            }
            "OK:density($density)"
        } catch (t: Throwable) {
            val root = t.cause ?: t
            "ERR:${root.javaClass.simpleName}:${root.message}"
        }
    }

    @SuppressLint("PrivateApi")
    override fun clearDensityFast(): String {
        return try {
            val wm = ensureWindowManager() ?: return "ERR:IWindowManager unavailable"
            val clear2 = cachedClearDensity2
            val clear1 = cachedClearDensity1
            when {
                clear2 != null -> {
                    val firstTry = runCatching { clear2.invoke(wm, 0, -2) }
                    if (firstTry.isFailure) {
                        clear2.invoke(wm, 0, getCurrentUserId())
                    }
                }
                clear1 != null -> clear1.invoke(wm, 0)
                else -> return "ERR:clearForcedDisplayDensity not found"
            }
            "OK:density(reset)"
        } catch (t: Throwable) {
            val root = t.cause ?: t
            "ERR:${root.javaClass.simpleName}:${root.message}"
        }
    }

    @SuppressLint("PrivateApi")
    private fun ensureWindowManager(): Any? {
        if (wmResolved && cachedWindowManager != null) return cachedWindowManager
        synchronized(this) {
            if (wmResolved && cachedWindowManager != null) return cachedWindowManager
            val smClass = Class.forName("android.os.ServiceManager")
            val getService = smClass.getMethod("getService", String::class.java)
            val binder = getService.invoke(null, "window") as? IBinder ?: return null
            val stubClass = Class.forName("android.view.IWindowManager\$Stub")
            val wm = stubClass.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
                ?: return null

            val cls = wm.javaClass
            cachedFreeze3 = runCatching {
                cls.getMethod(
                    "freezeDisplayRotation",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    String::class.java
                )
            }.getOrNull()
            cachedFreeze2 = runCatching {
                cls.getMethod(
                    "freezeDisplayRotation",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                )
            }.getOrNull()
            cachedThaw2 = runCatching {
                cls.getMethod(
                    "thawDisplayRotation",
                    Int::class.javaPrimitiveType,
                    String::class.java
                )
            }.getOrNull()
            cachedThaw1 = runCatching {
                cls.getMethod(
                    "thawDisplayRotation",
                    Int::class.javaPrimitiveType
                )
            }.getOrNull()
            cachedSetFixed = runCatching {
                cls.getMethod(
                    "setFixedToUserRotation",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                )
            }.getOrNull()
            cachedSetDensity3 = runCatching {
                cls.getMethod(
                    "setForcedDisplayDensityForUser",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                )
            }.getOrNull()
            cachedSetDensity2 = runCatching {
                cls.getMethod(
                    "setForcedDisplayDensity",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                )
            }.getOrNull()
            cachedClearDensity2 = runCatching {
                cls.getMethod(
                    "clearForcedDisplayDensityForUser",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                )
            }.getOrNull()
            cachedClearDensity1 = runCatching {
                cls.getMethod(
                    "clearForcedDisplayDensity",
                    Int::class.javaPrimitiveType
                )
            }.getOrNull()

            cachedWindowManager = wm
            wmResolved = true
            return wm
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

    @SuppressLint("PrivateApi")
    override fun inspectMiuiEmbeddingService(): String {
        return try {
            val smClass = Class.forName("android.os.ServiceManager")
            val getService = smClass.getMethod("getService", String::class.java)
            val binder = getService.invoke(null, "miui_embedding_window") as? IBinder
                ?: return "miui_embedding_window binder=null"
            val descriptor = binder.interfaceDescriptor ?: "unknown"
            val stubClass = Class.forName("${descriptor}\$Stub")
            val iface = stubClass.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
            val methods = iface?.javaClass?.declaredMethods
                ?.filter { !it.name.startsWith("asBinder") && !it.name.contains("$") }
                ?.map { m ->
                    val params = m.parameterTypes.joinToString(",") { it.simpleName }
                    "${m.name}($params)"
                }
                ?.sorted()
                ?.take(25)
                ?: emptyList()
            "descriptor=$descriptor\n" + methods.joinToString("\n")
        } catch (t: Throwable) {
            val root = t.cause ?: t
            "ERR:${root.javaClass.simpleName}:${root.message}"
        }
    }

    override fun destroy() {
        exitProcess(0)
    }
}
