package com.mobiinfer.demo

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.graphics.Typeface
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ListPopupWindow
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.drawerlayout.widget.DrawerLayout
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.CircularProgressIndicator
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.textfield.TextInputEditText
import com.mobiinfer.demo.LocalServerChatClient
import com.mobiinfer.demo.agent.AgentRunRenderer
import com.mobiinfer.demo.agent.AgentChatHost
import com.mobiinfer.demo.agent.AgentRuntimeProvider
import com.mobiinfer.demo.agent.AgentTranscript
import com.mobiinfer.demo.agent.AppEvent
import com.mobiinfer.demo.agent.decision.ChatRecovery
import com.mobiinfer.demo.agent.decision.ReplyChoices
import com.mobiinfer.demo.agent.ChatTranscript
import com.mobiinfer.demo.agent.RunSnapshot
import com.mobiinfer.demo.agent.SlashCommand
import com.mobiinfer.demo.agent.device.AccessPrompter
import com.mobiinfer.demo.agent.device.Capability
import com.mobiinfer.demo.agent.device.CapabilityText
import com.mobiinfer.demo.agent.online.ChatRoute
import com.mobiinfer.demo.agent.online.OnlineSettings
import com.mobiinfer.demo.agent.online.OnlineTurn
import com.mobiinfer.demo.agent.secrets.PastedKey
import com.mobiinfer.demo.agent.secrets.Secrets
import com.mobiinfer.demo.agent.ui.UiPanel
import com.mobiinfer.demo.agent.ui.UiPanelPolicy
import com.mobiinfer.demo.agent.ui.UiPanels
import com.mobiinfer.demo.agent.userMessage
import com.mobiinfer.demo.control.ChatScreen
import com.mobiinfer.demo.control.ControlController
import com.mobiinfer.demo.control.PendingQuestions
import com.mobiinfer.demo.control.ScreenBridge
import com.mobiinfer.demo.control.ScreenCommand
import com.mobiinfer.demo.control.ScreenCommands
import com.mobiinfer.demo.control.ScreenState
import com.mobiinfer.demo.control.WindowTracking
import com.mobiinfer.demo.imagegen.ImageTool
import com.mobiinfer.demo.imagegen.SystemPrompts
import com.mobiinfer.demo.monitor.EnginePill
import com.mobiinfer.demo.monitor.EngineShade
import com.mobiinfer.demo.monitor.EngineTelemetry
import com.mobiinfer.demo.monitor.StagePane
import com.mobiinfer.demo.monitor.ComparisonPane
import com.mobiinfer.demo.agent.ui.StageComparison
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

// sendUserPrompt returns a cold flow. Only intercept upstream failures, so
// cancellation and errors from the UI collector still propagate.
internal suspend fun Flow<String>.collectImageContinuation(onToken: suspend (String) -> Unit): Exception? {
    var failure: Exception? = null
    catch { error ->
        if (error !is Exception || error is CancellationException) throw error
        failure = error
    }.collect { onToken(it) }
    return failure
}

class MainActivity : AppCompatActivity() {

    private lateinit var recyclerChat: RecyclerView
    private lateinit var chatAdapter: ChatAdapter
    private lateinit var etInput: TextInputEditText
    private lateinit var btnSend: ImageButton
    private lateinit var btnImage: ImageButton
    private lateinit var btnDocument: ImageButton
    private lateinit var btnThink: MaterialButton
    private lateinit var layoutDocumentAttachment: View
    private lateinit var tvDocumentName: TextView
    private lateinit var tvDocumentMeta: TextView
    private lateinit var btnExpandDocumentContext: MaterialButton
    private lateinit var progressDocumentExtract: LinearProgressIndicator
    private lateinit var btnRemoveDocument: ImageButton
    private lateinit var layoutImageAttachment: View
    private lateinit var ivStagedImageThumb: ImageView
    private lateinit var progressStagedImage: CircularProgressIndicator
    private lateinit var tvStagedImageName: TextView
    private lateinit var tvStagedImageMeta: TextView
    private lateinit var btnRemoveImage: ImageButton
    private lateinit var btnModelManager: ImageButton
    private lateinit var btnModelSelect: ImageButton
    private lateinit var cardInputBar: View
    private lateinit var appBarLayout: AppBarLayout
    private lateinit var tvTitleModel: TextView
    private lateinit var loadingOverlay: View
    private lateinit var tvLoadingText: TextView
    private lateinit var localApiStatusCapsule: LocalApiStatusCapsule
    private lateinit var imageApiStatusCapsule: ImageApiStatusCapsule
    private lateinit var drawerLayout: DrawerLayout
    private lateinit var recyclerConversations: RecyclerView
    private lateinit var conversationAdapter: ConversationAdapter

    private var currentConversationId: String? = null
    private var conversationLoadJob: Job? = null
    private var conversationListJob: Job? = null
    private var exportConversationJob: Job? = null
    private var conversationLoadToken = 0L
    private var isLoadingConversation = false
    // Set when the UI is showing a conversation whose history still needs to be
    // pushed into the engine (cold start, model reload, or conversation switch).
    private var pendingRestore = false
    // Throttle for the in-flight streaming checkpoint (see [persistDuringStreaming]).
    private var lastStreamPersistAt = 0L
    // While the model streams, only keep the list pinned to the bottom when the
    // user has not scrolled away. Scrolling up disables it until they return to
    // the bottom (or send a new message).
    private var autoFollowStreaming = true
    private val bottomSettleAnchor = StreamingBottomAnchor()
    private var bottomSettleListenerAttached = false
    private var bottomSettlePinPosted = false
    private var bottomSettleTimeoutRunnable: Runnable? = null

    private val bottomSettlePinRunnable = Runnable {
        bottomSettlePinPosted = false
        if (bottomSettleAnchor.isArmed) {
            pinChatToBottomNow(onlyIfFollowing = true)
        }
    }

