package org.agentos.assistant

import android.app.Activity
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedDispatcher
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

/** The host may omit the hint. Never coerce strings, fractions or out-of-range numbers. */
internal fun mirrorFrameIntervalMs(status: JSONObject): Long {
    val value = status.opt("mirrorIntervalMs")
    return when (value) {
        is Int -> value.toLong()
        is Long -> value
        else -> null
    }?.takeIf { it in 80L..200L } ?: 200L
}

/** Read-only by default. Managed input is mediated by the broker's exact screen lease. */
class MirrorActivity : Activity() {
    private enum class Connection { CONNECTING, WAITING_FOR_FRAME, CONNECTED, INTERRUPTED, LEASE_GONE }
    private class LeaseGone : IOException()

    private companion object {
        const val OWNER_FRESHNESS_MS = 3000L
    }

    private lateinit var workspace: WorkspaceUi
    private val main = Handler(Looper.getMainLooper())
    private val commands = Executors.newSingleThreadExecutor()
    private lateinit var preview: ImageView
    private lateinit var state: TextView
    private lateinit var details: TextView
    private lateinit var note: TextView
    private var control: Button? = null
    private var stop: Button? = null
    private lateinit var appIcon: ImageView
    private lateinit var edit: ImageButton
    private lateinit var minimize: ImageButton
    private lateinit var exitPreview: Button
    private lateinit var backInApp: ImageButton
    private lateinit var activityToggle: ImageButton
    private lateinit var statusDot: View
    private var requirement: WorkspaceRequirementView? = null
    private var resumeRequest: WorkspaceExecutionRequest? = null
    private var activityRepository: AgentRepository? = null
    private lateinit var activityRows: LinearLayout
    private lateinit var stepRows: LinearLayout
    private lateinit var stepsFrame: FrameLayout
    private lateinit var activityContent: View
    private var activityOpen = false
    private var activityLoading = false
    private var editingRequirement = false
    private var minimizePending = false
    private var resumeUnknown = false
    private var resumeFailed = false
    private var currentScreen: JSONObject? = null
    private var currentPackage = ""
    private val activityPoll = Runnable { loadActivity() }
    private val expireResumeNotice = Runnable { showNote("") }
    private val expireStopLease = Runnable { controls() }
    private var activitySignature = ""
    private var expansion: ConversationExpansion? = null
    @Volatile private var resumed = false
    @Volatile private var userControl = false
    @Volatile private var connection = Connection.CONNECTING
    private var inputPending = false
    @Volatile private var frames: LocalSocket? = null
    @Volatile private var watchGeneration = 0
    @Volatile private var ownerCheckedAt = 0L
    @Volatile private var controlGeneration = 0L
    @Volatile private var controlRevision = -1L
    private var lastObservedControlRevision = -1L
    private var lease: JSONObject? = null
    @Volatile private var allocationId: String? = null
    private var admittedThread: String? = null
    private var returnedToConversation = false
    private var suppressWorkspaceReturn = false
    @Volatile private var width = 720
    @Volatile private var height = 1280
    private var downX = 0f
    private var downY = 0f
    private var downAt = 0L
    private var downControlRevision = -1L
    private var downControlGeneration = 0L
    private var tracking = false
    private var changing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        WorkspaceUi.applySystemTheme(this)
        super.onCreate(savedInstanceState)
        workspace = WorkspaceUi(this)
        WorkspaceFloatService.hide(this)
        onBackInvokedDispatcher.registerOnBackInvokedCallback(
            OnBackInvokedDispatcher.PRIORITY_DEFAULT, ::returnToConversation
        )
        try {
            val source = intent
            if (source.hasExtra("threadId") || source.hasExtra("screenKey") || source.hasExtra("generation")) {
                lease = readLease(source)
            }
        } catch (_: Exception) {
            finish()
            return
        }
        allocationId = savedInstanceState?.getString("allocationId") ?: intent.getStringExtra("allocationId")
        if (savedInstanceState?.getBoolean("admittedPreview") == true) admittedThread = lease?.getString("threadId")
        if (savedInstanceState?.getBoolean("releasedPreview") == true) transitionConnection(Connection.LEASE_GONE)
        buildLayout()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("admittedPreview", admittedThread != null)
        outState.putBoolean("releasedPreview", connection == Connection.LEASE_GONE)
        outState.putString("allocationId", allocationId)
        super.onSaveInstanceState(outState)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        try {
            val next = readLease(intent)
            minimizePending = false
            WorkspaceFloatService.hide(this)
            val nextAllocation = intent.getStringExtra("allocationId")
            if (WorkspaceUi.same(lease, next) && allocationId == nextAllocation && connection != Connection.LEASE_GONE) {
                setIntent(intent)
                minimize.contentDescription = getString(exitLabel())
                if (connection == Connection.CONNECTED) requirement?.start()
                controls()
            } else {
                // Readers and input gates stay bound to one lease for the Activity's lifetime.
                val fresh = Intent(this, MirrorActivity::class.java)
                intent.extras?.let { fresh.putExtras(it) }
                startActivity(fresh)
                suppressWorkspaceReturn = true
                finish()
            }
        } catch (_: Exception) {
            showNote(getString(R.string.workspace_interaction_changed))
        }
    }

    private fun readLease(source: Intent): JSONObject = WorkspaceCommands.request(
        "workspaces/preview",
        JSONObject().put("threadId", source.getStringExtra("threadId"))
            .put("screenKey", source.getStringExtra("screenKey"))
            .put("generation", source.getStringExtra("generation"))
    )

    @Deprecated("Uses the platform back dispatcher")
    override fun onBackPressed() = returnToConversation()

    private fun returnsHome(): Boolean = intent?.getBooleanExtra(AgentFrontendLauncher.RETURN_WORKSPACE_HOME, false) == true

    private fun exitLabel(): Int = if (returnsHome()) R.string.workspace_back else R.string.workspace_interaction_minimize

    override fun finish() {
        // Home launches restore its saved page even if the preview closes before admission.
        // Replacing a lease must not bring Home over the newly opened viewer.
        if (returnsHome() && !suppressWorkspaceReturn && !returnedToConversation) {
            returnedToConversation = true
            AgentFrontendLauncher.returnToWorkspaceHome(this)
        }
        super.finish()
    }

    private fun returnToConversation() {
        if (isFinishing || isDestroyed || returnedToConversation) return
        val thread = admittedThread
        val opened = when {
            returnsHome() -> AgentFrontendLauncher.returnToWorkspaceHome(this)
            thread != null -> AgentFrontendLauncher.openThread(this, thread)
            else -> true
        }
        if (!opened) {
            Toast.makeText(this, R.string.workspace_unavailable_copy, Toast.LENGTH_LONG).show()
            if (connection == Connection.CONNECTED) return
        }
        returnedToConversation = true
        finish()
    }

    private fun buildLayout() {
        window.setDecorFitsSystemWindows(false)
        window.statusBarColor = color(R.color.workspace_viewer_background)
        window.navigationBarColor = color(R.color.workspace_viewer_background)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING)
        val root = column()
        root.setBackgroundColor(color(R.color.workspace_viewer_background))
        root.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            requirement?.setAvailableHeight(bottom - top - root.paddingTop - root.paddingBottom)
        }
        root.setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val keyboard = insets.getInsets(WindowInsets.Type.ime()).bottom
            val resized = root.paddingBottom != maxOf(bars.bottom, keyboard)
            root.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, keyboard))
            requirement?.setAvailableHeight(root.height - root.paddingTop - root.paddingBottom)
            if (resized && keyboard > bars.bottom) root.post {
                val focused = root.findFocus()
                if (focused is EditText) {
                    val bounds = Rect()
                    focused.getDrawingRect(bounds)
                    focused.requestRectangleOnScreen(bounds, true)
                }
            }
            insets
        }
        setContentView(root)
        root.requestApplyInsets()
        val header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(8), dp(8), dp(8))
        }
        appIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_tako_mark)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        header.addView(appIcon, LinearLayout.LayoutParams(dp(32), dp(32)))
        val labels = column()
        details = text(getString(R.string.workspace_interaction_title), ChatDesign.Role.CONTEXT).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        state = text(getString(R.string.workspace_connecting), ChatDesign.Role.META_MEDIUM).apply {
            maxLines = 2
            setTextColor(color(R.color.workspace_viewer_secondary))
        }
        val stateRow = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        statusDot = dot(R.color.workspace_viewer_secondary)
        stateRow.addView(statusDot, LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(6) })
        stateRow.addView(state, LinearLayout.LayoutParams(-1, -2))
        labels.addView(details)
        labels.addView(stateRow)
        header.addView(labels, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(8) })
        edit = icon(R.drawable.ic_taku_edit, R.string.workspace_interaction_edit) {
            setEditingRequirement(!editingRequirement)
        }
        header.addView(edit)
        minimize = icon(R.drawable.ic_taku_fullscreen_exit, exitLabel()) {
            if (returnsHome()) {
                returnToConversation()
                return@icon
            }
            if (connection != Connection.CONNECTED) return@icon
            minimizePending = WorkspaceFloatService.show(this, currentScreen) {
                if (minimizePending && connection == Connection.CONNECTED && !isFinishing && !isDestroyed) {
                    minimizePending = false
                    finish()
                }
            }
            if (!minimizePending) showNote(getString(R.string.workspace_interaction_float_unavailable))
        }
        header.addView(minimize)
        root.addView(header, LinearLayout.LayoutParams(-1, -2))
        exitPreview = button(getString(R.string.workspace_interaction_close), R.drawable.ic_taku_arrow_left, ::returnToConversation)
        root.addView(exitPreview, LinearLayout.LayoutParams(-1, -2).apply {
            marginStart = dp(16)
            marginEnd = dp(16)
            bottomMargin = dp(8)
        })
        val frame = FrameLayout(this).apply {
            background = surface(R.color.workspace_viewer_control, 16)
            clipToOutline = true
        }
        preview = ImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = getString(R.string.workspace_preview_description)
            setOnTouchListener { _, event -> gesture(event) }
        }
        frame.addView(preview, FrameLayout.LayoutParams(-1, -1))
        backInApp = icon(R.drawable.ic_taku_arrow_left, R.string.workspace_screen_back) {
            try { input(JSONObject().put("type", "key").put("keyCode", 4)) }
            catch (_: Exception) { showNote(getString(R.string.workspace_input_failed)) }
        }.apply {
            background = surface(R.color.workspace_viewer_background, 6)
            visibility = View.GONE
        }
        frame.addView(backInApp, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.BOTTOM or Gravity.START).apply {
            setMargins(dp(8), dp(8), dp(8), dp(8))
        })
        val footer = column().apply { setPadding(dp(16), dp(8), dp(16), dp(12)) }
        root.addView(WorkspaceFocusScrollView(this, frame, footer), LinearLayout.LayoutParams(-1, 0, 1f))
        stepsFrame = FrameLayout(this).apply { minimumHeight = dp(48); visibility = View.GONE }
        stepRows = column().apply { setPadding(0, 0, dp(48), 0) }
        stepsFrame.addView(stepRows, FrameLayout.LayoutParams(-1, -2))
        activityToggle = icon(R.drawable.ic_taku_chevron_down, R.string.chat_expand_activity) {
            activityOpen = !activityOpen
            expansion?.toggle("workspace/details")
            activityContent.visibility = if (activityOpen) View.VISIBLE else View.GONE
            activityToggle.rotation = if (activityOpen) 0f else -90f
            activityToggle.contentDescription = getString(if (activityOpen) R.string.chat_collapse_activity else R.string.chat_expand_activity)
        }.apply { rotation = -90f }
        stepsFrame.addView(activityToggle, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.END or Gravity.CENTER_VERTICAL))
        footer.addView(stepsFrame, LinearLayout.LayoutParams(-1, -2))
        activityRows = column()
        activityContent = activityRows
        activityContent.visibility = View.GONE
        footer.addView(activityContent, LinearLayout.LayoutParams(-1, -2))
        note = text("", ChatDesign.Role.META).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            visibility = View.GONE
        }
        footer.addView(note)
        val origin = lease
        if (origin == null) {
            renderConnection()
            return
        }
        activityRepository = AgentRepository(this)
        expansion = ConversationExpansion(getSharedPreferences("agent-settings", 0), origin.optString("threadId"))
        activityOpen = expansion!!.contains("workspace/details")
        activityToggle.rotation = if (activityOpen) 0f else -90f
        activityToggle.contentDescription = getString(if (activityOpen) R.string.chat_collapse_activity else R.string.chat_expand_activity)
        if (connection == Connection.LEASE_GONE) {
            renderConnection()
            return
        }
        val transport = WorkspaceExecutionRequest.Transport { request, callback ->
            if (request.optString("action") == "executionStatus" || connection == Connection.CONNECTED) {
                NativeClient.async(request, callback)
            } else {
                callback.failed("SCREEN_GENERATION_CHANGED")
            }
        }
        resumeRequest = WorkspaceExecutionRequest(this, origin, "returnAndResume", ::resumeReceipt, transport)
        val requirementView = WorkspaceRequirementView(this, origin, transport)
        requirement = requirementView
        requirementView.visibility = View.GONE
        requirementView.setOnAttentionRequired { setEditingRequirement(true, false) }
        footer.addView(requirementView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8); bottomMargin = dp(8) })
        val stack = resources.configuration.fontScale > 1.3f
        val actions = LinearLayout(this).apply {
            isBaselineAligned = false
            orientation = if (stack) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
        }
        control = button(getString(R.string.workspace_interaction_take_over), R.drawable.ic_taku_hand) {
            when {
                canCheckResume() -> resumeRequest?.refresh()
                connection != Connection.CONNECTED -> Unit
                returnNeeded() -> resumeRequest?.submit("")
                else -> change("takeControl")
            }
        }
        stop = button(getString(R.string.workspace_interaction_stop), R.drawable.ic_taku_stop) {
            change(if (currentScreen?.optString("controlOwner") == "user") "release" else "pause")
        }
        actions.addView(control, LinearLayout.LayoutParams(if (stack) -1 else 0, if (stack) -2 else -1, if (stack) 0f else 1f))
        actions.addView(stop, LinearLayout.LayoutParams(if (stack) -1 else 0, if (stack) -2 else -1, if (stack) 0f else 1f).apply {
            if (stack) topMargin = dp(8) else marginStart = dp(8)
        })
        footer.addView(actions, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        renderConnection()
    }

    private fun setEditingRequirement(value: Boolean, focusInput: Boolean = value) {
        if (value && (connection != Connection.CONNECTED || WorkspaceUi.reviewPending(currentScreen))) return
        val view = requirement ?: return
        editingRequirement = value
        view.visibility = if (value) View.VISIBLE else View.GONE
        edit.setImageResource(if (value) R.drawable.ic_taku_check else R.drawable.ic_taku_edit)
        edit.contentDescription = getString(if (value) R.string.workspace_interaction_done_editing else R.string.workspace_interaction_edit)
        if (value) {
            if (focusInput) { view.start(); view.focusInput() }
        } else {
            view.findFocus()?.clearFocus()
            getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(view.windowToken, 0)
        }
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    private fun dp(value: Int) = Math.round(value * resources.displayMetrics.density)
    private fun color(resource: Int) = getColor(resource)
    private fun text(value: String, role: ChatDesign.Role) = TextView(this).apply {
        text = value
        setTextColor(color(R.color.workspace_viewer_foreground))
        includeFontPadding = false
        ChatDesign.text(this, role)
    }
    private fun icon(resource: Int, label: Int, action: () -> Unit) = ImageButton(this).apply {
        setImageResource(resource)
        setColorFilter(color(R.color.workspace_viewer_foreground))
        contentDescription = getString(label)
        setBackgroundColor(Color.TRANSPARENT)
        setPadding(dp(14), dp(14), dp(14), dp(14))
        layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        setOnClickListener { action() }
    }
    private fun surface(resource: Int, radius: Int) = GradientDrawable().apply {
        setColor(color(resource))
        cornerRadius = dp(radius).toFloat()
    }
    private fun dot(resource: Int) = View(this).apply {
        background = surface(resource, 999)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private fun buttonIcon(view: Button, icon: Int) {
        if (view.tag == icon) return
        view.tag = icon
        val drawable = ChatDesign.icon(this, icon, color(R.color.workspace_viewer_foreground))
        drawable?.setBounds(0, 0, dp(20), dp(20))
        view.setCompoundDrawablesRelative(drawable, null, null, null)
        view.compoundDrawablePadding = dp(4)
    }
    private fun button(label: String, icon: Int, action: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        stateListAnimator = null
        setTextColor(color(R.color.workspace_viewer_foreground))
        ChatDesign.text(this, ChatDesign.Role.BODY)
        background = surface(R.color.workspace_viewer_control, 6)
        minHeight = dp(48)
        minimumHeight = dp(48)
        minWidth = 0
        buttonIcon(this, icon)
        setPadding(dp(16), dp(12), dp(16), dp(12))
        setOnClickListener { action() }
    }

    private fun showNote(value: String) {
        if (!::note.isInitialized) return
        main.removeCallbacks(expireResumeNotice)
        note.text = value
        ChatDesign.text(note, ChatDesign.Role.META)
        note.visibility = if (value.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun returnNeeded(): Boolean = WorkspaceUi.returnNeeded(currentScreen)

    private fun resumeReceipt(record: JSONObject) {
        val status = record.optString("status")
        resumeUnknown = status == "unknown" || record.optBoolean("requiresReconciliation")
        resumeFailed = status == "failed" && !record.optBoolean("requiresReconciliation")
        if (WorkspaceExecutionRequest.unresolved(record)) {
            ++controlGeneration
            userControl = false
            controlRevision = -1
            cancelGesture()
        }
        when {
            status == "pending" -> showNote(getString(R.string.workspace_interaction_resuming))
            resumeUnknown -> showNote(getString(R.string.workspace_interaction_unknown))
            status == "failed" -> showNote(WorkspaceRequirementView.error(this, record.optString("error")))
            status == "accepted" -> {
                val remaining = WorkspaceRequirementView.acceptedNoticeRemaining(record, System.currentTimeMillis())
                showNote(if (remaining > 0) getString(R.string.workspace_interaction_resume_accepted) else "")
                if (remaining > 0) main.postDelayed(expireResumeNotice, remaining)
            }
        }
        controls()
    }

    private fun loadActivity() {
        val repository = activityRepository ?: return
        val origin = lease ?: return
        if (!resumed || activityLoading) return
        activityLoading = true
        val token = watchGeneration
        repository.snapshot(origin.optString("threadId"), object : AgentRepository.Callback<JSONObject> {
            override fun ready(snapshot: JSONObject) {
                if (!resumed || token != watchGeneration || isFinishing || isDestroyed) return
                activityLoading = false
                try {
                    snapshot.optJSONObject("thread")?.let { thread ->
                        var entries = ArrayList<AgentConversation.Entry>()
                        for (entry in AgentConversation.read(thread).entries) {
                            if (entry.kind == AgentConversation.Kind.TOOL && entry.type != "contextCompaction" &&
                                entry.type != "enteredReviewMode" && entry.type != "exitedReviewMode") entries.add(entry)
                        }
                        if (entries.size > 4) {
                            val chosen = HashSet<String>()
                            for (index in entries.lastIndex downTo 0) {
                                if (chosen.size >= 4) break
                                if (stepWorking(entries[index].item)) chosen.add(entries[index].key())
                            }
                            for (index in entries.lastIndex downTo 0) {
                                if (chosen.size >= 4) break
                                chosen.add(entries[index].key())
                            }
                            val visible = ArrayList<AgentConversation.Entry>()
                            for (entry in entries) if (entry.key() in chosen) visible.add(entry)
                            entries = visible
                        }
                        bindActivity(entries, snapshot.optJSONObject("native"))
                    }
                } catch (_: Exception) {
                    // Unavailable history cannot supply progress.
                }
                main.postDelayed(activityPoll, 2000)
            }
            override fun failed(message: String) {
                if (!resumed || token != watchGeneration || isFinishing || isDestroyed) return
                activityLoading = false
                main.postDelayed(activityPoll, 2000)
            }
        })
    }

    private fun bindActivity(entries: List<AgentConversation.Entry>, nativeState: JSONObject?) {
        val outputs = nativeState?.optJSONObject("outputs")
        val signature = buildString {
            for (entry in entries) append(entry.key()).append(entry.item.toString()).append(outputs?.optString(entry.id) ?: "")
        }
        if (signature == activitySignature) return
        activitySignature = signature
        stepsFrame.visibility = if (entries.isEmpty()) View.GONE else View.VISIBLE
        activityContent.visibility = if (activityOpen && entries.isNotEmpty()) View.VISIBLE else View.GONE
        stepRows.removeAllViews()
        activityRows.removeAllViews()
        val labels = WorkspaceUi.toolLabels(this)
        for ((index, entry) in entries.withIndex()) {
            var title = NativeToolPresentation.title(entry.item, labels)
            if (entry.type == "commandExecution") title = getString(R.string.workspace_interaction_task_step)
            if (title == entry.item.optString("tool") || title.contains("__") || title.contains("functions."))
                title = getString(R.string.workspace_interaction_app_step)
            val stepStatus = NativeToolPresentation.status(entry.item, labels)
            val row = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; setPadding(0, dp(4), 0, dp(4)) }
            row.addView(dot(stepColor(entry.item)), LinearLayout.LayoutParams(dp(8), dp(8)).apply { marginEnd = dp(6) })
            val label = text(title, ChatDesign.Role.META).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setTextColor(color(if (stepWorking(entry.item)) R.color.workspace_viewer_foreground else R.color.workspace_viewer_secondary))
            }
            row.addView(label, LinearLayout.LayoutParams(-1, -2))
            row.contentDescription = title + if (stepStatus.isEmpty()) "" else ". $stepStatus"
            stepRows.addView(row, LinearLayout.LayoutParams(-1, -2))
            if (index < entries.lastIndex) {
                val divider = View(this).apply { setBackgroundColor(color(R.color.workspace_viewer_border)) }
                stepRows.addView(divider, LinearLayout.LayoutParams(-1, dp(1)))
            }
            activityRows.addView(text(title + if (stepStatus.isEmpty()) "" else " · $stepStatus", ChatDesign.Role.META_MEDIUM).apply {
                setPadding(0, dp(8), 0, dp(4))
            })
            val value = NativeToolPresentation.details(entry.item, outputs?.optString(entry.id) ?: "", labels)
            if (value.isNotEmpty()) activityRows.addView(text(value, ChatDesign.Role.META).apply {
                setTextColor(color(R.color.workspace_viewer_secondary))
                setTextIsSelectable(true)
                setPadding(0, 0, 0, dp(8))
            })
        }
    }

    private fun stepWorking(item: JSONObject) = item.optString("status") == "inProgress" || item.optString("status") == "in_progress"
    private fun stepColor(item: JSONObject): Int {
        if (item.opt("success") == false || item.optString("status") == "failed" || item.optString("status") == "errored" ||
            item.optString("type") == "commandExecution" && item.has("exitCode") && !item.isNull("exitCode") && item.optInt("exitCode") != 0)
            return R.color.taku_status_error
        if (stepWorking(item)) return R.color.taku_status_attention
        if (item.optString("status") == "completed") return R.color.taku_status_success
        return R.color.taku_status_waiting
    }

    override fun onResume() {
        super.onResume()
        if (!::preview.isInitialized || isFinishing) return
        resumed = true
        val token = ++watchGeneration
        if (connection != Connection.LEASE_GONE) {
            resumeRequest?.start()
            requirement?.start()
        }
        loadActivity()
        if (connection != Connection.LEASE_GONE) Thread({ watch(token) }, "workspace-preview").start()
    }

    override fun onPause() {
        stopWatching()
        super.onPause()
    }

    private fun stopWatching() {
        resumed = false
        userControl = false
        transitionConnection(Connection.CONNECTING)
        ownerCheckedAt = 0
        changing = false
        inputPending = false
        controlRevision = -1
        cancelGesture()
        ++watchGeneration
        ++controlGeneration
        try { frames?.close() } catch (_: Exception) {}
        cancelMinimize()
        main.removeCallbacks(activityPoll)
        main.removeCallbacks(expireResumeNotice)
        main.removeCallbacks(expireStopLease)
        activityLoading = false
        resumeRequest?.stop()
        requirement?.stop()
        if (editingRequirement) setEditingRequirement(false)
        if (::preview.isInitialized && !isFinishing && !isDestroyed) {
            preview.setImageDrawable(null)
            renderConnection()
        }
    }

    override fun onDestroy() {
        stopWatching()
        commands.shutdownNow()
        activityRepository?.close()
        super.onDestroy()
    }

    private fun cancelMinimize() {
        if (!minimizePending) return
        minimizePending = false
        WorkspaceFloatService.hide(this)
    }

    private class Channel(name: String) : Closeable {
        val socket = LocalSocket()
        private val request: PrintWriter
        private val response: DataInputStream
        init {
            try {
                socket.connect(LocalSocketAddress("/data/local/agentos/runtime/sockets/$name", LocalSocketAddress.Namespace.FILESYSTEM))
                socket.soTimeout = 8000
                val uid = socket.peerCredentials.uid
                if (uid != 0 && uid != 1000 && uid != 2000) throw IOException("SCREEN_HOST_IDENTITY")
            } catch (failure: Exception) {
                try { socket.close() } catch (_: Exception) {}
                throw failure
            }
            request = PrintWriter(OutputStreamWriter(socket.outputStream, StandardCharsets.UTF_8), true)
            response = DataInputStream(socket.inputStream)
        }
        fun call(value: String): ByteArray {
            request.println(value)
            val size = response.readInt()
            if (size < 0 || size > 4_000_000) throw IOException("INVALID_FRAME_SIZE")
            return ByteArray(size).also { response.readFully(it) }
        }
        override fun close() = socket.close()
    }

    private fun verifyLease(): JSONObject? {
        val origin = lease ?: return null
        val entries = WorkspaceCommands.call(this, "workspaces/list", JSONObject().put("threadId", origin.getString("threadId")), Process.myUid())
            .getJSONArray("screens")
        for (index in 0 until entries.length()) {
            val current = entries.getJSONObject(index)
            if (WorkspaceUi.same(origin, current)) {
                val status = current.optString("status")
                if (!current.getBoolean("admitted")) throw LeaseGone()
                if (!WorkspaceUi.sameAllocation(origin, allocationId, current)) throw LeaseGone()
                if (allocationId == null) allocationId = current.optString("allocationId").ifEmpty { null }
                if (status == "unavailable" || status == "rebind_required" || status == "stale" || status == "disconnected")
                    throw IOException("SCREEN_REBIND_REQUIRED")
                return current
            }
        }
        throw LeaseGone()
    }

    private fun validateHost(channel: Channel, meta: JSONObject, binding: JSONObject?): Long {
        val peer = channel.socket.peerCredentials
        if (meta.getInt("uid") != peer.uid || meta.getInt("pid") != peer.pid || meta.getInt("displayId") <= 0)
            throw IOException("SCREEN_HOST_IDENTITY")
        if (binding != null) {
            val origin = lease ?: throw IOException("INVALID_SCREEN_LEASE")
            val key = origin.getString("screenKey")
            if (key != meta.getString("screenKey") || origin.getString("generation") != meta.getString("generation") ||
                binding.getInt("displayId") != meta.getInt("displayId") || "taku-mirror-$key" != meta.getString("mirrorSocket") ||
                "Taku-Independent-Screen-$key" != meta.getString("name")) throw IOException("SCREEN_GENERATION_CHANGED")
        } else if (meta.optString("screenKey") != "default" || meta.optString("mirrorSocket") != "taku-mirror")
            throw IOException("SCREEN_HOST_IDENTITY")
        val x = meta.getInt("width")
        val y = meta.getInt("height")
        if (x < 1 || y < 1 || x > 4096 || y > 4096) throw IOException("INVALID_SCREEN_SIZE")
        width = x
        height = y
        return mirrorFrameIntervalMs(meta)
    }

    private fun watching(token: Int): Boolean = resumed && token == watchGeneration && connection != Connection.LEASE_GONE

    private fun watch(token: Int) {
        val socketName = lease?.let { "taku-mirror-${it.getString("screenKey")}" } ?: "taku-mirror"
        val framePending = AtomicBoolean()
        while (watching(token)) {
            try {
                var binding = verifyLease()
                var checked = SystemClock.elapsedRealtime()
                if (!watching(token)) return
                Channel(socketName).use { channel ->
                    if (!watching(token)) return
                    frames = channel.socket
                    var intervalMs = validateHost(channel, JSONObject(String(channel.call("status"), StandardCharsets.UTF_8)), binding)
                    main.post {
                        if (watching(token) && !isFinishing && !isDestroyed) updateConnection(Connection.WAITING_FOR_FRAME)
                    }
                    owner(binding, token, checked)
                    while (watching(token)) {
                        if (SystemClock.elapsedRealtime() - checked > 1500) {
                            binding = verifyLease()
                            checked = SystemClock.elapsedRealtime()
                            intervalMs = validateHost(channel, JSONObject(String(channel.call("status"), StandardCharsets.UTF_8)), binding)
                            owner(binding, token, checked)
                        }
                        // A slow UI must not queue bitmaps or stall the lease checks above.
                        if (!framePending.get()) requestFrame(channel, token, framePending)
                        Thread.sleep(intervalMs)
                    }
                }
            } catch (_: LeaseGone) {
                if (transitionConnection(Connection.LEASE_GONE)) main.post {
                    if (!isDestroyed && !isFinishing) applyConnection()
                }
                return
            } catch (_: Exception) {
                main.post {
                    if (watching(token) && !isFinishing && !isDestroyed) updateConnection(Connection.INTERRUPTED)
                }
                try { Thread.sleep(1200) }
                catch (_: InterruptedException) { Thread.currentThread().interrupt(); break }
            } finally {
                if (token == watchGeneration) frames = null
            }
        }
    }

    private fun requestFrame(channel: Channel, token: Int, pending: AtomicBoolean) {
        val jpeg = channel.call("frame")
        if (jpeg.isEmpty()) return
        val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return
        pending.set(true)
        val posted = main.post {
            try {
                if (watching(token) && !isFinishing && !isDestroyed) {
                    preview.setImageBitmap(bitmap)
                    if (connection != Connection.CONNECTED) updateConnection(Connection.CONNECTED)
                } else bitmap.recycle()
            } finally {
                pending.set(false)
            }
        }
        if (!posted) {
            pending.set(false)
            bitmap.recycle()
        }
    }

    @Synchronized
    private fun transitionConnection(next: Connection): Boolean {
        if (connection == next || connection == Connection.LEASE_GONE) return false
        connection = next
        return true
    }

    private fun updateConnection(next: Connection) {
        if (transitionConnection(next)) applyConnection()
    }

    private fun applyConnection() {
        val next = connection
        if (next == Connection.INTERRUPTED || next == Connection.LEASE_GONE) {
            ++controlGeneration
            userControl = false
            controlRevision = -1
            cancelGesture()
            preview.setImageDrawable(null)
            cancelMinimize()
            if (editingRequirement) setEditingRequirement(false)
            requirement?.stop()
            resumeRequest?.stop()
            if (next == Connection.INTERRUPTED && resumed) {
                resumeRequest?.start()
                requirement?.start()
            }
            if (next == Connection.LEASE_GONE) {
                changing = false
                inputPending = false
                showNote("")
                main.removeCallbacks(expireStopLease)
                try { frames?.close() } catch (_: Exception) {}
            }
        } else if (next == Connection.CONNECTED) {
            requirement?.start()
            if (requirement?.needsAttention() == true) setEditingRequirement(true, false)
        }
        renderConnection()
    }

    private fun owner(current: JSONObject?, token: Int, checkedAt: Long = SystemClock.elapsedRealtime()) {
        val apply = Runnable {
            if (!watching(token) || isFinishing || isDestroyed) return@Runnable
            val revision = current?.optLong("controlRevision", -1) ?: -1
            if (changing || revision < lastObservedControlRevision) return@Runnable
            val owned = current != null && current.optString("controlOwner") == "user" && revision >= 0 && resumeRequest?.busy() != true
            if (revision != controlRevision || owned != userControl) { ++controlGeneration; cancelGesture() }
            lastObservedControlRevision = revision
            controlRevision = revision
            userControl = owned
            ownerCheckedAt = checkedAt
            main.removeCallbacks(expireStopLease)
            main.postDelayed(expireStopLease, (checkedAt + OWNER_FRESHNESS_MS + 1 - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
            currentScreen = current
            if (current != null && current.optBoolean("admitted") && WorkspaceUi.same(lease, current)) admittedThread = current.getString("threadId")
            details.text = if (current == null) getString(R.string.workspace_interaction_title)
                else getString(R.string.workspace_interaction_app, workspace.appLabel(current))
            ChatDesign.text(details, ChatDesign.Role.CONTEXT)
            if (current != null && current.optString("packageName") != currentPackage) {
                currentPackage = current.optString("packageName")
                try { appIcon.setImageDrawable(packageManager.getApplicationIcon(currentPackage)) }
                catch (_: Exception) { appIcon.setImageResource(R.drawable.ic_tako_mark) }
            }
            renderConnection()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) apply.run() else main.post(apply)
    }

    private fun fullStatus(screen: JSONObject): String {
        if (screen.optString("controlOwner") == "user") return workspace.status(screen)
        if (screen.optBoolean("resumeRequired") && !screen.optBoolean("canResume")) return getString(R.string.workspace_interaction_paused)
        return workspace.status(screen)
    }

    private fun renderConnection() {
        val screen = currentScreen
        val label = when (connection) {
            Connection.CONNECTING -> getString(R.string.workspace_connecting)
            Connection.WAITING_FOR_FRAME -> getString(R.string.workspace_waiting_frame)
            Connection.CONNECTED -> when {
                changing -> getString(R.string.workspace_action_pending)
                inputPending -> getString(R.string.workspace_input_pending)
                screen != null -> fullStatus(screen)
                else -> getString(R.string.workspace_view_only)
            }
            Connection.INTERRUPTED -> getString(R.string.workspace_interaction_reconnecting)
            Connection.LEASE_GONE -> getString(R.string.workspace_connection_lost)
        }
        if (state.text != label) {
            state.text = label
            ChatDesign.text(state, ChatDesign.Role.META_MEDIUM)
        }
        val dotColor = when (connection) {
            Connection.INTERRUPTED, Connection.LEASE_GONE -> R.color.taku_status_error
            Connection.CONNECTED -> screen?.let(::screenStatusColor) ?: R.color.workspace_viewer_secondary
            else -> R.color.workspace_viewer_secondary
        }
        (statusDot.background as GradientDrawable).setColor(color(dotColor))
        controls()
    }

    private fun screenStatusColor(screen: JSONObject): Int {
        val status = screen.optString("status")
        val owner = screen.optString("controlOwner")
        if (status == "unavailable" || status == "failed" || status == "disconnected") return R.color.taku_status_error
        if (owner == "paused" || owner == "user" || screen.optBoolean("resumeRequired")) return R.color.workspace_viewer_secondary
        return when {
            screen.optString("activeTurnId").isNotEmpty() || status == "running" || status == "working" ||
                screen.optBoolean("waitingForUser") -> R.color.taku_status_attention
            status == "ready" && owner != "stopping" -> R.color.taku_status_success
            else -> R.color.workspace_viewer_secondary
        }
    }

    private fun controls() {
        val connected = connection == Connection.CONNECTED
        val released = connection == Connection.LEASE_GONE
        val pending = resumeRequest?.busy() == true
        val review = WorkspaceUi.reviewPending(currentScreen)
        edit.setActionEnabled(connected && !changing && !review)
        if (review && editingRequirement) setEditingRequirement(false)
        edit.visibility = if (connected && lease != null) View.VISIBLE else View.GONE
        minimize.visibility = if (connected && lease != null) View.VISIBLE else View.GONE
        exitPreview.visibility = if (!connected || lease == null) View.VISIBLE else View.GONE
        exitPreview.setText(when {
            returnsHome() -> R.string.workspace_back
            admittedThread != null -> R.string.workspace_interaction_back_to_conversation
            else -> R.string.workspace_interaction_close
        })
        backInApp.visibility = if (connected && userControl) View.VISIBLE else View.GONE
        backInApp.setActionEnabled(connected && userControl && !changing && !pending && freshOwner())
        control?.apply {
            visibility = if (released) View.GONE else View.VISIBLE
            setText(controlLabel())
            ChatDesign.text(this, ChatDesign.Role.BODY)
            val icon = when {
                canCheckResume() -> R.drawable.ic_taku_refresh
                returnNeeded() -> R.drawable.ic_taku_play
                else -> R.drawable.ic_taku_hand
            }
            buttonIcon(this, icon)
            setActionEnabled(!changing && (canCheckResume() || connected && (review || !pending)))
        }
        stop?.apply {
            visibility = if (released) View.GONE else View.VISIBLE
            // An uncertain resume receipt cannot take away the user's exact-lease interrupt.
            setActionEnabled(!changing && freshStopLease())
        }
    }

    private fun View.setActionEnabled(enabled: Boolean) {
        isEnabled = enabled
        alpha = if (enabled) 1f else 0.45f
    }

    private fun canCheckResume() = resumeUnknown && connection != Connection.LEASE_GONE &&
        !WorkspaceUi.reviewPending(currentScreen)

    private fun freshOwner(): Boolean {
        val checkedAt = ownerCheckedAt
        return checkedAt > 0 && SystemClock.elapsedRealtime() - checkedAt <= OWNER_FRESHNESS_MS
    }

    private fun freshStopLease(): Boolean {
        val screen = currentScreen ?: return false
        return connection != Connection.LEASE_GONE && freshOwner() && screen.optBoolean("admitted") &&
            !screen.optBoolean("stopping") && screen.optLong("controlRevision", -1) >= 0
    }

    private fun controlLabel() = when {
        WorkspaceUi.reviewPending(currentScreen) -> R.string.workspace_interaction_take_over
        resumeUnknown -> R.string.workspace_interaction_check_status
        returnNeeded() -> if (resumeFailed) R.string.workspace_interaction_retry_continue else R.string.workspace_interaction_return_continue
        else -> R.string.workspace_interaction_take_over
    }

    private fun change(action: String) {
        val origin = lease ?: return
        val releasing = action == "release"
        val stopping = releasing || action == "pause"
        if (changing) return
        if (if (stopping) !freshStopLease() else connection != Connection.CONNECTED) {
            controls()
            return
        }
        val request = JSONObject(origin.toString()).put("allocationId", allocationId)
        if (stopping) request.put("controlRevision", currentScreen!!.getLong("controlRevision"))
        changing = true
        ++controlGeneration
        controlRevision = -1
        cancelGesture()
        userControl = false
        renderConnection()
        val token = watchGeneration
        val controlToken = controlGeneration
        NativeClient.io.execute {
            try {
                if (!watching(token)) return@execute
                val canDispatch = if (stopping) freshOwner()
                    else connection == Connection.CONNECTED && controlToken == controlGeneration
                val result = if (canDispatch) WorkspaceCommands.call(this, "workspaces/$action", request, Process.myUid()) else null
                main.post {
                    if (token != watchGeneration || isFinishing || isDestroyed) return@post
                    changing = false
                    if (releasing && result != null) {
                        updateConnection(Connection.LEASE_GONE)
                        returnToConversation()
                        return@post
                    }
                    val screen = result?.optJSONObject("screen")?.takeIf {
                        WorkspaceUi.sameAllocation(origin, allocationId, it) && it.optBoolean("admitted")
                    }
                    if (screen != null) owner(screen, token)
                    if (stopping && screen != null && screen.optString("controlOwner") == "paused" &&
                        screen.optString("activeTurnId").isEmpty() && !screen.optBoolean("stopping")) {
                        returnToConversation()
                    } else if (result != null) {
                        showNote(if (stopping) getString(R.string.workspace_interaction_stop_unconfirmed) else "")
                    }
                    renderConnection()
                }
            } catch (error: Exception) {
                main.post {
                    if (!watching(token) || isFinishing || isDestroyed) return@post
                    changing = false
                    userControl = false
                    cancelGesture()
                    showNote(workspace.error(error.message))
                    renderConnection()
                }
            }
        }
    }

    private fun gesture(event: MotionEvent): Boolean {
        if (connection != Connection.CONNECTED || !userControl || changing || !freshOwner()) {
            cancelGesture()
            return false
        }
        val scale = minOf(preview.width.toFloat() / width, preview.height.toFloat() / height)
        if (scale <= 0) return false
        val left = (preview.width - width * scale) / 2
        val top = (preview.height - height * scale) / 2
        val x = (event.x - left) / scale
        val y = (event.y - top) / scale
        if (event.actionMasked == MotionEvent.ACTION_CANCEL || x < 0 || y < 0 || x >= width || y >= height) {
            cancelGesture()
            return true
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            preview.parent.requestDisallowInterceptTouchEvent(true)
            tracking = true
            downX = x
            downY = y
            downAt = event.eventTime
            downControlRevision = controlRevision
            downControlGeneration = controlGeneration
            return true
        }
        if (event.actionMasked == MotionEvent.ACTION_UP && tracking) {
            cancelGesture()
            if (downControlRevision != controlRevision || downControlGeneration != controlGeneration) return true
            val duration = event.eventTime - downAt
            val distance = Math.hypot((x - downX).toDouble(), (y - downY).toDouble()).toFloat()
            try {
                val command = JSONObject()
                if (distance < 18 && duration < 500) command.put("type", "tap").put("x", Math.round(x)).put("y", Math.round(y))
                else command.put("type", "swipe").put("fromX", Math.round(downX)).put("fromY", Math.round(downY))
                    .put("toX", Math.round(x)).put("toY", Math.round(y)).put("durationMs", maxOf(150L, minOf(1200L, duration)))
                input(command, downControlRevision, downControlGeneration)
                preview.performClick()
            } catch (_: Exception) { showNote(getString(R.string.workspace_input_failed)) }
        }
        return true
    }

    private fun cancelGesture() {
        tracking = false
        if (::preview.isInitialized) preview.parent?.requestDisallowInterceptTouchEvent(false)
    }

    private fun input(input: JSONObject, revision: Long = controlRevision, controlToken: Long = controlGeneration) {
        val origin = lease ?: return
        if (!resumed || !userControl || revision < 0 || revision != controlRevision || controlToken != controlGeneration ||
            connection != Connection.CONNECTED || changing || inputPending || !freshOwner()) return
        val request = JSONObject().put("threadId", origin.getString("threadId")).put("screenKey", origin.getString("screenKey"))
            .put("generation", origin.getString("generation")).put("controlRevision", revision).put("input", input)
        val token = watchGeneration
        inputPending = true
        renderConnection()
        commands.execute {
            var failed = false
            try {
                if (!watching(token) || connection != Connection.CONNECTED || !userControl || revision != controlRevision ||
                    controlToken != controlGeneration || !freshOwner()) return@execute
                WorkspaceCommands.call(this, "workspaces/input", request, Process.myUid())
            } catch (_: Exception) {
                failed = true
            } finally {
                main.post {
                    if (!watching(token) || isFinishing || isDestroyed) return@post
                    inputPending = false
                    if (failed && controlToken == controlGeneration && revision == controlRevision) {
                        userControl = false
                        cancelGesture()
                        showNote(getString(R.string.workspace_input_failed))
                    }
                    renderConnection()
                }
            }
        }
    }
}
