package com.mobiinfer.demo.agent

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Append-only transcript of one agent conversation in Pi's JSONL session
 * format: a `session` header line followed by `message` lines, each linking
 * to its parent.
 *
 * Example line:
 * `{"type":"message","id":"7","parentId":"6","timestamp":1710000000000,"message":{"role":"toolResult","toolCallId":"call_0","toolName":"echo","content":[{"type":"text","text":"hi"}],"isError":false,"timestamp":1710000000000}}`
 *
 * A write is one whole appended line straight to the file, so a crash can only
 * truncate the last line; reading skips anything that does not parse, and the
 * next write starts on a fresh line after a truncated one.
 *
 * This is a linear transcript (each entry's parent is the previous one); Pi's
 * session-tree branching is not implemented. Not thread-safe: callers append
 * from one coroutine at a time.
 */
class AgentTranscript(private val file: File) {

    class Entry(val id: String, val parentId: String?, val message: AgentMessage)

    private val loaded: List<Entry> by lazy { readFile() }
    private val appended = ArrayList<Entry>()

    /** Everything on disk when this instance first read it, plus what it appended since. */
    val entries: List<Entry> get() = loaded + appended

    /** Every message in order, for replaying the conversation into a context. */
    fun toMessages(): List<AgentMessage> = entries.map { it.message }

    /** Writes the header unless the file already has one. */
    @Throws(IOException::class)
    fun ensureHeader(sessionId: String, timestamp: Long) {
        if (loaded.isNotEmpty() || file.isFile && fileHasHeader()) return
        appendLine(
            AgentJson.write(
                linkedMapOf(
                    "type" to "session",
                    "version" to 1,
                    "id" to sessionId,
                    "timestamp" to timestamp,
                )
            )
        )
    }

    /** Appends one message after the last entry and returns its id. */
    @Throws(IOException::class)
    fun append(message: AgentMessage): String {
        val id = (entries.size + 1).toString()
        append(id, entries.lastOrNull()?.id, message)
        return id
    }

    @Throws(IOException::class)
    fun append(id: String, parentId: String?, message: AgentMessage) {
        appendLine(
            AgentJson.write(
                linkedMapOf(
                    "type" to "message",
                    "id" to id,
                    "parentId" to parentId,
                    "timestamp" to message.timestamp,
                    "message" to encode(message),
                )
            )
        )
        appended += Entry(id, parentId, message)
    }

    private fun readFile(): List<Entry> {
        if (!file.isFile) return emptyList()
        val entries = ArrayList<Entry>()
        var headerSeen = false
        file.useLines { lines ->
            for (line in lines) {
                if (line.isBlank()) continue
                val root = try {
                    AgentJson.parseObject(line)
                } catch (_: IllegalArgumentException) {
                    continue
                }
                when (root["type"]) {
                    "session" -> headerSeen = true
                    "message" -> {
                        val message = decodeMessage(root["message"]) ?: continue
                        entries += Entry(
                            id = root["id"]?.toString() ?: (entries.size + 1).toString(),
                            parentId = root["parentId"]?.toString(),
                            message = message,
                        )
                    }
                }
            }
        }
        if (!headerSeen && entries.isNotEmpty()) {
            throw IOException("Transcript ${file.name} has messages but no session header")
        }
        return entries
    }

    private fun fileHasHeader(): Boolean {
        file.bufferedReader().useLines { lines ->
            return lines.firstOrNull { it.isNotBlank() }?.let { first ->
                (try { AgentJson.parseObject(first) } catch (_: IllegalArgumentException) { null })?.get("type") == "session"
            } == true
        }
    }

    private fun appendLine(line: String) {
        file.parentFile?.let { dir -> if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Cannot create $dir") }
        RandomAccessFile(file, "rw").use { out ->
            val length = out.length()
            if (length > 0) {
                out.seek(length - 1)
                // A crash can leave a half-written last line; keep it apart from what comes next.
                if (out.read() != '\n'.code) out.writeByte('\n'.code)
            }
            out.write((line + "\n").toByteArray(Charsets.UTF_8))
        }
    }

    private fun encode(message: AgentMessage): Map<String, Any?> = when (message) {
        is AgentMessage.User -> linkedMapOf(
            "role" to "user",
            // Pi writes plain text as a string and rich content as an array.
            "content" to if (message.content.all { it is ContentBlock.Text }) {
                message.text
            } else {
                message.content.map { block ->
                    when (block) {
                        is ContentBlock.Text -> mapOf("type" to "text", "text" to block.text)
                        is ContentBlock.Image -> mapOf("type" to "image", "data" to block.data, "mimeType" to block.mimeType)
                        else -> null
                    }
                }
            },
            "timestamp" to message.timestamp,
        )
        is AgentMessage.Assistant -> linkedMapOf(
            "role" to "assistant",
            "content" to message.content.mapNotNull { block ->
                when (block) {
                    is ContentBlock.Text -> mapOf("type" to "text", "text" to block.text)
                    is ContentBlock.Thinking -> mapOf("type" to "thinking", "thinking" to block.thinking)
                    // Pi stores the arguments as the object they are.
                    is ContentBlock.ToolCall -> linkedMapOf(
                        "type" to "toolCall",
                        "id" to block.id,
                        "name" to block.name,
                        "arguments" to (runCatching { AgentJson.parseObject(block.arguments) }.getOrNull() ?: block.arguments),
                    )
                    is ContentBlock.Image -> null
                }
            },
            "stopReason" to stopReasonName(message.stopReason),
            "usage" to message.usage?.let { usage ->
                linkedMapOf("input" to usage.input, "output" to usage.output, "total" to usage.total, "cached" to usage.cached)
            },
            "errorMessage" to message.errorMessage,
            "timestamp" to message.timestamp,
        ).apply {
            // Which model answered, and a note on the answer, only where there is one; an older file has neither.
            message.model?.let { put("model", it) }
            message.note?.let { put("note", it) }
        }
        is AgentMessage.ToolResult -> linkedMapOf(
            "role" to "toolResult",
            "toolCallId" to message.toolCallId,
            "toolName" to message.toolName,
            "content" to message.content.map { block ->
                when (block) {
                    is ContentBlock.Text -> mapOf("type" to "text", "text" to block.text)
                    is ContentBlock.Image -> mapOf("type" to "image", "data" to block.data, "mimeType" to block.mimeType)
                    else -> null
                }
            },
            "isError" to message.isError,
            "timestamp" to message.timestamp,
        )
    }

    private fun decodeMessage(raw: Any?): AgentMessage? {
        val map = raw as? Map<*, *> ?: return null
        val timestamp = (map["timestamp"] as? Number)?.toLong() ?: 0L
        return when (map["role"]) {
            "user" -> AgentMessage.User(decodeContent(map["content"], withImages = true), timestamp)
            "assistant" -> AgentMessage.Assistant(
                content = (map["content"] as? List<*>)?.mapNotNull { decodeBlock(it) }.orEmpty(),
                stopReason = stopReasonOf(map["stopReason"]?.toString()),
                errorMessage = map["errorMessage"] as? String,
                usage = (map["usage"] as? Map<*, *>)?.let { usage ->
                    TokenUsage(
                        input = (usage["input"] as? Number)?.toInt() ?: 0,
                        output = (usage["output"] as? Number)?.toInt() ?: 0,
                        total = (usage["total"] as? Number)?.toInt() ?: 0,
                        cached = (usage["cached"] as? Number)?.toInt() ?: 0,
                    )
                },
                timestamp = timestamp,
                model = map["model"] as? String,
                note = map["note"] as? String,
            )
            "toolResult" -> AgentMessage.ToolResult(
                toolCallId = map["toolCallId"]?.toString().orEmpty(),
                toolName = map["toolName"]?.toString().orEmpty(),
                content = decodeContent(map["content"], withImages = true),
                isError = map["isError"] == true,
                timestamp = timestamp,
            )
            else -> null
        }
    }

    private fun decodeContent(raw: Any?, withImages: Boolean): List<ContentBlock> = when (raw) {
        is String -> if (raw.isEmpty()) emptyList() else listOf(ContentBlock.Text(raw))
        is List<*> -> raw.mapNotNull { item ->
            val map = item as? Map<*, *> ?: return@mapNotNull null
            when (map["type"]) {
                "text" -> ContentBlock.Text(map["text"]?.toString().orEmpty())
                "image" -> if (withImages) {
                    ContentBlock.Image(map["data"]?.toString().orEmpty(), map["mimeType"]?.toString() ?: "image/jpeg")
                } else {
                    null
                }
                else -> null
            }
        }
        else -> emptyList()
    }

    private fun decodeBlock(raw: Any?): ContentBlock? {
        val map = raw as? Map<*, *> ?: return null
        return when (map["type"]) {
            "text" -> ContentBlock.Text(map["text"]?.toString().orEmpty())
            "thinking" -> ContentBlock.Thinking(map["thinking"]?.toString().orEmpty())
            "toolCall" -> ContentBlock.ToolCall(
                id = map["id"]?.toString().orEmpty(),
                name = map["name"]?.toString().orEmpty(),
                arguments = when (val arguments = map["arguments"]) {
                    is Map<*, *> -> AgentJson.write(arguments)
                    is String -> arguments
                    else -> "{}"
                },
            )
            else -> null
        }
    }

    private fun stopReasonName(reason: StopReason): String = when (reason) {
        StopReason.STOP -> "stop"
        StopReason.LENGTH -> "length"
        StopReason.TOOL_USE -> "toolUse"
        StopReason.ERROR -> "error"
        StopReason.ABORTED -> "aborted"
    }

    private fun stopReasonOf(name: String?): StopReason = when (name) {
        "length" -> StopReason.LENGTH
        "toolUse" -> StopReason.TOOL_USE
        "error" -> StopReason.ERROR
        "aborted" -> StopReason.ABORTED
        else -> StopReason.STOP
    }
}