    private val bottomSettleLayoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        if (!bottomSettleAnchor.isArmed) {
            detachBottomSettleObservers()
            return@OnLayoutChangeListener
        }
        val adapterCount = chatAdapter.itemCount
        val layoutManager = recyclerChat.layoutManager as? LinearLayoutManager
        val lastItemHeight = if (layoutManager != null && adapterCount > 0) {
            layoutManager.findViewByPosition(adapterCount - 1)
                ?.let { measureLastItemSpan(layoutManager, it) } ?: 0
        } else {
            0
        }
        val action = bottomSettleAnchor.onLayoutChanged(
            nowMs = SystemClock.uptimeMillis(),
            autoFollow = autoFollowStreaming,
            itemCount = adapterCount,
            lastItemHeight = lastItemHeight,
            recyclerHeight = recyclerChat.height,
            paddingTop = recyclerChat.paddingTop,
            paddingBottom = recyclerChat.paddingBottom,
            canScrollDown = recyclerChat.canScrollVertically(1),
        )
        when (action) {
            StreamingBottomAnchor.LayoutAction.PIN_BOTTOM -> {
                if (!bottomSettlePinPosted) {
                    bottomSettlePinPosted = true
                    recyclerChat.post(bottomSettlePinRunnable)
                }
            }
            StreamingBottomAnchor.LayoutAction.DISARM -> detachBottomSettleObservers()
            StreamingBottomAnchor.LayoutAction.NONE -> Unit
        }
    }

    private lateinit var engine: LlamaEngine
    private var generationJob: Job? = null

    // The agent's switch, and how its live run is drawn into the chat list.
    // The run itself belongs to AgentRuntime and outlives this screen.
    private lateinit var btnAgent: MaterialButton
    private lateinit var btnOnline: MaterialButton
    private var agentRenderer = AgentRunRenderer(
        AgentRunRenderer.Labels(
            stopped = { getString(R.string.agent_run_stopped) },
            failed = { reason -> getString(R.string.agent_run_failed, reason) },
            fellBack = { getString(R.string.online_fell_back) },
        ),
    )
    // Set by the screen that started the run in progress; a screen rebuilt
    // meanwhile finds the run's saved items in the list instead.
    private var agentRunStartedHere = false

    // The assistant's bubble, which runs the agent on a thread of its own.
    // Text it hands over goes to the agent whatever the Agent toggle says,
    // until it is sent or given back to the user.
    private var pendingAssistantSend: String? = null
    // What the assistant's thread last looked like to this screen.
    private var assistantRevision = -1
    /** How the assistant's host reaches this screen while it shows the assistant's thread. */
    private val assistantScreen = AgentChatHost.Screen { text ->
        !isFinishing && !isDestroyed && tryAgentSend(text, promptAlreadyListed = false)
    }

    /**
     * How the control endpoint reaches this screen: what it shows, and
     * sending, stopping, opening and drafting as they are done here. Called
     * on the main thread, and only while the screen is started.
     */
    private val controlScreen = object : ChatScreen {
        override fun snapshot() = ScreenState(
            resumed = isActivityResumed && !isFinishing && !isDestroyed,
            conversation = currentConversationId,
            busy = isBusy(),
            generating = generationJob?.isActive == true,
            agentRunning = isAgentRunning(),
            draft = if (::etInput.isInitialized) etInput.text?.toString() else null,
            messageCount = messages.size,
            streaming = (messages.lastOrNull() as? ChatMessage.AiMessage)?.takeIf { it.isGenerating }?.text,
            shade = engineShade?.isShowing == true,
            drawer = ::drawerLayout.isInitialized && drawerLayout.isDrawerOpen(GravityCompat.START),
            stage = stageShown,
            stagePanel = stagePanel?.first?.title,
        )

        // A turn going takes a steer through the agent; a plain one takes nothing until it ends, as for the user.
        override fun send(text: String): Boolean {
            if (isFinishing || isDestroyed || isLoadingConversation) return false
            if (isBusy() && !isAgentRunning()) return false
            sendFromPanel(text)
            return true
        }

        override fun cancel() = cancelActiveGeneration()

        override fun openConversation(id: String) = openConversation(id, restoreContext = true)

        override fun newConversation() = startNewConversation()

        override fun setDraft(text: String) {
            etInput.setText(text)
            etInput.setSelection(text.length)
        }
    }
    // The chat bubble currently streaming for the agent, or -1.
    private var agentStreamingId = -1L

    private var imageJob: Job? = null
    // Image work must not die with the Activity: leaving the screen (settings,
    // rotation fallback) used to cancel the job and report a failure even
    // though the native draw was still running. See onStop().
    private val imageWorkScope: CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    // Scope that owns the image flow started from a tool call; independent of
    // generationJob (cancelled before the image work starts).
    // Bumped for every image request so a late result from an abandoned or
    // superseded request cannot overwrite a newer one.
    private var imageGenerationToken = 0L
    // Whether the resident chat model was loaded with the generate_image tool
    // in its system prompt; null while no model is loaded.
    private var lastSystemPromptHadImageTool: Boolean? = null
    private var contextRefreshJob: Job? = null
    private data class PendingImageSubmission(
        val uri: Uri,
        val prompt: String,
        val fromShare: Boolean,
        val rawUserInput: String,
        val stagedPreview: ConsumedStagedImage?,
        val attachedDoc: DocumentTextExtractor.ExtractedDocument? = null,
    )

    private var isModelReady = false
    private var isImagePrefilled = false
    private var pendingImageProcessingMs: Long? = null
    // Set only when the user launches the picker from the welcome-card image
    // suggestion so that picking an image still runs that 1-tap suggestion.
    private var pendingSuggestionImagePrompt: String? = null
    // Image + custom prompt submitted before the model finished loading;
    // preserved intact across download / inline model load.
    private var pendingImageSubmission: PendingImageSubmission? = null
    // Video chosen before the model was ready; processed after it loads.
    private var pendingVideoUri: Uri? = null
    private var imagePrefillJob: Job? = null
    private var isProcessingVideo = false
    private var hasAutoLoaded = false
    /** Single source of truth for the model currently resident in [LlamaEngine]. */
    private val loadedModelId: String?
        get() = LlamaEngine.loadedModelId
    private var pendingPrompt: String? = null
    private var pendingDocument: DocumentTextExtractor.ExtractedDocument? = null
    private var downloadPromptId: Long = -1L
    private var downloadModelId: String? = null
    private var inlinePreflightInProgress = false
    private var pendingImageRequest: ImageRequest? = null
    private var onDownloadNotificationReady: ((Boolean) -> Unit)? = null
    private val downloadNotificationPrompt = DownloadNotificationPrompt(this) { proceed ->
        val callback = onDownloadNotificationReady
        onDownloadNotificationReady = null
        callback?.invoke(proceed)
    }
    private var isInlineDownloading = false
    @Volatile
    private var isInlineModelLoad = false
    @Volatile
    private var isDefaultModelLoad = false
    private var lastDownloadUiAt = 0L
    private var messageIdCounter = 1L
    private val messages = mutableListOf<ChatMessage>()

    // A blank draft has no messages file. An in-flight history load, however,
    // temporarily has an empty UI and must keep its original ID.
    private fun restorableConversationId(): String? = currentConversationId?.takeIf {
        ConversationStore.isValidConversationId(it) &&
            (isLoadingConversation || ConversationStore.hasPersistableContent(messages))
    }

    private val localeSync = LocaleSyncDelegate { activity ->
        // Store the active conversation ID in a process-local atomic slot rather
        // than an Intent extra because MainActivity is exported.
        pendingLocaleRestoreConversationId.set(
            restorableConversationId()
        )
        Intent(activity, MainActivity::class.java)
    }
    private var engineStateObserverJob: Job? = null
    private var localApiCapsuleObserverJob: Job? = null
    private var imageApiCapsuleObserverJob: Job? = null
    private var isActivityResumed = false
    // The live word in the toolbar on what the engine is doing, and the
    // dashboard it opens.
    private var enginePillJob: Job? = null
    private lateinit var tvEnginePill: TextView
    private lateinit var closeEngineShade: androidx.activity.OnBackPressedCallback
    private var engineShade: EngineShade? = null
    private var engineTelemetry: EngineTelemetry? = null

    /** The dashboard's last reading, for the pill's figures that only native and the server know. */
    private var enginePillReading: EngineTelemetry.Reading? = null
    private lateinit var enginePill: EnginePill

    // The stage beside the chat, on a screen wide enough for both.
    private lateinit var stagePane: StagePane
    private var comparison: ComparisonPane? = null
    private val stageGenerator by lazy { AgentRuntimeProvider.stageComparison(this) }
    private var stageShown = false

    /** The panel shown in the stage, and the call that made it, for as long as it is there. */
    private var stagePanel: Pair<UiPanel, String>? = null
    // True between onStart and onStop. The keep-alive notification is only
    // wanted while a run continues with none of this Activity on screen.
    private var isActivityStarted = false
    private var isTopResumed = true
    private var navigatingInternalActivity = false

    // Returning from "install unknown apps" must resume the install even if the
    // activity was recreated while the user was in Settings.
    private val installPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { otaUpdateCoordinator.retryPendingInstall() }

    private val otaUpdateCoordinator: OtaUpdateCoordinator by lazy {
        OtaUpdateCoordinator(
            activity = this,
            isBusy = ::isBusy,
            launchInstallPermission = { intent -> installPermissionLauncher.launch(intent) },
        )
    }

    private var xiaomiNpuNoticeDialog: AlertDialog? = null
    private var legacySnapdragonNoticeDialog: AlertDialog? = null

    private val crashReportCoordinator: CrashReportCoordinator by lazy {
        CrashReportCoordinator(activity = this)
    }

    private val chatExportCoordinator: ChatExportCoordinator by lazy {
        ChatExportCoordinator(this)
    }

    private val documentAttachmentCoordinator: DocumentAttachmentCoordinator by lazy {
        DocumentAttachmentCoordinator(
            activity = this,
            layoutDocumentAttachment = layoutDocumentAttachment,
            tvDocumentName = tvDocumentName,
            tvDocumentMeta = tvDocumentMeta,
            btnExpandDocumentContext = btnExpandDocumentContext,
            progressDocumentExtract = progressDocumentExtract,
            loadedVisionSupportOverride = {
                val selected = LlamaEngine.getSelectedModel(applicationContext)
                when {
                    selected.isImage || selected.isTts -> false
                    isModelReady && loadedModelId == selected.id && ::engine.isInitialized ->
                        engine.isVisionSupported
                    else -> null
                }
            },
            isVideoSupported = {
                val selected = LlamaEngine.getSelectedModel(applicationContext)
                if (isModelReady && loadedModelId == selected.id && ::engine.isInitialized) {
                    selected.supportsVideo && engine.isVideoUnderstandingSupported
                } else {
                    selected.supportsVideo
                }
            },
            onRouteToMedia = ::handleSelectedMedia,
            onStateChanged = ::refreshSendButtonState,
        )
    }

    private val imageAttachmentCoordinator: ImageAttachmentCoordinator by lazy {
        ImageAttachmentCoordinator(
            activity = this,
            layoutImageAttachment = layoutImageAttachment,
            ivStagedImageThumb = ivStagedImageThumb,
            progressStagedImage = progressStagedImage,
            tvStagedImageName = tvStagedImageName,
            tvStagedImageMeta = tvStagedImageMeta,
            onStateChanged = ::refreshSendButtonState,
        )
    }

    private val shareIntentCoordinator: ShareIntentCoordinator by lazy {
        ShareIntentCoordinator(
            activity = this,
            drawerLayout = drawerLayout,
            etInput = etInput,
            isBusyForShare = {
                generationJob?.isActive == true ||
                    imagePrefillJob?.isActive == true ||
                    isProcessingVideo ||
                    isDocumentExtracting() ||
                    isImageStaging() ||
                    isLoadingConversation ||
                    isInlineModelLoad ||
                    isInlineDownloading
            },
            isImageMode = ::isImageMode,
            isSelectedModelVisionAvailable = { isSelectedModelVisionAvailable() },
            onSharedDocument = { uri -> documentAttachmentCoordinator.handleSelectedDocument(uri) },
            onSharedImage = { uri ->
                triggerVisionPrewarmIfEligible("share_image_staged")
                imageAttachmentCoordinator.stageImage(uri, fromShare = true)
            },
        )
    }

    private val imageStackCoordinator: ImageStackLifecycleCoordinator by lazy {
        ImageStackLifecycleCoordinator(
            activity = this,
            isImageJobActive = { imageJob?.isActive == true },
            currentGenerationToken = { imageGenerationToken },
            createLoadProgressUi = { statusMessageId -> createImageProgressUi(statusMessageId) },
            updateAiStatus = ::updateAiStatus,
            showInsufficientStorageDialog = { modelName, decision ->
                ChatDialogs.showInsufficientStorageDialog(this, modelName, decision)
            },
            isDownloadNotificationBusy = { onDownloadNotificationReady != null },
            withDownloadNotification = { onReady -> withDownloadNotification(onReady) },
            isChatModelReady = { isModelReady },
            onChatModelUnloadedForImage = {
                isModelReady = false
            },
            llamaEngineProvider = { engine },
        )
    }

    private fun isDocumentExtracting(): Boolean =
        ::layoutDocumentAttachment.isInitialized && documentAttachmentCoordinator.isExtractingDocument

    private fun hasAttachedDocument(): Boolean =
        ::layoutDocumentAttachment.isInitialized && documentAttachmentCoordinator.attachedDocument != null

    private fun clearAttachedDocument() {
        if (::layoutDocumentAttachment.isInitialized) {
            documentAttachmentCoordinator.clearAttachedDocument()
        }
    }

    private fun isImageStaging(): Boolean =
        ::layoutImageAttachment.isInitialized && imageAttachmentCoordinator.isLoading

    private fun currentImageStage(): ImageAttachmentStage =
        if (::layoutImageAttachment.isInitialized) {
            imageAttachmentCoordinator.stage
        } else {
            ImageAttachmentStage.Empty
        }

    private fun clearStagedImage() {
        if (::layoutImageAttachment.isInitialized) {
            imageAttachmentCoordinator.clearStagedImage()
        }
    }

    private fun clearStagedImageIfIncompatible(
        visionAvailable: Boolean,
        imageMode: Boolean = isImageMode(),
    ) {
        if (::layoutImageAttachment.isInitialized) {
            imageAttachmentCoordinator.clearIfIncompatibleModel(visionAvailable, imageMode)
        }
    }

    private fun cancelActiveImagePrefill() {
        imagePrefillJob?.cancel()
        imagePrefillJob = null
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (localeSync.onConfigurationChanged(this)) return
        updateWindowOrientation(newConfig)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        activeInstanceCount++
        localeSync.onCreate(this)
        // Reconcile any pending cold-start locale recreation BEFORE consuming
        // one-shot incoming ACTION_SEND intents so shared payloads are preserved.
        if (localeSync.recreateIfColdStartPending(this, preserveIncomingIntent = savedInstanceState == null)) {
            return
        }

        // Roll an outdated stored selection forward to the shipped default
        // (MiniCPM). Must run before anything reads getSelectedModel().
        LlamaEngine.applyDefaultModelIfNeeded(applicationContext)

        // If the selected model is a TTS model, redirect to TtsActivity immediately.
        // The chat interface is only meaningful for LLM/VLM models.
        if (shouldRedirectToTts()) {
            if (ShareIntentParser.extractRawSnapshot(intent) != null) {
                ShareIntentParser.consumeShareIntent(intent)
                Toast.makeText(
                    this,
                    R.string.share_tts_mode_unsupported_toast,
                    Toast.LENGTH_LONG
                ).show()
            }
            startActivity(Intent(this, TtsActivity::class.java))
            finish()
            return
        }

        setContentView(R.layout.activity_main)
        updateWindowOrientation(resources.configuration)
        findViewById<AdaptiveColumnLayout>(R.id.main_column).apply {
            maxWidthDp = 640
            // The stage beside the chat, wherever the screen is wide enough for both; the column says how wide it is.
            roomForStage = true
            onStage = ::setStageWidth
        }
        stagePane = findViewById(R.id.stage_pane)
        stagePane.onBack = { leaveStage() }
        stagePane.onStep = ::scrollToToolCall
        stagePane.findViewById<View>(R.id.btn_stage_compare).setOnClickListener {
            if (latestStageReply() != null && !stagePane.showingPanel) {
                comparison = ComparisonPane(
                    stagePane, lifecycleScope, stageGenerator,
                    ::latestStageReply, ::appendDraft,
                ).also { it.open() }
            }
        }

        // Edge-to-edge: pad the root content for status/nav bars and the IME
        // so the bottom input bar follows the soft keyboard up. Without this,
        // targetSdk=35+ draws content behind the IME and the input bar gets
        // covered.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val rootContent = findViewById<View>(android.R.id.content)
        ViewCompat.setOnApplyWindowInsetsListener(rootContent) { v, insets ->
            val sysBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.updatePadding(
                left = sysBars.left,
                top = sysBars.top,
                right = sysBars.right,
                bottom = maxOf(sysBars.bottom, ime.bottom)
            )
            insets
        }

        LlamaEngine.migrateLegacyLayoutIfNeeded(applicationContext)

        initViews()
        syncSelectedModelUi()
        setupRecyclerView()

        val restoredConversation = (
            savedInstanceState?.getString(STATE_CURRENT_CONVERSATION)
                ?: pendingLocaleRestoreConversationId.getAndSet(null)
            )?.takeIf { ConversationStore.isValidConversationId(it) }
        if (restoredConversation != null) {
            // Activity recreation (rotation / trusted locale restart / process restore): keep the chat.
            openConversation(restoredConversation, restoreContext = true)
        } else {
            // Fresh launch: always begin a new conversation.  It stays a draft
            // (not in the history list) until the user actually sends something.
            openFreshDraft()
        }

        setupClickListeners()
        initEngine()
        AssistantBubbleService.sync(this)

        if (savedInstanceState == null) {
            handleIncomingShareIntent(intent)
        }
        takeAssistantRequest()

        // Silent once-a-day check; the manual entry is in the drawer footer.
        otaUpdateCoordinator.checkForUpdates(manual = false)

        // If the previous process run ended abnormally, ask for explicit consent
        // before uploading the sanitized crash/diagnostic log.
        crashReportCoordinator.checkAndPromptOnLaunch()

        if (!maybeShowLegacySnapdragonNotice()) {
            maybeShowXiaomiNpuMmapNotice()
        }
    }

    private fun maybeShowLegacySnapdragonNotice(): Boolean {
        if (isFinishing || isDestroyed) return false
        if (!ModelPrefsStore.shouldShowLegacySnapdragonNotice(this)) return false
        val chip = ModelPrefsStore.detectLegacySnapdragonChip() ?: return false
        if (legacySnapdragonNoticeDialog?.isShowing == true) return true
        val chipNameRes = when (chip) {
            ModelPrefsStore.LegacySnapdragonChip.SD_8_GEN_1 -> R.string.legacy_snapdragon_chip_8_gen_1
            ModelPrefsStore.LegacySnapdragonChip.SD_8_PLUS_GEN_1 -> R.string.legacy_snapdragon_chip_8_plus_gen_1
            ModelPrefsStore.LegacySnapdragonChip.SD_8_GEN_2 -> R.string.legacy_snapdragon_chip_8_gen_2
            ModelPrefsStore.LegacySnapdragonChip.SD_8S_GEN_3 -> R.string.legacy_snapdragon_chip_8s_gen_3
            ModelPrefsStore.LegacySnapdragonChip.SD_8_GEN_3 -> R.string.legacy_snapdragon_chip_8_gen_3
        }
        val chipLabel = getString(chipNameRes)
        val deviceModel = Build.MODEL.orEmpty().trim()
        val deviceLabel = if (deviceModel.isNotEmpty()) {
            getString(R.string.legacy_snapdragon_device_with_model, deviceModel, chipLabel)
        } else {
            chipLabel
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.legacy_snapdragon_notice_title)
            .setMessage(getString(R.string.legacy_snapdragon_notice_message, deviceLabel))
            .setPositiveButton(R.string.legacy_snapdragon_notice_ok) { _, _ ->
                ModelPrefsStore.markLegacySnapdragonNoticeShown(this)
            }
            .setOnCancelListener {
                ModelPrefsStore.markLegacySnapdragonNoticeShown(this)
            }
            .setOnDismissListener {
                legacySnapdragonNoticeDialog = null
                if (!isFinishing && !isDestroyed) {
                    maybeShowXiaomiNpuMmapNotice()
                }
            }
            .create()
        legacySnapdragonNoticeDialog = dialog
        dialog.show()
        return true
    }

    private fun maybeShowXiaomiNpuMmapNotice() {
        if (isFinishing || isDestroyed) return
        if (!ModelPrefsStore.shouldShowXiaomiNpuMmapNotice(this)) return
        if (xiaomiNpuNoticeDialog?.isShowing == true) return
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.xiaomi_npu_mmap_notice_title)
            .setMessage(R.string.xiaomi_npu_mmap_notice_message)
            .setPositiveButton(R.string.xiaomi_npu_mmap_notice_ok) { _, _ ->
                ModelPrefsStore.markXiaomiNpuMmapNoticeShown(this)
            }
            .setOnCancelListener {
                ModelPrefsStore.markXiaomiNpuMmapNoticeShown(this)
            }
            .setOnDismissListener {
                xiaomiNpuNoticeDialog = null
            }
            .create()
        xiaomiNpuNoticeDialog = dialog
        dialog.show()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingShareIntent(intent)
        takeAssistantRequest()
        // Brought to front for what the control endpoint queued: nothing else of this screen's life runs then.
        drainScreenCommands()
    }

    /**
     * Hands this screen what the control endpoint queued for it. A command
     * that opens a conversation is never followed by another at once: the
     * conversation takes a moment to load, and what comes after it is meant
     * for the one it opened. So the rest waits for this to run again, which
     * it does by itself until the queue is empty or its commands have waited
     * too long.
     */
    private fun drainScreenCommands() {
        if (isFinishing || isDestroyed || !isActivityResumed) return
        ScreenCommands.queue.drain(System.currentTimeMillis(), ready = { !isBusy() && !isLoadingConversation }) { command ->
            when (command) {
                is ScreenCommand.Open -> openConversation(command.conversation, restoreContext = true)
                is ScreenCommand.Send -> sendFromPanel(command.text)
                is ScreenCommand.NewChat -> startNewConversation()
            }
        }
        if (ScreenCommands.queue.size > 0) {
            window.decorView.postDelayed({ drainScreenCommands() }, SCREEN_COMMAND_POLL_MS)
        }
    }

    /**
     * While the control endpoint is on, the inflater this screen hands out
     * notes every dialog made with it, so the endpoint can list and tap the
     * dialog's controls. With the endpoint off it is the one it always was.
     */
    override fun getSystemService(name: String): Any? {
        val given = super.getSystemService(name)
        return if (Context.LAYOUT_INFLATER_SERVICE == name && ControlController.isRunning) {
            // While the control endpoint is on, the inflater this screen hands out notes the dialogs made for it.
            WindowTracking.inflateThrough(this, given as? LayoutInflater)
        } else {
            given
        }
    }

    private fun handleIncomingShareIntent(incoming: Intent?) {
        shareIntentCoordinator.handleIncomingShareIntent(incoming)
    }

    private fun initViews() {
        recyclerChat = findViewById(R.id.recycler_chat)
        findViewById<TextView>(R.id.tv_version).text =
            getString(R.string.version_label, UpdateChecker.installedVersionName(this))
        etInput = findViewById(R.id.et_input)
        btnSend = findViewById(R.id.btn_send)
        btnImage = findViewById(R.id.btn_image)
        btnDocument = findViewById(R.id.btn_document)
        btnThink = findViewById(R.id.btn_think)
        btnAgent = findViewById(R.id.btn_agent)
        btnOnline = findViewById(R.id.btn_online)
        layoutDocumentAttachment = findViewById(R.id.layout_document_attachment)
        tvDocumentName = findViewById(R.id.tv_document_name)
        tvDocumentMeta = findViewById(R.id.tv_document_meta)
        btnExpandDocumentContext = findViewById(R.id.btn_expand_document_context)
        progressDocumentExtract = findViewById(R.id.progress_document_extract)
        btnRemoveDocument = findViewById(R.id.btn_remove_document)
        layoutImageAttachment = findViewById(R.id.layout_image_attachment)
        ivStagedImageThumb = findViewById(R.id.iv_staged_image_thumb)
        progressStagedImage = findViewById(R.id.progress_staged_image)
        tvStagedImageName = findViewById(R.id.tv_staged_image_name)
        tvStagedImageMeta = findViewById(R.id.tv_staged_image_meta)
        btnRemoveImage = findViewById(R.id.btn_remove_image)
        btnModelManager = findViewById(R.id.btn_model_manager)
        btnModelSelect = findViewById(R.id.btn_model_select)
        cardInputBar = findViewById(R.id.card_input_bar)
        appBarLayout = findViewById(R.id.appBarLayout)
        tvTitleModel = findViewById(R.id.tv_title_model)
        tvEnginePill = findViewById(R.id.tv_engine_pill)
        tvEnginePill.setOnClickListener { showEngineShade() }
        enginePill = EnginePill(enginePillWords())
        // The log of the calls both models take is made from the start, so that the first turn is in it.
        AgentRuntimeProvider.callLog(applicationContext)
        // The pill keeps a steady share of its row, so that the model's name beside it
        // does not move as its figures turn over. With the stage beside the chat the row is wider, and so is its share.
        (tvEnginePill.parent as View).addOnLayoutChangeListener { row, _, _, _, _, _, _, _, _ ->
            val room = minOf(
                (row.width * ENGINE_PILL_SHARE).toInt(),
                ((if (stageShown) ENGINE_PILL_WIDE_MOST_DP else ENGINE_PILL_MOST_DP) * resources.displayMetrics.density).toInt(),
            )
            if (tvEnginePill.minWidth != room) {
                tvEnginePill.minWidth = room
                tvEnginePill.maxWidth = room
            }
        }
        // Back closes the dashboard while it is open, and does nothing else here.
        closeEngineShade = onBackPressedDispatcher.addCallback(this, enabled = false) { engineShade?.hide() }
        syncSelectedModelUi()
        loadingOverlay = findViewById(R.id.loading_overlay)
        tvLoadingText = findViewById(R.id.tv_loading_text)
        localApiStatusCapsule = LocalApiStatusCapsule(
            activity = this,
            container = findViewById(R.id.layout_local_api_capsule),
            triggerView = findViewById(R.id.layout_local_api_capsule_trigger),
            dotView = findViewById(R.id.view_local_api_capsule_dot),
            workingProgress = findViewById(R.id.pb_local_api_capsule_working),
            labelView = findViewById(R.id.tv_local_api_capsule_label),
            copyButton = findViewById(R.id.btn_local_api_capsule_copy),
            stopButton = findViewById(R.id.btn_local_api_capsule_stop),
            engineProvider = { if (::engine.isInitialized) engine else null },
        )
        imageApiStatusCapsule = ImageApiStatusCapsule(
            activity = this,
            container = findViewById(R.id.layout_image_api_capsule),
            triggerView = findViewById(R.id.layout_image_api_capsule_trigger),
            dotView = findViewById(R.id.view_image_api_capsule_dot),
            workingProgress = findViewById(R.id.pb_image_api_capsule_working),
            labelView = findViewById(R.id.tv_image_api_capsule_label),
            copyButton = findViewById(R.id.btn_image_api_capsule_copy),
            stopButton = findViewById(R.id.btn_image_api_capsule_stop),
        )
        imageApiCapsuleObserverJob?.cancel()
        imageApiCapsuleObserverJob = lifecycleScope.launch {
            ImageLocalApiController.runningInfoFlow.collect { info ->
                if (::imageApiStatusCapsule.isInitialized) {
                    imageApiStatusCapsule.render(info)
                }
            }
        }
        drawerLayout = findViewById(R.id.drawer_layout)
        recyclerConversations = findViewById(R.id.recycler_conversations)
    }

    private fun showLoading(show: Boolean, textRes: Int = R.string.status_loading) {
        if (show) {
            tvLoadingText.setText(textRes)
            loadingOverlay.visibility = View.VISIBLE
        } else {
            loadingOverlay.visibility = View.GONE
        }
    }

    /** What a panel's button sent: it goes to the agent as if the user typed it. */
    private fun sendFromPanel(text: String) {
        if (isProcessingVideo) {
            Toast.makeText(this, R.string.toast_wait_video, Toast.LENGTH_SHORT).show()
        } else {
            etInput.setText(text)
            handleUserInput()
        }
    }

    private fun setupRecyclerView() {
        chatAdapter = ChatAdapter(
            MarkdownRenderer.create(this),
            MarkdownRenderer.createStreaming(this)
        )
        chatAdapter.onRowsChanged = ::refreshComparison
        chatAdapter.setOnStopClick {
            engine.cancelGeneration()
            // A draw is not part of the llama stream: without this the stop
            // button left the image job running for its full minute.
            cancelImageJob()
            // Nor is an agent run: it ends its turn and keeps what it produced.
            AgentRuntimeProvider.peek()?.abort()
        }
        startAgentRendering()
        chatAdapter.setOnImageClick { path -> ImageViewer.show(this, path) }
        chatAdapter.setOnImageLongClick { path -> ImageViewer.saveToGallery(this, path) }
        chatAdapter.setOnImageReseed { id -> reseedImageGeneration(id) }
        chatAdapter.setOnCopyResponse { response ->
            val message = try {
                val clipboard = checkNotNull(getSystemService(ClipboardManager::class.java))
                clipboard.setPrimaryClip(ClipData.newPlainText(getString(R.string.copy_response), response))
                R.string.response_copied
            } catch (_: RuntimeException) {
                R.string.response_copy_failed
            }
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
        chatAdapter.setOnImageErrorClick { message ->
            val clipboard = getSystemService(ClipboardManager::class.java)
            clipboard?.setPrimaryClip(ClipData.newPlainText("Rosa image error", message))
            Toast.makeText(this, R.string.image_error_copied, Toast.LENGTH_SHORT).show()
        }
        chatAdapter.setOnDownloadConfirm {
            startInlineDownload()
        }
        chatAdapter.setOnDownloadCancel {
            cancelDownloadPrompt()
        }
        chatAdapter.setOnDownloadPause {
            ModelDownloadService.pause(this)
        }
        chatAdapter.setOnDownloadResume {
            startInlineDownload()
        }
        chatAdapter.setOnSuggestionClick { suggestion ->
            if (isProcessingVideo) {
                Toast.makeText(this, R.string.toast_wait_video, Toast.LENGTH_SHORT).show()
            } else {
                etInput.setText(suggestion)
                handleUserInput()
            }
        }
        // The panels the agent designs: what their buttons send goes as a suggestion does.
        chatAdapter.uiPanels = UiPanels(
            this,
            send = ::sendFromPanel,
            callTool = { name, args -> AgentRuntimeProvider.get(applicationContext).call(name, args)?.let(UiPanelPolicy::forPanel) },
            again = { container ->
                // A panel let go in the stage is asked for there again; one in a card, by its card.
                if (container === stagePane.panelSlot) showStagePanelAgain() else chatAdapter.showPanelAgain(container)
            },
            // The feed, when a panel asks for it; it does not wake the agent for that.
            feed = { AgentRuntimeProvider.peek()?.panelFeed(currentConversationId) },
        )
        chatAdapter.setOnSuggestionImageClick {
            when {
                isBusy() -> explainBusy()
                isProcessingVideo ->
                    Toast.makeText(this, R.string.toast_wait_video, Toast.LENGTH_SHORT).show()
                else -> {
                    // Pick the image first; the model is loaded only after the
                    // user has chosen a file (see handleSelectedMedia()).
                    pendingSuggestionImagePrompt = getString(R.string.starter_photo_prompt)
                    triggerVisionPrewarmIfEligible("suggestion_picker_open")
                    getMedia.launch(arrayOf("image/*"))
                }
            }
        }

        recyclerChat.layoutManager = object : LinearLayoutManager(this) {
            override fun measureChildWithMargins(child: View, widthUsed: Int, heightUsed: Int) {
                // Center short content, but allow scrolling with large type or the keyboard open.
                if (child.id == R.id.welcome_card) {
                    child.minimumHeight = (height - paddingTop - paddingBottom).coerceAtLeast(0)
                }
                super.measureChildWithMargins(child, widthUsed, heightUsed)
            }
        }
        recyclerChat.adapter = chatAdapter
        (recyclerChat.itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false
        recyclerChat.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(view: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING ||
                    newState == RecyclerView.SCROLL_STATE_SETTLING
                ) {
                    // User initiated a drag or fling: immediately cancel any
                    // post-stream settle anchor so we never fight their touch.
                    cancelBottomSettleAnchor()
                }
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    // The user grabbed the list: follow only if they are at the bottom.
                    autoFollowStreaming = isChatAtBottom()
                } else if (newState == RecyclerView.SCROLL_STATE_IDLE && isChatAtBottom()) {
                    autoFollowStreaming = true
                }
            }

            override fun onScrolled(view: RecyclerView, dx: Int, dy: Int) {
                // During a user drag/fling follow the viewport; while idle only
                // re-enable following, never disable it (layout changes from
                // growing messages also emit onScrolled).
                if (view.scrollState == RecyclerView.SCROLL_STATE_IDLE) {
                    if (isChatAtBottom()) autoFollowStreaming = true
                } else {
                    autoFollowStreaming = isChatAtBottom()
                }
            }
        })

        cardInputBar.viewTreeObserver.addOnGlobalLayoutListener {
            recyclerChat.setPadding(
                recyclerChat.paddingLeft,
                recyclerChat.paddingTop,
                recyclerChat.paddingRight,
                // The empty screen fills the space above the composer and needs no transcript scroll buffer.
                if (chatAdapter.currentList.singleOrNull() is ChatMessage.WelcomeCard) 0 else cardInputBar.height
            )
        }

        setupConversationDrawer()
    }

    // -------------------------------------------------------- conversation drawer

    private fun setupConversationDrawer() {
        conversationAdapter = ConversationAdapter(
            onOpen = { meta ->
                if (meta.id != currentConversationId) openConversation(meta.id, restoreContext = true)
                drawerLayout.closeDrawers()
            },
            onDelete = { meta -> confirmDeleteConversation(meta) },
            onRename = { meta -> showRenameDialog(meta) }
        )
        recyclerConversations.layoutManager = LinearLayoutManager(this)
        recyclerConversations.adapter = conversationAdapter
    }

    private fun refreshConversationList() {
        val appCtx = applicationContext
        conversationListJob?.cancel()
        conversationListJob = lifecycleScope.launch {
            val items = withContext(ConversationStore.ioDispatcher) {
                ConversationStore.list(appCtx)
            }
            if (isDestroyed || isFinishing) return@launch
            conversationAdapter.submit(items, currentConversationId)
        }
    }

    /**
     * Shows [id] in the chat and, when [restoreContext] is set, replays its
     * history into the engine so follow-up turns keep their context.
     */
    /**
     * Ends the plain chat turn in flight. With [keepAgentRunFor] set to the id
     * of the conversation a rebuilt screen is opening again, the agent run
     * going there is left alone: it belongs to the process, not to the screen,
     * and is about to be drawn by the new one.
     */
    private fun cancelActiveGeneration(keepAgentRunFor: String? = null) {
        val job = generationJob
        if (job != null && job.isActive) {
            if (::engine.isInitialized) {
                runCatching { engine.cancelGeneration() }
            }
            job.cancel()
        }
        generationJob = null
        // An agent run is not this job; it ends through its own handle.
        val runtime = AgentRuntimeProvider.peek()
        if (keepAgentRunFor == null || runtime?.snapshot?.value?.sessionId != keepAgentRunFor) runtime?.abort()
        syncBackgroundRunService()
    }

    /**
     * Stops an in-flight draw. Never call this from inside the image job: the
     * generate_image flow used to reach it through prepareImageEngine(), so a
     * tool call cancelled its own coroutine and reported a failure while the
     * untouched surface was still starting up. Bumping the token invalidates
     * every callback the old draw could still deliver.
     */
    private fun cancelImageJob() {
        imageJob?.cancel()
        imageJob = null
        imageGenerationToken++
        syncBackgroundRunService()
    }

    /** True while a chat turn, a plain image draw, or an agent run is still producing output. */
    private fun hasActiveRunWork(): Boolean =
        generationJob?.isActive == true || imageJob?.isActive == true || isAgentRunning()

    /**
     * Keeps the keep-alive foreground service in step with the work in flight:
     * up while a run continues with the screen gone, down the moment the work
     * ends or the user returns.
     */
    private fun syncBackgroundRunService() {
        val hold = BackgroundRunPolicy.shouldHoldService(
            backgroundRunEnabled = LlamaEngine.isBackgroundRunEnabled(applicationContext),
            workActive = hasActiveRunWork(),
            activityVisible = isActivityStarted,
        ) && !AssistantBubbleService.isRunning
        if (hold) BackgroundRunService.start(this) else BackgroundRunService.stop(this)
    }

    private fun showConversationStorageError() {
        runOnUiThread {
            if (!isDestroyed && !isFinishing) {
                Toast.makeText(this, R.string.conversation_storage_error, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun openConversation(
        id: String,
        restoreContext: Boolean,
        isFreshDraft: Boolean = false
    ) {
        // Switching conversations must abort the in-flight generation; otherwise
        // it keeps running against a cleared message list (wasted compute, and
        // the new chat's input stays disabled until it finishes). The draw goes
        // with it: its result would otherwise land in the new conversation.
        // An agent run of the conversation being opened again is the exception:
        // a rebuilt screen finds it going and picks it up below.
        if (currentConversationId != null && currentConversationId != id) {
            AgentRuntimeProvider.peek()?.invalidateSuggestions()
        }
        chatAdapter.showRecovery(null, null)
        chatAdapter.showReplyChoices(null, null)
        cancelBottomSettleAnchor()
        cancelActiveGeneration(keepAgentRunFor = id)
        cancelActiveImagePrefill()
        cancelImageJob()
        conversationLoadJob?.cancel()
        val loadToken = ++conversationLoadToken
        // Whatever the agent drew belonged to the conversation being left.
        agentRenderer.reset()
        agentRunStartedHere = false
        agentStreamingId = -1L
        // Another conversation from here on, until this one is on screen.
        AgentRuntimeProvider.peekHost()?.hideScreen(assistantScreen)
        // The selection is global, but leaving an image conversation for a chat
        // one leaves the multi-GB image stack resident with nothing to use it.
        // Drop it when the model that is selected now is not the loaded one.
        if (imageStackCoordinator.loadedImageModelId != null &&
            imageStackCoordinator.loadedImageModelId != LlamaEngine.getSelectedModel(applicationContext).id
        ) {
            imageStackCoordinator.releaseImageEngine()
        }
        if (!isLoadingConversation) {
            persistCurrentConversation()
        }
        currentConversationId = id
        refreshOnlineChip()
        // A panel in the stage belongs to the chat that was on screen; another conversation does not inherit it.
        leaveStage()
        isImagePrefilled = false
        pendingImageProcessingMs = null
        clearAttachedDocument()
        clearStagedImage()

        val appCtx = applicationContext
        if (isFreshDraft) {
            isLoadingConversation = false
            messages.clear()
            val selectedModel = LlamaEngine.getSelectedModel(appCtx)
            messages.add(
                ChatMessage.WelcomeCard(
                    isTextOnly = !isSelectedModelVisionAvailable(selectedModel),
                    isImageMode = selectedModel.isImage && isImageMode()
                )
            )
            messageIdCounter = 1L
            chatAdapter.submitList(messages.toList())
            pendingRestore = false
            if (::engine.isInitialized && engine.isReady) {
                clearEngineContext()
            } else if (!isBusy()) {
                enableInput(true)
            }
            conversationLoadJob = lifecycleScope.launch {
                val list = withContext(ConversationStore.ioDispatcher) {
                    ConversationStore.list(appCtx)
                }
                if (loadToken != conversationLoadToken || isDestroyed || isFinishing) return@launch
                conversationAdapter.submit(list, currentConversationId)
            }
            return
        }

        isLoadingConversation = true
        pendingRestore = false
        messages.clear()
        chatAdapter.submitList(emptyList())
        enableInput(false)
        // The assistant's thread before a word was said in it has nothing on disk: an empty conversation of its own, not a damaged one.
        val asAssistantThread = id == AgentRuntimeProvider.peekHost()?.thread()
        conversationLoadJob = lifecycleScope.launch {
            val (loaded, list, selectionSaved) = withContext(ConversationStore.ioDispatcher) {
                val onDisk = ConversationStore.loadOrNull(appCtx, id)
                val msgs = onDisk ?: if (asAssistantThread && ConversationStore.isUnwritten(appCtx, id)) mutableListOf() else null
                Triple(msgs, ConversationStore.list(appCtx), msgs != null && runCatching { ConversationStore.setCurrentId(appCtx, id) }.isSuccess)
            }
            if (loadToken != conversationLoadToken || isDestroyed || isFinishing) return@launch
            if (!selectionSaved) showConversationStorageError()
            if (loaded == null) {
                // Stay in loading mode until the draft takes ownership. Never
                // checkpoint an empty or partial view over the damaged file.
                startNewConversation()
                return@launch
            }
            isLoadingConversation = false
            messages.clear()
            val selectedModel = LlamaEngine.getSelectedModel(appCtx)
            if (loaded.isEmpty()) {
                messages.add(
                    ChatMessage.WelcomeCard(
                        isTextOnly = !isSelectedModelVisionAvailable(selectedModel),
                        isImageMode = selectedModel.isImage && isImageMode()
                    )
                )
            }
            messages.addAll(loaded)
            messageIdCounter = (loaded.maxOfOrNull { it.id } ?: 0L) + 1L
            chatAdapter.submitList(messages.toList())
            conversationAdapter.submit(list, currentConversationId)

            // A run that outlived the last screen, still going or ended unsaved,
            // is drawn as it stands. It owns the engine meanwhile, and at its end
            // hands the finished conversation over, so there is nothing to replay.
            val run = runAwaitingScreen(id)
            if (run != null) renderAgentRun(run)
            renderReplyChoices()
            renderRecovery()

            pendingRestore = restoreContext && loaded.isNotEmpty() && run == null
            // Showing the assistant's thread: its bubble leaves runs here to
            // this screen from now on.
            if (id == AgentRuntimeProvider.peekHost()?.thread()) syncAssistantScreen()
            val handedOver = pendingAssistantSend
            if (handedOver != null) {
                // The model may still be catching up with this thread; the send waits for that.
                contextRefreshJob?.join()
                if (loadToken != conversationLoadToken || isDestroyed || isFinishing || pendingAssistantSend != handedOver) return@launch
                etInput.setText(handedOver)
                handleUserInput(forceAgent = true)
            }
            if (pendingRestore &&
                ::engine.isInitialized &&
                engine.state.value is LlamaState.ModelReady &&
                MainActivityLifecycleGuard.shouldRunObserverContextSync(
                    engineIsReady = engine.isReady,
                    engineLoadedModelId = loadedModelId,
                    selectedModelId = selectedModel.id,
                    isInlineModelLoad = isInlineModelLoad,
                    isQuietReload = isQuietReload,
                    isDefaultModelLoad = isDefaultModelLoad,
                    navigatingInternalActivity = navigatingInternalActivity,
                    settingsChatSetupPending = engine.hasPendingSettingsChatSetup,
                )
            ) {
                restoreCurrentConversationHistory()
            } else if (!isBusy()) {
                enableInput(true)
            }
        }
    }

    /**
     * Saves now, then runs [afterwards] in the same IO task. Ordering is what
     * matters here, not blocking: image pruning must not read an older
     * messages.json than the one that references the new PNG, or it deletes a
     * picture that is already on screen. Sequencing them avoids that without
     * freezing the main thread on disk I/O.
     */
    private fun persistCurrentConversationThen(afterwards: () -> Unit) {
        val id = currentConversationId
        if (id == null || isLoadingConversation) {
            afterwards()
            return
        }
        val appCtx = applicationContext
        val snapshot = ArrayList<ChatMessage>(messages.size).apply { addAll(messages) }
        ConversationStore.writeScope.launch {
            try {
                ConversationStore.save(appCtx, id, snapshot)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Conversation save failed", e)
                showConversationStorageError()
                return@launch
            }
            try {
                afterwards()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Post-save maintenance failed", e)
            }
        }
    }

    private fun persistCurrentConversation() {
        val id = currentConversationId ?: return
        if (isLoadingConversation) return
        // `messages` is only mutated on the main thread; snapshotting from an
        // IO/Default coroutine could race (ConcurrentModificationException or a
        // torn list), so marshal the snapshot to the main thread.
        if (Looper.myLooper() != Looper.getMainLooper()) {
            runOnUiThread { persistCurrentConversation() }
            return
        }
        val appCtx = applicationContext
        val snapshot = ArrayList<ChatMessage>(messages.size).apply { addAll(messages) }
        ConversationStore.writeScope.launch {
            try {
                ConversationStore.save(appCtx, id, snapshot)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Conversation save failed", e)
                showConversationStorageError()
            }
        }
    }

    /**
     * Checkpoints the conversation while the assistant answer is still
     * streaming, throttled to [STREAM_PERSIST_INTERVAL_MS]. Without this a
     * process kill mid-generation would leave the saved assistant bubble empty;
     * now at most ~1s of tokens are lost.
     */
    private fun persistDuringStreaming() {
        val now = System.currentTimeMillis()
        if (now - lastStreamPersistAt < STREAM_PERSIST_INTERVAL_MS) return
        lastStreamPersistAt = now
        persistCurrentConversation()
    }

    private fun restoreCurrentConversationHistory() {
        val id = currentConversationId ?: return
        pendingRestore = false
        if (!::engine.isInitialized) return
        val prev = contextRefreshJob
        enableInput(false)
        contextRefreshJob = lifecycleScope.launch(Dispatchers.IO) {
            val selfJob = coroutineContext[Job]
            try {
                prev?.join()
                if (!engine.isReady) return@launch
                val turns = ConversationStore.toHistoryTurns(
                    withContext(ConversationStore.ioDispatcher) {
                        ConversationStore.load(applicationContext, id)
                    }
                )
                val toolEnabled = LlamaEngine.isImageToolEnabled(applicationContext)
                if (turns.isEmpty()) {
                    val applied = engine.appliedSystemPrompt
                    val expected = expectedChatSystemPrompt()
                    if (applied != null && applied != expected) {
                        engine.resetContextWithSystemPrompt(chatSystemPrompt(), toolEnabled)
                        CriticalLog.log("chat", "empty restore refreshed stale system prompt")
                    }
                    return@launch
                }
                engine.resetAndRestoreConversation(
                    turns = turns,
                    systemPrompt = chatSystemPrompt(),
                    toolEnabled = toolEnabled,
                )
                withContext(Dispatchers.Main) { refreshConversationList() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to restore conversation history", e)
            } finally {
                withContext(NonCancellable + Dispatchers.Main) {
                    if (contextRefreshJob === selfJob &&
                        engine.isReady &&
                        generationJob?.isActive != true
                    ) {
                        enableInput(true)
                    }
                }
            }
        }
    }

    // The fresh-draft path owns the engine reset, including after the last deletion.
    private fun openFreshDraft() {
        openConversation(ConversationStore.newDraftId(), restoreContext = false, isFreshDraft = true)
    }

    private fun startNewConversation() {
        openFreshDraft()
        drawerLayout.closeDrawers()
    }

    private fun clearEngineContext() {
        if (!::engine.isInitialized ||
            engine.state.value !is LlamaState.ModelReady ||
            !MainActivityLifecycleGuard.shouldRunObserverContextSync(
                engineIsReady = engine.isReady,
                engineLoadedModelId = loadedModelId,
                selectedModelId = LlamaEngine.getSelectedModel(applicationContext).id,
                isInlineModelLoad = isInlineModelLoad,
                isQuietReload = isQuietReload,
                isDefaultModelLoad = isDefaultModelLoad,
                navigatingInternalActivity = navigatingInternalActivity,
                settingsChatSetupPending = engine.hasPendingSettingsChatSetup,
            )
        ) return
        val prev = contextRefreshJob
        enableInput(false)
        contextRefreshJob = lifecycleScope.launch(Dispatchers.IO) {
            val selfJob = coroutineContext[Job]
            try {
                prev?.join()
                if (!engine.isReady) return@launch
                val toolEnabled = LlamaEngine.isImageToolEnabled(applicationContext)
                engine.resetContextWithSystemPrompt(chatSystemPrompt(), toolEnabled)
                CriticalLog.log("chat", "context cleared and system prompt re-applied")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "clearContext failed", e)
                CriticalLog.log("chat", "clearContext failed: ${e.javaClass.simpleName}")
            } finally {
                withContext(NonCancellable + Dispatchers.Main) {
                    if (contextRefreshJob === selfJob &&
                        engine.isReady &&
                        generationJob?.isActive != true
                    ) {
                        enableInput(true)
                    }
                }
            }
        }
    }

    private fun confirmDeleteConversation(meta: ConversationMeta) {
        ChatDialogs.showDeleteConversationDialog(
            activity = this,
            meta = meta,
            isCurrentConversation = { meta.id == currentConversationId },
            prepareDetachCurrent = {
                // Detach and silence the doomed conversation immediately so
                // neither onStop() nor openConversation() can re-save it.
                AgentRuntimeProvider.peek()?.invalidateSuggestions()
                leaveStage()
                cancelActiveGeneration()
                cancelActiveImagePrefill()
                cancelImageJob()
                conversationLoadJob?.cancel()
                currentConversationId = null
                isLoadingConversation = true
                clearAttachedDocument()
                clearStagedImage()
                messages.clear()
                chatAdapter.submitList(emptyList())
                enableInput(false)
                ++conversationLoadToken
            },
            onDeletedCurrent = { deleteToken, nextId ->
                if (deleteToken != conversationLoadToken) {
                    refreshConversationList()
                    return@showDeleteConversationDialog
                }
                isLoadingConversation = false
                if (nextId != null) {
                    openConversation(nextId, restoreContext = true)
                } else {
                    openFreshDraft()
                }
            },
            onDeletedOther = ::refreshConversationList,
        )
    }

    private fun showRenameDialog(meta: ConversationMeta) {
        ChatDialogs.showRenameConversationDialog(this, meta, onRenamed = ::refreshConversationList)
    }

    private fun setupClickListeners() {
        // Pick image OR video.  iOS demo's HXPhotoPicker exposes both
        // photo and video in a single picker; on Android we ask SAF
        // for either MIME, so the user gets the same "pick anything
        // viewable" affordance with no extra "video" button.  Video is
        // only fed to the model if the loaded model is V-4.6 (gated in
        // [handleSelectedMedia] / [LlamaEngine.isVideoUnderstandingSupported]).
        btnImage.setOnClickListener {
            when {
                isBusy() -> explainBusy()
                isProcessingVideo ->
                    Toast.makeText(this, R.string.toast_wait_video, Toast.LENGTH_SHORT).show()
                else -> {
                    pendingSuggestionImagePrompt = null
                    triggerVisionPrewarmIfEligible("picker_open")
                    getMedia.launch(arrayOf("image/*", "video/*"))
                }
            }
        }
        btnDocument.setOnClickListener {
            when {
                isBusy() -> explainBusy()
                isDocumentExtracting() ->
                    Toast.makeText(this, R.string.doc_wait_extracting, Toast.LENGTH_SHORT).show()
                else -> getDocument.launch(DocumentTextExtractor.PICKER_MIME_TYPES)
            }
        }
        btnRemoveDocument.setOnClickListener { clearAttachedDocument() }
        btnRemoveImage.setOnClickListener { clearStagedImage() }
        etInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                refreshSendButtonState()
            }
        })
        btnThink.setOnClickListener {
            val next = !LlamaEngine.getEnableThinking(this)
            engine.setEnableThinking(next)
            refreshThinkButton()
        }
        btnAgent.setOnClickListener {
            LlamaEngine.setAgentEnabled(applicationContext, !LlamaEngine.isAgentEnabled(applicationContext))
            refreshAgentToggle()
            refreshSendButtonState()
        }
        btnOnline.setOnClickListener {
            val conversation = currentConversationId ?: return@setOnClickListener
            switchOnlineModel(conversation, say = false)
        }
        findViewById<View>(R.id.btn_language).setOnClickListener {
            val languages = LocaleManager.AppLanguage.entries
            AlertDialog.Builder(this)
                .setTitle(R.string.language_picker_title)
                .setSingleChoiceItems(
                    languages.map { it.displayName }.toTypedArray(),
                    languages.indexOf(LocaleManager.currentLanguage(this))
                ) { dialog, which ->
                    dialog.dismiss()
                    localeSync.switchLanguage(this, languages[which])
                }
                .show()
        }
        // While an agent runs, Send hands the text to it as steering.
        btnSend.setOnClickListener { if (isAgentRunning() || !isBusy()) handleUserInput() else explainBusy() }
        tvTitleModel.setOnClickListener { showModelSelector() }
        btnModelSelect.setOnClickListener { showModelSelector() }
        btnModelManager.setOnClickListener {
            navigatingInternalActivity = true
            startActivity(Intent(this, ModelManagerActivity::class.java))
        }
        findViewById<ImageButton>(R.id.btn_menu).setOnClickListener {
            refreshConversationList()
            drawerLayout.openDrawer(androidx.core.view.GravityCompat.START)
        }
        findViewById<com.google.android.material.button.MaterialButton>(R.id.btn_new_conversation)
            .setOnClickListener { startNewConversation() }
        findViewById<View>(R.id.btn_export_conversation).setOnClickListener {
            drawerLayout.closeDrawers()
            if (exportConversationJob?.isActive == true) return@setOnClickListener
            val conversationId = currentConversationId
            val messagesSnapshot = messages.toList()
            val modelName = LlamaEngine.getSelectedModel(applicationContext).displayName
            val appCtx = applicationContext
            exportConversationJob = lifecycleScope.launch {
                val storedMeta = withContext(ConversationStore.ioDispatcher) {
                    ConversationStore.findMeta(appCtx, conversationId)
                }
                if (isDestroyed || isFinishing) return@launch
                if (currentConversationId != conversationId) return@launch
                val exportTitle = storedMeta?.takeUnless { ConversationStore.isUntitled(it) }?.title
                chatExportCoordinator.exportConversationMarkdown(
                    messages = messagesSnapshot,
                    modelName = modelName,
                    conversationTitle = exportTitle,
                )
            }
        }
        findViewById<View>(R.id.btn_check_update).setOnClickListener {
            drawerLayout.closeDrawers()
            otaUpdateCoordinator.checkForUpdates(manual = true)
        }

        etInput.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                collapseAppBar()
                scrollToBottom()
            }
        }
    }

    private fun collapseAppBar() {
        appBarLayout.setExpanded(false, true)
    }

    /**
     * System message the chat model is loaded with. The generate_image tool is
     * described here; switching it off in the config page changes the text
     * and reloads the model (see onResume).
     */
    /**
     * Applies the chat system prompt to the freshly loaded model. The tool
     * schema has to be declared first: a tool-aware template (Qwen et al.)
     * only renders tools that were passed to common_chat_templates_apply(),
     * and that happens while the system prompt is formatted. Templates that
     * do not know about tools get them as text in the prompt instead.
     */
    private suspend fun applyChatSystemPrompt() {
        val toolEnabled = LlamaEngine.isImageToolEnabled(applicationContext)
        val template = engine.chatTemplate()
        val templateKnowsTools = SystemPrompts.templateSupportsTools(template)
        engine.setToolSchemas(
            if (templateKnowsTools) SystemPrompts.toolSchemasJson(toolEnabled) else null
        )
        DebugLogBridge.dump(
            "system-prompt",
            "templateKnowsTools=$templateKnowsTools toolEnabled=$toolEnabled\n--- template (head) ---\n" +
                template?.take(600)
        )
        engine.setSystemPrompt(chatSystemPrompt())
    }

    private fun expectedChatSystemPrompt(): String {
        val ctx = applicationContext
        return SystemPrompts.chatSystemMessage(
            language = LocaleManager.currentLanguage(ctx),
            toolEnabled = LlamaEngine.isImageToolEnabled(ctx),
            defaultWidth = LlamaEngine.getImageGenWidth(ctx),
            defaultHeight = LlamaEngine.getImageGenHeight(ctx),
            defaultSteps = LlamaEngine.getImageGenSteps(ctx),
            defaultCfg = LlamaEngine.getImageGenCfg(ctx)
        )
    }

    private fun chatSystemPrompt(): String {
        val ctx = applicationContext
        val locale = LocaleManager.currentLanguage(ctx).tag
        val toolEnabled = LlamaEngine.isImageToolEnabled(ctx)
        lastSystemPromptHadImageTool = toolEnabled
        val prompt = expectedChatSystemPrompt()
        // The system prompt is the model's only source of truth about the
        // image tool; "it did not call the tool" is almost always this text
        // not having reached it, so keep a copy in the debug log.
        DebugLogBridge.dump("system-prompt", prompt)
        // DebugLogBridge only writes in debug builds; the shipped build needs a
        // durable record too, because "the model says it has no tool" is
        // indistinguishable from "the prompt never carried the tool".
        CriticalLog.log(
            "chat",
            "system prompt built: locale=$locale toolEnabled=$toolEnabled " +
                "hasToolSection=${prompt.contains(ImageTool.NAME)} " +
                "toolsJson=${SystemPrompts.toolSchemasJson(toolEnabled) != null} " +
                "chars=${prompt.length}"
        )
        return prompt
    }

    private fun isChatAtBottom(): Boolean = !recyclerChat.canScrollVertically(1)

    /**
     * Auto-scroll used by the streaming path: keeps the newest tokens visible
     * only while the user is following along at the bottom.
     */
    private fun followStreamingIfAtBottom() {
        scrollToBottom(onlyIfFollowing = true)
    }

    private fun measureLastItemSpan(layoutManager: LinearLayoutManager, view: View): Int {
        val lp = view.layoutParams as? ViewGroup.MarginLayoutParams
        val margins = if (lp != null) lp.topMargin + lp.bottomMargin else 0
        val decorated = layoutManager.getDecoratedBottom(view) - layoutManager.getDecoratedTop(view)
        val baseHeight = if (decorated > 0) decorated else view.height
        return baseHeight + margins
    }

    private fun pinChatToBottomNow(onlyIfFollowing: Boolean) {
        if (isDestroyed || isFinishing) return
        if (onlyIfFollowing && !autoFollowStreaming) return
        val adapterCount = chatAdapter.itemCount
        if (adapterCount == 0) return
        val layoutManager = recyclerChat.layoutManager as? LinearLayoutManager ?: return
        val lastPos = adapterCount - 1
        val lastView = layoutManager.findViewByPosition(lastPos)
        val offset = lastView?.let {
            StreamingBottomAnchor.computeBottomAnchorOffset(
                recyclerHeight = recyclerChat.height,
                paddingTop = recyclerChat.paddingTop,
                paddingBottom = recyclerChat.paddingBottom,
                lastItemHeight = measureLastItemSpan(layoutManager, it),
            )
        }
        if (offset != null) {
            layoutManager.scrollToPositionWithOffset(lastPos, offset)
        } else {
            recyclerChat.scrollToPosition(lastPos)
        }
    }

    private fun scrollToBottom(onlyIfFollowing: Boolean = false) {
        recyclerChat.post {
            pinChatToBottomNow(onlyIfFollowing)
        }
    }

    private fun attachBottomSettleObservers(token: Long) {
        if (!bottomSettleListenerAttached) {
            recyclerChat.addOnLayoutChangeListener(bottomSettleLayoutListener)
            bottomSettleListenerAttached = true
        }
        bottomSettleTimeoutRunnable?.let { recyclerChat.removeCallbacks(it) }
        val timeout = Runnable {
            if (bottomSettleAnchor.onTimeout(token)) {
                detachBottomSettleObservers()
            }
        }
        bottomSettleTimeoutRunnable = timeout
        recyclerChat.postDelayed(timeout, StreamingBottomAnchor.DEFAULT_SETTLE_WINDOW_MS)
    }

    private fun detachBottomSettleObservers() {
        if (bottomSettleListenerAttached) {
            recyclerChat.removeOnLayoutChangeListener(bottomSettleLayoutListener)
            bottomSettleListenerAttached = false
        }
        bottomSettleTimeoutRunnable?.let { recyclerChat.removeCallbacks(it) }
        bottomSettleTimeoutRunnable = null
        if (bottomSettlePinPosted) {
            recyclerChat.removeCallbacks(bottomSettlePinRunnable)
            bottomSettlePinPosted = false
        }
    }

    private fun cancelBottomSettleAnchor() {
        bottomSettleAnchor.cancel()
        if (::recyclerChat.isInitialized) {
            detachBottomSettleObservers()
        }
    }

    /**
     * Commits a stream-completion snapshot to [chatAdapter] and, when the user
     * was following along at the bottom, pins the viewport after `DiffUtil`
     * commits and keeps a bounded settle observer armed while Markwon's
     * `TableRowsScheduler` finishes measuring any final `TableRowSpan` rows.
     */
    private fun submitCompletedStreamList(shouldFollowBottom: Boolean) {
        val token = bottomSettleAnchor.beginPendingCommit(shouldFollowBottom)
        detachBottomSettleObservers()
        chatAdapter.submitList(messages.toList()) {
            if (isDestroyed || isFinishing) return@submitList
            if (bottomSettleAnchor.onCommit(token, SystemClock.uptimeMillis(), autoFollowStreaming)) {
                attachBottomSettleObservers(token)
                if (!bottomSettlePinPosted) {
                    bottomSettlePinPosted = true
                    recyclerChat.post(bottomSettlePinRunnable)
                }
            }
        }
    }

    private fun showClearChatDialog() {
        ChatDialogs.showClearChatDialog(this, onConfirmed = ::clearChat)
    }

    private fun clearChatUI() {
        cancelBottomSettleAnchor()
        messages.clear()
        val selectedModel = LlamaEngine.getSelectedModel(applicationContext)
        messages.add(
            ChatMessage.WelcomeCard(
                isTextOnly = !isSelectedModelVisionAvailable(selectedModel),
                isImageMode = selectedModel.isImage && isImageMode()
            )
        )
        messageIdCounter = 1L
        isImagePrefilled = false
        pendingImageProcessingMs = null
        clearAttachedDocument()
        clearStagedImage()
        chatAdapter.submitList(messages.toList())
    }

    private fun clearChat() {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                engine.clearContext()
                withContext(Dispatchers.Main) {
                    clearChatUI()
                    persistCurrentConversation()
                    Toast.makeText(this@MainActivity, R.string.clear_chat_toast, Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error clearing context", e)
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, getString(R.string.toast_clear_chat_failed, e.message), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun initEngine() {
        lifecycleScope.launch(Dispatchers.Default) {
            engine = LlamaEngine.getInstance(applicationContext)
            // When the model cannot get memory for a prefill, the panels are what the app can let go of.
            engine.releaseMemory = { chatAdapter.uiPanels?.letGoOfAll() }
            withContext(Dispatchers.Main) {
                updateDmaPaceMode(resumed = isActivityResumed)
                observeEngineState()
                observeDownloads()
            }
        }
    }

    private fun updateKeepScreenOn(active: Boolean) {
        if (active) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun ensureLiveEngineInstance(): Boolean {
        val currentState = if (::engine.isInitialized) engine.state.value else null
        if (!MainActivityLifecycleGuard.needsEngineReacquisition(::engine.isInitialized, currentState)) {
            return false
        }
        CriticalLog.log(
            "chat",
            "Re-acquiring LlamaEngine (initialized=${::engine.isInitialized}, state=${currentState?.javaClass?.simpleName})"
        )
        isModelReady = false
        lastSystemPromptHadImageTool = null
        engine = LlamaEngine.getInstance(applicationContext)
        updateDmaPaceMode(resumed = isActivityResumed)
        observeEngineState()
        return true
    }

    private fun observeEngineState() {
        localApiCapsuleObserverJob?.cancel()
        localApiCapsuleObserverJob = lifecycleScope.launch {
            engine.localApiRunningInfoFlow.collect { info ->
                if (::localApiStatusCapsule.isInitialized) {
                    localApiStatusCapsule.render(info)
                }
            }
        }
        enginePillJob?.cancel()
        enginePillJob = lifecycleScope.launch {
            var tick = 0
            while (isActive) {
                val onPhone = ::engine.isInitialized && engine.decodeMeter.reading().active
                // The online model's stream moves just as fast while it answers.
                val active = onPhone || enginePillReading?.online?.decode?.active == true
                if (isActivityResumed) {
                    // The figures only native and the server know are read off the main thread every second.
                    if (tick % 2 == 0) refreshEnginePillReading()
                    renderEnginePill()
                }
                tick++
                // Nothing moves quickly while no call is in flight.
                delay(if (active) ENGINE_PILL_MS else ENGINE_PILL_REST_MS)
            }
        }
        engineStateObserverJob?.cancel()
        engineStateObserverJob = lifecycleScope.launch {
            engine.state.collect { state ->
                val activeInference = state is LlamaState.LoadingModel ||
                    state is LlamaState.ProcessingSystemPrompt ||
                    state is LlamaState.PrefillingImage ||
                    state is LlamaState.ProcessingUserPrompt ||
                    state is LlamaState.Generating
                updateKeepScreenOn(activeInference)
                when (state) {
                    is LlamaState.Uninitialized,
                    is LlamaState.Initializing -> {
                        isModelReady = false
                        lastSystemPromptHadImageTool = null
                        enableInput(false)
                    }
                    is LlamaState.Initialized -> {
                        isModelReady = false
                        showLoading(false)
                        syncSelectedModelUi()
                        updateUIForModelType()
                        enableTextInput()
                    }
                    is LlamaState.LoadingModel -> {
                        enableInput(false)
                        // A reload after a draw is ours, not the user's: keep the
                        // chat visible and let the bubble's own status line
                        // report it, instead of covering the new picture with a
                        // full-screen spinner.
                        if (!isInlineModelLoad && !isQuietReload) showLoading(true)
                    }
                    is LlamaState.ModelReady -> {
                        isModelReady = true
                        showLoading(false)
                        // Between two turns of an agent run. The run owns the
                        // engine until it ends: nothing to sync or restore here,
                        // and the user may keep typing to steer it.
                        if (isAgentRunning()) {
                            enableInput(true)
                            return@collect
                        }
                        if (generationJob?.isActive != true &&
                            contextRefreshJob?.isActive != true &&
                            imagePrefillJob?.isActive != true &&
                            !isInlineModelLoad &&
                            !isQuietReload &&
                            !isDefaultModelLoad
                        ) {
                            enableInput(true)
                        }
                        updateUIForModelType()
                        val selectedId = LlamaEngine.getSelectedModel(applicationContext).id
                        val canObserverSync = MainActivityLifecycleGuard.shouldRunObserverContextSync(
                            engineIsReady = engine.isReady,
                            engineLoadedModelId = loadedModelId,
                            selectedModelId = selectedId,
                            isInlineModelLoad = isInlineModelLoad,
                            isQuietReload = isQuietReload,
                            isDefaultModelLoad = isDefaultModelLoad,
                            navigatingInternalActivity = navigatingInternalActivity,
                            settingsChatSetupPending = engine.hasPendingSettingsChatSetup,
                        )
                        if (!prepareChatAfterSettingsLoad() && canObserverSync) {
                            if (pendingRestore) {
                                restoreCurrentConversationHistory()
                            } else {
                                // Switching UI language restarts MainActivity while keeping the
                                // singleton LlamaEngine resident. Refresh the KV system prompt
                                // atomically when the locale prompt no longer matches.
                                val applied = engine.appliedSystemPrompt
                                val expected = expectedChatSystemPrompt()
                                val hasTurns = messages.any {
                                    it is ChatMessage.UserMessage || it is ChatMessage.AiMessage
                                }
                                if (!hasTurns &&
                                    contextRefreshJob?.isActive != true &&
                                    generationJob?.isActive != true &&
                                    applied != null &&
                                    applied != expected
                                ) {
                                    clearEngineContext()
                                }
                            }
                        }
                    }
                    is LlamaState.ProcessingSystemPrompt,
                    is LlamaState.ProcessingUserPrompt -> {
                        // An agent turn passes through these too; the composer stays open to steer it.
                        if (!isAgentRunning()) enableInput(false)
                    }
                    is LlamaState.Generating -> {
                        // While an agent runs, each turn flips the state to Generating;
                        // the composer stays open so the user can steer.
                        if (!isAgentRunning()) enableInput(false)
                    }
                    is LlamaState.PrefillingImage -> {
                        isModelReady = true
                        // Video prefill keeps etInput enabled so the user can draft a
                        // question while frames encode; single-image prefill runs right
                        // after Send, so keep input locked until generation completes.
                        etInput.isEnabled = isProcessingVideo
                        btnImage.isEnabled = false
                        btnDocument.isEnabled = false
                        btnDocument.alpha = 0.38f
                        refreshSendButtonState()
                    }
                    is LlamaState.UnloadingModel -> {
                        isModelReady = false
                        enableInput(false)
                    }
                    is LlamaState.Error -> {
                        isModelReady = false
                        showLoading(false)
                        enableTextInput()
                    }
                }
            }
        }
    }

    private fun refreshSendButtonState() {
        if (!::btnSend.isInitialized || !::etInput.isInitialized) return
        // A run going does not make text wait: typed now, it steers the agent.
        val busy = (!isAgentRunning() && isBusy()) || isProcessingVideo || !etInput.isEnabled
        val canSend = ImageAttachmentComposerState.canSend(
            inputText = etInput.text?.toString().orEmpty(),
            stage = currentImageStage(),
            hasAttachedDocument = hasAttachedDocument(),
            isImageMode = isImageMode(),
            isBusy = busy,
            isDocumentExtracting = isDocumentExtracting(),
        )
        // Keep the send button clickable on purpose: tapping while busy
        // explains the wait, and tapping while empty explains what is missing
        // instead of looking frozen.
        btnSend.isEnabled = true
        btnSend.alpha = when {
            busy -> 0.38f
            canSend -> 1f
            else -> 0.55f
        }
    }

    private fun enableInput(enable: Boolean) {
        etInput.isEnabled = enable
        if (!enable) {
            btnImage.isEnabled = false
            btnDocument.isEnabled = false
            btnDocument.alpha = 0.38f
        } else {
            val allowVision = isSelectedModelVisionAvailable()
            btnImage.visibility = if (allowVision) View.VISIBLE else View.GONE
            btnImage.isEnabled = allowVision
            val allowDoc = !isImageMode()
            btnDocument.visibility = if (allowDoc) View.VISIBLE else View.GONE
            btnDocument.isEnabled = allowDoc
            btnDocument.alpha = if (allowDoc) 1f else 0.38f
        }
        refreshSendButtonState()
    }

    /** True while a draw, image prefill, context refresh, agent run, or stream owns the chat. */
    private fun isBusy(): Boolean =
        imageJob?.isActive == true ||
            generationJob?.isActive == true ||
            imagePrefillJob?.isActive == true ||
            contextRefreshJob?.isActive == true ||
            isAgentRunning() ||
            isLoadingConversation ||
            isInlineModelLoad ||
            isQuietReload ||
            isDefaultModelLoad

    private fun triggerVisionPrewarmIfEligible(reason: String) {
        if (!isModelReady || !::engine.isInitialized || isBusy() || isProcessingVideo || isImageMode()) {
            return
        }
        val selected = LlamaEngine.resolveLoadedOrSelectedModel(applicationContext)
        if (!isSelectedModelVisionAvailable(selected)) {
            return
        }
        engine.prewarmVisionAsync(
            reason = reason,
            isCallerBusy = isBusy() || isProcessingVideo,
            isImageMode = isImageMode(),
        )
    }

    /** Says why a send was not accepted instead of swallowing it. */
    private fun explainBusy() {
        val text = when {
            imageJob?.isActive == true -> getString(R.string.image_generating)
            isInlineModelLoad -> getString(R.string.model_loading_in_progress)
            imagePrefillJob?.isActive == true -> getString(R.string.status_prefilling_image)
            isProcessingVideo -> getString(R.string.toast_wait_video)
            else -> getString(R.string.thinking_in_progress)
        }
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    /**
     * Before any model is loaded we still want the user to type and send, so the
     * request itself can trigger the download/load flow.  Thinking is stored as
     * a preference and applied when the selected model is loaded; vision stays
     * hidden until its mmproj is actually available.
     */
    private fun enableTextInput() {
        etInput.isEnabled = true
        val allowVision = isSelectedModelVisionAvailable()
        btnImage.visibility = if (allowVision) View.VISIBLE else View.GONE
        btnImage.isEnabled = allowVision
        val allowDoc = !isImageMode()
        btnDocument.visibility = if (allowDoc) View.VISIBLE else View.GONE
        btnDocument.isEnabled = allowDoc
        btnDocument.alpha = if (allowDoc) 1f else 0.38f
        val supportsThinking = LlamaEngine.getSelectedModel(applicationContext).supportsThinking
        btnThink.visibility = if (supportsThinking) View.VISIBLE else View.GONE
        if (supportsThinking) refreshThinkButton()
        refreshAgentToggle()
        refreshImageModeUi()
        refreshSendButtonState()
    }

    private fun shouldRedirectToTts(): Boolean {
        val model = LlamaEngine.getSelectedModel(applicationContext)
        return model.isTts
    }

    private fun isSelectedModelVisionAvailable(
        model: ModelInfo = LlamaEngine.getSelectedModel(applicationContext)
    ): Boolean {
        if (model.isImage || model.isTts) return false
        if (isModelReady && loadedModelId == model.id && ::engine.isInitialized) {
            return engine.isVisionSupported
        }
        return LlamaEngine.hasVisionSupport(applicationContext, model)
    }

    private fun updateUIForModelType() {
        val model = LlamaEngine.getSelectedModel(applicationContext)
        val isVision = isSelectedModelVisionAvailable(model)

        syncSelectedModelUi()
        btnImage.visibility = if (isVision) View.VISIBLE else View.GONE
        btnImage.isEnabled = isVision && etInput.isEnabled
        clearStagedImageIfIncompatible(visionAvailable = isVision, imageMode = isImageMode())
        btnThink.visibility = if (model.supportsThinking) View.VISIBLE else View.GONE
        if (model.supportsThinking) {
            refreshThinkButton()
        }
        refreshAgentToggle(model)
        // A model switch may cross the chat/image boundary (or pick a different
        // image checkpoint): drop the stale image engine and re-sync the UI.
        if (imageStackCoordinator.loadedImageModelId != null &&
            imageStackCoordinator.loadedImageModelId != model.id
        ) {
            imageStackCoordinator.releaseImageEngine()
        }
        refreshImageModeUi()
        refreshWelcomeCard(!isVision)
    }

    private fun syncSelectedModelUi() {
        val modelName = LlamaEngine.getSelectedModel(applicationContext).displayName
        val switchHint = getString(R.string.select_model_named, modelName)
        tvTitleModel.text = getString(R.string.model_label, modelName)
        tvTitleModel.contentDescription = switchHint
        btnModelSelect.contentDescription = switchHint
    }

    /**
     * The pill in the toolbar on what the engine is doing: the figure of the
     * moment, and after it as many of the other figures of the execution as
     * fit, each with its turn ([EnginePill]). The speed and the prompt's
     * progress are the meter's own, read at once; the rest is the dashboard's
     * last reading.
     */
    private fun renderEnginePill() {
        if (!::engine.isInitialized || !::tvEnginePill.isInitialized || !::enginePill.isInitialized) return
        // The dashboard also shows device support before a model is loaded.
        val onPhone = !LlamaEngine.loadedModelId.isNullOrBlank()
        val online = enginePillReading?.online != null
        tvEnginePill.visibility = View.VISIBLE
        if (!onPhone && !online) {
            tvEnginePill.setTextColor(ContextCompat.getColor(this, R.color.on_surface_variant))
            tvEnginePill.setText(R.string.engine_pill_open)
            return
        }
        val decode = engine.decodeMeter.reading()
        val facts = EnginePill.Facts.of(engine.state.value, decode, engine.prefillProgress.value, enginePillReading)
        val line = enginePill.line(facts, SystemClock.uptimeMillis(), ::pillFits)
        tvEnginePill.setTextColor(
            ContextCompat.getColor(this, if (facts.decode.active) R.color.monitor_dot_serving else R.color.on_surface_variant),
        )
        if (line.parts.none { it.warn }) {
            tvEnginePill.text = line.text
            return
        }
        // A figure that is a warning is coloured as one, where it lies in the line.
        val warning = ContextCompat.getColor(this, R.color.monitor_dot_error)
        tvEnginePill.text = SpannableString(line.text).apply {
            var at = 0
            for (part in line.parts) {
                if (part.warn) setSpan(ForegroundColorSpan(warning), at, at + part.text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                at += part.text.length + EnginePill.SEPARATOR.length
            }
        }
    }

    /** Whether [text] fits in the pill as laid out; until it is laid out, nothing but its first figure does. */
    private fun pillFits(text: String): Boolean {
        // A little is left over: the pill's figures are tabular, which the paint does not know.
        val room = (tvEnginePill.width - tvEnginePill.paddingLeft - tvEnginePill.paddingRight) * ENGINE_PILL_SLACK
        return room > 0 && tvEnginePill.paint.measureText(text) <= room
    }

    /** Reads what only native and the server know, for the pill; a reading that fails leaves the last one standing. */
    private suspend fun refreshEnginePillReading() {
        if (!::engine.isInitialized) return
        // Without a model on the phone there is still the online model's side to read, once a key is saved for it.
        if (LlamaEngine.loadedModelId.isNullOrBlank() && ModelPrefsStore.getOnlineApiKey(applicationContext) == null) return
        val telemetry = engineTelemetry?.takeIf { it.engine === engine } ?: newEngineTelemetry()
        try {
            enginePillReading = telemetry.read()
            renderStage()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "The dashboard's reading failed; the pill keeps the last one", e)
        }
    }

    /** The dashboard's reading for this engine, asked each time for the online model's side and the calls both models took. */
    private fun newEngineTelemetry(): EngineTelemetry = EngineTelemetry(applicationContext, engine).also { made ->
        made.online = { AgentRuntimeProvider.onlineFacts(applicationContext, currentConversationId) }
        made.inspector = { AgentRuntimeProvider.peek()?.inspector?.display(currentConversationId).orEmpty() }
        made.calls = { AgentRuntimeProvider.recentCalls(applicationContext, EngineShade.MAX_CALL_ROWS) }
        engineTelemetry = made
    }

    /** The stage beside the chat. [widthPx] is its width as the column made room for it: 0 when the chat has the screen to itself. */
    private fun setStageWidth(widthPx: Int) {
        if (isDestroyed || isFinishing) return
        val show = widthPx > 0
        if (show != stageShown) {
            stageShown = show
            refreshComparison()
            // Folding the phone takes the stage away: a panel in it goes back to its card.
            if (!show) leaveStage()
            chatAdapter.onOpenInStage = if (show) { item -> openInStage(item) } else null
            chatAdapter.onStagePanelReplaced = if (show) { item -> openInStage(item) } else null
            chatAdapter.notifyDataSetChanged()
        }
        stagePane.layoutParams = stagePane.layoutParams.apply { this.width = widthPx }
        stagePane.visibility = if (show) View.VISIBLE else View.GONE
        renderStage()
    }

    private fun latestStageReply(): ComparisonPane.Reply? {
        if (!stageShown || isLoadingConversation) return null
        val id = currentConversationId ?: return null
        val reply = messages.lastOrNull() as? ChatMessage.AiMessage ?: return null
        if (reply.isGenerating || reply.isLoadingPlaceholder || reply.waitingForImage ||
            reply.status != null || reply.text.isBlank()) return null
        return ComparisonPane.Reply(id, reply.id, reply.text)
    }

    private fun refreshComparison() {
        if (!stageShown) return
        stagePane.findViewById<TextView>(R.id.btn_stage_compare).apply {
            visibility = if (latestStageReply() == null) View.GONE else View.VISIBLE
            setText(if (stageGenerator.enabled(StageComparison.Action.CREATE)) R.string.stage_compare_remote else R.string.stage_compare)
        }
        comparison?.refresh()
    }

    /** Puts on the stage what the pill knows, the steps of the run on screen, and the last calls. */
    private fun renderStage() {
        if (!stageShown || !::engine.isInitialized || !::enginePill.isInitialized) return
        val reading = enginePillReading
        val facts = EnginePill.Facts.of(engine.state.value, engine.decodeMeter.reading(), engine.prefillProgress.value, reading)
        // A run of another conversation is not this screen's to list.
        val snapshot = AgentRuntimeProvider.peek()?.snapshot?.value?.takeIf { it.sessionId == null || it.sessionId == currentConversationId }
        stagePane.render(facts, enginePill, StagePane.steps(snapshot), reading?.calls.orEmpty())
    }

    /** "Open in stage": the card's panel is shown in the stage, whole, and the card says where it is. */
    private fun openInStage(item: ChatMessage.ToolCall) {
        val panel = item.ui ?: return
        if (!stageShown || (stagePane.showingPanel && stagePanel?.second == item.callId)) return
        leaveStage()
        stagePanel = panel to item.callId
        chatAdapter.stageCallId = item.callId
        chatAdapter.showToolCall(item.callId)
        stagePane.showPanel(item.name)
        chatAdapter.uiPanels?.show(stagePane.panelSlot, panel, item.callId)
    }

    /** The panel in the stage, if any, goes back to its card, which shows it again when it is drawn. */
    private fun leaveStage() {
        comparison?.close()
        comparison = null
        val (_, callId) = stagePanel ?: return
        stagePanel = null
        chatAdapter.uiPanels?.release(stagePane.panelSlot)
        chatAdapter.stageCallId = null
        chatAdapter.showToolCall(callId)
        stagePane.hidePanel()
    }

    /** The stage's panel was let go for a newer one: asked for again, it is shown in the stage as before. */
    private fun showStagePanelAgain() {
        val (panel, callId) = stagePanel ?: return
        chatAdapter.uiPanels?.show(stagePane.panelSlot, panel, callId)
    }

    /** A tap on a step of the run in the stage brings that card into view in the chat. */
    private fun scrollToToolCall(callId: String) {
        val position = chatAdapter.currentList.indexOfFirst { it is ChatMessage.ToolCall && it.callId == callId }
        if (position < 0) return
        (recyclerChat.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(position, recyclerChat.height / 4)
    }

    /** The pill's words, from the app's strings. */
    private fun enginePillWords() = EnginePill.Words(
        idle = getString(R.string.engine_pill_idle),
        loading = getString(R.string.engine_pill_loading),
        generating = getString(R.string.engine_pill_generating),
        error = getString(R.string.engine_pill_error),
        unloading = getString(R.string.engine_pill_unloading),
        kvInRam = getString(R.string.engine_pill_kv_ram),
        rate = { getString(R.string.engine_pill_rate, it) },
        reading = { processed, total -> getString(R.string.engine_pill_reading, processed, total) },
        cached = { getString(R.string.engine_pill_cached, it) },
        context = { used, window -> getString(R.string.engine_pill_context, used, window) },
        experts = { getString(R.string.engine_pill_experts, it) },
        window = { slots, widest -> getString(R.string.engine_pill_window, slots, widest) },
        cacheOnFlash = { getString(R.string.engine_pill_kv_flash, it) },
        cacheTrimmed = { getString(R.string.engine_pill_kv_trimmed, it) },
        free = { getString(R.string.engine_pill_free, it) },
        thermal = { getString(R.string.engine_pill_thermal, it) },
        lastCall = { tokens, speed -> getString(R.string.engine_pill_last, tokens, speed) },
        firstToken = { getString(R.string.engine_pill_first_token, it) },
        npu = { getString(R.string.engine_pill_npu, it) },
        online = { getString(R.string.online_reply_label, it) },
    )

    /** Drops the dashboard over the chat; it is made the first time it is asked for. */
    private fun showEngineShade() {
        if (!::engine.isInitialized || isFinishing || isDestroyed) return
        hideKeyboard()
        val telemetry = engineTelemetry?.takeIf { it.engine === engine } ?: newEngineTelemetry()
        val shade = engineShade ?: EngineShade(this).also { made ->
            // Above everything in the chat, the input bar included.
            findViewById<ViewGroup>(R.id.chat_root).addView(
                made,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
            )
            made.onShowing = { showing -> closeEngineShade.isEnabled = showing }
            engineShade = made
        }
        shade.show(telemetry)
    }

    /** Toolbar dropdown that changes [selectedModelId] only (lazy loading). */
    private fun showModelSelector() {
        val models = ModelInfo.availableModelsFor(LlamaEngine.getActiveBackend())
        val selectedId = LlamaEngine.getSelectedModel(this).id
        val labels = models.map { it.displayName }
        val popup = ListPopupWindow(this)
        popup.anchorView = btnModelSelect
        val popupAdapter = object : ArrayAdapter<String>(
            this, R.layout.item_model_option, R.id.tv_option_text, labels
        ) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val view = super.getView(position, convertView, parent)
                view.findViewById<View>(R.id.iv_option_check).visibility =
                    if (models[position].id == selectedId) View.VISIBLE else View.INVISIBLE
                return view
            }
        }
        popup.setAdapter(popupAdapter)
        popup.isModal = true
        // Most of the screen, but no wider than a menu needs to be on a wide one.
        popup.width = minOf(
            (resources.displayMetrics.widthPixels * 0.8f).toInt(),
            (MODEL_MENU_MOST_DP * resources.displayMetrics.density).toInt(),
        )
        popup.setOnItemClickListener { _, _, position, _ ->
            popup.dismiss()
            val model = models[position]
            if (model.id == LlamaEngine.getSelectedModel(this).id) return@setOnItemClickListener
            lifecycleScope.launch { engine.stopLocalApi() }
            LlamaEngine.setSelectedModel(this, model.id)
            syncSelectedModelUi()
            updateUIForModelType()
            if (!LlamaEngine.modelsExist(this, model)) {
                Toast.makeText(this, R.string.model_not_downloaded_hint, Toast.LENGTH_SHORT).show()
            } else if (isModelReady && loadedModelId != model.id) {
                Toast.makeText(
                    this,
                    getString(R.string.model_switched_lazy, model.displayName),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        popup.show()
    }

    // ------------------------------------------------------------------
    // Text-to-image (an image checkpoint is the selected model)
    // ------------------------------------------------------------------

    /** True when the selected model draws pictures instead of chatting. */
    private fun isImageMode(): Boolean =
        LlamaEngine.getSelectedModel(applicationContext).isImage

    /**
     * Re-syncs everything whose answer depends on the selected model: the
     * attachment / deep-thinking buttons, the input hint and, when the model
     * is a text-to-image checkpoint, the image prompt placeholder.
     *
     * There is deliberately no separate "text to image" switch: an image
     * checkpoint turns the input into an image prompt by itself, and a chat
     * model reaches the same engine through the generate_image tool.
     */
    private fun refreshImageModeUi() {
        val model = LlamaEngine.getSelectedModel(applicationContext)
        val imageModel = model.isImage
        if (imageModel) {
            // sdcpp takes text only and has no reasoning channel, but the deep
            // thinking button belongs to the chat flow: leave both of its
            // visibility rules alone (they follow model support) so the button
            // never disappears just because a picture model is selected.
            btnImage.visibility = View.GONE
            btnImage.isEnabled = false
            btnDocument.visibility = View.GONE
            btnDocument.isEnabled = false
            clearAttachedDocument()
            clearStagedImage()
            etInput.setHint(R.string.image_prompt_hint)
            etInput.contentDescription = getString(R.string.image_prompt_hint)
        } else {
            btnDocument.visibility = View.VISIBLE
            btnDocument.isEnabled = etInput.isEnabled
            btnDocument.alpha = if (etInput.isEnabled) 1f else 0.38f
            documentAttachmentCoordinator.refitAttachedDocumentIfNeeded()
            etInput.setHint(R.string.hint_input)
            etInput.contentDescription = getString(R.string.hint_input)
        }
        refreshSendButtonState()
        refreshWelcomeCard(!isSelectedModelVisionAvailable(model))
    }

    /** Home-screen image mode entry point (the switch is on). */
    /**
     * Draws the same prompt again under a new seed, as an additional picture.
     *
     * Only the seed changes: the size, step count and CFG of the row that asked
     * for it are reused, so the new picture is comparable to the one on screen.
     * The original stays where it is - this appends rather than replaces - and
     * no user message is added, because the prompt was already said once.
     */
    private fun reseedImageGeneration(itemId: Long) {
        val previous = messages.firstOrNull { it.id == itemId } as? ChatMessage.ImageResult ?: return
        val ctx = applicationContext
        val model = LlamaEngine.getSelectedModel(ctx)
        if (imageJob?.isActive == true) {
            Toast.makeText(this, R.string.image_generating, Toast.LENGTH_SHORT).show()
            return
        }
        val fresh = imageStackCoordinator.currentImageRequest(previous.prompt, model)
        beginImageGeneration(
            previous.prompt,
            fresh.copy(seed = ImageStackLifecycleCoordinator.newSeedDistinctFrom(previous.seedUsed)),
        )
    }

    private fun beginImageGeneration(
        prompt: String,
        requestOverride: ImageRequest? = null,
        model: ModelInfo = requestOverride?.model ?: LlamaEngine.getSelectedModel(applicationContext)
    ) {
        val ctx = applicationContext
        if (!LlamaEngine.modelsExist(ctx, model)) {
            beginModelFlow(prompt, requestOverride)
            return
        }
        if (isInlineDownloading || isInlineModelLoad) {
            Toast.makeText(this, R.string.toast_please_wait_model, Toast.LENGTH_SHORT).show()
            return
        }
        if (imageJob?.isActive == true) {
            Toast.makeText(this, R.string.image_generating, Toast.LENGTH_SHORT).show()
            return
        }

        etInput.text = null
        etInput.clearFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(etInput.windowToken, 0)
        collapseAppBar()
        cancelBottomSettleAnchor()
        autoFollowStreaming = true

        // A chat stream may still be running (the user can send while the
        // model is answering). It owns the llama context that prepareImageEngine
        // unloads when memory is tight, so it has to stop first. Called here,
        // on the main thread and before the draw is launched: calling it from
        // inside the image job would cancel the job itself.
        cancelActiveGeneration()

        // A redraw keeps the prompt already on screen: adding it a second time
        // would read as if the user had asked twice.
        if (requestOverride == null) {
            val userMsgId = messageIdCounter++
            messages.add(
                ChatMessage.UserMessage(
                    id = userMsgId,
                    text = prompt,
                    isImagePrompt = true
                )
            )
        }
        val resultId = addImageResultPlaceholder(prompt, requestedByModel = false)
        chatAdapter.submitList(messages.toList()) { scrollToBottom() }
        persistCurrentConversation()
        enableInput(false)

        val request = requestOverride ?: imageStackCoordinator.currentImageRequest(prompt, model)
        imageStackCoordinator.markDrawStarted()
        val outFile = ImageOutput.newOutputFile(ctx)
        val token = ++imageGenerationToken
        imageJob = imageWorkScope.launch {
            val startNs = SystemClock.elapsedRealtime()
            // Declared outside the try so the finally stops it on every exit
            // path: generate() returning null (the ordinary native failure) and
            // cancellation both used to skip the stop.
            var drawUi: ImageProgressUi? = null
            ImageLocalApiController.beginInteractiveEngineSession()
            try {
                val imageEngine = imageStackCoordinator.prepareImageEngine(model, resultId) ?: run {
                    failImageResult(
                        resultId,
                        imageStackCoordinator.lastImagePreparationError ?: getString(R.string.image_generate_failed),
                    )
                    return@launch
                }
                if (token != imageGenerationToken) return@launch

                // Held so the finally can stop exactly this instance. Reading
                // engine.progressListener there instead would stop whatever
                // happens to be installed at that moment, which is only the same
                // object because imageJob keeps the two draw paths exclusive.
                drawUi = createImageProgressUi(resultId, request).also {
                    it.expectSteps(request.steps)
                    it.onStart()
                }
                imageEngine.setProgressListener(token, drawUi)
                CriticalLog.log("image", "generate start: native heap ${ImageStackLifecycleCoordinator.nativeHeapMb()} MB")
                val usedSeed = withContext(NonCancellable) {
                    imageEngine.generate(
                        prompt = request.prompt,
                        negativePrompt = request.negativePrompt,
                        width = request.width,
                        height = request.height,
                        steps = request.steps,
                        cfg = request.cfg,
                        seed = request.seed,
                        outputPath = outFile.absolutePath
                    )
                }
                CriticalLog.log("image", "generate end: seed=$usedSeed, native heap ${ImageStackLifecycleCoordinator.nativeHeapMb()} MB")
                if (token != imageGenerationToken) return@launch
                if (usedSeed == null) {
                    val appError = AppErrorFormatter.classifyImageGenError(imageEngine.lastError, isInit = false)
                    failImageResult(resultId, AppErrorFormatter.format(this@MainActivity, appError, includeDetail = true))
                    return@launch
                }

                // Only the measurement is success-gated; stopping the ticker
                // happens in the finally below, because generate() returning
                // null is the ordinary native-failure path and it used to leave
                // a ticker appending to the error card.
                drawUi?.saveTiming(request.steps)
                // Stopped before finishImageResult(): that shows the picture and
                // saves the conversation, and none of that is drawing time.
                val drawMs = SystemClock.elapsedRealtime() - startNs
                finishImageResult(resultId, outFile.absolutePath, request, usedSeed, drawMs)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Image generation failed", e)
                if (token == imageGenerationToken) {
                    failImageResult(
                        resultId,
                        AppErrorFormatter.formatThrowable(
                            context = this@MainActivity,
                            throwable = e,
                            fallbackRes = R.string.image_generate_failed,
                            includeDetail = true,
                        ),
                    )
                }
            } finally {
                ImageLocalApiController.endInteractiveEngineSession()
                drawUi?.stop()
                imageStackCoordinator.imageEngine?.setProgressListener(token, null)
                if (token == imageGenerationToken) {
                    enableInput(true)
                }
                // Closes pendingImageRelease: a release asked for during the
                // draw (model switch, leaving an image conversation) had no
                // place to run and left the stack resident for good.
                imageJob = null
                syncBackgroundRunService()
                imageStackCoordinator.releaseImageEngineIfPending()
            }
        }
    }

    /**
     * Inserts the result cell and returns its id. Params stay empty until the
     * engine reports the seed it actually used.
     */
    /**
     * [beforeId] inserts the bubble ahead of that message. The tool flow uses
     * it so the picture comes first and the model's sentence lands underneath,
     * which is the order people read a generated picture in.
     */
    private fun addImageResultPlaceholder(
        prompt: String,
        requestedByModel: Boolean,
        beforeId: Long? = null,
        imageModelName: String? = null
    ): Long {
        val id = messageIdCounter++
        val result = ChatMessage.ImageResult(
            id = id,
            prompt = prompt,
            pngPath = null,
            paramsText = null,
            isGenerating = true,
            requestedByModel = requestedByModel,
            progress = 0f,
            stage = getString(R.string.image_stage_loading),
            imageModelName = imageModelName
        )
        val at = beforeId?.let { anchor -> messages.indexOfFirst { it.id == anchor } } ?: -1
        if (at >= 0) messages.add(at, result) else messages.add(result)
        return id
    }

    /**
     * Drives the image bubble's progress bar and replaces its picture with the
     * per-step latent preview.
     *
     * The callbacks arrive on the native generation thread. Everything UI
     * related is marshalled to the main thread; preview frames are throttled
     * and replaced in place through the adapter, because re-submitting the
     * whole list would restart the RecyclerView's animations every step.
     */
    private fun createImageProgressUi(
        resultId: Long,
        request: ImageRequest? = null,
    ): ImageProgressUi = ImageProgressUi(
        resultId = resultId,
        spec = request?.let {
            ImageDrawSpec(
                modelId = it.model.id,
                width = it.width,
                height = it.height,
                steps = it.steps,
                cfg = it.cfg,
                promptChars = it.prompt.length,
            )
        },
        context = applicationContext,
        scope = lifecycleScope,
        isHostActive = { !isDestroyed && !isChangingConfigurations },
        runOnUi = { block -> runOnUiThread(block) },
        imageEngineProvider = { imageStackCoordinator.imageEngine },
        isMessageGenerating = { id ->
            (messages.firstOrNull { it.id == id } as? ChatMessage.ImageResult)?.isGenerating == true
        },
        onPreviewBitmap = { id, bitmap ->
            val index = messages.indexOfFirst { it.id == id }
            val current = messages.getOrNull(index) as? ChatMessage.ImageResult
            if (current == null || !current.isGenerating) {
                false
            } else {
                val updated = current.copy(previewBitmap = bitmap)
                messages[index] = updated
                chatAdapter.updateImageItem(updated, messages.toList())
                true
            }
        },
        onProgressLabel = { id, fraction, label ->
            val index = messages.indexOfFirst { it.id == id }
            if (index >= 0) {
                val current = messages[index] as? ChatMessage.ImageResult
                if (current != null && current.isGenerating && current.stage != label) {
                    val updated = current.copy(progress = fraction, stage = label)
                    messages[index] = updated
                    chatAdapter.updateImageItem(updated, messages.toList())
                }
            }
        },
        formatLocalizedString = { resId, args ->
            if (args.isEmpty()) getString(resId) else getString(resId, *args)
        },
    )

    /**
     * A draw may finish after the screen is gone. The message list only exists
     * in memory, so the finished bubble is appended to the saved conversation
     * directly; otherwise the picture silently disappears from the history.
     */
    private fun persistDetachedImageResult(
        id: Long,
        pngPath: String,
        request: ImageRequest,
        seed: Long,
        elapsedMs: Long
    ) {
        val conversationId = currentConversationId ?: return
        imageWorkScope.launch(ConversationStore.ioDispatcher + NonCancellable) {
            runCatching {
                val saved = ConversationStore.loadOrNull(applicationContext, conversationId) ?: return@runCatching
                if (saved.any { it is ChatMessage.ImageResult && it.id == id }) return@runCatching
                val result = ChatMessage.ImageResult(
                    id = id,
                    prompt = request.prompt,
                    pngPath = pngPath,
                    paramsText = ImageOutput.paramsText(
                        applicationContext, request.width, request.height, request.steps, request.cfg, seed
                    ),
                    isGenerating = false,
                    requestedByModel = false,
                    seedUsed = seed,
                    progress = 1f,
                    elapsedMs = elapsedMs
                )
                ConversationStore.save(applicationContext, conversationId, saved + result)
            }.onFailure { Log.w(TAG, "Could not persist a detached image result", it) }
        }
    }

    private fun finishImageResult(
        id: Long,
        pngPath: String,
        request: ImageRequest,
        seed: Long,
        elapsedMs: Long
    ) {
        LlamaEngine.setLastImageSeed(applicationContext, seed)
        val index = messages.indexOfFirst { it.id == id }
        if (index < 0) {
            // The Activity that started this draw is gone (settings, or the
            // system reclaimed it). The picture still exists on disk, so put
            // it in the saved conversation instead of dropping it.
            persistDetachedImageResult(id, pngPath, request, seed, elapsedMs)
            return
        }
        val current = messages[index] as? ChatMessage.ImageResult ?: return
        // A pinned seed keeps producing the same picture; a random one is
        // surfaced as "last seed" so the user can pin it from the config page.
        messages[index] = current.copy(
            pngPath = pngPath,
            paramsText = ImageOutput.paramsText(
                applicationContext, request.width, request.height, request.steps, request.cfg, seed
            ),
            isGenerating = false,
            error = null,
            seedUsed = seed,
            // Dropped, not recycled: the last frame may still be the bitmap an
            // ImageView or a pending diff is showing. The reference is all this
            // needs to release - the finished picture comes from pngPath.
            previewBitmap = null,
            elapsedMs = elapsedMs
        )
        submitMessages(scrollToEnd = true)
        // Prune only after the save that references this PNG has landed:
        // pruning on a separate IO task could otherwise read the old
        // messages.json, treat the fresh file as unreferenced and delete it -
        // the history then loses the picture even though the bubble was shown.
        persistCurrentConversationThen {
            runOnUiThread { refreshConversationList() }
            imageStackCoordinator.pruneUnusedImages()
        }
        // Tell the native side, so the next prompt sees this turn as a real
        // generate_image call + tool result (see tool_history_append_image_turn).
        // Only while a language model is resident: the history it renders is
        // discarded when that model is unloaded.
        if (isModelReady) {
            lifecycleScope.launch(Dispatchers.IO) {
                runCatching {
                    engine.recordImageToolTurn(request.prompt, File(pngPath).name)
                }.onFailure { Log.w(TAG, "recordImageToolTurn failed", it) }
            }
        }
    }

    private fun failImageResult(id: Long, reason: String) {
        val index = messages.indexOfFirst { it.id == id }
        if (index < 0) return
        val current = messages[index] as? ChatMessage.ImageResult ?: return
        // Same as the success path: drop the transient frame reference.
        messages[index] = current.copy(isGenerating = false, error = reason, previewBitmap = null)
        submitMessages(scrollToEnd = true)
        persistCurrentConversation()
    }

    // ------------------------------------------------------------------
    // generate_image tool called by the language model
    // ------------------------------------------------------------------

    /** Switches the assistant bubble between "thinking" and "drawing". */
    private fun markAssistantWaitingForImage(id: Long, waiting: Boolean) {
        val index = messages.indexOfFirst { it.id == id }
        if (index < 0) return
        val current = messages[index] as? ChatMessage.AiMessage ?: return
        if (current.waitingForImage == waiting) return
        messages[index] = current.copy(waitingForImage = waiting)
        // Every later state change reads `messages` and copies from it, so the
        // flag survives on its own; the submit only has to make it visible.
        chatAdapter.submitList(messages.toList())
    }

    /**
     * Runs the image engine for a tool call the model made inside [aiMsgId].
     *
     * The turnaround is: download the checkpoint if needed (progress stays on
     * the assistant bubble) -> free the chat model when it does not fit ->
     * draw the picture as a new ImageResult -> reload the chat model and feed
     * the result back so the model can close the answer.
     */
    private suspend fun runImageGenerationForTool(
        aiMsgId: Long,
        call: ImageTool.Call
    ): Boolean {
        val ctx = applicationContext
        val imageModel = imageStackCoordinator.imageModelForTool()
        val prompt = call.prompt
        markAssistantWaitingForImage(aiMsgId, true)
        // Picture first, the model's sentence under it: the bubble is inserted
        // ahead of the assistant message that asked for it.
        val resultId = addImageResultPlaceholder(
            prompt,
            requestedByModel = true,
            beforeId = aiMsgId,
            imageModelName = imageModel.displayName
        )
        submitMessages(scrollToEnd = true)

        val startNs = SystemClock.elapsedRealtime()
        val request = imageStackCoordinator.currentImageRequest(prompt, imageModel)
        imageStackCoordinator.markDrawStarted()
        val outFile = ImageOutput.newOutputFile(ctx)
        // Started before prepareImageEngine(), like the image-mode path: preparing
        // the engine unloads the chat model and loads the image stack, which takes
        // tens of seconds. Building the UI afterwards left the bubble frozen on
        // its placeholder for that whole wait, and then started the clock from
        // zero anyway - so the bar shot up and sat at its cap until the picture
        // arrived. Owning it here makes the wait part of the draw it belongs to.
        val drawUi = createImageProgressUi(resultId, request).also {
            it.expectSteps(request.steps)
            it.onStart()
        }
        // The stream that produced this call still owns the llama context; it
        // has to stop before the image stack can take the NPU (and before the
        // chat model may be unloaded). Only the chat stream: cancelling the
        // image job here would cancel this very coroutine, since the tool flow
        // runs inside it.
        cancelActiveGeneration()
        ImageLocalApiController.beginInteractiveEngineSession()
        val (imageEngine, usedSeed) = try {
            val preparedEngine = try {
                // Preparation runs detached: it unloads the chat model (which may
                // take a while) and must finish even though the stream that
                // produced this call is being cancelled right above.
                withContext(NonCancellable) { imageStackCoordinator.prepareImageEngine(imageModel, aiMsgId) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Nothing to do about it here, but it must not be silent: it is
                // the difference between "the user cancelled" and "the draw
                // failed", and only the log can tell them apart.
                CriticalLog.log("image", "tool preparation cancelled: ${e.message}")
                drawUi.stop()
                return false
            } catch (e: Exception) {
                Log.e(TAG, "Image tool: preparation failed", e)
                CriticalLog.log("image", "tool preparation failed: ${e.javaClass.simpleName}: ${e.message}")
                null
            }
            if (preparedEngine == null) {
                // The ticker is already running (it was started before preparation,
                // so the wait was visible). Nothing else will stop it on this path.
                drawUi.stop()
                markAssistantWaitingForImage(aiMsgId, false)
                if (messages.any { it.id == aiMsgId }) {
                    failImageResult(
                        resultId,
                        imageStackCoordinator.lastImagePreparationError ?: getString(R.string.image_generate_failed),
                    )
                }
                return false
            }
            if (!messages.any { it.id == aiMsgId }) {
                drawUi.stop()
                return false
            }
            CriticalLog.log("image", "prepare returned a loaded engine (isLoaded=${preparedEngine.isLoaded})")

            updateAiStatus(aiMsgId, getString(R.string.tool_generating_image, prompt))
            // Registered inside the same try that detaches it below: if anything
            // between here and generate() threw, the engine would keep a listener
            // pointing at a stopped ticker.
            preparedEngine.setProgressListener(imageGenerationToken, drawUi)
            Log.i(TAG, "Image tool: drawing ${request.width}x${request.height} steps=${request.steps} cfg=${request.cfg}")
            CriticalLog.log("image", "tool generate start: native heap ${ImageStackLifecycleCoordinator.nativeHeapMb()} MB")
            CriticalLog.log("image", "calling imageEngine.generate(...)")
            // NonCancellable: the tool flow is owned by a fresh scope, but the
            // llama stream that produced the call is still being torn down around
            // it and would otherwise cancel the generate() coroutine right here
            // (observed: "tool flow ended: JobCancellationException" one ms after
            // the call).
            // Detach the listener and stop its tick in a finally: generate() can
            // throw, and a surviving ticker keeps repainting the bubble forever.
            val seed = try {
                withContext(NonCancellable) {
                    preparedEngine.generate(
                        prompt = request.prompt,
                        negativePrompt = request.negativePrompt,
                        width = request.width,
                        height = request.height,
                        steps = request.steps,
                        cfg = request.cfg,
                        seed = request.seed,
                        outputPath = outFile.absolutePath
                    )
                }
            } finally {
                preparedEngine.setProgressListener(imageGenerationToken, null)
                drawUi.stop()
            }
            preparedEngine to seed
        } finally {
            ImageLocalApiController.endInteractiveEngineSession()
        }
        // The draw is over; from here the model is the one that will be busy.
        markAssistantWaitingForImage(aiMsgId, false)
        // Put the bubble on screen now, before the reload: the chat model may
        // have been unloaded to make room for the image stack, and reloading it
        // takes tens of seconds during which the reply used to be invisible.
        setAiText(aiMsgId, "", isGenerating = true)
        chatAdapter.showPendingReply(aiMsgId, waiting = false)
        CriticalLog.log("image", "tool generate end: seed=$usedSeed, native heap ${ImageStackLifecycleCoordinator.nativeHeapMb()} MB")
        if (usedSeed == null) {
            val appError = AppErrorFormatter.classifyImageGenError(imageEngine.lastError, isInit = false)
            failImageResult(resultId, AppErrorFormatter.format(this@MainActivity, appError, includeDetail = true))
            return false
        }
        finishImageResult(resultId, outFile.absolutePath, request, usedSeed, (SystemClock.elapsedRealtime() - startNs))
        // The picture is on screen; say so before the model reboot, which takes
        // a while on a 35B checkpoint and used to look like a hang.
        updateAiStatus(aiMsgId, getString(R.string.tool_image_done))

        // Give the model its turn back so it can answer around the picture.
        if (!isModelReady) {
            reloadStatusMessageId = aiMsgId
            isQuietReload = true
            val reloaded = try {
                updateAiStatus(aiMsgId, getString(R.string.tool_reloading_model))
                // The image stack (up to 9 GB for the q4 checkpoint) is idle now
                // and the chat model needs that memory back: free it before the
                // reload, otherwise the allocator has to reclaim pages under
                // pressure and the reload crawls. The next draw reloads it, which
                // is the same cost the other direction already pays.
                imageStackCoordinator.releaseLoadedContextForToolReload(imageEngine)
                reloadChatModel()
            } finally {
                isQuietReload = false
                reloadStatusMessageId = null
            }
            if (!reloaded) {
                updateAiStatus(aiMsgId, null)
                appendAiText(
                    aiMsgId,
                    getString(R.string.tool_image_done_no_reply)
                )
                return true
            }
        }
        val reply = ImageTool.formatImageReply(prompt, outFile.name)
        appendAiText(aiMsgId, reply, isGenerating = true)
        CriticalLog.log("image", "tool continuation: history has ${messages.size} messages")
        // The instruction goes in the prompt, not in the bubble: the bubble is
        // what the user reads, the prompt is what the model answers. Sending a
        // bare "(continue)" let it free-associate for eight lines about what it
        // could draw next.
        streamChatContinuation(aiMsgId, ImageTool.continuationInstruction(prompt, outFile.name))
        return true
    }

    /** Reloads the chat model after the image stack freed its memory. */
    // Assistant message whose status line describes the reload, if any.
    @Volatile
    private var reloadStatusMessageId: Long? = null

    // True while reloadChatModel() runs: its load must not raise the
    // full-screen overlay.
    @Volatile
    private var isQuietReload = false

    private fun setImageReloadStatus(text: String) {
        val id = reloadStatusMessageId ?: return
        updateAiStatus(id, text)
    }

    private suspend fun reloadChatModel(): Boolean {
        if (!::engine.isInitialized) return false
        val ctx = applicationContext
        val model = LlamaEngine.getSelectedModel(ctx)
        if (!LlamaEngine.modelsExist(ctx, model)) return false
        val hadPendingRestore = pendingRestore
        return try {
            pendingRestore = false
            contextRefreshJob?.join()
            val mmproj = LlamaEngine.resolveEffectiveMmprojPath(ctx, model)
            engine.loadModel(LlamaEngine.modelPath(ctx, model), mmproj)
            applyChatSystemPrompt()
            // The lazy reload starts from an empty context: replay the
            // conversation (minus the turn being answered) so follow-ups and
            // the image acknowledgement stay in context. On a large checkpoint
            // that is a real amount of work, and the reply is blocked until it
            // ends - say so instead of spinning with no explanation.
            setImageReloadStatus(getString(R.string.tool_restoring_context))
            restoreHistoryForCurrentConversation()
            isModelReady = true
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to reload the chat model after image generation", e)
            if (hadPendingRestore) pendingRestore = true
            isModelReady = false
            false
        }
    }

    /** Streams the model's follow-up message into [aiMsgId]. */
    private fun streamChatContinuation(aiMsgId: Long, prompt: String = "(continue)") {
        generationJob = lifecycleScope.launch(Dispatchers.Default) {
            val selfJob = coroutineContext[Job]
            val text = StringBuilder()
            try {
                val failure = engine.sendUserPrompt(prompt, predictLength = 160)
                    .collectImageContinuation { token ->
                        text.append(token)
                        withContext(Dispatchers.Main) {
                            setAiText(aiMsgId, text.toString(), isGenerating = true)
                        }
                    }
                if (failure != null) {
                    Log.e(TAG, "Continuation failed", failure)
                    withContext(Dispatchers.Main) {
                        if (generationJob === selfJob) {
                            Toast.makeText(this@MainActivity, formatStreamErrorMessage(failure), Toast.LENGTH_LONG).show()
                        }
                    }
                }
            } finally {
                // Stop cancels the stream. A chat switch also replaces its owner.
                withContext(NonCancellable + Dispatchers.Main) {
                    val owned = generationJob === selfJob
                    if (owned) {
                        generationJob = null
                        syncBackgroundRunService()
                    }
                    if (!owned || isDestroyed) return@withContext
                    updateAiStatus(aiMsgId, null)
                    val reply = text.toString().ifBlank { getString(R.string.tool_image_done_no_reply) }
                    setAiText(aiMsgId, reply, isGenerating = false)
                    enableInput(true)
                    persistCurrentConversation()
                    refreshConversationList()
                }
            }
        }
    }

    // ---- small helpers used by both paths -----------------------------

    private fun submitMessages(scrollToEnd: Boolean) {
        chatAdapter.submitList(messages.toList()) {
            if (scrollToEnd) followStreamingIfAtBottom()
        }
    }

    /** Replaces the AI message's text (used by status and continuation paths). */
    private fun setAiText(id: Long, text: String, isGenerating: Boolean) {
        val index = messages.indexOfFirst { it.id == id }
        if (index < 0) return
        val current = messages[index] as? ChatMessage.AiMessage ?: return
        messages[index] = current.copy(text = text, isGenerating = isGenerating)
        if (isGenerating) {
            chatAdapter.updateStreamingText(id, text)
        } else {
            submitCompletedStreamList(autoFollowStreaming)
        }
    }

    /** Appends to the assistant text and pushes it to the bound holder. */
    private fun appendAiText(id: Long, extra: String, isGenerating: Boolean = false) {
        val index = messages.indexOfFirst { it.id == id }
        if (index < 0) return
        val current = messages[index] as? ChatMessage.AiMessage ?: return
        val text = if (current.text.isBlank()) extra else current.text.trimEnd() + "\n\n" + extra
        messages[index] = current.copy(text = text, isGenerating = isGenerating)
        chatAdapter.updateStreamingText(id, text)
        if (!isGenerating) submitCompletedStreamList(autoFollowStreaming)
    }

    /** Shows (or clears, with null) the display-only status line of a bubble. */
    private fun updateAiStatus(id: Long, status: String?) {
        val index = messages.indexOfFirst { it.id == id }
        if (index < 0) return
        val current = messages[index] as? ChatMessage.AiMessage ?: return
        if (current.status == status) return
        messages[index] = current.copy(status = status)
        chatAdapter.submitList(messages.toList()) {
            if (status != null) followStreamingIfAtBottom()
        }
    }

    private fun refreshThinkButton() {
        val on = LlamaEngine.getEnableThinking(this)
        btnThink.isChecked = on
        btnThink.alpha = 1f
    }

    /**
     * The agent switch is offered for chat models. It can be changed only while
     * the loaded model has the loopback server the harness runs on; until then
     * it shows the stored state, dimmed.
     */
    private fun refreshAgentToggle(model: ModelInfo = LlamaEngine.getSelectedModel(applicationContext)) {
        val offered = !model.isImage && !model.isTts
        // A conversation switched to the online model needs no model loaded; anything else runs on the loopback server.
        val capable = offered && ((::engine.isInitialized && engine.hasLoopbackServer) || goesOnline())
        btnAgent.visibility = if (offered) View.VISIBLE else View.GONE
        btnAgent.isChecked = offered && LlamaEngine.isAgentEnabled(applicationContext)
        btnAgent.isEnabled = capable
        btnAgent.alpha = if (capable) 1f else 0.38f
        refreshOnlineChip(offered)
    }

    /** True while the conversation shown is switched to the online model, and the user has not switched that off. */
    private fun goesOnline(): Boolean = AgentRuntimeProvider.routeOf(applicationContext, currentConversationId) == ChatRoute.ONLINE

    /**
     * Switches [conversation] between the phone and the online model, from the
     * next turn. The chip shows the result by its state; /online, typed, is
     * told it aloud ([say]). Turning the online model on asks the user's leave.
     */
    private fun switchOnlineModel(conversation: String, say: Boolean) {
        lifecycleScope.launch {
            val model = OnlineSettings.from(applicationContext).model
            when (AgentRuntimeProvider.switchOnlineModel(applicationContext, conversation)) {
                AgentRuntimeProvider.OnlineSwitch.TURNED_ON -> if (say) toast(R.string.online_switched_on, model)
                AgentRuntimeProvider.OnlineSwitch.TURNED_OFF -> if (say) toast(R.string.online_switched_off, model)
                AgentRuntimeProvider.OnlineSwitch.NO_KEY -> toast(R.string.online_chip_no_key)
                AgentRuntimeProvider.OnlineSwitch.DENIED -> toast(R.string.online_chip_denied)
                AgentRuntimeProvider.OnlineSwitch.NOT_CHANGED -> Unit
            }
            refreshOnlineChip()
        }
    }

    private fun toast(@StringRes text: Int, vararg args: Any) = Toast.makeText(this, getString(text, *args), Toast.LENGTH_LONG).show()

    /**
     * The Online chip beside the agent's: shown once a key is saved for the online model. It
     * says whether this conversation goes there, and switching it is what asks the user's leave.
     */
    private fun refreshOnlineChip(offered: Boolean = LlamaEngine.getSelectedModel(applicationContext).let { !it.isImage && !it.isTts }) {
        val saved = ModelPrefsStore.getOnlineApiKey(applicationContext) != null
        btnOnline.visibility = if (offered && saved) View.VISIBLE else View.GONE
        val on = saved && goesOnline()
        btnOnline.isChecked = on
        val model = OnlineSettings.from(applicationContext).model
        btnOnline.contentDescription = getString(if (on) R.string.online_chip_on else R.string.online_chip_off, model)
    }

    private fun refreshWelcomeCard(isTextOnly: Boolean) {
        val welcomeIndex = messages.indexOfFirst { it is ChatMessage.WelcomeCard }
        if (welcomeIndex >= 0) {
            messages[welcomeIndex] = ChatMessage.WelcomeCard(
                isTextOnly = isTextOnly,
                isImageMode = isImageMode()
            )
            chatAdapter.submitList(messages.toList())
        }
    }

    private fun showChatModelLoadError(error: Exception) {
        val reason = AppErrorFormatter.formatThrowable(
            context = this,
            throwable = error,
            fallbackRes = R.string.error_model_load_generic,
            includeDetail = false,
        )
        val detail = getString(R.string.toast_model_load_failed, reason)
        if (error is LlamaEngine.HtpLoadException) {
            AlertDialog.Builder(this)
                .setTitle(R.string.htp_load_rejected_title)
                .setMessage(getString(R.string.htp_load_rejected_message, detail))
                .setPositiveButton(android.R.string.ok, null)
                .show()
        } else {
            Toast.makeText(this, detail, Toast.LENGTH_LONG).show()
        }
    }

    private fun loadDefaultModel() {
        val ctx = applicationContext
        val model = LlamaEngine.getSelectedModel(ctx)
        val ggufFile = File(LlamaEngine.modelPath(ctx, model))
        val mmprojPathStr = ModelStorage.mmprojPath(ctx, model)
        val mmprojFile = mmprojPathStr?.let { File(it) }

        val ggufMissing = !ggufFile.exists()
        val mmprojMissing = !model.isTextOnly && !model.mmprojOptionalForInference &&
            (mmprojFile == null || !mmprojFile.exists())

        // modelsExist() also validates bundle payloads (expert layers + draft),
        // so a partially-downloaded flow-through model is treated as "not
        // downloaded" and routed to the download prompt instead of a load
        // that would fail.
        if (!LlamaEngine.modelsExist(ctx)) {
            promptDownloadModels(
                ggufMissing = ggufMissing,
                mmprojMissing = mmprojMissing
            )
            return
        }

        if (isDefaultModelLoad) return
        val shouldRestore = pendingRestore
        pendingRestore = false
        isDefaultModelLoad = true
        showLoading(true)
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                contextRefreshJob?.join()
                val mmprojArg = LlamaEngine.resolveEffectiveMmprojPath(ctx, model)
                engine.loadModel(ggufFile.absolutePath, mmprojArg)
                applyChatSystemPrompt()
                if (shouldRestore) {
                    restoreHistoryForCurrentConversation()
                }
                withContext(Dispatchers.Main) {
                    isDefaultModelLoad = false
                    if (pendingRestore && engine.isReady) {
                        restoreCurrentConversationHistory()
                    } else if (!isBusy() && engine.isReady) {
                        enableInput(true)
                    }
                }
            } catch (e: CancellationException) {
                isDefaultModelLoad = false
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Error loading model", e)
                runCatching { engine.unloadModel() }
                engine.resetToInitialized()
                hasAutoLoaded = false
                withContext(NonCancellable + Dispatchers.Main) {
                    isDefaultModelLoad = false
                    if (shouldRestore) pendingRestore = true
                    showChatModelLoadError(e)
                }
            } finally {
                isDefaultModelLoad = false
            }
        }
    }

    private fun promptDownloadModels(ggufMissing: Boolean, mmprojMissing: Boolean) {
        val message = when {
            ggufMissing && mmprojMissing ->
                getString(R.string.download_prompt_all_missing)
            mmprojMissing ->
                getString(R.string.download_prompt_mmproj_missing)
            else ->
                getString(R.string.download_prompt_incomplete)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.download_prompt_title)
            .setMessage(message)
            .setCancelable(false)
            .setPositiveButton(R.string.go_download) { _, _ ->
                startActivity(Intent(this, ModelManagerActivity::class.java))
            }
            .setNegativeButton(R.string.later) { _, _ ->
                Toast.makeText(
                    this,
                    R.string.download_prompt_hint,
                    Toast.LENGTH_LONG
                ).show()
            }
            .show()
    }

    private val getMedia = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            handleSelectedMedia(uri)
        } else {
            pendingSuggestionImagePrompt = null
        }
    }

    private val getDocument = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            documentAttachmentCoordinator.handleSelectedDocument(uri)
        }
    }

    /** Android's answer to the agent's permission request; null when the screen went away first. */
    private var agentPermissionReply: ((Map<String, Boolean>?) -> Unit)? = null

    private val agentAccess = AgentAccess()

    private val agentPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        agentPermissionReply?.invoke(grants)
        agentPermissionReply = null
    }

    /**
     * The capability guard's way to the user while this screen is in front.
     * Each question is answered once; a dialog that is dismissed counts as no
     * answer, and the guard then keeps the capability closed. The question is
     * opened at the control endpoint as well, where whoever holds its token
     * may answer it the same way; the dialog then comes down. What Android
     * asks for itself is not opened there: it belongs to the phone.
     */
    private inner class AgentAccess : AccessPrompter {

        private val alive: Boolean get() = !isFinishing && !isDestroyed

        private suspend fun <T : Any> answered(describe: PendingQuestions.Describe<T>?, show: ((T?) -> Unit) -> DialogInterface?): T? {
            var opened: PendingQuestions.Question? = null
            try {
                return withContext(Dispatchers.Main) {
                    if (!alive) return@withContext null
                    suspendCancellableCoroutine<T?> { continuation ->
                        val settled = AtomicBoolean(false)
                        val settle: (T?) -> Unit = { value ->
                            if (settled.compareAndSet(false, true) && continuation.isActive) continuation.resumeWith(Result.success(value))
                        }
                        val dialog = show(settle)
                        if (describe != null) {
                            opened = PendingQuestions.open(
                                describe,
                                { value ->
                                    settle(value)
                                    runOnUiThread { dialog?.dismiss() }
                                },
                                (dialog as? Dialog)?.window?.decorView,
                            )
                        }
                        // The run was stopped while the question was up: take it down too.
                        continuation.invokeOnCancellation { runOnUiThread { dialog?.dismiss() } }
                    }
                }
            } finally {
                PendingQuestions.close(opened)
            }
        }

        override suspend fun ask(capability: Capability): AccessPrompter.Answer? = answered(
            PendingQuestions.Describe(
                kind = PendingQuestions.Describe.CAPABILITY,
                title = getString(R.string.agent_consent_title, CapabilityText.label(this@MainActivity, capability)),
                lines = listOf("what" to CapabilityText.purpose(this@MainActivity, capability)),
                choices = listOf(
                    PendingQuestions.Describe.ONCE to AccessPrompter.Answer.ONCE,
                    PendingQuestions.Describe.ALWAYS to AccessPrompter.Answer.ALWAYS,
                    PendingQuestions.Describe.NO to AccessPrompter.Answer.NO,
                ),
                capability = capability.name.lowercase(),
            ),
        ) { resolve ->
            AlertDialog.Builder(this@MainActivity)
                .setTitle(getString(R.string.agent_consent_title, CapabilityText.label(this@MainActivity, capability)))
                .setMessage(getString(R.string.agent_consent_text, CapabilityText.purpose(this@MainActivity, capability)))
                .setPositiveButton(R.string.agent_consent_always) { dialog, _ ->
                    dialog.dismiss()
                    resolve(AccessPrompter.Answer.ALWAYS)
                }
                .setNegativeButton(R.string.agent_consent_no) { dialog, _ ->
                    dialog.dismiss()
                    resolve(AccessPrompter.Answer.NO)
                }
                .setNeutralButton(R.string.agent_consent_once) { dialog, _ ->
                    dialog.dismiss()
                    resolve(AccessPrompter.Answer.ONCE)
                }
                .setOnCancelListener { resolve(null) }
                .show()
        }

        override suspend fun requestPermissions(capability: Capability): Boolean {
            if (capability.permissions.all { granted(it) }) return true
            val grants = answered<Map<String, Boolean>>(null) { resolve ->
                agentPermissionReply = { resolve(it) }
                try {
                    agentPermissionLauncher.launch(capability.permissions.toTypedArray())
                } catch (e: Exception) {
                    agentPermissionReply = null
                    Log.w(TAG, "Could not ask for ${capability.name}: ${e.message}")
                    resolve(null)
                }
                null
            }
            return capability.permissions.all { grants?.get(it) == true }
        }

        // A change the agent wants to make to itself, with its source there to read in full.
        override suspend fun approve(title: String, lines: List<Pair<String, String>>, source: String): Boolean = answered(
            PendingQuestions.Describe(
                kind = PendingQuestions.Describe.APPROVE,
                title = title,
                lines = lines,
                choices = listOf(
                    PendingQuestions.Describe.YES to true,
                    PendingQuestions.Describe.NO to false,
                ),
                detail = source,
            ),
        ) { resolve ->
                val body = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    val side = (20 * resources.displayMetrics.density).toInt()
                    setPadding(side, 0, side, 0)
                    addView(
                        TextView(this@MainActivity).apply {
                            text = lines.joinToString("\n") { "${it.first}: ${it.second}" }
                            textSize = 14f
                        },
                    )
                    addView(
                        ScrollView(this@MainActivity).apply {
                            addView(
                                TextView(this@MainActivity).apply {
                                    text = source
                                    typeface = Typeface.MONOSPACE
                                    textSize = 11f
                                    setTextIsSelectable(true)
                                    isVerticalScrollBarEnabled = true
                                },
                            )
                        },
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            (280 * resources.displayMetrics.density).toInt(),
                        ),
                    )
                }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle(title)
                    .setView(body)
                    .setPositiveButton(R.string.agent_consent_once) { dialog, _ ->
                        dialog.dismiss()
                        resolve(true)
                    }
                    .setNegativeButton(R.string.agent_consent_no) { dialog, _ ->
                        dialog.dismiss()
                        resolve(false)
                    }
                    .setOnCancelListener { resolve(false) }
                    .show()
            } ?: false

        override suspend fun confirm(title: String, lines: List<Pair<String, String>>): Boolean = answered(
            PendingQuestions.Describe(
                kind = PendingQuestions.Describe.CONFIRM,
                title = title,
                lines = lines,
                choices = listOf(
                    PendingQuestions.Describe.YES to true,
                    PendingQuestions.Describe.NO to false,
                ),
            ),
        ) { resolve ->
                AlertDialog.Builder(this@MainActivity)
                    .setTitle(title)
                    .setMessage(lines.joinToString("\n\n") { "${it.first}: ${it.second}" })
                    .setPositiveButton(R.string.send) { dialog, _ ->
                        dialog.dismiss()
                        resolve(true)
                    }
                    .setNegativeButton(R.string.agent_consent_no) { dialog, _ ->
                        dialog.dismiss()
                        resolve(false)
                    }
                    .setOnCancelListener { resolve(false) }
                    .show()
            } ?: false

        // An exact confirmation, with a way to allow the same again when there is one.
        override suspend fun confirmAllowing(
            title: String,
            lines: List<Pair<String, String>>,
            alwaysLabel: String?,
        ): AccessPrompter.Always = answered(
            PendingQuestions.Describe(
                kind = PendingQuestions.Describe.CONFIRM_ALLOWING,
                title = title,
                lines = lines,
                // Always is spelled as a choice only where the dialog offers it.
                choices = listOf(
                    PendingQuestions.Describe.YES to AccessPrompter.Always.YES,
                    PendingQuestions.Describe.NO to AccessPrompter.Always.NO,
                ) + if (alwaysLabel != null) {
                    listOf(PendingQuestions.Describe.ALWAYS to AccessPrompter.Always.ALWAYS)
                } else {
                    emptyList()
                },
            ),
        ) { resolve ->
            val body = TextView(this@MainActivity).apply {
                text = lines.joinToString("\n\n") { "${it.first}:\n${it.second}" }
                setTextIsSelectable(true)
                val density = resources.displayMetrics.density
                setPadding((20 * density).toInt(), (8 * density).toInt(), (20 * density).toInt(), 0)
            }
            val builder = AlertDialog.Builder(this@MainActivity)
                .setTitle(title)
                .setView(body)
                .setPositiveButton(R.string.agent_consent_once) { dialog, _ ->
                    dialog.dismiss()
                    resolve(AccessPrompter.Always.YES)
                }
                .setNegativeButton(R.string.agent_consent_no) { dialog, _ ->
                    dialog.dismiss()
                    resolve(AccessPrompter.Always.NO)
                }
                .setOnCancelListener { resolve(null) }
            if (alwaysLabel != null) {
                builder.setNeutralButton(alwaysLabel) { dialog, _ ->
                    dialog.dismiss()
                    resolve(AccessPrompter.Always.ALWAYS)
                }
            }
            builder.show()
        } ?: AccessPrompter.Always.NO

        /** The question on screen; closed from elsewhere when it is answered by typed text. */
        private var questionDialog: AlertDialog? = null

        override fun dismissQuestion() {
            questionDialog?.dismiss()
            questionDialog = null
        }

        override suspend fun askQuestion(question: String, options: List<String>): String? = answered(
            if (options.isEmpty()) {
                PendingQuestions.Describe.free(question, emptyList())
            } else {
                PendingQuestions.Describe(PendingQuestions.Describe.ASK, question, emptyList(), options.map { it to it })
            },
        ) { resolve ->
            val builder = AlertDialog.Builder(this@MainActivity)
                .setTitle(R.string.agent_toggle)
                .setMessage(question)
                .setOnCancelListener { resolve(null) }
            if (options.isEmpty()) {
                val input = EditText(this@MainActivity).apply {
                    hint = getString(R.string.agent_ask_hint)
                    inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                }
                builder
                    .setView(input)
                    .setPositiveButton(R.string.send) { dialog, _ ->
                        dialog.dismiss()
                        resolve(input.text?.toString()?.trim()?.takeIf { it.isNotEmpty() })
                    }
            } else {
                builder.setItems(options.toTypedArray()) { dialog, which ->
                    dialog.dismiss()
                    resolve(options[which])
                }
            }
            val dialog = builder.show()
            questionDialog = dialog
            dialog.setOnDismissListener {
                if (questionDialog === dialog) {
                    questionDialog = null
                }
            }
            dialog
        }

        private fun granted(permission: String): Boolean =
            ContextCompat.checkSelfPermission(this@MainActivity, permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun handleSelectedMedia(uri: Uri) {
        val suggestionPrompt = pendingSuggestionImagePrompt
        pendingSuggestionImagePrompt = null
        lifecycleScope.launch {
            val (mime, displayName) = withContext(Dispatchers.IO) {
                val resolvedMime = try {
                    contentResolver.getType(uri).orEmpty()
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to resolve media MIME type", e)
                    ""
                }
                val resolvedName = if (MediaAttachmentHelper.needsDisplayNameFallback(resolvedMime)) {
                    MediaAttachmentHelper.getFileName(this@MainActivity, uri)
                } else {
                    null
                }
                resolvedMime to resolvedName
            }
            if (isDestroyed || isFinishing) return@launch
            val selected = LlamaEngine.getSelectedModel(applicationContext)
            when (MediaAttachmentHelper.classifyMediaMime(mime, displayName)) {
                MediaAttachmentHelper.MediaKind.VIDEO -> {
                    if (!selected.supportsVideo) {
                        Toast.makeText(this@MainActivity, R.string.video_only_v46, Toast.LENGTH_LONG).show()
                        return@launch
                    }
                    clearStagedImage()
                    if (!ensureModelLoadedForVideo(uri)) return@launch
                    if (!engine.isVideoUnderstandingSupported) {
                        Toast.makeText(this@MainActivity, R.string.video_only_v46, Toast.LENGTH_LONG).show()
                        return@launch
                    }
                    handleSelectedVideo(uri)
                }
                MediaAttachmentHelper.MediaKind.IMAGE -> {
                    if (!isSelectedModelVisionAvailable(selected)) {
                        Toast.makeText(
                            this@MainActivity,
                            R.string.doc_image_vision_unavailable_toast,
                            Toast.LENGTH_LONG,
                        ).show()
                        return@launch
                    }
                    val pickSource = if (suggestionPrompt != null) {
                        ImagePickSource.WELCOME_SUGGESTION
                    } else {
                        ImagePickSource.COMPOSER_PICKER
                    }
                    when (ImageAttachmentComposerState.resolvePickHandling(pickSource, suggestionPrompt)) {
                        ImagePickHandling.AUTO_SEND_WITH_PROMPT -> {
                            clearStagedImage()
                            submitImageMessage(
                                uri = uri,
                                prompt = suggestionPrompt!!,
                                fromShare = false,
                                rawUserInput = suggestionPrompt,
                                stagedPreview = null,
                                attachedDoc = null,
                            )
                        }
                        ImagePickHandling.STAGE_IN_COMPOSER -> {
                            triggerVisionPrewarmIfEligible("image_staged")
                            imageAttachmentCoordinator.stageImage(uri, fromShare = false)
                        }
                    }
                }
                MediaAttachmentHelper.MediaKind.UNSUPPORTED -> {
                    Toast.makeText(this@MainActivity, getString(R.string.toast_unsupported_file, mime), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun canReuseLoadedChatModel(
        selected: ModelInfo,
        includeToolPromptCheck: Boolean = true,
    ): Boolean {
        val reacquired = ensureLiveEngineInstance()
        val budgetReload = LlamaEngine.consumeRuntimeReloadPending(applicationContext)
        val configStale = ServerFirstChatBridge.needsRuntimeConfigReload(
            isModelReady = isModelReady,
            loadedContextSize = engine.getLoadedContextSize(),
            desiredContextSize = LlamaEngine.getContextSize(applicationContext),
            loadedElasticResize = engine.getLoadedElasticResize(),
            desiredElasticResize = LlamaEngine.isElasticResizeEnabled(applicationContext),
            loadedMemoryBudgetMb = engine.getLoadedMemoryBudgetMb(),
            desiredMemoryBudgetMb = LlamaEngine.getEffectiveMemoryBudgetMb(applicationContext),
            loadedRequestedContextSize = engine.getLoadedRequestedContextSize(),
        )
        val liveEngineReady = MainActivityLifecycleGuard.isLiveEngineReadyForSend(
            activityModelReady = isModelReady,
            engineInitialized = ::engine.isInitialized,
            engineIsReady = ::engine.isInitialized && engine.isReady,
            engineState = if (::engine.isInitialized) engine.state.value else null,
        )
        val appliedTool = lastSystemPromptHadImageTool
        val promptStaleForTool = includeToolPromptCheck &&
            appliedTool != null &&
            appliedTool != LlamaEngine.isImageToolEnabled(applicationContext)
        CriticalLog.log(
            "chat",
            "canReuseLoadedChatModel: isModelReady=$isModelReady liveReady=$liveEngineReady reacquired=$reacquired " +
                "loaded=$loadedModelId selected=${selected.id} budgetReload=$budgetReload " +
                "configStale=$configStale expectedTool=$appliedTool"
        )
        if (promptStaleForTool) {
            CriticalLog.log(
                "chat",
                "system prompt out of date (applied=$lastSystemPromptHadImageTool): reloading"
            )
        }
        return MainActivityLifecycleGuard.shouldReuseLoadedModel(
            activityModelReady = isModelReady,
            engineInitialized = ::engine.isInitialized,
            engineIsReady = ::engine.isInitialized && engine.isReady,
            engineState = if (::engine.isInitialized) engine.state.value else null,
            reacquired = reacquired,
            engineLoadedModelId = loadedModelId,
            selectedModelId = selected.id,
            budgetReloadPending = budgetReload,
            configStale = configStale,
            promptStaleForTool = promptStaleForTool,
        )
    }

    /**
     * Video can be picked before the model is loaded, so stash it and let the
     * inline loading flow resume [handleSelectedVideo] once ready.
     */
    private fun ensureModelLoadedForVideo(uri: Uri): Boolean {
        if (isInlineModelLoad || isInlineDownloading) {
            Toast.makeText(this, R.string.toast_please_wait_model, Toast.LENGTH_SHORT).show()
            return false
        }
        val selected = LlamaEngine.getSelectedModel(applicationContext)
        if (canReuseLoadedChatModel(selected, includeToolPromptCheck = false)) {
            return true
        }
        pendingVideoUri = uri
        pendingImageSubmission = null
        pendingPrompt = null
        pendingDocument = null
        pendingImageRequest = null
        if (!LlamaEngine.modelsExist(applicationContext, selected)) {
            showDownloadPrompt(selected)
        } else {
            loadModelThenSend()
        }
        return false
    }

    private fun restorePendingImageToComposer(submission: PendingImageSubmission) {
        if (submission.rawUserInput.isNotEmpty() && etInput.text.isNullOrEmpty()) {
            etInput.setText(submission.rawUserInput)
            etInput.setSelection(submission.rawUserInput.length)
        }
        submission.stagedPreview?.let { preview ->
            imageAttachmentCoordinator.restoreStagedImage(preview)
        }
        submission.attachedDoc?.let { doc ->
            documentAttachmentCoordinator.restoreAttachedDocument(doc)
        }
    }

    private fun submitImageMessage(
        uri: Uri,
        prompt: String,
        fromShare: Boolean,
        rawUserInput: String,
        stagedPreview: ConsumedStagedImage?,
        attachedDoc: DocumentTextExtractor.ExtractedDocument?,
    ) {
        val selected = LlamaEngine.getSelectedModel(applicationContext)
        val submission = PendingImageSubmission(
            uri = uri,
            prompt = prompt,
            fromShare = fromShare,
            rawUserInput = rawUserInput,
            stagedPreview = stagedPreview,
            attachedDoc = attachedDoc,
        )
        if (canReuseLoadedChatModel(selected)) {
            if (!engine.isVisionSupported) {
                restorePendingImageToComposer(submission)
                Toast.makeText(
                    this,
                    R.string.share_image_vision_unsupported_toast,
                    Toast.LENGTH_LONG,
                ).show()
                return
            }
            val promptOverride = attachedDoc?.let {
                DocumentTextExtractor.buildPrompt(it, prompt, getString(R.string.doc_default_question))
            }
            handleSelectedImage(
                uri = uri,
                prompt = prompt,
                persistUriPermission = !fromShare,
                attachedDoc = attachedDoc,
                promptOverride = promptOverride,
            )
            return
        }

        if (isInlineDownloading || isInlineModelLoad) {
            restorePendingImageToComposer(submission)
            Toast.makeText(this, R.string.toast_please_wait_model, Toast.LENGTH_SHORT).show()
            return
        }
        if (generationJob?.isActive == true) {
            restorePendingImageToComposer(submission)
            CriticalLog.log("chat", "submitImageMessage ignored: a stream is already active")
            return
        }

        pendingImageSubmission = submission
        pendingPrompt = null
        pendingDocument = null
        pendingImageRequest = null
        pendingVideoUri = null

        if (!LlamaEngine.modelsExist(applicationContext, selected)) {
            showDownloadPrompt(selected)
        } else {
            loadModelThenSend()
        }
    }

    private fun addImageUserMessage(
        uri: Uri,
        image: PreparedImage,
        persistUri: Boolean = true,
        attachedDoc: DocumentTextExtractor.ExtractedDocument? = null,
        promptOverride: String? = null,
    ): Long {
        val msgId = messageIdCounter++
        messages.add(
            ChatMessage.UserMessage(
                id = msgId,
                text = image.prompt,
                imageBitmap = image.bitmap,
                imageInfo = image.info,
                isPrefilling = true,
                imageUri = if (persistUri) uri.toString() else null,
                documentName = attachedDoc?.fileName,
                documentMeta = attachedDoc?.let { documentAttachmentCoordinator.formatDocumentMeta(it) },
                promptText = promptOverride,
            )
        )
        chatAdapter.submitList(messages.toList()) {
            scrollToBottom()
        }
        return msgId
    }

    private fun setImagePrefilling(msgId: Long, prefilling: Boolean) {
        val index = messages.indexOfFirst { it.id == msgId }
        if (index < 0) return
        val message = messages[index] as? ChatMessage.UserMessage ?: return
        messages[index] = message.copy(isPrefilling = prefilling)
        chatAdapter.submitList(messages.toList())
    }

    private fun handleSelectedImage(
        uri: Uri,
        prompt: String = getString(R.string.image_only_prompt),
        preparedImage: PreparedImage? = null,
        userMessageId: Long? = null,
        persistUriPermission: Boolean = true,
        attachedDoc: DocumentTextExtractor.ExtractedDocument? = null,
        promptOverride: String? = null,
    ) {
        if (persistUriPermission) {
            MediaAttachmentHelper.takePersistableReadPermission(this, uri)
        }
        cancelActiveImagePrefill()
        enableInput(false)
        imagePrefillJob = lifecycleScope.launch(Dispatchers.IO) {
            val selfJob = coroutineContext[Job]
            var msgId = userMessageId
            try {
                val image = preparedImage ?: MediaAttachmentHelper.prepareImage(this@MainActivity, uri, prompt)
                if (msgId == null) {
                    withContext(Dispatchers.Main) {
                        msgId = addImageUserMessage(
                            uri = uri,
                            image = image,
                            persistUri = persistUriPermission,
                            attachedDoc = attachedDoc,
                            promptOverride = promptOverride,
                        )
                    }
                }

                engine.resetPerformanceStats()
                val prefillStartNs = System.nanoTime()
                engine.prefillImage(image.bytes)
                pendingImageProcessingMs = image.preparationMs +
                    (System.nanoTime() - prefillStartNs) / 1_000_000

                isImagePrefilled = true

                withContext(Dispatchers.Main) {
                    msgId?.let { setImagePrefilling(it, false) }
                }
                persistCurrentConversation()

                withContext(Dispatchers.Main) {
                    if (imagePrefillJob === selfJob) {
                        imagePrefillJob = null
                    }
                    sendPrompt(
                        userMsg = image.prompt,
                        userMessageAlreadyAdded = true,
                        attachedDoc = attachedDoc,
                        promptOverride = promptOverride,
                    )
                }
            } catch (e: CancellationException) {
                withContext(NonCancellable + Dispatchers.Main) {
                    if (imagePrefillJob === selfJob) {
                        imagePrefillJob = null
                    }
                    msgId?.let { setImagePrefilling(it, false) }
                }
                throw e
            } catch (e: Exception) {
                pendingImageProcessingMs = null
                Log.e(TAG, "Error processing image", e)
                withContext(Dispatchers.Main) {
                    if (imagePrefillJob === selfJob) {
                        imagePrefillJob = null
                    }
                    msgId?.let { setImagePrefilling(it, false) }
                    enableInput(true)
                    Toast.makeText(this@MainActivity, getString(R.string.toast_image_failed, e.message), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    /**
     * Video-understanding pipeline (iOS-equivalent
     * MBHomeViewController+CaptureVideo.processVideoFrame):
     * extract up to 64 uniformly-sampled frames off the IO dispatcher,
     * append a single chat cell with the first frame as thumbnail,
     * then hand the frames to [LlamaEngine.prefillVideoFrames] which
     * loops `prefillImage(...)` under a temporary slice=1 cap.
     *
     * Gated to MiniCPM-V-4.6 because that's where iOS enables the
     * feature and where the native nCtx bump to 8192 takes effect
     * (see prepare() in llama_jni.cpp).
     */
    private fun handleSelectedVideo(uri: Uri) {
        if (!engine.isVideoUnderstandingSupported) {
            Toast.makeText(this,
                R.string.video_only_v46,
                Toast.LENGTH_LONG).show()
            return
        }

        isProcessingVideo = true
        MediaAttachmentHelper.takePersistableReadPermission(this, uri)
        lifecycleScope.launch(Dispatchers.IO) {
            val msgId = messageIdCounter++
            val startNs = System.nanoTime()
            try {
                val scaleFactor = LlamaEngine.getImageScaleFactor(applicationContext)
                val extracted = VideoFrameExtractor.extract(applicationContext, uri, scaleFactor)
                val info = VideoFrameExtractor.formatVideoInfo(applicationContext, extracted)
                Log.i(TAG, "Video info: $info")

                withContext(Dispatchers.Main) {
                    val videoMessage = ChatMessage.UserMessage(
                        id = msgId,
                        text = "",
                        imageBitmap = extracted.thumbnail,
                        imageInfo = info,
                        isPrefilling = true,
                        isVideo = true,
                        imageUri = uri.toString()
                    )
                    messages.add(videoMessage)
                    chatAdapter.submitList(messages.toList()) {
                        scrollToBottom()
                    }
                }

                engine.resetPerformanceStats()
                engine.prefillVideoFrames(extracted.frames) { current, total ->
                    withContext(Dispatchers.Main) {
                        val index = messages.indexOfFirst { it.id == msgId }
                        if (index >= 0) {
                            val cur = messages[index] as ChatMessage.UserMessage
                            messages[index] = cur.copy(
                                imageInfo = getString(R.string.video_processing_progress, info, current, total)
                            )
                            chatAdapter.submitList(messages.toList())
                        }
                    }
                }

                isImagePrefilled = true

                val elapsedMs = (System.nanoTime() - startNs) / 1_000_000
                pendingImageProcessingMs = elapsedMs
                withContext(Dispatchers.Main) {
                    isProcessingVideo = false
                    val index = messages.indexOfFirst { it.id == msgId }
                    if (index >= 0) {
                        val cur = messages[index] as ChatMessage.UserMessage
                        messages[index] = cur.copy(
                            imageInfo = getString(R.string.video_preprocessing_done, info, elapsedMs / 1000.0),
                            isPrefilling = false
                        )
                        chatAdapter.submitList(messages.toList())
                    }
                    refreshSendButtonState()
                }
                persistCurrentConversation()
            } catch (e: Exception) {
                pendingImageProcessingMs = null
                Log.e(TAG, "Error processing video", e)
                withContext(Dispatchers.Main) {
                    isProcessingVideo = false
                    val index = messages.indexOfFirst { it.id == msgId }
                    if (index >= 0) {
                        messages.removeAt(index)
                        chatAdapter.submitList(messages.toList())
                    }
                    refreshSendButtonState()
                    Toast.makeText(this@MainActivity, getString(R.string.toast_video_failed, e.message), Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    /**
     * Sends what is typed. With [forceAgent], set for text the assistant's
     * bubble handed over, it goes to the agent whatever the Agent toggle says.
     */
    private fun handleUserInput(forceAgent: Boolean = false, pastedKeyApproved: Boolean = false) {
        // A line with a slash is for the app; only a lone word counts, so paths stay ordinary text.
        when (val command = SlashCommand.parse(etInput.text?.toString().orEmpty())) {
            null -> Unit
            SlashCommand.New -> {
                etInput.text = null
                startNewConversation()
                return
            }
            SlashCommand.Compact -> {
                etInput.text = null
                AgentRuntimeProvider.get(applicationContext).requestCompaction()
                Toast.makeText(this, R.string.agent_compact_queued, Toast.LENGTH_SHORT).show()
                return
            }
            SlashCommand.Tools -> {
                etInput.text = null
                showAgentTools()
                return
            }
            SlashCommand.Online -> {
                etInput.text = null
                currentConversationId?.let { switchOnlineModel(it, say = true) }
                return
            }
            SlashCommand.Reload -> {
                etInput.text = null
                reloadPlugins()
                return
            }
            SlashCommand.Help -> {
                etInput.text = null
                showAgentCommands(unknown = null)
                return
            }
            is SlashCommand.Unknown -> {
                // The text stays in the box; the list shows what the commands are.
                showAgentCommands(unknown = command.word)
                return
            }
        }
        if (isProcessingVideo) {
            Toast.makeText(this, R.string.toast_wait_video, Toast.LENGTH_SHORT).show()
            return
        }
        val selected = LlamaEngine.getSelectedModel(applicationContext)
        val rawInput = etInput.text?.toString().orEmpty()
        val currentDoc = documentAttachmentCoordinator.attachedDocument
        // A key pasted into the chat is not sent on as it stands: it would go to the model and stay in this
        // conversation's file. The user is asked whether to keep it in Secrets and send a reference instead.
        if (!pastedKeyApproved && PastedKey.inText(rawInput) != null) {
            askAboutPastedKey(rawInput, forceAgent)
            return
        }
        val imageMode = selected.isImage && isImageMode()
        val defaultDocQuestion = getString(R.string.doc_default_question)
        val defaultImageQuestion = getString(R.string.image_only_prompt)

        // With the agent switched on, plain text goes to it: a new run, or, while
        // one is going, steering that it reads after its current step.
        if ((forceAgent || LlamaEngine.isAgentEnabled(applicationContext)) &&
            rawInput.isNotBlank() &&
            currentDoc == null &&
            !imageMode &&
            !selected.isTts &&
            currentImageStage() is ImageAttachmentStage.Empty &&
            tryAgentSend(rawInput, promptAlreadyListed = false)
        ) {
            pendingAssistantSend = null
            return
        }

        when (
            val action = ImageAttachmentComposerState.resolveSendAction(
                rawInput = rawInput,
                stage = currentImageStage(),
                hasAttachedDocument = currentDoc != null,
                isImageMode = imageMode,
                visionAvailable = isSelectedModelVisionAvailable(selected),
                isBusy = isBusy(),
                isDocumentExtracting = isDocumentExtracting(),
                defaultImagePrompt = defaultImageQuestion,
                defaultDocumentPrompt = defaultDocQuestion,
            )
        ) {
            is ComposerSendAction.Blocked -> {
                when (action.reason) {
                    SendBlockReason.BUSY -> explainBusy()
                    SendBlockReason.DOCUMENT_EXTRACTING ->
                        Toast.makeText(this, R.string.doc_wait_extracting, Toast.LENGTH_SHORT).show()
                    SendBlockReason.IMAGE_LOADING ->
                        Toast.makeText(this, R.string.image_attachment_loading_wait, Toast.LENGTH_SHORT).show()
                    SendBlockReason.EMPTY_INPUT ->
                        Toast.makeText(this, R.string.toast_empty_input, Toast.LENGTH_SHORT).show()
                    SendBlockReason.VISION_UNAVAILABLE -> {
                        clearStagedImage()
                        Toast.makeText(this, R.string.share_image_vision_unsupported_toast, Toast.LENGTH_LONG).show()
                    }
                }
                return
            }
            is ComposerSendAction.SendImageGeneration -> {
                AgentRuntimeProvider.peek()?.invalidateSuggestions()
                clearStagedImage()
                beginImageGeneration(action.prompt)
                return
            }
            is ComposerSendAction.SendStagedImage -> {
                val consumed = imageAttachmentCoordinator.consumeForSend() ?: return
                AgentRuntimeProvider.peek()?.invalidateSuggestions()
                val effectiveDoc = currentDoc?.refitToContext(
                    LlamaEngine.getContextSize(applicationContext),
                    LlamaEngine.getMaxContextSize(applicationContext)
                )
                clearAttachedDocument()
                etInput.text = null
                etInput.clearFocus()
                (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
                    .hideSoftInputFromWindow(etInput.windowToken, 0)
                collapseAppBar()
                submitImageMessage(
                    uri = consumed.uri,
                    prompt = action.prompt,
                    fromShare = action.spec.fromShare,
                    rawUserInput = action.rawUserInput,
                    stagedPreview = consumed,
                    attachedDoc = effectiveDoc,
                )
                return
            }
            is ComposerSendAction.SendTextOrDocument -> {
                AgentRuntimeProvider.peek()?.invalidateSuggestions()
                val effectiveDoc = currentDoc?.refitToContext(
                    LlamaEngine.getContextSize(applicationContext),
                    LlamaEngine.getMaxContextSize(applicationContext)
                )
                val promptOverride = effectiveDoc?.let {
                    DocumentTextExtractor.buildPrompt(it, action.rawUserInput, defaultDocQuestion)
                }
                // A conversation switched to the online model is answered there, whatever is loaded.
                val online = !isImagePrefilled && goesOnline()
                if (online || canReuseLoadedChatModel(selected)) {
                    clearAttachedDocument()
                    sendPrompt(action.userMessage, attachedDoc = effectiveDoc, promptOverride = promptOverride)
                    return
                }
                beginModelFlow(action.userMessage, attachedDoc = effectiveDoc)
            }
        }
    }

    /**
     * First request before any model is loaded: make sure the files are present
     * (download inline in the chat stream if not) and then load the model, all
     * without leaving the home screen and without any dialog.
     */
    private fun beginModelFlow(
        userMsg: String,
        imageRequest: ImageRequest? = null,
        attachedDoc: DocumentTextExtractor.ExtractedDocument? = null
    ) {
        if (isInlineDownloading || isInlineModelLoad) {
            Toast.makeText(this, R.string.toast_please_wait_model, Toast.LENGTH_SHORT).show()
            return
        }
        // A stream is already answering (or the model is being prepared for
        // one): a second send would start a parallel load and fight for the
        // same context.
        if (generationJob?.isActive == true) {
            CriticalLog.log("chat", "beginModelFlow ignored: a stream is already active")
            return
        }
        clearAttachedDocument()
        pendingPrompt = userMsg
        pendingDocument = attachedDoc
        pendingImageRequest = imageRequest
        pendingImageSubmission = null
        pendingVideoUri = null
        etInput.text = null
        etInput.clearFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(etInput.windowToken, 0)
        collapseAppBar()

        val model = imageRequest?.model ?: LlamaEngine.getSelectedModel(applicationContext)
        if (!LlamaEngine.modelsExist(applicationContext, model)) {
            showDownloadPrompt(model)
        } else {
            loadModelThenSend()
        }
    }

    private fun showDownloadPrompt(model: ModelInfo = LlamaEngine.getSelectedModel(applicationContext)) {
        removeDownloadPrompt()
        val id = messageIdCounter++
        downloadPromptId = id
        downloadModelId = model.id
        messages.add(ChatMessage.ModelDownloadPrompt(id = id, modelName = model.displayName))
        chatAdapter.submitList(messages.toList()) { scrollToBottom() }
        lifecycleScope.launch {
            val snapshot = withContext(Dispatchers.IO) {
                LlamaEngine.partialDownloadProgress(applicationContext, model)
            }
            if (downloadPromptId != id || isInlineDownloading) return@launch
            val paused = (ModelDownloadController.status.value as? ModelDownloadController.Status.Paused)
                ?.takeIf { it.modelId == model.id }?.progress
            (snapshot ?: paused)?.let(::showPausedDownload)
        }
    }

    private fun showPausedDownload(progress: LlamaEngine.Companion.DownloadProgress) {
        isInlineDownloading = false
        chatAdapter.clearActiveDownload()
        updateDownloadPrompt(
            downloading = true,
            paused = true,
            fraction = progress.fraction,
            status = progress.message
        )
    }

    private fun updateDownloadPrompt(
        downloading: Boolean,
        fraction: Float = 0f,
        status: String? = null,
        paused: Boolean = false
    ) {
        val index = messages.indexOfFirst { it.id == downloadPromptId }
        if (index < 0) return
        val current = messages[index] as? ChatMessage.ModelDownloadPrompt ?: return
        messages[index] = current.copy(
            downloading = downloading,
            paused = paused,
            fraction = fraction,
            status = status
        )
        chatAdapter.submitList(messages.toList()) {
            scrollToBottom()
        }
    }

    private fun removeDownloadPrompt() {
        if (downloadPromptId < 0) return
        chatAdapter.clearActiveDownload()
        removeMessage(downloadPromptId)
        downloadPromptId = -1L
        downloadModelId = null
    }

    private fun cancelDownloadPrompt() {
        if (isInlineDownloading) return
        removeDownloadPrompt()
        pendingPrompt?.let { etInput.setText(it) }
        pendingPrompt = null
        pendingDocument?.let { doc ->
            documentAttachmentCoordinator.restoreAttachedDocument(doc)
        }
        pendingDocument = null
        pendingImageRequest = null
        pendingImageSubmission?.let { restorePendingImageToComposer(it) }
        pendingImageSubmission = null
        pendingVideoUri = null
        pendingSuggestionImagePrompt = null
        enableInput(true)
        etInput.requestFocus()
    }

    private fun startInlineDownload() {
        val modelId = downloadModelId ?: return
        if (ModelDownloadController.isRunning && ModelDownloadController.runningModelId() != modelId) {
            Toast.makeText(this, R.string.toast_downloading, Toast.LENGTH_SHORT).show()
            return
        }
        if (inlinePreflightInProgress) return
        inlinePreflightInProgress = true
        val promptId = downloadPromptId
        lifecycleScope.launch {
            try {
                LlamaEngine.awaitBackendProbed()
                val resolved = ModelInfo.findModelFor(modelId, LlamaEngine.getActiveBackend())
                if (resolved == null) {
                    if (!isDestroyed && !isFinishing) {
                        Toast.makeText(
                            this@MainActivity,
                            R.string.model_retired_download_disabled,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    return@launch
                }
                val spaceDecision = withContext(Dispatchers.IO) {
                    StoragePreflight.checkModelDownloadSpace(applicationContext, resolved)
                }
                if (isDestroyed || isFinishing || downloadPromptId != promptId || downloadModelId != modelId) {
                    return@launch
                }
                if (!spaceDecision.hasEnoughSpace) {
                    ChatDialogs.showInsufficientStorageDialog(this@MainActivity, resolved.displayName, spaceDecision)
                    return@launch
                }
                if (isDestroyed || isFinishing || downloadPromptId != promptId || downloadModelId != modelId) {
                    return@launch
                }
                withDownloadNotification { proceed ->
                    if (!proceed || downloadPromptId != promptId || downloadModelId != modelId) return@withDownloadNotification
                    isInlineDownloading = true
                    updateDownloadPrompt(
                        downloading = true,
                        fraction = 0f,
                        status = getString(R.string.download_preparing),
                        paused = false
                    )
                    chatAdapter.setActiveDownload(downloadPromptId)
                    enableInput(false)
                    ModelDownloadService.start(this@MainActivity, modelId)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Download preflight failed for $modelId", e)
                if (!isDestroyed && !isFinishing) {
                    val msg = AppErrorFormatter.formatThrowable(
                        context = this@MainActivity,
                        throwable = e,
                        fallbackRes = R.string.error_backend_preflight_failed,
                        includeDetail = false,
                    )
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                }
            } finally {
                inlinePreflightInProgress = false
            }
        }
    }

    private fun withDownloadNotification(onReady: (Boolean) -> Unit) {
        if (onDownloadNotificationReady != null) return
        onDownloadNotificationReady = onReady
        downloadNotificationPrompt.request()
    }

    /**
     * Mirrors the shared [ModelDownloadController] into the inline chat card.
     * Downloads started elsewhere (model manager) are ignored here because
     * [downloadPromptId] is only set while a card exists.
     */
    private fun observeDownloads() {
        lifecycleScope.launch {
            ModelDownloadController.status.collect { status ->
                if (downloadPromptId < 0) return@collect
                val modelId = downloadModelId ?: return@collect
                when (status) {
                    is ModelDownloadController.Status.Idle -> Unit
                    is ModelDownloadController.Status.Running -> {
                        if (status.modelId == modelId) {
                            if (!isInlineDownloading) {
                                isInlineDownloading = true
                                chatAdapter.setActiveDownload(downloadPromptId)
                            }
                            chatAdapter.updateDownloadProgress(
                                downloadPromptId,
                                status.fraction,
                                status.message
                            )
                        }
                    }
                    is ModelDownloadController.Status.Paused -> {
                        if (status.modelId == modelId) {
                            showPausedDownload(status.progress)
                            Toast.makeText(this@MainActivity, R.string.download_paused, Toast.LENGTH_SHORT).show()
                        }
                    }
                    is ModelDownloadController.Status.Completed -> {
                        if (status.modelId == modelId) {
                            isInlineDownloading = false
                            removeDownloadPrompt()
                            ModelDownloadController.acknowledge()
                            loadModelThenSend(modelId)
                        }
                    }
                    is ModelDownloadController.Status.Failed -> {
                        if (status.modelId == modelId) {
                            isInlineDownloading = false
                            updateDownloadPrompt(downloading = false)
                            Toast.makeText(
                                this@MainActivity,
                                AppErrorFormatter.formatDownloadFailure(
                                    context = this@MainActivity,
                                    error = status.error,
                                    fallbackMessage = status.message,
                                ),
                                Toast.LENGTH_LONG
                            ).show()
                            pendingPrompt?.let { etInput.setText(it) }
                            pendingPrompt = null
                            pendingDocument?.let { doc ->
                                documentAttachmentCoordinator.restoreAttachedDocument(doc)
                            }
                            pendingDocument = null
                            pendingImageSubmission?.let { restorePendingImageToComposer(it) }
                            pendingImageSubmission = null
                            pendingVideoUri = null
                            pendingSuggestionImagePrompt = null
                            enableInput(true)
                            ModelDownloadController.acknowledge()
                        }
                    }
                    is ModelDownloadController.Status.Cancelled -> {
                        if (status.modelId == modelId) {
                            isInlineDownloading = false
                            updateDownloadPrompt(downloading = false)
                            enableInput(true)
                            ModelDownloadController.acknowledge()
                        }
                    }
                    // Published on busyEvents only, never on status; present
                    // here so the when stays exhaustive.
                    is ModelDownloadController.Status.Busy -> Unit
                }
            }
        }
    }

    private fun loadModelThenSend(modelId: String? = null) {
        val pendingText = pendingPrompt
        val pendingDoc = pendingDocument
        val imageModel = modelId?.let { ModelInfo.findModelFor(it, LlamaEngine.getActiveBackend()) }
            ?: LlamaEngine.getSelectedModel(applicationContext)
        if (imageModel.isImage && pendingText != null) {
            val request = pendingImageRequest
            pendingImageRequest = null
            pendingPrompt = null
            pendingDocument = null
            beginImageGeneration(pendingText, request, imageModel)
            return
        }
        val pendingImage = pendingImageSubmission
        val pendingVideo = pendingVideoUri
        if (pendingText == null && pendingImage == null && pendingVideo == null) return
        if (isInlineModelLoad) return
        val hadPendingRestore = pendingRestore
        pendingRestore = false
        cancelBottomSettleAnchor()
        autoFollowStreaming = true
        isInlineModelLoad = true
        enableInput(false)
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(etInput.windowToken, 0)

        val selectedForLoad = LlamaEngine.getSelectedModel(applicationContext)
        val ggufFile = File(LlamaEngine.modelPath(applicationContext, selectedForLoad))
        val mmprojFile = LlamaEngine.resolveEffectiveMmprojPath(applicationContext, selectedForLoad)?.let { File(it) }
        val effectivePendingDoc = pendingDoc?.refitToContext(
            LlamaEngine.getContextSize(applicationContext),
            LlamaEngine.getMaxContextSize(applicationContext)
        )
        val pendingPromptOverride = if (pendingText != null && effectivePendingDoc != null) {
            DocumentTextExtractor.buildPrompt(
                effectivePendingDoc,
                pendingText,
                getString(R.string.doc_default_question)
            )
        } else {
            null
        }
        val effectiveImageDoc = pendingImage?.attachedDoc?.refitToContext(
            LlamaEngine.getContextSize(applicationContext),
            LlamaEngine.getMaxContextSize(applicationContext)
        )
        val pendingImagePromptOverride = if (pendingImage != null && effectiveImageDoc != null) {
            DocumentTextExtractor.buildPrompt(
                effectiveImageDoc,
                pendingImage.prompt,
                getString(R.string.doc_default_question)
            )
        } else {
            null
        }

        lifecycleScope.launch(Dispatchers.IO) {
            var placeholderId = -1L
            var imageMessageId: Long? = null
            try {
                val preparedImage = pendingImage?.let {
                    MediaAttachmentHelper.prepareImage(this@MainActivity, it.uri, it.prompt)
                }

                // Show the selected image/question before model loading starts.
                // The loading placeholder follows the user's turn so the chat
                // order matches the already-loaded path.
                withContext(Dispatchers.Main) {
                    when {
                        pendingImage != null && preparedImage != null -> {
                            imageMessageId = addImageUserMessage(
                                uri = pendingImage.uri,
                                image = preparedImage,
                                persistUri = !pendingImage.fromShare,
                                attachedDoc = effectiveImageDoc,
                                promptOverride = pendingImagePromptOverride,
                            )
                        }
                        pendingText != null -> {
                            messages.add(
                                ChatMessage.UserMessage(
                                    id = messageIdCounter++,
                                    text = pendingText,
                                    documentName = effectivePendingDoc?.fileName,
                                    documentMeta = effectivePendingDoc?.let { documentAttachmentCoordinator.formatDocumentMeta(it) },
                                    promptText = pendingPromptOverride
                                )
                            )
                        }
                    }
                    placeholderId = messageIdCounter++
                    messages.add(
                        ChatMessage.AiMessage(
                            id = placeholderId,
                            text = "",
                            isGenerating = true,
                            isLoadingPlaceholder = true
                        )
                    )
                    chatAdapter.setActiveAiMessage(placeholderId)
                    chatAdapter.submitList(messages.toList()) {
                        scrollToBottom()
                    }
                }

                // Wait for any in-flight conversation context refresh before
                // unloading/reloading so it cannot race with applyChatSystemPrompt().
                contextRefreshJob?.join()

                // A different model may still be loaded (selection is lazy), or a
                // previous generation/load may have left the engine in Error with
                // native resources still held. Drop them before loading fresh.
                if (isModelReady ||
                    engine.state.value is LlamaState.ModelReady ||
                    engine.state.value is LlamaState.Error
                ) {
                    runCatching { engine.unloadModel() }
                    isModelReady = false
                }
                val mmprojArg = mmprojFile?.takeIf { it.exists() }?.absolutePath
                engine.loadModel(ggufFile.absolutePath, mmprojArg)
                applyChatSystemPrompt()

                // The lazy (re)load starts from an empty context. Replay the
                // saved turns so follow-up messages keep the conversation
                // context instead of silently forgetting it. Media also needs
                // the history replayed before its image/audio prefill.
                if (pendingText != null || pendingImage != null || pendingVideo != null) {
                    restoreHistoryForCurrentConversation()
                }

                withContext(Dispatchers.Main) {
                    isInlineModelLoad = false
                    chatAdapter.clearActiveAiMessage()
                    if (placeholderId >= 0) removeMessage(placeholderId)
                    isModelReady = true
                    updateUIForModelType()
                    pendingPrompt = null
                    pendingDocument = null
                    pendingImageSubmission = null
                    pendingVideoUri = null
                    if (pendingImage != null && preparedImage != null) {
                        if (!engine.isVisionSupported) {
                            imageMessageId?.let { setImagePrefilling(it, false) }
                            enableInput(true)
                            Toast.makeText(
                                this@MainActivity,
                                R.string.share_image_vision_unsupported_toast,
                                Toast.LENGTH_LONG
                            ).show()
                        } else {
                            handleSelectedImage(
                                uri = pendingImage.uri,
                                prompt = pendingImage.prompt,
                                preparedImage = preparedImage,
                                userMessageId = imageMessageId,
                                persistUriPermission = !pendingImage.fromShare,
                                attachedDoc = effectiveImageDoc,
                                promptOverride = pendingImagePromptOverride,
                            )
                        }
                    } else if (pendingVideo != null) {
                        enableInput(true)
                        if (!engine.isVideoUnderstandingSupported) {
                            Toast.makeText(this@MainActivity, R.string.video_only_v46, Toast.LENGTH_LONG).show()
                        } else {
                            handleSelectedVideo(pendingVideo)
                        }
                    } else if (pendingText != null) {
                        enableInput(true)
                        // The request that triggered the load goes to the agent when it is
                        // switched on, or when the assistant's bubble handed it over.
                        val handedOver = pendingAssistantSend
                        pendingAssistantSend = null
                        val agentTakesIt = effectivePendingDoc == null &&
                            (handedOver != null || LlamaEngine.isAgentEnabled(applicationContext)) &&
                            tryAgentSend(pendingText, promptAlreadyListed = true)
                        if (!agentTakesIt) {
                            sendPrompt(
                                pendingText,
                                userMessageAlreadyAdded = true,
                                attachedDoc = effectivePendingDoc,
                                promptOverride = pendingPromptOverride
                            )
                        }
                    } else {
                        enableInput(true)
                    }
                }
            } catch (e: CancellationException) {
                isInlineModelLoad = false
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Inline model load failed", e)
                runCatching { engine.unloadModel() }
                withContext(NonCancellable + Dispatchers.Main) {
                    isInlineModelLoad = false
                    // The text goes back to the user to send again; the toggle applies then.
                    pendingAssistantSend = null
                    if (hadPendingRestore) pendingRestore = true
                    chatAdapter.clearActiveAiMessage()
                    if (placeholderId >= 0) removeMessage(placeholderId)
                    imageMessageId?.let { removeMessage(it) }
                    runCatching { engine.resetToInitialized() }
                    isModelReady = false
                    pendingPrompt?.let { etInput.setText(it) }
                    pendingPrompt = null
                    pendingDocument?.let { doc ->
                        documentAttachmentCoordinator.restoreAttachedDocument(doc)
                    }
                    pendingDocument = null
                    pendingImageSubmission?.let { restorePendingImageToComposer(it) }
                    pendingImageSubmission = null
                    pendingVideoUri = null
                    pendingSuggestionImagePrompt = null
                    enableInput(true)
                    showChatModelLoadError(e)
                }
            } finally {
                isInlineModelLoad = false
            }
        }
    }

    private suspend fun restoreHistoryForCurrentConversation() {
        val id = currentConversationId ?: return
        // clearContext/restoreConversation require a ready engine. They are
        // called right after loadModel(), which sets that state on the llama
        // dispatcher - the StateFlow the UI collects has not caught up yet, so
        // asking engine.state here used to throw on every replay and leave the
        // model with an empty context (no history, no tool turn).
        if (!engine.isReady) {
            CriticalLog.log("chat", "history replay skipped: engine not ready")
            return
        }
        try {
            val turns = ConversationStore.toHistoryTurns(
                withContext(ConversationStore.ioDispatcher) {
                    ConversationStore.load(applicationContext, id)
                }
            )
            if (turns.isEmpty()) return
            // No clearContext() here: on a fresh load the context is already
            // empty, and fullReset() also drops the tool schema, the replayed
            // tool history and the chat templates - wiping exactly what
            // applyChatSystemPrompt() had just installed a moment earlier.
            engine.restoreConversation(turns)
            CriticalLog.log("chat", "history replayed: ${turns.size} turns")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Silence here used to hide a permanently empty context.
            Log.e(TAG, "Failed to replay conversation history", e)
            CriticalLog.log("chat", "history replay failed: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun removeMessage(id: Long) {
        val index = messages.indexOfFirst { it.id == id }
        if (index >= 0) {
            messages.removeAt(index)
            chatAdapter.submitList(messages.toList())
        }
    }

    private fun formatStreamErrorMessage(error: Throwable): String {
        ServerFirstChatBridge.parsePrefillAllocationError(error)?.let {
            if (it.availableMiB != null && it.reserveMiB != null && it.chunkMiB != null) {
                return getString(
                    R.string.moe_prefill_memory_limit, it.availableMiB, it.reserveMiB, it.chunkMiB,
                    it.layer, it.group, it.requiredSlots,
                )
            }
            return getString(R.string.moe_prefill_allocation_error, it.layer, it.group, it.requiredSlots)
        }
        if (ServerFirstChatBridge.isContextOverflowError(error)) {
            val details = ServerFirstChatBridge.parseContextOverflowDetails(error)
            val promptTokens = details?.promptTokens ?: 0
            val effectiveLimit = details?.contextLimit?.takeIf { it > 0 }
                ?: engine.getLoadedContextSize()?.takeIf { it > 0 }
                ?: 0
            return when {
                promptTokens > 0 && effectiveLimit > 0 ->
                    getString(R.string.context_overflow_prompt_with_usage, promptTokens, effectiveLimit)
                effectiveLimit > 0 ->
                    getString(R.string.context_overflow_prompt_with_limit, effectiveLimit)
                else -> getString(R.string.context_overflow_prompt)
            }
        }
        return error.message.orEmpty().ifBlank { getString(android.R.string.dialog_alert_title) }
    }

    // ---- Agent ----------------------------------------------------------------
    // The run itself belongs to AgentRuntime and outlives this screen; what
    // follows only hands text to it and keeps the chat list in step with it.

    /** True while the agent runtime has a run going, whichever conversation it belongs to. */
    private fun isAgentRunning(): Boolean = AgentRuntimeProvider.peek()?.isRunning == true

    /**
     * Hands [text] to the agent: a new run when the model is loaded and none
     * is going, steering when one is. Returns false when the plain path should
     * take the message instead (no model yet, or a run of another conversation).
     *
     * With [promptAlreadyListed] the chat list shows this prompt already, added
     * before a model load; the run brings its own copy, so that one is dropped.
     */
    /**
     * The user typed a key into the chat. It is not sent as it stands: saving
     * it in Secrets keeps it for a plugin and puts a reference in its place;
     * the user may still send it as typed, or leave it in the box.
     */
    private fun askAboutPastedKey(text: String, forceAgent: Boolean) {
        AlertDialog.Builder(this)
            .setTitle(R.string.pasted_key_title)
            .setMessage(R.string.pasted_key_message)
            .setPositiveButton(R.string.pasted_key_save) { dialog, _ ->
                dialog.dismiss()
                val key = PastedKey.inText(text)
                if (key != null) {
                    val named = PastedKey.suggestName(Secrets.names(applicationContext))
                    try {
                        Secrets.store(applicationContext).put(named, key)
                    } catch (e: Exception) {
                        // The class only: a message from the keystore could echo what it was given.
                        Log.w(TAG, "A pasted key could not be saved: ${e.javaClass.simpleName}")
                        Toast.makeText(this, R.string.secrets_keystore_failed, Toast.LENGTH_LONG).show()
                        return@setPositiveButton
                    }
                    etInput.setText(PastedKey.referred(text, named))
                }
                handleUserInput(forceAgent)
            }
            .setNegativeButton(R.string.pasted_key_send) { dialog, _ ->
                dialog.dismiss()
                handleUserInput(forceAgent, pastedKeyApproved = true)
            }
            .show()
    }

    private fun tryAgentSend(text: String, promptAlreadyListed: Boolean): Boolean {
        val runtime = AgentRuntimeProvider.get(applicationContext)
        if (runtime.isRunning) {
            val runningFor = runtime.snapshot.value?.sessionId
            if (runningFor != null && runningFor != currentConversationId) return false
            if (runtime.steer(text)) {
                collapseAppBar()
                etInput.text = null
                etInput.clearFocus()
                hideKeyboard()
                Toast.makeText(this, R.string.agent_steering_toast, Toast.LENGTH_SHORT).show()
                return true
            }
        }
        val selected = LlamaEngine.getSelectedModel(applicationContext)
        val sessionId = currentConversationId ?: return false
        // A conversation switched to the online model needs nothing loaded. Anything else runs on the
        // loopback server: without it (a model not on the NPU, or none loaded yet) there is nothing to
        // run the harness on, and plain chat takes the text.
        val online = goesOnline()
        if (!online && (!::engine.isInitialized || !isModelReady || !engine.isReady || loadedModelId != selected.id || !engine.hasLoopbackServer)) {
            return false
        }

        val prompt = userMessage(text.trim())
        if (promptAlreadyListed) {
            // The copy the list held goes first: the run starts where it stood.
            val listedIndex = messages.indexOfLast { it is ChatMessage.UserMessage && it.text.trim() == prompt.text }
            if (listedIndex >= 0) {
                while (messages.size > listedIndex) messages.removeAt(messages.size - 1)
            }
        }
        // Starting the run draws its first step at once, on this thread, so the screen has to
        // be the one that started it by then. Marked after, as it was, that step was drawn as
        // a copy the list already held and the run was then drawn again behind it: every prompt
        // sent with the model loaded appeared twice.
        agentRenderer.reset()
        agentRunStartedHere = true
        val started = runtime.start(
            history = ChatTranscript.toAgentMessages(messages),
            prompt = prompt,
            sessionId = sessionId,
            transcript = ConversationStore.agentTranscriptFile(applicationContext, sessionId)?.let { AgentTranscript(it) },
        )
        if (!started) {
            // A run began between the checks above; the text stays with the user, and that run
            // is drawn the way a screen that finds a run going draws it.
            agentRunStartedHere = false
            etInput.setText(text)
            explainBusy()
            return true
        }
        cancelBottomSettleAnchor()
        autoFollowStreaming = true
        collapseAppBar()
        etInput.text = null
        etInput.clearFocus()
        hideKeyboard()
        CriticalLog.log("agent", "run started in $sessionId: ${messages.size - 1} messages before it")
        return true
    }

    /** Hides the keyboard after text was handed to the agent. */
    private fun hideKeyboard() {
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(etInput.windowToken, 0)
    }

    private fun showAgentCommands(unknown: String?) {
        val lines = listOf(
            R.string.agent_command_new,
            R.string.agent_command_compact,
            R.string.agent_command_tools,
            R.string.agent_command_online,
            R.string.agent_command_reload,
            R.string.agent_command_help,
        ).map { getString(it) }
        AlertDialog.Builder(this)
            .setTitle(if (unknown == null) getString(R.string.agent_commands_title) else getString(R.string.agent_unknown_command, unknown))
            .setItems(lines.toTypedArray(), null)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    /** Reads the agent's plugins again and lists what is running. */
    private fun reloadPlugins() {
        lifecycleScope.launch {
            val report = try {
                AgentRuntimeProvider.reloadPlugins(applicationContext)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle(R.string.agent_reload_title)
                    .setMessage(getString(R.string.agent_reload_failed, e.message ?: e.javaClass.simpleName))
                    .setPositiveButton(android.R.string.ok, null)
                    .show()
                return@launch
            }
            val running = report.plugins.map { plugin ->
                val tools = plugin.tools.joinToString(", ") { it.name }.ifEmpty { getString(R.string.agent_reload_no_tools) }
                "${plugin.manifest.name} ${plugin.manifest.version}: $tools" +
                    plugin.notes.joinToString("") { " ($it)" }
            }
            AlertDialog.Builder(this@MainActivity)
                .setTitle(getString(R.string.agent_reload_summary, report.plugins.size, report.failures.size))
                .setItems((running + report.failures.map { "${it.name}: ${it.problem}" }).toTypedArray(), null)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
    }

    private fun showAgentTools() {
        val tools = runCatching { AgentRuntimeProvider.get(applicationContext).describeTools() }.getOrDefault(emptyList())
        // Each group as it stands in the conversation shown, then what the agent has right now.
        val groups = runCatching { AgentRuntimeProvider.toolGroups(applicationContext, currentConversationId) }.getOrDefault(emptyList())
        val lines = groups.map { (group, on) ->
            getString(if (on) R.string.agent_tools_group_loaded else R.string.agent_tools_group_not_loaded, group.key)
        } + tools.map { (name, what) -> "$name — $what" }
        AlertDialog.Builder(this)
            .setTitle(R.string.agent_tools_title)
            .setItems(lines.toTypedArray(), null)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    /** Draws the agent's run into the chat list for as long as this screen lives. */
    private fun startAgentRendering() {
        chatAdapter.onRecovery = ::onRecovery
        chatAdapter.onReplyChoice = ::onReplyChoice
        lifecycleScope.launch {
            AgentRuntimeProvider.get(applicationContext).replyChoices?.offer?.collect { renderReplyChoices() }
        }
        lifecycleScope.launch {
            AgentRuntimeProvider.get(applicationContext).snapshot.collect { snapshot -> renderAgentRun(snapshot) }
        }
        lifecycleScope.launch {
            AgentRuntimeProvider.get(applicationContext).recovery?.suggestion?.collect { renderRecovery() }
        }
    }

    private var recoveryDialog: AlertDialog? = null

    private fun renderReplyChoices() {
        val offer = AgentRuntimeProvider.peek()?.replyChoices?.offer?.value
            ?.takeIf { !isLoadingConversation && it.conversation == currentConversationId }
        val reply = messages.lastOrNull() as? ChatMessage.AiMessage
        if (offer == null || reply == null || reply.isGenerating || !offer.matches(reply.text)) {
            chatAdapter.showReplyChoices(null, null)
            return
        }
        chatAdapter.showReplyChoices(reply.id, offer)
        if (autoFollowStreaming) scrollToBottom(onlyIfFollowing = true)
    }

    private fun onReplyChoice(offer: ReplyChoices.Offer, option: String) {
        if (isLoadingConversation || !etInput.isEnabled || currentConversationId != offer.conversation) return
        val choices = AgentRuntimeProvider.peek()?.replyChoices ?: return
        val reply = messages.lastOrNull() as? ChatMessage.AiMessage ?: return
        if (reply.isGenerating || !offer.matches(reply.text) || option !in offer.options || !choices.consume(offer)) return
        appendDraft(option)
    }

    private fun appendDraft(option: String) {
        if (!etInput.isEnabled) return
        if (etInput.text?.lastOrNull()?.isWhitespace() == false) etInput.append(" ")
        etInput.append(option)
        etInput.setSelection(etInput.length())
        etInput.requestFocus()
        WindowCompat.getInsetsController(window, etInput).show(WindowInsetsCompat.Type.ime())
    }

    private fun renderRecovery() {
        val hint = AgentRuntimeProvider.peek()?.recovery?.suggestion?.value
            ?.takeIf { !isLoadingConversation && it.conversation == currentConversationId }
        if (hint == null) recoveryDialog?.dismiss()
        val row = hint?.let {
            messages.lastOrNull { m -> m is ChatMessage.ToolCall && m.callId == it.callId && m.isError }
        }
        chatAdapter.showRecovery(row?.id, hint)
    }

    private fun onRecovery(hint: ChatRecovery.Suggestion, click: ChatAdapter.RecoveryClick) {
        val recovery = AgentRuntimeProvider.peek()?.recovery ?: return
        if (isLoadingConversation || currentConversationId != hint.conversation || recovery.suggestion.value !== hint) return
        when (click) {
            ChatAdapter.RecoveryClick.DISMISS -> recovery.consume(hint)
            ChatAdapter.RecoveryClick.OPEN -> {
                if (!etInput.isEnabled || !recovery.consume(hint)) return
                // Preserve any draft. Opening the composer never reads the clipboard or sends a turn.
                etInput.requestFocus()
                WindowCompat.getInsetsController(window, etInput).show(WindowInsetsCompat.Type.ime())
            }
            ChatAdapter.RecoveryClick.WHY -> {
                val cause = when (hint.failure) {
                    AppEvent.Failure.TIMEOUT -> R.string.recovery_timeout
                    AppEvent.Failure.NETWORK -> R.string.recovery_network
                    else -> R.string.recovery_io
                }
                recoveryDialog?.dismiss()
                recoveryDialog = AlertDialog.Builder(this)
                    .setTitle(R.string.recovery_why)
                    .setMessage(getString(R.string.recovery_explanation, hint.tool, hint.attempts, getString(cause)))
                    .setPositiveButton(android.R.string.ok, null)
                    .setNeutralButton(R.string.recovery_mute) { _, _ ->
                        if (recovery.consume(hint)) {
                            ModelPrefsStore.prefs(applicationContext).edit().putBoolean(ChatRecovery.KEY, false).apply()
                        }
                    }
                    .setOnDismissListener { recoveryDialog = null }
                    .show()
            }
        }
    }

    private fun renderAgentRun(snapshot: RunSnapshot?) {
        if (snapshot == null || isLoadingConversation) return
        // The stage lists the steps of whichever run this screen shows, or none.
        renderStage()
        if (snapshot.sessionId != null && snapshot.sessionId != currentConversationId) {
            // A run of another conversation: nothing of it belongs on this screen.
            agentRenderer.reset()
            agentRunStartedHere = false
            if (!isAgentRunning() && !isBusy()) enableInput(true)
            return
        }
        val runtime = AgentRuntimeProvider.get(applicationContext)
        val change = agentRenderer.render(
            messages,
            snapshot,
            promptAlreadyListed = !agentRunStartedHere,
            // A run that ended while no screen was drawing it exists only in the runtime.
            endedUnseen = !agentRunStartedHere && !runtime.resultTaken,
            nextId = { messageIdCounter++ },
        )
        if (change.structureChanged) {
            renderRecovery()
            CriticalLog.log("agent", "run drawn from ${change.start} (listed=${change.listed}): ${messages.size} messages after")
            chatAdapter.submitList(messages.toList()) { if (autoFollowStreaming) scrollToBottom() }
        } else {
            for ((id, text) in change.movedText) chatAdapter.updateStreamingText(id, text)
        }
        val streaming = change.streamingIds.lastOrNull() ?: -1L
        if (streaming != agentStreamingId) {
            // Re-arming on every token would defeat the adapter's render throttle.
            agentStreamingId = streaming
            if (streaming >= 0) chatAdapter.setActiveAiMessage(streaming) else chatAdapter.clearActiveAiMessage()
        }
        // A rebuilt screen starts with the composer closed. While a run goes on
        // it stays open: what the user types next steers the run.
        if (!snapshot.finished && !etInput.isEnabled && isModelReady && ::engine.isInitialized) enableInput(true)
        persistDuringStreaming()
        if (change.finished) finishAgentRun(snapshot, change)
    }

    /**
     * The runtime's run when a rebuilt screen opening [id] has to draw it: one
     * still going, or one that ended before any screen took its result. Null
     * when the run belongs to another conversation or is already saved.
     */
    private fun runAwaitingScreen(id: String?): RunSnapshot? {
        val runtime = AgentRuntimeProvider.peek() ?: return null
        val snapshot = runtime.snapshot.value ?: return null
        if (snapshot.sessionId != id) return null
        return if (snapshot.finished && runtime.resultTaken) null else snapshot
    }

    private fun finishAgentRun(snapshot: RunSnapshot, change: AgentRunRenderer.Change) {
        agentRenderer.reset()
        agentRunStartedHere = false
        agentStreamingId = -1L
        chatAdapter.clearActiveAiMessage()
        val failure = change.failure
        if (failure != null) {
            // The run gave up as a whole: said on its last reply, or as a line of its own.
            val note = getString(R.string.agent_run_failed, failure)
            val lastReply = messages.indexOfLast { it is ChatMessage.AiMessage }
            val lastPrompt = messages.indexOfLast { it is ChatMessage.UserMessage }
            val reply = messages.getOrNull(lastReply) as? ChatMessage.AiMessage
            if (reply != null && lastReply > lastPrompt && reply.status == null) {
                messages[lastReply] = reply.copy(status = note)
            } else {
                messages += ChatMessage.AiMessage(id = messageIdCounter++, text = "", status = note)
            }
        }
        chatAdapter.submitList(messages.toList()) { if (autoFollowStreaming) scrollToBottom() }
        persistCurrentConversation()
        AgentRuntimeProvider.peek()?.markResultTaken(snapshot)
        renderReplyChoices()
        // Plain chat continues from the stored conversation, which now holds the agent's turns.
        if (::engine.isInitialized) {
            val turns = ConversationStore.toHistoryTurns(messages)
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    if (engine.isReady) engine.adoptServerHistory(turns)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Could not bring the chat context in line after the agent run", e)
                }
            }
        }
        updateUIForModelType()
        syncBackgroundRunService()
        if (!isLoadingConversation && !isBusy()) enableInput(true)
    }

    // ---- The assistant's bubble ----------------------------------------------
    // The bubble runs the agent on a thread of its own through AgentChatHost.
    // It hands a run to this screen whenever the screen shows that thread.

    /** A run on the assistant's thread while its bubble is up: the bubble's own service keeps it alive. */
    private fun isAssistantRun(): Boolean {
        if (!AssistantBubbleService.isRunning) return false
        val host = AgentRuntimeProvider.peekHost() ?: return false
        val snapshot = AgentRuntimeProvider.peek()?.snapshot?.value ?: return false
        return snapshot.sessionId == host.thread() && !snapshot.finished
    }

    /**
     * The chat screen is in front on the assistant's thread from now on: the
     * bubble's host leaves runs there to this screen, which draws and saves
     * them as it does for any conversation.
     */
    private fun syncAssistantScreen() {
        val host = AgentRuntimeProvider.peekHost() ?: return
        if (isActivityStarted && !isFinishing && !isDestroyed && currentConversationId == host.thread()) {
            host.showScreen(host.thread(), assistantScreen)
        } else {
            host.hideScreen(assistantScreen)
        }
    }

    /**
     * Catches up with the assistant's thread, which may have moved on while
     * this screen was away: it is reopened when it is the one on show, and the
     * model's conversation is replayed when the assistant's last run left it
     * holding another.
     */
    private fun syncAssistantThread() {
        val host = AgentRuntimeProvider.peekHost() ?: return
        val revision = host.revision
        if (assistantRevision < 0) {
            assistantRevision = revision
        } else if (revision != assistantRevision) {
            assistantRevision = revision
            if (currentConversationId == host.thread()) {
                openConversation(host.thread(), restoreContext = false)
                return
            }
            refreshConversationList()
        }
        if (host.takeContextMoved() && currentConversationId != null &&
            AgentRuntimeProvider.peek()?.snapshot?.value?.sessionId != currentConversationId
        ) {
            pendingRestore = true
        }
    }

    /**
     * What the bubble asked for while no screen was there to act on it: its
     * thread on show, and text to send there. The request comes from inside
     * the process, never from the Intent, so no other app can send text.
     *
     * Opened for its own sake, the assistant's thread is shown when it has
     * something to show. Before a word was said in it there is nothing to
     * show, and the conversation on screen stays: not a run in it is stopped
     * for the sake of an empty thread.
     */
    private fun takeAssistantRequest() {
        val request = AgentRuntimeProvider.takeAssistantRequest() ?: return
        if (isFinishing || isDestroyed) return
        val host = AgentRuntimeProvider.peekHost() ?: return
        request.text?.let { pendingAssistantSend = it }
        val thread = host.thread()
        // Text is sent once the thread is on screen, by the opening below.
        if (request.text != null) {
            openConversation(thread, restoreContext = true)
            return
        }
        if (currentConversationId == thread) return
        val appCtx = applicationContext
        lifecycleScope.launch {
            val said = withContext(ConversationStore.ioDispatcher) { ConversationStore.findMeta(appCtx, thread) != null }
            if (said && !isFinishing && !isDestroyed && currentConversationId != thread) openConversation(thread, restoreContext = true)
        }
    }

    /**
     * What an online turn of plain chat is sent: the chat's system prompt without the image tool
     * (an online model has none to call), the earlier turns, and the text being answered.
     */
    private fun onlineRequest(userText: String): LocalServerChatClient.ChatCompletionRequest {
        val ctx = applicationContext
        val history = ConversationStore.toHistoryTurns(messages)
        // The turn being answered is the last user turn in the list; it is asked here, once.
        val earlier = if (history.lastOrNull()?.role == "user") history.dropLast(1) else history
        val chat = buildList {
            add(
                LocalServerChatClient.ChatMessage.System(
                    SystemPrompts.chatSystemMessage(
                        language = LocaleManager.currentLanguage(ctx),
                        toolEnabled = false,
                        defaultWidth = LlamaEngine.getImageGenWidth(ctx),
                        defaultHeight = LlamaEngine.getImageGenHeight(ctx),
                        defaultSteps = LlamaEngine.getImageGenSteps(ctx),
                        defaultCfg = LlamaEngine.getImageGenCfg(ctx),
                    ),
                ),
            )
            for (turn in earlier) {
                add(if (turn.role == "user") LocalServerChatClient.ChatMessage.User(turn.text) else LocalServerChatClient.ChatMessage.Assistant(turn.text))
            }
            add(LocalServerChatClient.ChatMessage.User(userText))
        }
        return LocalServerChatClient.ChatCompletionRequest(model = "", messages = chat)
    }

    private fun sendPrompt(
        userMsg: String,
        userMessageAlreadyAdded: Boolean = false,
        attachedDoc: DocumentTextExtractor.ExtractedDocument? = null,
        promptOverride: String? = null
    ) {
        cancelBottomSettleAnchor()
        autoFollowStreaming = true
        etInput.clearFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(etInput.windowToken, 0)

        etInput.text = null
        enableInput(false)

        collapseAppBar()

        val userMsgId: Long? = if (!userMessageAlreadyAdded) {
            val msgId = messageIdCounter++
            val userMessage = ChatMessage.UserMessage(
                id = msgId,
                text = userMsg,
                imageBitmap = null,
                imageInfo = null,
                documentName = attachedDoc?.fileName,
                documentMeta = attachedDoc?.let { documentAttachmentCoordinator.formatDocumentMeta(it) },
                promptText = promptOverride
            )
            messages.add(userMessage)
            chatAdapter.submitList(messages.toList()) {
                scrollToBottom()
            }
            msgId
        } else {
            (messages.lastOrNull { it is ChatMessage.UserMessage } as? ChatMessage.UserMessage)?.id
        }
        // Persist immediately so the new conversation enters the history list
        // (and the user's turn survives an interruption).
        persistCurrentConversation()

        val imageProcessingMs = if (isImagePrefilled) pendingImageProcessingMs else null
        // A conversation switched to the online model is answered there. A turn with a picture stays on the
        // phone: the picture was read into its context already.
        val conversationId = currentConversationId
        val online = if (!isImagePrefilled && conversationId != null &&
            AgentRuntimeProvider.routeOf(applicationContext, conversationId) == ChatRoute.ONLINE
        ) {
            OnlineTurn(AgentRuntimeProvider.online(applicationContext).source, conversationId)
        } else null
        // Capture the same conversation's messages before waiting for a context refresh or switching chats.
        val onlineAnswer = online?.stream(onlineRequest(promptOverride ?: userMsg))
        val resetStatsForTextOnlyTurn = !isImagePrefilled
        isImagePrefilled = false
        pendingImageProcessingMs = null

        val aiMsgId = messageIdCounter++
        val aiMessage = ChatMessage.AiMessage(id = aiMsgId, text = "", isGenerating = true)
        messages.add(aiMessage)
        chatAdapter.setActiveAiMessage(aiMsgId)
        chatAdapter.submitList(messages.toList()) {
            scrollToBottom()
        }
        persistCurrentConversation()

        val isFirstUserTurn = messages.count { it is ChatMessage.UserMessage } <= 1
        val pendingRefresh = contextRefreshJob
        generationJob = lifecycleScope.launch(Dispatchers.Default) {
            val selfJob = coroutineContext[Job]
            try {
            pendingRefresh?.join()
            if (resetStatsForTextOnlyTurn && isFirstUserTurn && engine.isReady) {
                val expected = expectedChatSystemPrompt()
                if (engine.appliedSystemPrompt != expected) {
                    try {
                        val toolEnabled = LlamaEngine.isImageToolEnabled(applicationContext)
                        engine.resetContextWithSystemPrompt(chatSystemPrompt(), toolEnabled)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to refresh stale system prompt before send", e)
                    }
                }
            }
            if (online == null && (!engine.isReady || engine.state.value is LlamaState.Uninitialized)) {
                Log.w(TAG, "Aborting sendPrompt: engine is no longer ready (${engine.state.value.javaClass.simpleName})")
                withContext(Dispatchers.Main) {
                    chatAdapter.clearActiveAiMessage()
                    removeMessage(aiMsgId)
                    ensureLiveEngineInstance()
                    isModelReady = false
                    lastSystemPromptHadImageTool = null
                    if (generationJob === selfJob) generationJob = null
                    enableInput(true)
                }
                return@launch
            }
            val inferenceStartNs = System.nanoTime()
            if (resetStatsForTextOnlyTurn) engine.resetPerformanceStats()
            var fullResponse = StringBuilder()
            var completedReply = false
            val firstTokenSeen = AtomicBoolean(false)
            var toolInvoked = false
            var streamError: Throwable? = null
            // Stream live prefill progress into the active bubble while the prompt
            // is being evaluated, without triggering full RecyclerView rebinds.
            // The phone reports how far it has read the prompt; an online model does not, so nothing is shown for it.
            val prefillStatusJob = if (online == null) launch(Dispatchers.Main) {
                engine.prefillProgress.collect { progress ->
                    if (firstTokenSeen.get()) return@collect
                    val label = progress?.formatLabel(
                        formatWithRate = { evaluated, total, rate ->
                            getString(R.string.prefill_progress_with_rate, evaluated, total, rate)
                        },
                        formatWithoutRate = { evaluated, total ->
                            getString(R.string.prefill_progress_no_rate, evaluated, total)
                        }
                    )
                    val index = messages.indexOfFirst { it.id == aiMsgId }
                    if (index >= 0) {
                        val current = messages[index] as? ChatMessage.AiMessage
                        if (current != null && current.isGenerating && current.text.isEmpty()) {
                            messages[index] = current.copy(status = label)
                        }
                    }
                    chatAdapter.updatePrefillStatus(aiMsgId, label)
                }
            } else null
            // A conversation switched to the online model is answered there, in the text form this collector expects.
            val answer: Flow<String> = onlineAnswer
                ?: engine.sendUserPrompt(promptOverride ?: userMsg)
            answer
                .onCompletion { cause ->
                    prefillStatusJob?.cancel()
                    if (cause != null && cause !is CancellationException) {
                        streamError = cause
                    }
                    withContext(NonCancellable) {
                        // An online answer has the online model's own speed, as its call was logged; one the phone stood in
                        // for has the phone's, logged the same way.
                        val (prefillRate, decodeRate) = when {
                            online == null -> runCatching { engine.readPerformanceRates() }.getOrDefault(null to null)
                            else -> null to AgentRuntimeProvider.online(applicationContext).calls.latest.value?.tokensPerSecond
                        }
                        val visionEncodingMs = if (imageProcessingMs != null) {
                            runCatching { engine.readVisionEncodingMs() }.getOrNull()
                        } else null
                        val totalMs = imageProcessingMs?.plus((System.nanoTime() - inferenceStartNs) / 1_000_000)
                            ?: ((System.nanoTime() - inferenceStartNs) / 1_000_000)
                        val metrics = if (cause == null) InferenceMetrics(
                            imageProcessingMs = visionEncodingMs ?: imageProcessingMs,
                            prefillTokensPerSecond = prefillRate,
                            decodeTokensPerSecond = decodeRate,
                            totalMs = totalMs
                        ) else null
                        val truncationInfo = if (cause == null && online == null) {
                            try {
                                engine.lastGenerationTruncationInfo()
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Throwable) {
                                ContextTruncationInfo(TruncationReason.NONE)
                            }
                        } else {
                            ContextTruncationInfo(TruncationReason.NONE)
                        }
                        val contextLimitToastMsg = if (truncationInfo.reason == TruncationReason.CONTEXT_LIMIT) {
                            when {
                                truncationInfo.contextLimit > 0 && truncationInfo.usedTokens > 0 ->
                                    getString(
                                        R.string.context_limit_reached_with_usage,
                                        truncationInfo.usedTokens,
                                        truncationInfo.contextLimit
                                    )
                                truncationInfo.contextLimit > 0 ->
                                    getString(
                                        R.string.context_limit_reached_with_limit,
                                        truncationInfo.contextLimit
                                    )
                                else -> getString(R.string.context_limit_reached)
                            }
                        } else null
                        val errorNotice = if (cause != null && cause !is CancellationException) {
                            formatStreamErrorMessage(cause)
                        } else null
                        val finalStatus = errorNotice ?: contextLimitToastMsg
                        completedReply = cause == null && truncationInfo.reason == TruncationReason.NONE
                        val excludeUserFromHistory = cause != null &&
                            cause !is CancellationException &&
                            (fullResponse.isEmpty() || ServerFirstChatBridge.isContextOverflowError(cause))
                        withContext(Dispatchers.Main) {
                            if (excludeUserFromHistory && userMsgId != null) {
                                val uIdx = messages.indexOfFirst { it.id == userMsgId }
                                val uMsg = if (uIdx >= 0) messages[uIdx] as? ChatMessage.UserMessage else null
                                if (uMsg != null && !uMsg.excludeFromHistory) {
                                    messages[uIdx] = uMsg.copy(excludeFromHistory = true)
                                }
                            }
                            if (cause != null && generationJob === selfJob) {
                                generationJob = null
                            }
                            val index = messages.indexOfFirst { it.id == aiMsgId }
                            if (index >= 0) {
                                val shouldFollowBottom = autoFollowStreaming
                                // Keep whatever the collector last rendered
                                // (protocol already stripped); a cancelled or
                                // failed stream must not paint the raw bytes.
                                messages[index] = (messages[index] as ChatMessage.AiMessage).copy(
                                    text = ImageTool.strip(fullResponse.toString()),
                                    isGenerating = false,
                                    metrics = metrics,
                                    // A reply that came from somewhere else says so: which model, and when the phone stood in.
                                    status = finalStatus ?: online?.takeIf { it.fellBack }?.let { getString(R.string.online_fell_back) },
                                    model = online?.model,
                                )
                                chatAdapter.setGeneratingDone(aiMsgId)
                                chatAdapter.clearActiveAiMessage()
                                enableInput(true)
                                submitCompletedStreamList(shouldFollowBottom)
                            } else {
                                chatAdapter.setGeneratingDone(aiMsgId)
                                if (generationJob?.isActive != true) {
                                    chatAdapter.clearActiveAiMessage()
                                }
                                if (!isLoadingConversation && !isBusy()) {
                                    enableInput(true)
                                }
                            }
                            when (truncationInfo.reason) {
                                TruncationReason.CONTEXT_LIMIT -> {
                                    Toast.makeText(
                                        this@MainActivity,
                                        contextLimitToastMsg ?: getString(R.string.context_limit_reached),
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                                TruncationReason.OUTPUT_TOKEN_LIMIT -> {
                                    Toast.makeText(
                                        this@MainActivity,
                                        R.string.output_limit_reached,
                                        Toast.LENGTH_LONG
                                    ).show()
                                }
                                TruncationReason.NONE -> Unit
                            }
                        }
                        // The phone's own copy of the conversation follows an online turn, so the next one on the phone knows it.
                        if (online != null && engine.isReady) {
                            runCatching { engine.adoptServerHistory(ConversationStore.toHistoryTurns(messages)) }
                        }
                        persistCurrentConversation()
                        withContext(Dispatchers.Main) { refreshConversationList() }
                    }
                }
                .catch { error ->
                    streamError = error
                    withContext(Dispatchers.Main) {
                        val text = formatStreamErrorMessage(error)
                        Toast.makeText(this@MainActivity, text, Toast.LENGTH_LONG).show()
                    }
                }
                .collect { token ->
                    if (firstTokenSeen.compareAndSet(false, true)) {
                        prefillStatusJob?.cancel()
                    }
                    fullResponse.append(token)
                    // The raw stream may already contain a tool call: keep the
                    // protocol out of the bubble from the first token on (a
                    // partial call is stripped too), so it never flashes.
                    val visible = ImageTool.strip(fullResponse.toString())
                    withContext(Dispatchers.Main) {
                        val index = messages.indexOfFirst { it.id == aiMsgId }
                        if (index >= 0) {
                            messages[index] = ChatMessage.AiMessage(
                                id = aiMsgId,
                                text = visible,
                                isGenerating = true
                            )
                        }
                        chatAdapter.updateStreamingText(aiMsgId, visible)
                        followStreamingIfAtBottom()
                    }
                    persistDuringStreaming()
                }

            if (streamError != null) {
                return@launch
            }

            // The model asked for a picture. The text so far is what it said
            // before the call; from here on the image path owns this bubble.
            val call = takeIf { LlamaEngine.isImageToolEnabled(applicationContext) }
                ?.let { ImageTool.parse("$fullResponse") }
            // Whether or not a call was found, keep what the model produced:
            // when the tool does not fire, this is the only record of how the
            // model phrased it (the chat bubble only shows the cleaned text).
            DebugLogBridge.dump(
                "image-tool",
                "call=${call?.prompt ?: "none"}\n--- model output ---\n" + fullResponse
            )
            if (call != null) {
                toolInvoked = true
                val visible = ImageTool.strip(fullResponse.toString())
                withContext(Dispatchers.Main) {
                    setAiText(aiMsgId, visible, isGenerating = true)
                    // The model usually emits nothing before the call. An empty
                    // assistant bubble above the picture reads as a second
                    // "Qwen3-VL" header with nothing under it, so drop the
                    // placeholder until the continuation fills it.
                    if (visible.isBlank()) {
                        markAssistantWaitingForImage(aiMsgId, true)
                    }
                    persistCurrentConversation()
                }
                // Dedicated scope: generationJob is cancelled above, and a
                // coroutine started from it (or from a NonCancellable block
                // whose parent is still that job) silently never resumes after
                // a suspension point -- this is the "generating image" that
                // never finishes. The image job owns its own parent.
                imageJob = imageWorkScope.launch {
                    val ok = runImageGenerationForTool(aiMsgId, call)
                    Log.i(TAG, "Image tool finished: served=$ok")
                    CriticalLog.log("image", "tool flow finished: served=$ok")
                    imageJob = null
                    imageStackCoordinator.releaseImageEngineIfPending()
                }.apply {
                    invokeOnCompletion { cause ->
                        // A cancellation here is routine: the streaming job
                        // that produced this call is cancelled on purpose once
                        // the tool fires, and leaving the screen cancels the
                        // image job as well. Only real failures are worth a
                        // line; the served= line above already records the rest.
                        if (cause != null && cause !is kotlinx.coroutines.CancellationException) {
                            CriticalLog.log("image", "tool flow failed: ${cause.javaClass.simpleName}: ${cause.message}")
                        }
                    }
                }
                // Wait for the image flow here so the outer coroutine keeps
                // its lifecycle (it is cancelled when the screen goes away,
                // which also cancels the image job through cancelActiveGeneration).
                imageJob?.join()
            }
            if (!toolInvoked) {
                // Any stray protocol text must never reach the screen.
                val raw = fullResponse.toString()
                val clean = ImageTool.strip(raw)
                withContext(Dispatchers.Main) {
                    if (clean != raw) setAiText(aiMsgId, clean, isGenerating = false)
                    if (completedReply && generationJob === selfJob && conversationId == currentConversationId &&
                        messages.lastOrNull()?.id == aiMsgId) {
                        AgentRuntimeProvider.peek()?.replyChoices?.submit(conversationId, clean)
                    }
                }
            }
            } finally {
                withContext(NonCancellable + Dispatchers.Main) {
                    if (generationJob === selfJob) {
                        generationJob = null
                        syncBackgroundRunService()
                        if (!isBusy() && !isLoadingConversation) {
                            enableInput(true)
                        } else {
                            refreshSendButtonState()
                        }
                    }
                }
            }
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.action == MotionEvent.ACTION_DOWN) {
            val v = currentFocus
            if (v is TextInputEditText) {
                val barRect = android.graphics.Rect()
                cardInputBar.getGlobalVisibleRect(barRect)
                if (!barRect.contains(ev.rawX.toInt(), ev.rawY.toInt())) {
                    v.clearFocus()
                    val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                    imm.hideSoftInputFromWindow(v.windowToken, 0)
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun updateDmaPaceMode(
        resumed: Boolean,
        multiWindow: Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && isInMultiWindowMode,
        topResumed: Boolean = isTopResumed
    ) {
        if (!::engine.isInitialized) return
        val inAppSettings = navigatingInternalActivity && !multiWindow
        val coResident = !inAppSettings && (!resumed || multiWindow || !topResumed)
        val mode = if (LlamaEngine.isForegroundDmaPacingEnabled(this) || coResident) {
            LlamaEngine.DMA_PACE_MODE_HYBRID
        } else {
            LlamaEngine.DMA_PACE_MODE_OFF
        }
        engine.setDmaPaceMode(mode)
        engine.updateElasticCoResidency(coResident)
    }

    override fun onResume() {
        super.onResume()
        val returningFromInternal = navigatingInternalActivity
        navigatingInternalActivity = false
        isActivityResumed = true
        drainScreenCommands()
        if (returningFromInternal) {
            isTopResumed = true
        }
        if (::engine.isInitialized) {
            engine.onForeground()
        }
        if (::localApiStatusCapsule.isInitialized) {
            localApiStatusCapsule.setActivityResumed(true)
        }
        updateDmaPaceMode(resumed = true)
        if (localeSync.syncOnResume(this)) return
        // Re-check: if the model was switched to a TTS model while this
        // activity was in the background, redirect to TtsActivity.
        if (shouldRedirectToTts()) {
            startActivity(Intent(this, TtsActivity::class.java))
            finish()
            return
        }
        otaUpdateCoordinator.retryPendingInstall()
        if (!::engine.isInitialized) return
        // The image model / generation parameters may have changed in the
        // configuration page while we were in the background.
        if (imageStackCoordinator.loadedImageModelId != null &&
            imageStackCoordinator.loadedImageModelId != LlamaEngine.getSelectedModel(applicationContext).id
        ) {
            imageStackCoordinator.releaseImageEngine()
        }
        refreshImageModeUi()
        // A key may have been saved or removed under Settings while this was in the background.
        refreshOnlineChip()
        // The generate_image toggle changes the system prompt, which is only
        // read when a model is loaded: drop the resident model so the next
        // request picks the new prompt up.
        if (isModelReady && loadedModelId != null &&
            loadedModelId == LlamaEngine.getSelectedModel(applicationContext).id
        ) {
            val appliedTool = lastSystemPromptHadImageTool
            if (appliedTool != null && appliedTool != LlamaEngine.isImageToolEnabled(applicationContext)) {
                lifecycleScope.launch {
                    runCatching { engine.unloadModel() }
                    isModelReady = false
                    Toast.makeText(
                        this@MainActivity,
                        R.string.config_reload_for_prompt,
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
        // Selection is lazy: a model switch (here or on the model manager page)
        // only updates the title/selection. The engine keeps whatever model it
        // currently has until the next request, which then unloads + loads the
        // selected model. loadedModelId is read strictly from LlamaEngine so
        // handleUserInput() always detects loadedModelId != selected.id.
        val selectedOnResume = LlamaEngine.getSelectedModel(applicationContext)
        if (LlamaEngine.consumeModelSwitched(applicationContext)) {
            val hasVisibleTurns = messages.any {
                it is ChatMessage.UserMessage || it is ChatMessage.AiMessage
            }
            when (
                MainActivityLifecycleGuard.resolvePostModelSwitchAction(
                    engineIsReady = engine.isReady,
                    engineLoadedModelId = loadedModelId,
                    selectedModelId = selectedOnResume.id,
                    hasVisibleTurns = hasVisibleTurns,
                )
            ) {
                MainActivityLifecycleGuard.PostModelSwitchAction.CLEAR_CHAT_FOR_NEW_MODEL -> {
                    clearChatUI()
                    updateUIForModelType()
                    pendingRestore = currentConversationId != null
                }
                MainActivityLifecycleGuard.PostModelSwitchAction.KEEP_RESIDENT_CHAT -> {
                    updateUIForModelType()
                }
                MainActivityLifecycleGuard.PostModelSwitchAction.RESET_RESIDENT_CONTEXT -> {
                    updateUIForModelType()
                    pendingRestore = false
                    clearEngineContext()
                }
            }
        } else {
            val selected = selectedOnResume
            if (selected.supportsThinking) {
                refreshThinkButton()
            }
            if (returningFromInternal && !selected.isImage && !selected.isTts) {
                lifecycleScope.launch {
                    val hasDiskVision = withContext(Dispatchers.IO) {
                        LlamaEngine.hasVisionSupport(applicationContext, selected)
                    }
                    if (isDestroyed || isFinishing) return@launch
                    val current = LlamaEngine.getSelectedModel(applicationContext)
                    if (current.id != selected.id) return@launch
                    val effectiveVision = if (isModelReady && loadedModelId == current.id && ::engine.isInitialized) {
                        engine.isVisionSupported
                    } else {
                        hasDiskVision
                    }
                    val showImageBtn = effectiveVision && !isImageMode()
                    btnImage.visibility = if (showImageBtn) View.VISIBLE else View.GONE
                    btnImage.isEnabled = showImageBtn && etInput.isEnabled
                    clearStagedImageIfIncompatible(visionAvailable = effectiveVision, imageMode = isImageMode())
                    refreshWelcomeCard(!effectiveVision)
                }
            }
        }
        if (!prepareChatAfterSettingsLoad() &&
            pendingRestore &&
            MainActivityLifecycleGuard.shouldRunObserverContextSync(
                engineIsReady = engine.isReady,
                engineLoadedModelId = loadedModelId,
                selectedModelId = selectedOnResume.id,
                isInlineModelLoad = isInlineModelLoad,
                isQuietReload = isQuietReload,
                isDefaultModelLoad = isDefaultModelLoad,
                navigatingInternalActivity = navigatingInternalActivity,
                settingsChatSetupPending = engine.hasPendingSettingsChatSetup,
            )
        ) {
            restoreCurrentConversationHistory()
        }
    }

    private fun prepareChatAfterSettingsLoad(): Boolean {
        if (!isActivityResumed || navigatingInternalActivity || isInlineModelLoad ||
            isQuietReload || isDefaultModelLoad ||
            !engine.claimSettingsChatSetup()
        ) return false

        val hadPendingRestore = pendingRestore
        pendingRestore = false
        isInlineModelLoad = true
        lifecycleScope.launch {
            try {
                contextRefreshJob?.join()
                applyChatSystemPrompt()
                restoreHistoryForCurrentConversation()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to initialize chat after loading from Settings", e)
                if (hadPendingRestore) pendingRestore = true
                showChatModelLoadError(e)
            } finally {
                withContext(NonCancellable + Dispatchers.Main) {
                    isInlineModelLoad = false
                    if (pendingRestore && engine.isReady) {
                        restoreCurrentConversationHistory()
                    } else if (!isBusy() && engine.isReady) {
                        enableInput(true)
                    }
                }
            }
        }
        return true
    }

    private fun reloadAfterModelSwitch() {
        enableInput(false)
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                if (engine.state.value is LlamaState.ModelReady ||
                    engine.state.value is LlamaState.Error
                ) {
                    engine.unloadModel()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error unloading during model switch", e)
            }
            withContext(Dispatchers.Main) {
                clearChatUI()
                pendingRestore = currentConversationId != null
                loadDefaultModel()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        restorableConversationId()?.let { outState.putString(STATE_CURRENT_CONVERSATION, it) }
        super.onSaveInstanceState(outState)
    }

    override fun onPause() {
        isActivityResumed = false
        if (::localApiStatusCapsule.isInitialized) {
            localApiStatusCapsule.setActivityResumed(false)
        }
        updateDmaPaceMode(resumed = false)
        super.onPause()
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        isTopResumed = isTopResumedActivity
        updateDmaPaceMode(resumed = isActivityResumed, topResumed = isTopResumedActivity)
    }

    override fun onMultiWindowModeChanged(isInMultiWindowMode: Boolean, newConfig: Configuration) {
        super.onMultiWindowModeChanged(isInMultiWindowMode, newConfig)
        updateDmaPaceMode(resumed = isActivityResumed, multiWindow = isInMultiWindowMode)
    }

    override fun onStart() {
        isActivityStarted = true
        super.onStart()
        // The user is back in front of the chat: the stream is on screen again
        // and the keep-alive notification has nothing left to do.
        syncBackgroundRunService()
        // The assistant's thread may have moved on while this screen was away.
        syncAssistantThread()
        syncAssistantScreen()
        // From now on the agent asks for a capability on this screen, in front of the bubble.
        startedInstances++
        AgentRuntimeProvider.peek()?.let { AgentRuntimeProvider.guard(this).attach(this, agentAccess) }
        refreshComparison()
        // From now on the control endpoint can read this screen and hand it what it queued.
        ScreenBridge.attach(controlScreen, this)
    }

    override fun onStop() {
        comparison?.cancel()
        isActivityStarted = false
        ScreenBridge.detach(controlScreen)
        // Nothing can be asked while the screen is away; a question in flight
        // ends unanswered here and goes back to the bubble.
        startedInstances--
        AgentRuntimeProvider.peek()?.let { AgentRuntimeProvider.guard(this).detach(this) }
        AgentRuntimeProvider.peekHost()?.hideScreen(assistantScreen)
        // With the screen gone, the assistant's bubble asks, while it is up.
        if (AssistantBubbleService.isRunning) AssistantBubbleService.screenGone()
        agentPermissionReply?.invoke(null)
        agentPermissionReply = null
        // The chat stream is tied to this screen: leaving it stops the answer,
        // unless the user asked for runs to continue in the background.
        val keepAlive = BackgroundRunPolicy.shouldKeepRunAlive(
            backgroundRunEnabled = LlamaEngine.isBackgroundRunEnabled(applicationContext),
            workActive = hasActiveRunWork(),
            assistantRun = isAssistantRun(),
        )
        if (!keepAlive) {
            generationJob?.cancel()
            AgentRuntimeProvider.peek()?.abort()
        }
        // An image draw is not. It runs for a minute on the native thread and
        // cannot be interrupted; cancelling the job here would report a
        // failure while the GPU is still working. It keeps running and the
        // result is written to the history even if we never come back.
        persistCurrentConversation()
        // Up if a run is outliving this screen, down if the last one just ended.
        syncBackgroundRunService()
        super.onStop()
    }

    override fun onDestroy() {
        recoveryDialog?.dismiss()
        cancelBottomSettleAnchor()
        cancelActiveImagePrefill()
        clearStagedImage()
        updateKeepScreenOn(false)
        otaUpdateCoordinator.dismissDialogs()
        crashReportCoordinator.dismissDialogs()
        xiaomiNpuNoticeDialog?.dismiss()
        xiaomiNpuNoticeDialog = null
        legacySnapdragonNoticeDialog?.dismiss()
        legacySnapdragonNoticeDialog = null
        if (::localApiStatusCapsule.isInitialized) {
            localApiStatusCapsule.dismissDialogs()
        }
        if (::imageApiStatusCapsule.isInitialized) {
            imageApiStatusCapsule.dismissDialogs()
        }
        // Never let the image stack go away underneath a running draw or live Image API server;
        // the job outlives this Activity and finishes on the native thread it owns.
        val imageBusy = imageJob?.isActive == true ||
            imageStackCoordinator.isGenerating ||
            ImageLocalApiController.isRunning
        if (imageBusy) {
            CriticalLog.log("image", "onDestroy during image generation or Image API: keeping the engine alive")
        } else {
            imageStackCoordinator.releaseImageEngine()
        }
        val remaining = (activeInstanceCount - 1).coerceAtLeast(0)
        activeInstanceCount = remaining
        if (MainActivityLifecycleGuard.shouldDestroySharedEngineOnMainDestroy(
                activeInstancesAfterDecrement = remaining,
                isFinishing = isFinishing,
                isChangingConfigurations = isChangingConfigurations,
                isLocaleRestart = localeSync.isLocaleRestart,
                // The assistant's bubble holds the process and the model until it is switched off.
                keptByAssistant = AssistantBubbleService.isRunning,
            ) && ::engine.isInitialized
        ) {
            // The engine is going away, so no run can outlive this Activity.
            BackgroundRunService.stop(this)
            AgentRuntimeProvider.peek()?.abort()
            engine.destroy()
        }
        super.onDestroy()
    }

    companion object {
        private val TAG = MainActivity::class.java.simpleName
        private var activeInstanceCount = 0
        private var startedInstances = 0

        /** How often the toolbar's pill is refreshed while a call is in flight, and while none is. */
        private const val ENGINE_PILL_MS = 500L
        private const val ENGINE_PILL_REST_MS = 1_000L

        /** The model menu's most width on a wide screen. */
        private const val MODEL_MENU_MOST_DP = 420

        /** The share of its row the pill keeps, and the most it ever takes: room on the cover screen for two figures, more when unfolded. */
        private const val ENGINE_PILL_SHARE = 0.45f
        private const val ENGINE_PILL_MOST_DP = 260

        /** The pill's most width on a screen wide enough for the stage beside the chat. */
        private const val ENGINE_PILL_WIDE_MOST_DP = 420

        /** The share of the pill's width its text may fill. */
        private const val ENGINE_PILL_SLACK = 0.92f

        /** Whether any instance of this screen is alive, for what outlives it to know. */
        internal fun hasLiveInstance(): Boolean = activeInstanceCount > 0

        /** Whether this screen is in front right now, and so the better place than the bubble to ask the user. */
        internal fun hasStartedInstance(): Boolean = startedInstances > 0
        private const val STREAM_PERSIST_INTERVAL_MS = 1000L

        /** How soon the screen looks again for a command that had to wait for it. */
        private const val SCREEN_COMMAND_POLL_MS = 250L
        private const val STATE_CURRENT_CONVERSATION = "state_current_conversation"
        // Process-local handoff for trusted locale restarts (never read from external Intents).
        private val pendingLocaleRestoreConversationId =
            java.util.concurrent.atomic.AtomicReference<String?>(null)
        private const val KEY_IMAGE_PROMPTS = "recent_image_prompts"
        private const val MAX_IMAGE_PROMPTS = 10
    }
}
