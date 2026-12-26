package com.mobiinfer.demo.agent

/**
 * What the agent is told about itself, for the prompt: which model answers,
 * where it runs, and where its data is kept. Asked three times in one chat
 * what model it was and how chats were stored, it answered wrong each time,
 * because nothing had told it.
 *
 * Pure, so the wording is tried on the JVM.
 */
object SelfKnowledge {

    /** Whether a reply is written on the phone or by the online model. */
    enum class Where { PHONE, ONLINE }

    data class Facts(
        /** The phone's model as the app names it; null when none is chosen. */
        val modelId: String?,
        val modelName: String?,
        val modelLoaded: Boolean,
        val contextTokens: Int?,
        /** Such as "Hexagon NPU v81". */
        val backend: String?,
        val where: Where,
        /** The online model's id; null with no key saved. */
        val onlineModel: String?,
        /** The phone as its owner named it, with its model; null when not known. */
        val phone: String?,
        /** The app: whose it is, its version, and where its changes are written; null when not known. */
        val app: String? = null,
    )

    /** The lines for the prompt, each one sentence or two. */
    fun lines(f: Facts): List<String> {
        val lines = ArrayList<String>(4)
        val model = describeModel(f)
        lines += when (f.where) {
            Where.PHONE -> "Your replies are written on this phone by $model, not by a model on a server."
            Where.ONLINE -> "Your replies in this conversation are written by the online model ${f.onlineModel ?: "(unnamed)"} over the " +
                "internet; the phone's own model, $model, is ${if (f.modelLoaded) "loaded and idle" else "not loaded"}."
        }
        if (f.modelId != null) {
            val holds = f.contextTokens?.let { " holds at most $it tokens of context and" }.orEmpty()
            val runs = f.backend?.let { " runs on the $it" }.orEmpty()
            lines += "That model$holds$runs. model_status says what it is doing now: speed, memory and the cache."
        }
        lines += "This app keeps its chats, the agent's own files and each chat's KV cache in its private storage on the " +
            "phone. A KV cache is what the model has already read of a chat, at most as long as the context, kept so the " +
            "chat can go on without reading it all again; it is trimmed or moved to flash when memory is short."
        f.phone?.let { lines += "The phone is a $it." }
        f.app?.let { lines += "The app is $it." }
        return lines
    }

    private fun describeModel(f: Facts): String = when {
        f.modelId == null -> "the phone's model (none chosen yet)"
        f.modelName == null || f.modelName == f.modelId -> f.modelId
        else -> "${f.modelName} (${f.modelId})"
    }
}
