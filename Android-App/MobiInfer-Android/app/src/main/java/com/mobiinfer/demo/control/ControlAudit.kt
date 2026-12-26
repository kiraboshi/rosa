package com.mobiinfer.demo.control

import android.content.Context
import com.mobiinfer.demo.agent.extend.AuditLog
import java.io.File

/**
 * What the control endpoint did, one JSON line each, in the agent's folder.
 * Every request that changed something, every request that was refused, and
 * every question answered from outside is here: the method and the path, what
 * became of it, and how long it took. Never a body, never a header, and never
 * the token. Nothing of this is ever a reason to fail a request; a line that
 * cannot be written is dropped.
 */
internal class ControlAudit private constructor(private val log: AuditLog) {
    constructor(context: Context) : this(AuditLog(File(context.applicationContext.filesDir, "agent/$FILE")))

    /** The same in a folder of one's own, for a test. */
    constructor(folder: File) : this(AuditLog(File(folder, FILE)))

    fun request(method: String, path: String, status: Int, ms: Long) {
        log.record("control_request", System.currentTimeMillis(), mapOf("method" to method, "path" to path.cut(), "status" to status, "ms" to ms))
    }

    fun denied(kind: String, detail: String) {
        log.record("control_denied", System.currentTimeMillis(), mapOf("kind" to kind, "of" to detail.cut()))
    }

    fun answered(id: String, kind: String, choice: String) {
        log.record("control_answered", System.currentTimeMillis(), mapOf("id" to id, "kind" to kind, "choice" to choice.take(200)))
    }

    /** Something the endpoint made the app do, in terms a reader of the audit understands. */
    fun change(what: String, vararg facts: Pair<String, Any?>) {
        log.record("control_$what", System.currentTimeMillis(), mapOf(*facts))
    }

    /** The newest lines last. */
    fun read(limit: Int): List<String> = log.read(limit)

    private fun String.cut(): String = take(300)

    companion object {
        const val FILE = "control-audit.jsonl"
    }
}
