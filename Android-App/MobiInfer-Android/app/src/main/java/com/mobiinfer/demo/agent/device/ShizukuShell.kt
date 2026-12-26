package com.mobiinfer.demo.agent.device

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.mobiinfer.demo.CriticalLog
import rikka.shizuku.Shizuku
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import kotlin.math.min
import kotlin.concurrent.thread

/**
 * [ShellActions] through Shizuku: an optional app that runs commands for
 * this one as the shell user. The user has to install Shizuku, start it and
 * allow this app to use it; until then [state] says which of those is
 * missing, and nothing is attempted.
 */
class ShizukuShell(private val context: Context) : ShellActions {

    /** The last state written to the log, so that a state is written when it changes and not at every reading. */
    @Volatile
    private var noted: ShellState? = null

    @Volatile
    private var notedAllowance: String? = null

    override fun state(): ShellState {
        val state = when {
            !installed() -> ShellState.NOT_INSTALLED
            !Shizuku.pingBinder() -> ShellState.NOT_RUNNING
            !allowed() -> ShellState.NO_PERMISSION
            else -> ShellState.READY
        }
        if (state != noted) {
            noted = state
            if (state != ShellState.READY) CriticalLog.log(TAG, describe(state))
        }
        return state
    }

    /**
     * Whether the app may use Shizuku: what its server says of this app, and
     * nothing else. The server judges an attached app by its own record of the
     * user's answer alone; the permission its manager gives Android is a sign
     * of that answer, not the answer, and it outlives a server that was started
     * again with its record gone. On 2026-12-26 the permission showed as granted
     * while every command was refused.
     *
     * Both are written to the log when either changes, since this is asked many
     * times a run and the two together were an evening's puzzle.
     */
    private fun allowed(): Boolean {
        val allowed = try {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Exception) {
            false
        }
        val granted = try {
            ContextCompat.checkSelfPermission(context, MANAGER_PERMISSION) == PackageManager.PERMISSION_GRANTED
        } catch (_: Exception) {
            false
        }
        val line = "Shizuku ${if (allowed) "allows" else "does not allow"} this app; " +
            "the permission its manager gives Android is ${if (granted) "granted" else "not granted"}" +
            if (granted && !allowed) {
                ". The server keeps its own record of the user's answer and can lose it when it starts again: " +
                    "the user has to allow the app in Shizuku once more, which request_access asks for"
            } else {
                ""
            }
        if (line != notedAllowance) {
            notedAllowance = line
            CriticalLog.log(TAG, line)
        }
        return allowed
    }

    private fun describe(state: ShellState): String = when (state) {
        ShellState.NOT_INSTALLED -> "Shizuku is not installed"
        ShellState.NOT_RUNNING -> "Shizuku is installed but not answering"
        ShellState.NO_PERMISSION -> "Shizuku is running and this app is not allowed to use it"
        ShellState.READY -> "Shizuku is ready"
    }

    /** True when Shizuku, or an app calling itself that, is installed. */
    @Suppress("DEPRECATION")
    fun installed(): Boolean = try {
        context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    } catch (_: Exception) {
        false
    }

    override fun run(command: String, timeoutMillis: Long): ShellOutput {
        val captured = execute(command, timeoutMillis, OUTPUT_LIMIT_BYTES)
        val text = buildString {
            if (!captured.finished) append("(The command had not finished after ${timeoutMillis / 1000} seconds and was stopped.)\n")
            append(captured.text())
            if (captured.lost != null) append("\n(").append(captured.lost).append(')')
        }
        return ShellOutput(text, captured.exitCode)
    }

    /** A picture of the whole screen through `screencap`; null when the shell could not take one. */
    override fun screenshot(): ByteArray? {
        val captured = try {
            execute("screencap -p", SHOT_TIMEOUT_MILLIS, SHOT_LIMIT_BYTES)
        } catch (_: IllegalArgumentException) {
            return null
        }
        val bytes = captured.bytes
        return bytes.takeIf {
            captured.finished && captured.exitCode == 0 && it.size > PNG_SIGNATURE.size && PNG_SIGNATURE.indices.all { i -> it[i] == PNG_SIGNATURE[i] }
        }
    }

    private class Captured(val bytes: ByteArray, val exitCode: Int, val finished: Boolean, val lost: String?) {
        fun text(): String = String(bytes, Charsets.UTF_8).replace("\u0000", "")
    }

