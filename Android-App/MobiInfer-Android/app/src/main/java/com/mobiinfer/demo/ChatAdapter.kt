package com.mobiinfer.demo

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.SpannableString
import android.text.Spanned
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.mobiinfer.demo.agent.ToolCallText
import com.mobiinfer.demo.agent.decision.ChatRecovery
import com.mobiinfer.demo.agent.decision.ReplyChoices
import com.mobiinfer.demo.agent.ui.UiPanels
import io.noties.markwon.Markwon
import io.noties.markwon.ext.tables.TablePlugin
import java.util.concurrent.Executors

class ChatAdapter(
    private val markwon: Markwon,
    private val streamingMarkwon: Markwon = markwon
) : ListAdapter<ChatMessage, RecyclerView.ViewHolder>(DiffCallback()) {

    private val tablePlugin: TablePlugin? = markwon.getPlugin(TablePlugin::class.java)
    private val emptySpanned: Spanned = SpannableString("")

    /** Shows the panels the agent designs inside tool cards; null when none can be shown. */
    var uiPanels: UiPanels? = null

    internal enum class RecoveryClick { OPEN, WHY, DISMISS }
    internal var onRecovery: ((ChatRecovery.Suggestion, RecoveryClick) -> Unit)? = null
    private var recovery: ChatRecovery.Suggestion? = null
    private var recoveryRow: Long? = null
    internal var onReplyChoice: ((ReplyChoices.Offer, String) -> Unit)? = null
    private var choices: ReplyChoices.Offer? = null
    private var choicesRow: Long? = null

    internal fun showReplyChoices(row: Long?, item: ReplyChoices.Offer?) {
        if (choicesRow == row && choices === item) return
        val previous = choicesRow
        choicesRow = row
        choices = item
        for (id in listOfNotNull(previous, row).distinct()) {
            val position = indexOf(id)
            if (position >= 0) notifyItemChanged(position)
        }
    }

    /** Bind to a chat row ID, since model-provided call IDs can repeat between runs. */
    internal fun showRecovery(row: Long?, item: ChatRecovery.Suggestion?) {
        if (recoveryRow == row && recovery === item) return
        val previous = recoveryRow
        recoveryRow = row
        recovery = item
        for (id in listOfNotNull(previous, row).distinct()) {
            val position = indexOf(id)
            if (position >= 0) notifyItemChanged(position)
        }
    }

    /** The call whose panel is shown in the stage beside the chat, while the stage is there; its card says so instead of showing it. */
    var stageCallId: String? = null

    /** Asks for a card's panel to be shown in the stage; set only while the stage is beside the chat. */
    var onOpenInStage: ((ChatMessage.ToolCall) -> Unit)? = null

    /** A panel that took the place of one shown in the stage goes there in its turn. */
    var onStagePanelReplaced: ((ChatMessage.ToolCall) -> Unit)? = null

    /** Asks for the card holding [container] to be drawn again, as after its panel was let go for a newer one. */
    fun showPanelAgain(container: ViewGroup) {
        val id = container.tag as? Long ?: return
        val position = indexOf(id)
        if (position >= 0) notifyItemChanged(position)
    }

    /** Asks for the card of the tool call [callId] to be drawn again, as after its panel moved to or from the stage. */
    fun showToolCall(callId: String) {
        val position = currentList.indexOfFirst { it is ChatMessage.ToolCall && it.callId == callId }
        if (position >= 0) notifyItemChanged(position)
    }

    private fun unscheduleTableRows(tv: TextView) {
        // TableRowsScheduler is package-private; TablePlugin.beforeSetText() is
        // Markwon's public entry point to TableRowsScheduler.unschedule(tv).
        tablePlugin?.beforeSetText(tv, emptySpanned)
    }

    companion object {
        private const val TYPE_WELCOME = 0
        private const val TYPE_USER = 1
        private const val TYPE_AI = 2
        private const val TYPE_DOWNLOAD = 3
        private const val TYPE_IMAGE_RESULT = 4
        private const val TYPE_TOOL_CALL = 5
        private const val COLLAPSED_ARGUMENT_LINES = 2
        private const val COLLAPSED_RESULT_LINES = 4
        // A collapsed card never lays out more than this; a page can be 20,000 characters.
        private const val COLLAPSED_RESULT_CHARS = 600
        // Minimum gap between forced rebinds of an unbound image row. Matches
        // the Activity's preview throttle: frames do not arrive faster anyway.
        private const val REBIND_INTERVAL_MS = 500L
        // Throttle streaming Markdown re-parses to ~15 FPS so high-rate token
        // emission doesn't burn main-thread CPU during co-resident workloads.
        private const val STREAM_RENDER_INTERVAL_MS = 66L

        // Decoded results are cached by path: ListAdapter rebinds every time the
        // list is submitted, and re-decoding a 1-2 MB PNG on the main thread on
        // each pass would stutter while the next image streams in.
        private val bitmapCache = androidx.collection.LruCache<String, Bitmap>(6)
        private val imageDecodeExecutor = Executors.newFixedThreadPool(2) { r ->
            Thread(r, "chat-image-decode").apply { isDaemon = true }
        }

        /**
         * The name of the selected checkpoint for a bound row, or null.
         *
         * A View's context is not usable before it is attached
         * (applicationContext is still null), and binding does run that early
         * for the first submitList(); resolving the model there threw.
         */
        private fun modelNameOrNull(view: View): String? {
            val context = (view.context as? Context)?.applicationContext ?: return null
            return LlamaEngine.getSelectedModel(context).displayName
        }
    }

    private var onSuggestionClick: ((String) -> Unit)? = null
    private var onSuggestionImageClick: (() -> Unit)? = null
    private var onStopClick: (() -> Unit)? = null
    private var onDownloadConfirm: (() -> Unit)? = null
    private var onDownloadCancel: (() -> Unit)? = null
    private var onDownloadPause: (() -> Unit)? = null
    private var onDownloadResume: (() -> Unit)? = null
    private var onImageClick: ((String) -> Unit)? = null
    private var onImageLongClick: ((String) -> Unit)? = null
    private var onCopyResponse: ((String) -> Unit)? = null
    private var onImageErrorClick: ((String) -> Unit)? = null
    private var onImageReseed: ((Long) -> Unit)? = null

    private var activeAiHolder: AiMessageViewHolder? = null
    private var activeAiId: Long = -1L
    private val streamRenderHandler = Handler(Looper.getMainLooper())
    private var lastStreamRenderAt = 0L
    private var pendingStreamId = -1L
    private var pendingStreamText: String? = null
    private val flushStreamRender = Runnable {
        val text = pendingStreamText
        val id = pendingStreamId
        pendingStreamText = null
        if (text != null && id == activeAiId) {
            lastStreamRenderAt = SystemClock.elapsedRealtime()
            activeAiHolder?.updateText(text)
        }
    }
    private var activeDownloadHolder: DownloadPromptViewHolder? = null
    private var activeDownloadId: Long = -1L
    // Row currently showing an in-flight image; progress and preview frames
    // are pushed straight into it instead of re-submitting the list.
    private var activeImageHolder: ImageResultViewHolder? = null
    private var activeImageId: Long = -1L
    // Last time a rebind was forced for a row that was not bound, per id.
    // Without this the "row not bound yet" fallback would submit a new list on
    // every preview frame and reintroduce the flicker it exists to avoid.
    private val lastRebindAt = HashMap<Long, Long>()
    // Tool-call cards the user opened; the rest show a few lines only.
    private val expandedToolCalls = HashSet<Long>()

    fun setOnSuggestionClick(listener: (String) -> Unit) {
        onSuggestionClick = listener
    }

    fun setOnSuggestionImageClick(listener: () -> Unit) {
        onSuggestionImageClick = listener
    }

    fun setOnStopClick(listener: () -> Unit) {
        onStopClick = listener
    }

    fun setOnDownloadConfirm(listener: () -> Unit) {
        onDownloadConfirm = listener
    }

    fun setOnDownloadCancel(listener: () -> Unit) {
        onDownloadCancel = listener
    }

    fun setOnDownloadPause(listener: () -> Unit) {
        onDownloadPause = listener
    }

    fun setOnDownloadResume(listener: () -> Unit) {
        onDownloadResume = listener
    }

    /** Full-screen preview of a generated picture. */
    fun setOnImageClick(listener: (String) -> Unit) {
        onImageClick = listener
    }

    /** Save a generated picture to the gallery. */
    fun setOnImageLongClick(listener: (String) -> Unit) {
        onImageLongClick = listener
    }

    fun setOnCopyResponse(listener: (String) -> Unit) {
        onCopyResponse = listener
    }

    /** Copy a generation error somewhere the user can paste it. */
    fun setOnImageErrorClick(listener: (String) -> Unit) {
        onImageErrorClick = listener
    }

    /** Draw the same prompt again under a fresh seed, as a new row. */
    fun setOnImageReseed(listener: (Long) -> Unit) {
        onImageReseed = listener
    }

    fun setActiveAiMessage(id: Long) {
        streamRenderHandler.removeCallbacks(flushStreamRender)
        pendingStreamText = null
        pendingStreamId = -1L
        lastStreamRenderAt = 0L
        activeAiId = id
    }

    fun clearActiveAiMessage() {
        streamRenderHandler.removeCallbacks(flushStreamRender)
        pendingStreamText = null
        pendingStreamId = -1L
        lastStreamRenderAt = 0L
        activeAiId = -1L
        activeAiHolder = null
    }

    fun setActiveDownload(id: Long) {
        activeDownloadId = id
        activeDownloadHolder = null
    }

    fun clearActiveDownload() {
        activeDownloadId = -1L
        activeDownloadHolder = null
    }

    /**
     * Direct, in-place progress update for the download card.  Going through
     * submitList() on every progress tick rebinds the item and restarts the
     * progress animation, which makes the card flicker.
     */
    fun updateDownloadProgress(id: Long, fraction: Float, status: String?) {
        if (id == activeDownloadId) {
            activeDownloadHolder?.updateProgress(fraction, status)
        }
    }

    /**
     * In-place progress update for the image bubble. Re-submitting the list
     * would rebind every row and restart the bar animation on each step.
     */
    /**
     * Latest state of every image row that is still drawing, by message id.
     *
     * The submitted list is only replaced when messages appear or disappear;
     * progress and preview frames change several times per second, and pushing
     * each of them through submitList() rebinds the row (restarting the
     * Material progress animation and re-setting the thumbnail), which is what
     * made the bar flicker continuously. onBindViewHolder() reads this map
     * instead, so a rebind - scrolling, a neighbouring message arriving - shows
     * the newest state rather than the progress 0 the list was submitted with.
     */
    private val liveImageItems = HashMap<Long, ChatMessage.ImageResult>()

    /** Records the newest state of a drawing row; repaints only its label. */
    fun updateImageItem(item: ChatMessage.ImageResult, allMessages: List<ChatMessage>? = null) {
        // Two paths write this row - the progress label and the preview frames -
        // and each carries whatever copy of the message its caller had. Keeping
        // the larger progress (and the newer frame) stops the older write from
        // undoing the newer one when a rebind reads the map back.
        val known = liveImageItems[item.id]
        val merged = if (known != null && known.isGenerating && item.isGenerating) {
            item.copy(
                progress = maxOf(item.progress, known.progress).coerceIn(0f, 1f),
                previewBitmap = item.previewBitmap ?: known.previewBitmap
            )
        } else {
            item
        }
        liveImageItems[item.id] = merged
        val holder = activeImageHolder
        // A finished row is not "live" even when its holder is still the active
        // one: failImageResult()/finishImageResult() do not notify the adapter,
        // so a failed draw left activeImageId pointing at the dead row and every
        // later write took the bound branch - repainting a row that no longer
        // needs it and never scheduling the rebind that shows the error. (An
        // earlier attempt compared `merged.id` here instead of `item.id`, which
        // was a no-op: merged is item or item.copy, so the ids are always equal.)
        val isBound = merged.isGenerating && merged.id == activeImageId && holder != null
        if (!isBound) {
            // The row is not the one currently bound: either another image is
            // drawing, or this row is not on screen yet. The frames must not be
            // dropped here - that is what made the preview appear only
            // sometimes, depending on whether the row happened to be bound when
            // the first frames arrived.
            //
            // notifyItemChanged() alone is not enough: it resolves the position
            // through currentList, and the image row is inserted ahead of the
            // assistant bubble, so while that insert is still pending the index
            // is -1 and the rebind is skipped.
            //
            // Re-submitting currentList().toMutableList() is NOT enough either -
            // that was a real defect. The list is a new object but its
            // ImageResult is still the stale copy the adapter holds, so the diff
            // sees nothing changed, onBindViewHolder is never called, and the
            // new progress sat in liveImageItems with nobody to read it. The
            // merged item has to be planted into the list being submitted.
            // Throttled, because a rebind re-creates the row and a submit per
            // frame is exactly the flicker this avoids.
            if (item.isGenerating) {
                val now = SystemClock.elapsedRealtime()
                val last = lastRebindAt[item.id] ?: 0L
                if (now - last >= REBIND_INTERVAL_MS) {
                    // Plant the merged image into the CALLER's list, not into
                    // currentList: currentList carries copies of every other row
                    // taken at the time of the last submit, so re-submitting it
                    // makes later diffs compare a stale row against an equally
                    // stale row and skip the rebind - which is how the assistant
                    // bubble kept its spinner after the draw.
                    val list = (allMessages ?: currentList).toMutableList()
                    val at = list.indexOfFirst { it.id == item.id }
                    if (at >= 0) {
                        lastRebindAt[item.id] = now
                        list[at] = merged
                        submitList(list)
                    }
                }
            } else {
                liveImageItems.remove(item.id)
            }
            return
        }
        holder.updateProgress(merged.id, merged.progress, merged.stage)
        merged.previewBitmap?.let { holder.showPreview(it) }
    }

    /** Drops the live state of a row that finished or was removed. */
    fun forgetImageItem(id: Long) {
        liveImageItems.remove(id)
    }
    /**
     * Swaps in a live preview frame. Returns false when the row is no longer
     * bound, so the caller can recycle the bitmap.
     */
    fun showImagePreview(id: Long, bitmap: Bitmap): Boolean {
        val holder = activeImageHolder
        if (id != activeImageId || holder == null) return false
        return holder.showPreview(bitmap)
    }

    fun updateStreamingText(id: Long, text: String) {
        if (id != activeAiId) return
        val now = SystemClock.elapsedRealtime()
        val elapsed = now - lastStreamRenderAt
        if (lastStreamRenderAt == 0L || elapsed >= STREAM_RENDER_INTERVAL_MS) {
            streamRenderHandler.removeCallbacks(flushStreamRender)
            pendingStreamText = null
            pendingStreamId = -1L
            lastStreamRenderAt = now
            activeAiHolder?.updateText(text)
        } else {
            val wasPending = pendingStreamText != null
            pendingStreamId = id
            pendingStreamText = text
            if (!wasPending) {
                streamRenderHandler.postDelayed(flushStreamRender, STREAM_RENDER_INTERVAL_MS - elapsed)
            }
        }
    }

    /**
     * Shows the "reply is coming" spinner on the bubble that [updateStreamingText]
     * will feed. Falls back to a rebind when the row is not bound yet (the
     * picture was just inserted/removed around it), because [updateStreamingText]
     * silently drops updates while there is no holder and the bubble would stay
     * frozen until the stream ends.
     */
    fun showPendingReply(id: Long, waiting: Boolean) {
        if (id != activeAiId) return
        val holder = activeAiHolder
        if (holder == null) {
            notifyItemChanged(indexOf(id))
            return
        }
        holder.showPending(waiting)
    }

    private fun indexOf(id: Long): Int {
        val items = currentList
        for (i in items.indices) {
            if (items[i].id == id) return i
        }
        return -1
    }

    fun updatePrefillStatus(id: Long, status: String?) {
        if (id != activeAiId) return
        activeAiHolder?.updatePrefillStatus(status)
    }

    fun setGeneratingDone(id: Long) {
        if (id == activeAiId) {
            activeAiHolder?.setStopButtonVisible(false)
        }
    }

    // The draft keeps its welcome card so it can return after cancelling a download.
    // Never include it in a transcript, including image preview updates.
    var onRowsChanged: (() -> Unit)? = null

    override fun onCurrentListChanged(previousList: List<ChatMessage>, currentList: List<ChatMessage>) {
        super.onCurrentListChanged(previousList, currentList)
        onRowsChanged?.invoke()
    }

    override fun submitList(list: List<ChatMessage>?) = submitList(list, null)

    override fun submitList(list: List<ChatMessage>?, commitCallback: Runnable?) {
        super.submitList(list?.visibleChatRows(), commitCallback)
    }

    override fun getItemViewType(position: Int): Int {
        return when (getItem(position)) {
            is ChatMessage.WelcomeCard -> TYPE_WELCOME
            is ChatMessage.UserMessage -> TYPE_USER
            is ChatMessage.AiMessage -> TYPE_AI
            is ChatMessage.ModelDownloadPrompt -> TYPE_DOWNLOAD
            is ChatMessage.ImageResult -> TYPE_IMAGE_RESULT
            is ChatMessage.ToolCall -> TYPE_TOOL_CALL
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        return when (viewType) {
            TYPE_WELCOME -> {
                val view = LayoutInflater.from(parent.context)
                    .inflate(R.layout.item_welcome_card, parent, false)
                WelcomeViewHolder(view)
            }
            TYPE_USER -> {
                val view = LayoutInflater.from(parent.context)
                    .inflate(R.layout.item_user_message, parent, false)
                UserMessageViewHolder(view)
            }
            TYPE_AI -> {
                val view = LayoutInflater.from(parent.context)
                    .inflate(R.layout.item_ai_message, parent, false)
                AiMessageViewHolder(view)
            }
            TYPE_DOWNLOAD -> {
                val view = LayoutInflater.from(parent.context)
                    .inflate(R.layout.item_download_prompt, parent, false)
                DownloadPromptViewHolder(view)
            }
            TYPE_IMAGE_RESULT -> {
                val view = LayoutInflater.from(parent.context)
                    .inflate(R.layout.item_image_result, parent, false)
                ImageResultViewHolder(view)
            }
            TYPE_TOOL_CALL -> {
                val view = LayoutInflater.from(parent.context)
                    .inflate(R.layout.item_tool_call, parent, false)
                ToolCallViewHolder(view)
            }
            else -> throw IllegalArgumentException("Unknown view type: $viewType")
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = getItem(position)) {
            is ChatMessage.WelcomeCard -> (holder as WelcomeViewHolder).bind(item)
            is ChatMessage.UserMessage -> (holder as UserMessageViewHolder).bind(item)
            is ChatMessage.AiMessage -> {
                val aiHolder = holder as AiMessageViewHolder
                aiHolder.bind(item)
                if (item.id == activeAiId) {
                    activeAiHolder = aiHolder
                } else if (aiHolder == activeAiHolder) {
                    // The row was rebound with a newer copy of the streaming
                    // bubble (the code below the image tool replaces the whole
                    // message, so its id no longer matched). Dropping it left
                    // updateStreamingText() with nothing to update and the
                    // reply stayed invisible until the stream finished.
                    activeAiId = item.id
                }
            }
            is ChatMessage.ModelDownloadPrompt -> {
                val promptHolder = holder as DownloadPromptViewHolder
                promptHolder.bind(item)
                if (item.id == activeDownloadId) {
                    activeDownloadHolder = promptHolder
                }
            }
            is ChatMessage.ImageResult -> {
                val imageHolder = holder as ImageResultViewHolder
                // A rebind must show the newest progress/preview of a drawing
                // row, not the snapshot the list was submitted with.
                val live = if (item.isGenerating) liveImageItems[item.id] else null
                imageHolder.bind(live ?: item)
                // Identity check, not id: a finishing row can be bound into the
                // very holder that was tracking it, and leaving that holder as
                // the active target made the next draw's progress land on a row
                // that was no longer generating.
                if (imageHolder == activeImageHolder && !item.isGenerating) {
                    activeImageHolder = null
                    activeImageId = -1L
                }
                if (item.isGenerating) {
                    activeImageHolder = imageHolder
                    activeImageId = item.id
                } else {
                    liveImageItems.remove(item.id)
                    lastRebindAt.remove(item.id)
                }
            }
            is ChatMessage.ToolCall -> (holder as ToolCallViewHolder).bind(item)
        }
    }

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        if (holder is ToolCallViewHolder) holder.releasePanel()
        if (holder is AiMessageViewHolder) {
            holder.onRecycled()
            if (holder == activeAiHolder) {
                activeAiHolder = null
            }
        }
        if (holder is DownloadPromptViewHolder && holder == activeDownloadHolder) {
            activeDownloadHolder = null
        }
        if (holder is ImageResultViewHolder) {
            holder.clearPendingDecode()
            if (holder == activeImageHolder) {
                activeImageHolder = null
                activeImageId = -1L
            }
        }
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        streamRenderHandler.removeCallbacksAndMessages(null)
        activeAiHolder = null
        activeDownloadHolder = null
        activeImageHolder = null
        activeImageId = -1L
        expandedToolCalls.clear()
    }

    /** A tool call the agent made: its name, what it was asked, and how it went. Tap to read all of it. */
    inner class ToolCallViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val progress: ProgressBar = itemView.findViewById(R.id.progress_tool)
        private val stateIcon: ImageView = itemView.findViewById(R.id.iv_tool_state)
        private val tvName: TextView = itemView.findViewById(R.id.tv_tool_name)
        private val tvArguments: TextView = itemView.findViewById(R.id.tv_tool_arguments)
        private val tvResult: TextView = itemView.findViewById(R.id.tv_tool_result)
        private val panel: FrameLayout = itemView.findViewById(R.id.panel_tool)
        private val stageRow: View = itemView.findViewById(R.id.layout_tool_stage)
        private val stageNote: TextView = itemView.findViewById(R.id.tv_tool_in_stage)
        private val stageButton: View = itemView.findViewById(R.id.btn_tool_stage)
        private var recoveryCard: View? = null

        private fun bindRecovery(item: ChatMessage.ToolCall) {
            val hint = recovery?.takeIf { recoveryRow == item.id && it.callId == item.callId && item.isError && !item.isRunning }
            if (hint == null) {
                recoveryCard?.visibility = View.GONE
                return
            }
            val card = recoveryCard ?: itemView.findViewById<android.view.ViewStub>(R.id.stub_recovery).inflate()
                .also { recoveryCard = it }
            card.visibility = View.VISIBLE
            val paste = hint.action == ChatRecovery.Action.PASTE_TEXT
            card.findViewById<TextView>(R.id.recovery_heading).setText(if (paste) R.string.recovery_paste else R.string.recovery_change)
            card.findViewById<TextView>(R.id.recovery_body).setText(if (paste) R.string.recovery_paste_body else R.string.recovery_change_body)
            card.findViewById<View>(R.id.recovery_accept).setOnClickListener { onRecovery?.invoke(hint, RecoveryClick.OPEN) }
            card.findViewById<View>(R.id.recovery_why).setOnClickListener { onRecovery?.invoke(hint, RecoveryClick.WHY) }
            card.findViewById<View>(R.id.recovery_dismiss).setOnClickListener { onRecovery?.invoke(hint, RecoveryClick.DISMISS) }
        }
        private var boundId: Long = -1L

        fun bind(item: ChatMessage.ToolCall) {
            bindRecovery(item)
            val context = itemView.context
            val expanded = item.id in expandedToolCalls
            boundId = item.id
            tvName.text = item.name
            tvArguments.text = ToolCallText.arguments(item.arguments)
            tvArguments.maxLines = if (expanded) Int.MAX_VALUE else COLLAPSED_ARGUMENT_LINES
            itemView.setOnClickListener { toggleExpanded(item.id) }
            // A panel is shown whole in the card, and comes back on a tap when it was let go for another.
            // While the stage is beside the chat it can stand there instead: the card then says where it is.
            // One that a later render_ui took the place of is shown no more: the chat keeps one panel on a line, the newest.
            val taken = item.ui != null && currentList.any { it is ChatMessage.ToolCall && it.ui?.replaces == item.callId }
            val shown = item.ui?.takeUnless { taken }
            val inStage = shown != null && item.callId == stageCallId
            // Posted: moving it changes other cards, which cannot be done while this one is being drawn.
            if (shown?.replaces != null && shown.replaces == stageCallId) itemView.post { onStagePanelReplaced?.invoke(item) }
            val offered = shown != null && !item.isRunning && onOpenInStage != null
            when {
                shown == null || item.isRunning -> {
                    uiPanels?.release(panel)
                    panel.visibility = View.GONE
                }

                inStage -> {
                    uiPanels?.release(panel)
                    panel.visibility = View.GONE
                }

                else -> {
                    panel.visibility = View.VISIBLE
                    panel.tag = item.id
                    uiPanels?.show(panel, shown, item.callId)
                }
            }
            stageRow.visibility = if (offered) View.VISIBLE else View.GONE
            stageNote.visibility = if (inStage) View.VISIBLE else View.GONE
            stageButton.visibility = if (offered && !inStage) View.VISIBLE else View.GONE
            stageButton.setOnClickListener { onOpenInStage?.invoke(item) }
            if (item.isRunning) {
                progress.visibility = View.VISIBLE
                stateIcon.visibility = View.GONE
                tvResult.visibility = View.GONE
                itemView.contentDescription = context.getString(R.string.tool_call_running, item.name)
                return
            }
            progress.visibility = View.GONE
            stateIcon.visibility = View.VISIBLE
            val failed = item.isError
            stateIcon.setImageResource(if (failed) R.drawable.ic_close else R.drawable.ic_check)
            val colorAttribute = if (failed) com.google.android.material.R.attr.colorError else com.google.android.material.R.attr.colorPrimary
            stateIcon.imageTintList = ColorStateList.valueOf(MaterialColors.getColor(stateIcon, colorAttribute))
            tvResult.visibility = View.VISIBLE
            tvResult.maxLines = if (expanded) Int.MAX_VALUE else COLLAPSED_RESULT_LINES
            val result = item.result
            tvResult.text = when {
                // A run that was cut short (process killed, engine lost) leaves the call unfinished.
                result == null -> context.getString(R.string.tool_call_interrupted)
                taken -> context.getString(R.string.tool_panel_replaced)
                expanded -> result
                else -> result.take(COLLAPSED_RESULT_CHARS)
            }
            itemView.contentDescription = tvName.text
        }

        /** The card is leaving: its panel's WebView goes with it. */
        fun releasePanel() {
            uiPanels?.release(panel)
        }

        private fun toggleExpanded(id: Long) {
            if (!expandedToolCalls.remove(id)) expandedToolCalls += id
            val position = indexOf(id)
            if (position >= 0) notifyItemChanged(position)
        }
    }

    inner class WelcomeViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val title: TextView = itemView.findViewById(R.id.tv_welcome_title)
        private val subtitle: TextView = itemView.findViewById(R.id.tv_welcome_desc)
        private val first: TextView = itemView.findViewById(R.id.btn_suggestion_1)
        private val second: TextView = itemView.findViewById(R.id.btn_suggestion_2)
        private val third: TextView = itemView.findViewById(R.id.btn_suggestion_3)

        private fun TextView.action(label: Int, icon: Int, prompt: Int = label) {
            setText(label)
            setCompoundDrawablesRelativeWithIntrinsicBounds(icon, 0, R.drawable.ic_starter_arrow, 0)
            setOnClickListener { onSuggestionClick?.invoke(context.getString(prompt)) }
        }

        fun bind(item: ChatMessage.WelcomeCard) {
            title.setText(if (item.isImageMode) R.string.welcome_title_image else R.string.welcome_title)
            subtitle.setText(if (item.isImageMode) R.string.welcome_desc_image else R.string.welcome_desc)
            if (item.isImageMode) {
                first.action(R.string.suggestion_image_1, R.drawable.ic_starter_flower)
                second.action(R.string.suggestion_image_2, R.drawable.ic_starter_photo)
                third.action(R.string.suggestion_image_3, R.drawable.ic_starter_idea)
                return
            }
            first.action(R.string.starter_plan, R.drawable.ic_starter_plan, R.string.starter_plan_prompt)
            second.action(R.string.starter_write, R.drawable.ic_starter_write, R.string.starter_write_prompt)
            if (item.isTextOnly) {
                third.action(R.string.starter_learn, R.drawable.ic_starter_idea, R.string.starter_learn_prompt)
            } else {
                third.setText(R.string.starter_photo)
                third.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_starter_photo, 0, R.drawable.ic_starter_arrow, 0)
                third.setOnClickListener { onSuggestionImageClick?.invoke() }
            }
        }
    }

    inner class DownloadPromptViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvTitle: TextView = itemView.findViewById(R.id.tv_download_title)
        private val tvStatus: TextView = itemView.findViewById(R.id.tv_download_status)
        private val progress: LinearProgressIndicator = itemView.findViewById(R.id.progress_download)
        private val layoutButtons: View = itemView.findViewById(R.id.layout_download_buttons)
        private val btnConfirm: MaterialButton = itemView.findViewById(R.id.btn_download_confirm)
        private val btnCancel: MaterialButton = itemView.findViewById(R.id.btn_download_cancel)
        private val btnPause: MaterialButton = itemView.findViewById(R.id.btn_download_pause)
        private val btnResume: MaterialButton = itemView.findViewById(R.id.btn_download_resume)

        fun bind(item: ChatMessage.ModelDownloadPrompt) {
            tvTitle.text = itemView.context.getString(R.string.model_download_prompt, item.modelName)
            layoutButtons.visibility = View.VISIBLE
            if (item.downloading) {
                progress.visibility = View.VISIBLE
                progress.isIndeterminate = false
                progress.setProgressCompat((item.fraction * 100f).toInt().coerceIn(0, 100), false)
                applyStatus(item.status)
            } else {
                progress.visibility = View.GONE
                tvStatus.visibility = View.GONE
            }
            btnConfirm.visibility = if (!item.downloading) View.VISIBLE else View.GONE
            btnCancel.visibility = if (!item.downloading || item.paused) View.VISIBLE else View.GONE
            btnPause.visibility = if (item.downloading && !item.paused) View.VISIBLE else View.GONE
            btnResume.visibility = if (item.downloading && item.paused) View.VISIBLE else View.GONE

            btnConfirm.setOnClickListener { onDownloadConfirm?.invoke() }
            btnCancel.setOnClickListener { onDownloadCancel?.invoke() }
            btnPause.setOnClickListener { onDownloadPause?.invoke() }
            btnResume.setOnClickListener { onDownloadResume?.invoke() }
        }

        /** In-place progress update; avoids rebinding / animation restart. */
        fun updateProgress(fraction: Float, status: String?) {
            progress.visibility = View.VISIBLE
            progress.isIndeterminate = false
            progress.setProgressCompat((fraction * 100f).toInt().coerceIn(0, 100), false)
            applyStatus(status)
        }

        private fun applyStatus(status: String?) {
            if (status != null) {
                tvStatus.visibility = View.VISIBLE
                tvStatus.text = status
            } else {
                tvStatus.visibility = View.GONE
            }
        }
    }

    inner class ImageResultViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvModel: TextView = itemView.findViewById(R.id.tv_image_model)
        private val layoutProgress: View = itemView.findViewById(R.id.layout_image_progress)
        private val tvProgress: TextView = itemView.findViewById(R.id.tv_image_progress)
        private val ivResult: ImageView = itemView.findViewById(R.id.iv_image_result)
        private val tvError: TextView = itemView.findViewById(R.id.tv_image_error)
        private val tvParams: TextView = itemView.findViewById(R.id.tv_image_params)
        private val tvHint: TextView = itemView.findViewById(R.id.tv_image_hint)
        private val tvReseed: TextView = itemView.findViewById(R.id.tv_image_reseed)
        private val progressBar: LinearProgressIndicator = itemView.findViewById(R.id.progress_image_gen)
        // The model that drew this picture is recorded on the message itself
        // (the selection may have changed since), but ImageResult carries no
        // model name; the label is therefore only shown while generating.
        private var boundPath: String? = null
        // Id of the draw this row is showing, and the furthest the bar has got.
        // bind() receives whatever copy of the item the list holds, and the
        // progress label and the preview frames are written by two different
        // paths, so that copy is not always the newest one. Without a floor the
        // bar stepped back to the older value on every rebind - the flicker.
        private var progressItemId: Long = -1L
        private var maxProgress: Float = 0f

        fun clearPendingDecode() {
            boundPath = null
        }

        private fun applyFinishedImageUi(item: ChatMessage.ImageResult, path: String, bitmap: Bitmap?) {
            ivResult.setImageBitmap(bitmap)
            val available = bitmap != null
            ivResult.visibility = if (available) View.VISIBLE else View.GONE
            tvHint.visibility = if (available) View.VISIBLE else View.GONE
            // Only a finished picture can be redrawn, and only for a
            // draw the user asked for: a tool call belongs to the model
            // turn that asked for it.
            tvReseed.visibility =
                if (available && !item.requestedByModel && onImageReseed != null) View.VISIBLE else View.GONE
            tvReseed.setOnClickListener { onImageReseed?.invoke(item.id) }
            // Tap opens the picture full screen, long-press offers to
            // save it; both are also reachable from the viewer.
            ivResult.setOnClickListener { if (available) onImageClick?.invoke(path) }
            ivResult.setOnLongClickListener {
                if (available) onImageLongClick?.invoke(path)
                available
            }
            tvHint.setOnClickListener { if (available) onImageClick?.invoke(path) }
        }

        fun bind(item: ChatMessage.ImageResult) {
            val ctx = itemView.context
            // A recycled view may still hold the previous draw's high-water mark;
            // the floor only makes sense within one message.
            if (item.id != progressItemId) {
                progressItemId = item.id
                maxProgress = 0f
            }
            // The card names the checkpoint that draws the picture, not the
            // selection: during a tool turn the selection is the language model.
            tvModel.text = item.imageModelName
                ?: modelNameOrNull(itemView)?.takeIf { it.isNotEmpty() }

            val params = mutableListOf<String>()
            item.paramsText?.let { params += it }
            item.elapsedMs?.let {
                params += ctx.getString(R.string.image_result_elapsed, formatDuration(it))
            }
            if (params.isNotEmpty() && !item.isGenerating && item.error == null) {
                tvParams.text = params.joinToString(" · ")
                tvParams.visibility = View.VISIBLE
            } else {
                tvParams.visibility = View.GONE
            }

            when {
                item.isGenerating -> {
                    boundPath = null
                    layoutProgress.visibility = View.VISIBLE
                    tvError.visibility = View.GONE
                    tvHint.visibility = View.GONE
                    tvReseed.visibility = View.GONE
                    updateProgress(item.id, item.progress, item.stage)
                    val preview = item.previewBitmap
                    if (preview != null) {
                        // Only replace what the view shows when it is a newer
                        // frame. bind() can run after showPreview() painted a
                        // fresh one straight into the ImageView, and rebinding
                        // the slightly older frame made the thumbnail step
                        // backwards (a visible stutter on every rebind).
                        if (ivResult.drawable?.let { it as? BitmapDrawable }?.bitmap !== preview) {
                            ivResult.setImageBitmap(preview)
                        }
                        ivResult.visibility = View.VISIBLE
                    } else {
                        ivResult.setImageDrawable(null)
                        ivResult.visibility = View.GONE
                    }
                }
                item.error != null -> {
                    boundPath = null
                    layoutProgress.visibility = View.GONE
                    ivResult.visibility = View.GONE
                    tvHint.visibility = View.GONE
                    tvReseed.visibility = View.GONE
                    tvError.visibility = View.VISIBLE
                    // Show the engine's own words: "image generation failed"
                    // alone gives the user (and us) nothing to act on. Tap
                    // copies it for a bug report.
                    tvError.text = ctx.getString(R.string.image_error, item.error) +
                        "\n" + ctx.getString(R.string.image_copy_error)
                    tvError.setOnClickListener { onImageErrorClick?.invoke(item.error) }
                }
                else -> {
                    layoutProgress.visibility = View.GONE
                    tvError.visibility = View.GONE
                    val path = item.pngPath
                    if (path == null) {
                        boundPath = null
                        ivResult.setImageDrawable(null)
                        ivResult.visibility = View.GONE
                        tvHint.visibility = View.GONE
                        tvReseed.visibility = View.GONE
                        return
                    }
                    val cached = bitmapCache[path]
                    if (cached != null) {
                        boundPath = path
                        applyFinishedImageUi(item, path, cached)
                    } else if (boundPath != path) {
                        // Decode off the main thread to avoid jank/ANR while
                        // scrolling or opening conversations with generated PNGs.
                        boundPath = path
                        ivResult.setImageDrawable(null)
                        ivResult.visibility = View.GONE
                        tvHint.visibility = View.GONE
                        tvReseed.visibility = View.GONE
                        imageDecodeExecutor.execute {
                            val decoded = runCatching {
                                ImageOutput.decodeForDisplay(path)
                            }.getOrNull()?.also { bitmapCache.put(path, it) }
                            streamRenderHandler.post {
                                if (boundPath == path) {
                                    applyFinishedImageUi(item, path, decoded)
                                }
                            }
                        }
                    }
                }
            }
        }

        fun updateProgress(itemId: Long, fraction: Float, stage: String?) {
            layoutProgress.visibility = View.VISIBLE
            // This path repaints the row without a bind(), so the high-water mark
            // has to be reset here too: a recycled holder still carrying the
            // previous draw's ceiling made maxOf() pin the bar at that old value
            // for the whole draw, while the label underneath kept counting up.
            if (itemId != progressItemId) {
                progressItemId = itemId
                maxProgress = 0f
            }
            if (fraction < 0f) {
                progressBar.isIndeterminate = true
            } else {
                progressBar.isIndeterminate = false
                // The bar never goes backwards within one draw: a stale copy of
                // the item (another write path got there first) must not pull it
                // back down to an earlier percentage.
                val shown = maxOf(fraction, maxProgress).coerceIn(0f, 1f)
                maxProgress = shown
                // No animation: a 500 ms cross-fade per step reads as jitter
                // while the bar is being restarted every step.
                progressBar.setProgressCompat((shown * 100f).toInt().coerceIn(0, 100), false)
            }
            stage?.let { tvProgress.text = it }
        }

        /** Shows a step preview in place of the (not yet existing) result. */
        fun showPreview(bitmap: Bitmap): Boolean {
            ivResult.setImageBitmap(bitmap)
            ivResult.visibility = View.VISIBLE
            return true
        }
        private fun formatDuration(milliseconds: Long): String =
            String.format(java.util.Locale.getDefault(), "%.1fs", milliseconds / 1000.0)
    }

    inner class UserMessageViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvText: TextView = itemView.findViewById(R.id.tv_user_text)
        private val flImageContainer: View = itemView.findViewById(R.id.fl_user_image_container)
        private val ivImage: ImageView = itemView.findViewById(R.id.iv_user_image)
        private val ivVideoBadge: ImageView = itemView.findViewById(R.id.iv_video_play_badge)
        private val tvImageInfo: TextView = itemView.findViewById(R.id.tv_image_info)
        private val progressImage: LinearProgressIndicator = itemView.findViewById(R.id.progress_image)
        private val layoutDocument: View = itemView.findViewById(R.id.layout_user_document)
        private val tvDocumentName: TextView = itemView.findViewById(R.id.tv_user_document_name)
        private val tvDocumentMeta: TextView = itemView.findViewById(R.id.tv_user_document_meta)

        fun bind(item: ChatMessage.UserMessage) {
            tvText.text = item.text
            tvText.visibility = if (item.text.isNotBlank()) View.VISIBLE else View.GONE

            if (!item.documentName.isNullOrBlank()) {
                layoutDocument.visibility = View.VISIBLE
                tvDocumentName.text = item.documentName
                if (!item.documentMeta.isNullOrBlank()) {
                    tvDocumentMeta.visibility = View.VISIBLE
                    tvDocumentMeta.text = item.documentMeta
                } else {
                    tvDocumentMeta.visibility = View.GONE
                }
            } else {
                layoutDocument.visibility = View.GONE
            }

            if (item.imageBitmap != null) {
                ivImage.setImageBitmap(item.imageBitmap)
                flImageContainer.visibility = View.VISIBLE
                ivVideoBadge.visibility = if (item.isVideo) View.VISIBLE else View.GONE
                tvImageInfo.visibility = View.VISIBLE
                tvImageInfo.text = item.imageInfo ?: ""
                progressImage.visibility = if (item.isPrefilling) View.VISIBLE else View.GONE
            } else {
                flImageContainer.visibility = View.GONE
                ivVideoBadge.visibility = View.GONE
                tvImageInfo.visibility = View.GONE
                progressImage.visibility = View.GONE
            }
        }
    }

    inner class AiMessageViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvAiModel: TextView = itemView.findViewById(R.id.tv_ai_model)
        private val tvText: TextView = itemView.findViewById(R.id.tv_ai_text)
        private val tvPendingTail: TextView = itemView.findViewById(R.id.tv_ai_pending_tail)
        private val tvStatus: TextView = itemView.findViewById(R.id.tv_ai_status)
        private val tvMetrics: TextView = itemView.findViewById(R.id.tv_ai_metrics)
        private val layoutActions: View = itemView.findViewById(R.id.layout_ai_actions)
        private val btnCopyResponse: MaterialButton = itemView.findViewById(R.id.btn_copy_response)
        private val btnCopyCode: MaterialButton = itemView.findViewById(R.id.btn_copy_code)
        private val btnStop: MaterialButton = itemView.findViewById(R.id.btn_stop_generating)
        private val layoutThinking: View = itemView.findViewById(R.id.layout_thinking)
        private val layoutThinkingHeader: View = itemView.findViewById(R.id.layout_thinking_header)
        private val tvThinkingArrow: TextView = itemView.findViewById(R.id.tv_thinking_arrow)
        private val tvThinkingLabel: TextView = itemView.findViewById(R.id.tv_thinking_label)
        private val tvThinkingText: TextView = itemView.findViewById(R.id.tv_thinking_text)
        private val dividerThinking: View = itemView.findViewById(R.id.divider_thinking)

        private val prefillStatus: View = itemView.findViewById(R.id.layout_prefill_status)
        private val tvPrefillStatus: TextView = itemView.findViewById(R.id.tv_prefill_status)
        private var thinkingExpanded = false
        private var streamingMinWidth = 0
        private var lastRenderedDisplay: String? = null
        private var lastRenderedWithTables = false
        private var lastRenderedPendingTail: String? = null
        private var lastRenderedThinking: String? = null
        private var lastRenderedThinkingWithTables = false
        private var lastCodeBlockSource: String? = null
        private var lastExtractedCodeBlocks: List<MarkdownCodeBlockExtractor.CodeBlock> = emptyList()

        private val replies: com.google.android.material.chip.ChipGroup = itemView.findViewById(R.id.reply_choices)

        private fun bindChoices(item: ChatMessage.AiMessage) {
            replies.removeAllViews()
            replies.visibility = View.GONE
            val offer = choices?.takeIf {
                item.id == choicesRow && !item.isGenerating && !item.waitingForImage && !item.isLoadingPlaceholder
            } ?: return
            for (option in offer.options) {
                val button = MaterialButton(replies.context, null, com.google.android.material.R.attr.materialButtonOutlinedStyle)
                button.isAllCaps = false
                button.text = option
                button.setOnClickListener { onReplyChoice?.invoke(offer, option) }
                replies.addView(button, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            replies.visibility = View.VISIBLE
        }

        fun bind(item: ChatMessage.AiMessage) {
            bindChoices(item)
            // A tool turn leaves the assistant bubble empty while the image is
            // being drawn: showing it would stack a second model header with no
            // content above the picture.
            val hideWholeBubble = item.waitingForImage && item.text.isBlank()
            itemView.visibility = if (hideWholeBubble) View.GONE else View.VISIBLE
            if (hideWholeBubble) {
                if (lastRenderedWithTables) {
                    unscheduleTableRows(tvText)
                    lastRenderedWithTables = false
                }
                if (lastRenderedThinkingWithTables) {
                    unscheduleTableRows(tvThinkingText)
                    lastRenderedThinkingWithTables = false
                }
                lastRenderedDisplay = null
                clearPendingTail()
                lastRenderedThinking = null
                lastCodeBlockSource = null
                lastExtractedCodeBlocks = emptyList()
                clearCopyActions()
                return
            }
            // A reply from the online model is headed by its name, so it is never taken for the phone's own.
            tvAiModel.text = item.model?.let { itemView.context.getString(R.string.online_reply_label, it) }
                ?: modelNameOrNull(itemView).orEmpty()
            val showStatusInPrefillSpinner = item.isGenerating &&
                item.text.isEmpty() &&
                !item.isLoadingPlaceholder &&
                !item.waitingForImage &&
                !item.status.isNullOrBlank()
            if (!item.status.isNullOrBlank() && !showStatusInPrefillSpinner) {
                tvStatus.text = item.status
                tvStatus.visibility = View.VISIBLE
            } else {
                tvStatus.visibility = View.GONE
            }
            if (!item.isGenerating) {
                streamingMinWidth = 0
                (tvText.parent as? ViewGroup)?.minimumWidth = 0
            }
            // The same spinner block is used for model loading, prefill progress
            // (e.g. "Reading prompt… 2048 / 3072 (480 tok/s)"), and thinking.
            tvPrefillStatus.text = if (showStatusInPrefillSpinner) {
                item.status
            } else {
                itemView.context.getString(
                    when {
                        item.waitingForImage -> R.string.tool_generating_image_short
                        item.isLoadingPlaceholder -> R.string.model_loading_in_progress
                        else -> R.string.thinking_in_progress
                    }
                )
            }
            renderWithThinking(item.text, item.isGenerating)
            val metrics = item.metrics
            if (!item.isGenerating && metrics != null) {
                val parts = mutableListOf<String>()
                metrics.imageProcessingMs?.let {
                    parts += itemView.context.getString(R.string.metric_image_time, formatDuration(it))
                }
                metrics.prefillTokensPerSecond?.let {
                    parts += itemView.context.getString(R.string.metric_prefill, it)
                }
                metrics.decodeTokensPerSecond?.let {
                    parts += itemView.context.getString(R.string.metric_decode, it)
                }
                parts += itemView.context.getString(R.string.metric_total, formatDuration(metrics.totalMs))
                tvMetrics.text = parts.joinToString(itemView.context.getString(R.string.metric_separator))
                tvMetrics.visibility = View.VISIBLE
            } else {
                tvMetrics.visibility = View.GONE
            }
            btnStop.visibility = if (item.isGenerating && !item.isLoadingPlaceholder) View.VISIBLE else View.GONE
            btnStop.setOnClickListener {
                onStopClick?.invoke()
            }
        }

        /**
         * Grows the bubble to say a reply is coming before the first token.
         *
         * The tool flow leaves the assistant bubble empty and collapsed while
         * the picture is drawn, and an empty bubble has nothing to render the
         * spinner into: the picture appeared and then nothing happened until
         * the first token, which on a reloaded model is many seconds later. It
         * shows the text line (blank) and the spinner below the model name,
         * and only once the model is clearly answering ([waiting] false).
         */
        fun showPending(waiting: Boolean) {
            itemView.visibility = View.VISIBLE
            unscheduleTableRows(tvText)
            unscheduleTableRows(tvThinkingText)
            lastRenderedDisplay = null
            lastRenderedWithTables = false
            clearPendingTail()
            lastRenderedThinking = null
            lastRenderedThinkingWithTables = false
            lastCodeBlockSource = null
            lastExtractedCodeBlocks = emptyList()
            clearCopyActions()
            tvText.text = ""
            tvText.visibility = View.VISIBLE
            prefillStatus.visibility = View.VISIBLE
            tvPrefillStatus.text = itemView.context.getString(
                if (waiting) R.string.tool_generating_image_short else R.string.thinking_in_progress
            )
        }

        private fun formatDuration(milliseconds: Long): String =
            String.format(java.util.Locale.getDefault(), "%.1fs", milliseconds / 1000.0)

        fun updatePrefillStatus(status: String?) {
            if (tvText.visibility == View.VISIBLE ||
                tvStatus.visibility == View.VISIBLE ||
                layoutThinking.visibility == View.VISIBLE
            ) {
                return
            }
            prefillStatus.visibility = View.VISIBLE
            tvPrefillStatus.text = status?.takeIf { it.isNotBlank() }
                ?: itemView.context.getString(R.string.thinking_in_progress)
        }

        fun updateText(text: String) {
            val contentLayout = tvText.parent as? ViewGroup
            if (contentLayout != null && contentLayout.width > streamingMinWidth) {
                streamingMinWidth = contentLayout.width
            }
            contentLayout?.minimumWidth = streamingMinWidth
            renderWithThinking(text, true)
        }

        fun onRecycled() {
            clearCopyActions()
            if (lastRenderedWithTables) {
                unscheduleTableRows(tvText)
            }
            if (lastRenderedThinkingWithTables) {
                unscheduleTableRows(tvThinkingText)
            }
            lastRenderedDisplay = null
            lastRenderedWithTables = false
            clearPendingTail()
            lastRenderedThinking = null
            lastRenderedThinkingWithTables = false
        }

        private fun clearPendingTail() {
            if (lastRenderedPendingTail != null || tvPendingTail.visibility != View.GONE) {
                tvPendingTail.visibility = View.GONE
                tvPendingTail.text = ""
                lastRenderedPendingTail = null
            }
        }

        fun setStopButtonVisible(visible: Boolean) {
            btnStop.visibility = if (visible) View.VISIBLE else View.GONE
            if (!visible) prefillStatus.visibility = View.GONE
        }

        private fun renderWithThinking(raw: String, isGenerating: Boolean) {
            // The prefill spinner only makes sense for a plain token stream; a
            // status line (e.g. image tool progress) replaces it.
            prefillStatus.visibility =
                if (isGenerating && raw.isEmpty() && tvStatus.visibility != View.VISIBLE) View.VISIBLE else View.GONE
            val parsed = parseThinkingBlock(raw, isGenerating)

            val thinkingMarkwon = if (isGenerating) streamingMarkwon else markwon
            val thinkingWithTables = !isGenerating

            if (parsed.thinkingText != null) {
                layoutThinking.visibility = View.VISIBLE

                if (parsed.isThinking) {
                    tvThinkingLabel.text = itemView.context.getString(R.string.thinking_in_progress)
                    thinkingExpanded = true
                } else {
                    tvThinkingLabel.text = itemView.context.getString(R.string.thinking_process)
                }

                tvThinkingArrow.text = if (thinkingExpanded) "▾" else "▸"
                tvThinkingText.visibility = if (thinkingExpanded) View.VISIBLE else View.GONE
                dividerThinking.visibility = if (!parsed.isThinking) View.VISIBLE else View.GONE

                val normalizedThinking = MarkdownEscape.normalizeResponseText(parsed.thinkingText)
                if (normalizedThinking != lastRenderedThinking || thinkingWithTables != lastRenderedThinkingWithTables) {
                    if (lastRenderedThinkingWithTables && !thinkingWithTables) {
                        unscheduleTableRows(tvThinkingText)
                    }
                    lastRenderedThinking = normalizedThinking
                    lastRenderedThinkingWithTables = thinkingWithTables
                    MarkdownTablePrewarmer.setMarkdownWithPrewarmedTables(
                        markwon = thinkingMarkwon,
                        textView = tvThinkingText,
                        markdown = normalizedThinking,
                        prewarmTables = thinkingWithTables,
                    )
                }

                layoutThinkingHeader.setOnClickListener {
                    thinkingExpanded = !thinkingExpanded
                    tvThinkingArrow.text = if (thinkingExpanded) "▾" else "▸"
                    tvThinkingText.visibility = if (thinkingExpanded) View.VISIBLE else View.GONE
                }
            } else {
                if (lastRenderedThinkingWithTables) {
                    unscheduleTableRows(tvThinkingText)
                }
                lastRenderedThinking = null
                lastRenderedThinkingWithTables = false
                layoutThinking.visibility = View.GONE
            }

            val display = parsed.responseText
            var normalizedDisplayForCopy: String? = null
            if (display.isNotEmpty()) {
                tvText.visibility = View.VISIBLE
                val normalizedDisplay = MarkdownEscape.normalizeResponseText(display)
                normalizedDisplayForCopy = normalizedDisplay
                val plan = StreamingTableMarkdown.plan(normalizedDisplay, isGenerating)
                val responseMarkwon = if (plan.useTablePlugin) markwon else streamingMarkwon
                if (plan.committedText != lastRenderedDisplay || plan.useTablePlugin != lastRenderedWithTables) {
                    if (lastRenderedWithTables && !plan.useTablePlugin) {
                        unscheduleTableRows(tvText)
                    }
                    lastRenderedDisplay = plan.committedText
                    lastRenderedWithTables = plan.useTablePlugin
                    MarkdownTablePrewarmer.setMarkdownWithPrewarmedTables(
                        markwon = responseMarkwon,
                        textView = tvText,
                        markdown = plan.committedText,
                        prewarmTables = plan.useTablePlugin,
                    )
                }
                val pendingTail = plan.pendingTailText
                if (pendingTail != null) {
                    tvPendingTail.visibility = View.VISIBLE
                    if (pendingTail != lastRenderedPendingTail) {
                        tvPendingTail.text = pendingTail
                        lastRenderedPendingTail = pendingTail
                    }
                } else {
                    clearPendingTail()
                }
            } else {
                if (lastRenderedWithTables) {
                    unscheduleTableRows(tvText)
                }
                lastRenderedDisplay = null
                lastRenderedWithTables = false
                clearPendingTail()
                tvText.visibility = View.GONE
            }
            updateCopyActions(normalizedDisplayForCopy, isGenerating)
        }

        private fun clearCopyActions() {
            layoutActions.visibility = View.GONE
            btnCopyResponse.setOnClickListener(null)
            btnCopyCode.visibility = View.GONE
            btnCopyCode.setOnClickListener(null)
        }

        private fun updateCopyActions(normalizedDisplay: String?, isGenerating: Boolean) {
            // Keep the action row hidden while streaming so token updates never
            // cause RecyclerView height jitter or re-layout mid-generation.
            if (isGenerating || normalizedDisplay.isNullOrBlank()) {
                clearCopyActions()
                return
            }
            // Markwon table rows are replacement spans. Copy the underlying
            // response Markdown so cells survive and hidden thinking stays out.
            layoutActions.visibility = View.VISIBLE
            btnCopyResponse.setOnClickListener { onCopyResponse?.invoke(normalizedDisplay) }
            val blocks = if (normalizedDisplay == lastCodeBlockSource) {
                lastExtractedCodeBlocks
            } else {
                MarkdownCodeBlockExtractor.extract(normalizedDisplay).also {
                    lastCodeBlockSource = normalizedDisplay
                    lastExtractedCodeBlocks = it
                }
            }
            if (blocks.isEmpty()) {
                btnCopyCode.visibility = View.GONE
                btnCopyCode.setOnClickListener(null)
                return
            }
            val ctx = itemView.context
            btnCopyCode.text = if (blocks.size == 1) {
                ctx.getString(R.string.copy_code)
            } else {
                ctx.getString(R.string.copy_code_count, blocks.size)
            }
            btnCopyCode.visibility = View.VISIBLE
            btnCopyCode.setOnClickListener {
                if (blocks.size == 1) {
                    copyCodeBlock(ctx, blocks[0])
                } else {
                    showCodeBlockPicker(ctx, blocks)
                }
            }
        }

        private fun copyCodeBlock(ctx: Context, block: MarkdownCodeBlockExtractor.CodeBlock) {
            val clipboard = ctx.getSystemService(ClipboardManager::class.java)
            clipboard?.setPrimaryClip(ClipData.newPlainText("Code", block.code))
            val toastText = if (block.language.isNotBlank()) {
                ctx.getString(R.string.code_copied_with_lang, block.language)
            } else {
                ctx.getString(R.string.code_copied)
            }
            Toast.makeText(ctx, toastText, Toast.LENGTH_SHORT).show()
        }

        private fun showCodeBlockPicker(
            ctx: Context,
            blocks: List<MarkdownCodeBlockExtractor.CodeBlock>
        ) {
            val activity = findActivity(ctx)
            if (activity != null && (activity.isFinishing || activity.isDestroyed)) return
            val genericLabel = ctx.getString(R.string.copy_code_generic_label)
            val labels = blocks.map { block ->
                val title = MarkdownCodeBlockExtractor.formatBlockLabel(block, genericLabel)
                val preview = MarkdownCodeBlockExtractor.firstLinePreview(block.code)
                if (preview.isNotEmpty()) "$title · $preview" else title
            }.toTypedArray()
            AlertDialog.Builder(ctx)
                .setTitle(R.string.copy_code_picker_title)
                .setItems(labels) { _, which ->
                    blocks.getOrNull(which)?.let { copyCodeBlock(ctx, it) }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }

        private fun findActivity(context: Context): Activity? {
            var current: Context? = context
            while (current is ContextWrapper) {
                if (current is Activity) return current
                current = current.baseContext
            }
            return current as? Activity
        }

        private fun parseThinkingBlock(text: String, isGenerating: Boolean): ParsedThinking {
            val thinkStart = text.indexOf("<think>")
            if (thinkStart < 0) {
                return ParsedThinking(null, text, false)
            }

            val contentAfterTag = text.substring(thinkStart + "<think>".length)
            val thinkEnd = contentAfterTag.indexOf("</think>")

            return if (thinkEnd < 0) {
                if (!isGenerating) {
                    return ParsedThinking(null, contentAfterTag.trimStart(), false)
                }
                ParsedThinking(
                    thinkingText = contentAfterTag.trim(),
                    responseText = "",
                    isThinking = true
                )
            } else {
                ParsedThinking(
                    thinkingText = contentAfterTag.substring(0, thinkEnd).trim(),
                    responseText = contentAfterTag.substring(thinkEnd + "</think>".length).trimStart('\n'),
                    isThinking = false
                )
            }
        }
    }

    private data class ParsedThinking(
        val thinkingText: String?,
        val responseText: String,
        val isThinking: Boolean
    )

    class DiffCallback : DiffUtil.ItemCallback<ChatMessage>() {
        override fun areItemsTheSame(oldItem: ChatMessage, newItem: ChatMessage): Boolean {
            return oldItem.id == newItem.id
        }

        override fun areContentsTheSame(oldItem: ChatMessage, newItem: ChatMessage): Boolean {
            return when {
                oldItem is ChatMessage.UserMessage && newItem is ChatMessage.UserMessage ->
                    oldItem.text == newItem.text &&
                            oldItem.imageBitmap == newItem.imageBitmap &&
                            oldItem.imageInfo == newItem.imageInfo &&
                            oldItem.isPrefilling == newItem.isPrefilling &&
                            oldItem.isVideo == newItem.isVideo &&
                            oldItem.documentName == newItem.documentName &&
                            oldItem.documentMeta == newItem.documentMeta
                oldItem is ChatMessage.AiMessage && newItem is ChatMessage.AiMessage ->
                    // waitingForImage and status are part of the bubble: a
                    // submitList() that only changed them was treated as
                    // "same content" and never rebound, so the spinner the
                    // model's turn needs never appeared after the picture.
                    oldItem.isGenerating == newItem.isGenerating &&
                            oldItem.waitingForImage == newItem.waitingForImage &&
                            oldItem.status == newItem.status &&
                            oldItem.model == newItem.model &&
                            (oldItem.isGenerating || (oldItem.text == newItem.text && oldItem.metrics == newItem.metrics))
                oldItem is ChatMessage.WelcomeCard && newItem is ChatMessage.WelcomeCard ->
                    oldItem.isTextOnly == newItem.isTextOnly &&
                            oldItem.isImageMode == newItem.isImageMode
                oldItem is ChatMessage.ImageResult && newItem is ChatMessage.ImageResult ->
                    oldItem.isGenerating == newItem.isGenerating &&
                            oldItem.progress == newItem.progress &&
                            oldItem.stage == newItem.stage &&
                            // Presence, not identity: every step brings a new
                            // Bitmap, and comparing identities rebound the row
                            // on every frame. The new frame is painted directly
                            // into the bound view by showPreview(), so a rebind
                            // is only needed when a preview first appears or
                            // disappears (which decides GONE vs VISIBLE).
                            (oldItem.previewBitmap != null) == (newItem.previewBitmap != null) &&
                            oldItem.pngPath == newItem.pngPath &&
                            oldItem.error == newItem.error &&
                            oldItem.paramsText == newItem.paramsText &&
                            oldItem.elapsedMs == newItem.elapsedMs
                oldItem is ChatMessage.ModelDownloadPrompt && newItem is ChatMessage.ModelDownloadPrompt ->
                    oldItem.modelName == newItem.modelName &&
                            oldItem.downloading == newItem.downloading &&
                            oldItem.paused == newItem.paused &&
                            oldItem.fraction == newItem.fraction &&
                            oldItem.status == newItem.status
                oldItem is ChatMessage.ToolCall && newItem is ChatMessage.ToolCall ->
                    oldItem.name == newItem.name &&
                            oldItem.arguments == newItem.arguments &&
                            oldItem.isRunning == newItem.isRunning &&
                            oldItem.isError == newItem.isError &&
                            oldItem.result == newItem.result
                else -> false
            }
        }
    }
}
