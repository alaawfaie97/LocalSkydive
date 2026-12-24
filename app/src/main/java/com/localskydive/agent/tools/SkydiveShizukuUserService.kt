package com.localskydive.agent.tools

import android.content.Context
import android.graphics.Rect
import android.os.HandlerThread
import android.os.Looper
import android.view.accessibility.AccessibilityNodeInfo
import androidx.annotation.Keep
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.system.exitProcess

/**
 * Shizuku UserService running in a privileged shell process (UID 2000).
 *
 * - [runShell] enforces [ShizukuCommandPolicy] before executing via `sh -c` with timeout and output caps.
 * - [dumpUiHierarchyJson] connects `UiAutomation` ONLY with
 *   [ShizukuCommandPolicy.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES] (`1`) so the active
 *   `AccessibilityService` is never suppressed or disconnected.
 */
@Keep
class SkydiveShizukuUserService() : ISkydiveShizukuService.Stub() {

    @Suppress("unused")
    constructor(@Suppress("UNUSED_PARAMETER") context: Context) : this()

    override fun runShell(command: String?): String {
        val clean = when (val verdict = ShizukuCommandPolicy.validate(command.orEmpty())) {
            is ShizukuCommandPolicy.ShellValidationResult.Blocked -> return verdict.reason
            is ShizukuCommandPolicy.ShellValidationResult.Allowed -> verdict.clean
        }

        var proc: Process? = null
        return try {
            val started = ProcessBuilder("sh", "-c", clean).start()
            proc = started

            val stdout = StringBuilder()
            val stderr = StringBuilder()
            val truncatedOut = AtomicBoolean(false)

            val outThread = Thread {
                try {
                    BufferedReader(InputStreamReader(started.inputStream)).use { reader ->
                        var line = reader.readLine()
                        while (line != null) {
                            if (stdout.length < ShizukuCommandPolicy.MAX_OUTPUT_CHARS) {
                                stdout.appendLine(line)
                            } else {
                                truncatedOut.set(true)
                            }
                            line = reader.readLine()
                        }
                    }
                } catch (_: Throwable) {
                }
            }.apply {
                isDaemon = true
                name = "skydive-sh-out"
                start()
            }

            val errThread = Thread {
                try {
                    BufferedReader(InputStreamReader(started.errorStream)).use { reader ->
                        var line = reader.readLine()
                        while (line != null) {
                            if (stderr.length < ShizukuCommandPolicy.MAX_ERR_OUTPUT_CHARS) {
                                stderr.appendLine("[err] $line")
                            }
                            line = reader.readLine()
                        }
                    }
                } catch (_: Throwable) {
                }
            }.apply {
                isDaemon = true
                name = "skydive-sh-err"
                start()
            }

            val finished = started.waitFor(ShizukuCommandPolicy.SHELL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            if (!finished) {
                started.destroyForcibly()
                outThread.join(500L)
                errThread.join(500L)
                return "Error: shell command timed out after ${ShizukuCommandPolicy.SHELL_TIMEOUT_SECONDS}s"
            }

            outThread.join(1000L)
            errThread.join(1000L)

            val combined = StringBuilder()
            combined.append(stdout)
            if (stderr.isNotEmpty() && combined.length < ShizukuCommandPolicy.MAX_ERR_OUTPUT_CHARS) {
                val remaining = (ShizukuCommandPolicy.MAX_ERR_OUTPUT_CHARS - combined.length).coerceAtLeast(0)
                combined.append(stderr.substring(0, minOf(stderr.length, remaining)))
            }
            if (truncatedOut.get()) {
                combined.appendLine("[... output truncated at ${ShizukuCommandPolicy.MAX_OUTPUT_CHARS} chars]")
            }
            val exit = started.exitValue()
            val text = combined.toString().trim()
            if (text.isBlank()) "OK (exit=$exit)" else "exit=$exit\n$text"
        } catch (e: Throwable) {
            proc?.destroyForcibly()
            "Shizuku UserService exec error: ${e.javaClass.simpleName}: ${e.message}"
        }
    }

    override fun dumpUiHierarchyJson(maxNodes: Int): String {
        val limit = maxNodes.coerceIn(1, 500)
        var thread: HandlerThread? = null
        var uiAutomation: Any? = null
        var connected = false
        var rootNode: AccessibilityNodeInfo? = null

        return try {
            val ht = HandlerThread("skydive-uiauto")
            ht.start()
            thread = ht
            val looper = ht.looper
                ?: return jsonError("HandlerThread looper unavailable")

            val connClass = Class.forName("android.app.UiAutomationConnection")
            val connIface = Class.forName("android.app.IUiAutomationConnection")
            val autoClass = Class.forName("android.app.UiAutomation")

            val conn = connClass.getDeclaredConstructor().newInstance()
            val autoCtor = autoClass.getDeclaredConstructor(Looper::class.java, connIface)
            autoCtor.isAccessible = true
            val auto = autoCtor.newInstance(looper, conn)
            uiAutomation = auto

            // Safety invariant: ONLY connect(int) with FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES (1).
            // NEVER call zero-arg connect() or connect without flag 1.
            val connectWithFlags = try {
                autoClass.getMethod("connect", Int::class.javaPrimitiveType)
            } catch (_: NoSuchMethodException) {
                return jsonError("UiAutomation.connect(int) unavailable on this Android build")
            }

            connectWithFlags.invoke(auto, ShizukuCommandPolicy.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            connected = true

            val getRoot = autoClass.getMethod("getRootInActiveWindow")
            rootNode = getRoot.invoke(auto) as? AccessibilityNodeInfo
            val root = rootNode ?: return jsonError("rootInActiveWindow is null")

            val nodesArr = JSONArray()
            val queue = ArrayDeque<AccessibilityNodeInfo>()
            queue.add(root)
            val bounds = Rect()

            while (queue.isNotEmpty() && nodesArr.length() < limit) {
                val node = queue.removeFirst()
                try {
                    node.getBoundsInScreen(bounds)
                    val obj = JSONObject()
                        .put("text", node.text?.toString().orEmpty())
                        .put("contentDesc", node.contentDescription?.toString().orEmpty())
                        .put("viewId", node.viewIdResourceName.orEmpty())
                        .put("className", node.className?.toString().orEmpty())
                        .put(
                            "bounds",
                            JSONObject()
                                .put("left", bounds.left)
                                .put("top", bounds.top)
                                .put("right", bounds.right)
                                .put("bottom", bounds.bottom)
                        )
                        .put("clickable", node.isClickable)
                        .put("editable", node.isEditable)
                    nodesArr.put(obj)

                    val childCount = node.childCount
                    for (i in 0 until childCount) {
                        val child = node.getChild(i) ?: continue
                        if (nodesArr.length() + queue.size < limit) {
                            queue.addLast(child)
                        } else {
                            recycleQuietly(child)
                        }
                    }
                } finally {
                    if (node !== root) {
                        recycleQuietly(node)
                    }
                }
            }

            while (queue.isNotEmpty()) {
                val leftover = queue.removeFirst()
                if (leftover !== root) {
                    recycleQuietly(leftover)
                }
            }

            JSONObject()
                .put("ok", true)
                .put("nodeCount", nodesArr.length())
                .put("nodes", nodesArr)
                .toString()
        } catch (e: Throwable) {
            jsonError("${e.javaClass.simpleName}: ${e.message ?: "unknown error"}")
        } finally {
            rootNode?.let { recycleQuietly(it) }
            if (connected && uiAutomation != null) {
                try {
                    uiAutomation.javaClass.getMethod("disconnect").invoke(uiAutomation)
                } catch (_: Throwable) {
                }
            }
            try {
                thread?.quitSafely()
            } catch (_: Throwable) {
            }
        }
    }

    override fun destroy() {
        exitProcess(0)
    }

    private fun recycleQuietly(node: AccessibilityNodeInfo) {
        try {
            @Suppress("DEPRECATION")
            node.recycle()
        } catch (_: Throwable) {
        }
    }

    private fun jsonError(message: String): String =
        JSONObject()
            .put("ok", false)
            .put("error", message)
            .toString()
}