    /** Runs the command and collects what it printed, for at most [timeoutMillis]. */
    private fun execute(command: String, timeoutMillis: Long, limit: Int): Captured {
        val process = try {
            start(command)
        } catch (e: Exception) {
            throw IllegalArgumentException("The shell could not start the command: ${reason(e)}")
        }
        val collected = BoundedBuffer(limit)
        // Both streams are read as they come, or a command with much to say would wait on a full pipe.
        val readers = listOf(process.inputStream, process.errorStream).map { stream ->
            thread(name = "agent-shell-read", isDaemon = true) {
                runCatching { stream.use { it.copyTo(collected) } }
            }
        }
        // Nothing is typed into the command: one that reads its input sees it end.
        runCatching { process.outputStream.close() }
        val finished = try {
            process.waitFor(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            false
        }
        if (!finished) stop(process)
        // Stopping the process closes its streams, which ends the readers; none of them is waited on for long.
        readers.forEach { it.join(READER_JOIN_MILLIS) }
        val exit = if (finished) {
            try {
                process.exitValue()
            } catch (_: Exception) {
                -1
            }
        } else {
            -1
        }
        // Whether the shell is still there says more about a lost connection than any exception does.
        val lost = if (finished && !Shizuku.pingBinder()) "Shizuku stopped answering while the command ran." else null
        return Captured(collected.bytes(), exit, finished, lost)
    }

    /**
     * A process for the command. Shizuku 13 keeps its `newProcess` to itself
     * and wants a user service instead; the method is still there, and it is
     * the one way to a process whose streams are pipes rather than a binder's
     * worth of bytes. It is found once, and this build pins the library.
     */
    private fun start(command: String): Process {
        val method = NEW_PROCESS ?: throw IllegalStateException("This version of the Shizuku library cannot start a process")
        try {
            return method.invoke(null, arrayOf("sh", "-c", command), null, null) as Process
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    private fun stop(process: Process) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) process.destroyForcibly() else process.destroy()
        } catch (_: Exception) {
        }
    }

    /** Why a command could not start, in words the agent can act on. */
    private fun reason(error: Throwable): String {
        if (!Shizuku.pingBinder()) return "Shizuku stopped answering"
        val message = error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName
        // The server's own words, from its check of the caller: said here as what the agent can do about it.
        return when {
            message.endsWith("requires permission") ->
                "Shizuku refused it, since its server has no record that the user allowed this app; " +
                    "request_access (for \"shizuku\") raises Shizuku's own question for the user"
            message.endsWith("is not an attached client") -> "Shizuku does not know this app yet; it does once the app binds to Shizuku again"
            else -> message
        }
    }

    private fun permission(): Int = try {
        Shizuku.checkSelfPermission()
    } catch (_: Exception) {
        PackageManager.PERMISSION_DENIED
    }

    /** Keeps what is read up to a limit and lets the rest go by. */
    private class BoundedBuffer(private val limit: Int) : OutputStream() {
        private val kept = java.io.ByteArrayOutputStream()
        private var size = 0

        @Synchronized
        override fun write(value: Int) {
            if (size < limit) {
                kept.write(value)
                size++
            }
        }

        @Synchronized
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            val room = limit - size
            if (room <= 0) return
            val taken = min(length, room)
            kept.write(bytes, offset, taken)
            size += taken
        }

        @Synchronized
        fun bytes(): ByteArray = kept.toByteArray()
    }

    companion object {
        const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
        private const val TAG = "shizuku"
        /** The permission Shizuku's manager owns; a sign that the user allowed the app, and no more (see [allowed]). */
        private const val MANAGER_PERMISSION = "moe.shizuku.manager.permission.API_V23"
        const val OUTPUT_LIMIT_BYTES = 256 * 1024
        const val SHOT_LIMIT_BYTES = 32 * 1024 * 1024
        const val SHOT_TIMEOUT_MILLIS = 15_000L
        const val READER_JOIN_MILLIS = 2000L
        /** `Shizuku.newProcess`, found once; null when this version of the library has none. */
        private val NEW_PROCESS: Method? = try {
            Shizuku::class.java
                .getDeclaredMethod("newProcess", Array<String>::class.java, Array<String>::class.java, String::class.java)
                .apply { isAccessible = true }
        } catch (_: NoSuchMethodException) {
            null
        }
        val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    }
}
