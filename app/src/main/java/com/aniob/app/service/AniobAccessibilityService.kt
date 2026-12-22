package com.aniob.app.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.aniob.core.diff.AniobScreenDiff
import com.aniob.core.domain.*
import com.aniob.core.verifier.TapEvidence
import com.aniob.core.perception.AniobScreenCaptureSource
import com.aniob.core.perception.AniobFusedIndex
import com.aniob.core.perception.AniobPerceptionTier
import com.aniob.core.perception.CompactNode
import com.aniob.core.perception.ObserveSnapshot
import com.aniob.core.perception.ObserveTreeCompactor
import android.view.accessibility.AccessibilityWindowInfo

import com.aniob.core.execution.AniobActionExecutor
import com.aniob.core.execution.DispatchCommand
import com.aniob.core.grounding.AniobGroundingResolver
import com.aniob.core.optimizer.AniobTokenOptimizer
import com.aniob.core.perception.ActionTargetResolver
import com.aniob.core.perception.FieldFocusPolicy
import com.aniob.core.perception.TextCommitGuard
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

data class ScreenshotCaptureResult(
    val bitmap: android.graphics.Bitmap? = null,
    val timestampMs: Long = System.currentTimeMillis(),
    val status: ScreenshotStatus
)

enum class ScreenshotStatus {
    SUCCESS,
    UNSUPPORTED_API,
    FAILED,
    RETRY_EXHAUSTED
}

/**
 * High-performance Accessibility Service for Aniob UI Automation.
 * References ARTEMIS (https://github.com/google/artemis) & PrivateAgent (https://github.com/deepakraj-18/mobileappagent).
 */
class AniobAccessibilityService : AccessibilityService(), AniobScreenCaptureSource {

    companion object {
        private const val TAG = "AniobAccessibility"
        private const val MAX_IDLE_WAIT_MS = 1000L
        private const val IDLE_POLL_INTERVAL_MS = 50L

        /** Hard cap on references retained from one compact pass (prompt nodes are <= 60). */
        private const val MAX_COMPACT_REFS = 400

        /**
         * Focus-confirmation polling for text entry: checks run on this cadence and the commit
         * happens on the first check that sees the intended field focused — no fixed settle
         * delay, and no commit at all when focus is never confirmed (the cap below).
         */
        private const val FOCUS_POLL_MS = 25L

        /** Bounded wait for a field to confirm input focus before typing is refused. */
        private const val FOCUS_WAIT_CAP_MS = 1200L

        /** Bounded wait for an entry tap to produce a newly focused editor. */
        private const val ENTRY_FOCUS_WAIT_CAP_MS = 1500L

        /** Ancestor hops allowed when looking for the clickable owner of a grounded label. */
        private const val MAX_ANCESTOR_HOPS = 6

        /** Bounds on the scrollable-container walk used by the pre-observe scroll. */
        private const val SCROLL_SEARCH_DEPTH = 12
        private const val CONTAINER_SWIPE_TIMEOUT_MS = 1500L
        private const val CONTAINER_SWIPE_MIN_PX = 40
        private const val CONTAINER_SWIPE_MAX_FRACTION = 0.8

        /**
         * A swipe of about [dyPx] that stays inside [bounds]. Wide, short containers (carousels)
         * are swiped horizontally. Null when the container has no usable area.
         */
        internal fun containerSwipe(bounds: AniobRect, forward: Boolean, dyPx: Int): DispatchCommand.SwipeGesture? {
            if (bounds.isEmpty) return null
            val width = bounds.right - bounds.left
            val height = bounds.bottom - bounds.top
            val horizontal = width > height * 2
            val extent = if (horizontal) width else height
            val maxTravel = (extent * CONTAINER_SWIPE_MAX_FRACTION).toInt()
            if (maxTravel < CONTAINER_SWIPE_MIN_PX) return null
            val half = dyPx.coerceIn(CONTAINER_SWIPE_MIN_PX, maxTravel) / 2
            val cx = (bounds.left + bounds.right) / 2
            val cy = (bounds.top + bounds.bottom) / 2
            // Later content is revealed by moving the finger towards the start of the container.
            val from = if (forward) half else -half
            return if (horizontal) {
                DispatchCommand.SwipeGesture(cx + from, cy, cx - from, cy, 250L, "scroll inside container")
            } else {
                DispatchCommand.SwipeGesture(cx, cy + from, cx, cy - from, 250L, "scroll inside container")
            }
        }
        private const val SCROLL_SEARCH_NODES = 8

        /**
         * Research switch for the compact observe pipeline. Static so a task started before the
         * service connects still gets the right behaviour on the first capture.
         */
        @Volatile
        var fastObservationEnabled: Boolean = false
            private set

        /** Set once per task by the ViewModel from the active ablation mode. */
        fun setFastObservation(enabled: Boolean) {
            fastObservationEnabled = enabled
        }

        /**
         * Research ablation switch for the event-driven capture skip (waterfall level 1) (M-3).
         * Companion field so tasks started before service binds get the correct flag.
         */
        @Volatile
        private var researchFastDeltaVerifyEnabled: Boolean = false

        fun setResearchFastDeltaVerify(enabled: Boolean) {
            researchFastDeltaVerifyEnabled = enabled
        }

        private val XML_CONTROL_CHARS_REGEX = Regex("[^\\u0009\\u000A\\u000D\\u0020-\\uD7FF\\uE000-\\uFFFD]")
        var instance: AniobAccessibilityService? = null
            private set
        var isServiceConnected: Boolean = false
            private set
        var isTaskActive: Boolean = false

        /** Answer of the last device command dispatched through this service (replays, skills). */
        @Volatile
        var lastDeviceResult: com.aniob.app.device.DeviceControlResult? = null

        /**
         * Fired when the service is destroyed, carrying whether a task was still running.
         * UX-6 turns this into the "Aniob lost access" recovery surface. Zero-cost when unset.
         */
        @Volatile
        var onServiceLost: ((wasTaskActive: Boolean) -> Unit)? = null

        @Volatile
        var isRecordingDemo: Boolean = false
        private val demoRecordedEvents = mutableListOf<com.aniob.core.skills.RecordedDemoEvent>()

        fun startDemoRecording() {
            synchronized(demoRecordedEvents) {
                demoRecordedEvents.clear()
            }
            isRecordingDemo = true
        }

        fun stopDemoRecording(): List<com.aniob.core.skills.RecordedDemoEvent> {
            isRecordingDemo = false
            return synchronized(demoRecordedEvents) {
                demoRecordedEvents.toList()
            }
        }
    }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val spotlightOverlay by lazy { com.aniob.app.overlay.AniobSpotlightOverlay(this) }
    private var bridgeServer: com.aniob.app.bridge.AniobBridgeServer? = null
    private val serviceScope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO)
    @Volatile private var contentChangedSinceLastStep: Boolean = true
    @Volatile private var lastScreenState: AniobScreenState? = null

    /**
     * Per-stage durations (ms) of the most recent tracked dispatch — RESOLVE, NODE_ACTION,
     * GESTURE, FOCUS_READY, TEXT_COMMIT. Timings only: no typed values, field contents or
     * screen text ever enter this map. Read (and cleared) by the ViewModel after each dispatch
     * into the research telemetry's stage samples.
     */
    @Volatile private var lastStageTimings: Map<String, Long> = emptyMap()
    private val stageTimingLock = Any()

    private fun recordStageTiming(stage: String, startedUptimeMs: Long) {
        val elapsed = (SystemClock.uptimeMillis() - startedUptimeMs).coerceAtLeast(0L)
        synchronized(stageTimingLock) {
            lastStageTimings = lastStageTimings.toMutableMap().apply { put(stage, elapsed) }
        }
    }

    /** Stage timings of the last dispatch; clears the buffer so stages never leak across steps. */
    fun consumeLastActionTimings(): Map<String, Long> = synchronized(stageTimingLock) {
        val taken = lastStageTimings
        lastStageTimings = emptyMap()
        taken
    }

    /**
     * Class name of the last `TYPE_WINDOW_STATE_CHANGED` event, i.e. the activity or dialog that
     * owns the current window. Used only as the activity part of the structural screen hash; the
     * verification path keeps reading [AniobScreenState.activityName], which the platform capture
     * has never filled.
     */
    @Volatile private var lastWindowClassName: String = ""

    /** Monotonic window-event sequence recorded at the start of the previous capture (B-6). */
    @Volatile private var lastCapturedEventSeq: Long = -1L

    /**
     * Live node handles retained for the latest compact observation, keyed by prompt id.
     * Replaced (and the previous batch recycled) on every capture, so the map is always in step
     * with `lastScreenState`.
     */
    private val refLock = Any()
    private var latestNodeRefs: Map<Int, AccessibilityNodeInfo> = emptyMap()

    /** Serialises compact captures so one pass cannot recycle another pass's node handles. */
    private val compactCaptureLock = Any()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        isServiceConnected = true
        // Copy-paste flows: remember clipboard changes while this service is allowed to read them.
        com.aniob.app.device.AniobClipboardWatcher.start(this)
        notifySystemState()
        // Refresh the app registry off the main thread to avoid ANR on devices with hundreds of
        // apps. This is the *launchable* inventory (MAIN/LAUNCHER), hydrated at application start
        // by AniobAppBootstrap — never a getInstalledApplications() dump of packages that have no
        // launcher entry and therefore cannot be opened by the UI-automation loop.
        serviceScope.launch {
            try {
                val launchable = com.aniob.app.knowledge.AniobAppBootstrap.refresh(
                    this@AniobAccessibilityService,
                    force = com.aniob.core.knowledge.AniobAppRegistry.getInstance().isEmpty()
                )
                Log.i(TAG, "App registry ready: $launchable launchable apps")
            } catch (e: Exception) {
                Log.e(TAG, "App registry refresh failed", e)
            }
        }
        if (com.aniob.app.BuildConfig.DEBUG) {
            try {
                bridgeServer = com.aniob.app.bridge.AniobBridgeServer()
                bridgeServer?.start()
                Log.i(TAG, "AniobBridgeServer started on port 8765")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to start AniobBridgeServer", e)
            }
        }
        Log.i(TAG, "AniobAccessibilityService successfully connected and ready.")
    }

    /**
     * Monotonic count of window and input interaction events. The post-action verifier polls this cheap
     * counter every 50 ms and reads the node tree only when it moved, instead of walking the
     * tree on every tick.
     */
    private val windowEventCounter = java.util.concurrent.atomic.AtomicLong(0L)

    private val recentInteractionEvents = ArrayDeque<UiInteractionEvent>()

    private fun recordInteractionEvent(event: AccessibilityEvent, kind: UiInteractionEvent.Kind) {
        val source = event.source
        try {
            synchronized(recentInteractionEvents) {
                val sequence = windowEventCounter.incrementAndGet()
                if (source == null) return
                val rect = Rect().also(source::getBoundsInScreen)
                if (recentInteractionEvents.size == 16) recentInteractionEvents.removeFirst()
                recentInteractionEvents.addLast(UiInteractionEvent(kind, sequence, event.eventTime,
                    event.packageName?.toString().orEmpty(), source.className?.toString().orEmpty(),
                    source.viewIdResourceName.orEmpty(), AniobRect(rect.left, rect.top, rect.right, rect.bottom)))
            }
        } finally {
            source?.recycle()
        }
    }

    /** Monotonic counter for structural and input interaction events. */
    fun windowEventSequence(): Long = windowEventCounter.get()

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> recordInteractionEvent(event, UiInteractionEvent.Kind.CLICKED)
            AccessibilityEvent.TYPE_VIEW_FOCUSED -> recordInteractionEvent(event, UiInteractionEvent.Kind.FOCUSED)
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> windowEventCounter.incrementAndGet()
        }
        if (isRecordingDemo) {
            when (event.eventType) {
                AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                    val source = event.source
                    val pkg = event.packageName?.toString()
                    val text = (source?.text ?: event.text.firstOrNull())?.toString()
                    val desc = (source?.contentDescription ?: event.contentDescription)?.toString()
                    val resId = source?.viewIdResourceName
                    synchronized(demoRecordedEvents) {
                        demoRecordedEvents.add(
                            com.aniob.core.skills.RecordedDemoEvent(
                                actionType = "click",
                                resourceId = resId,
                                text = text,
                                contentDescription = desc,
                                packageName = pkg
                            )
                        )
                    }
                    source?.recycle()
                }
                AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> {
                    val source = event.source
                    val pkg = event.packageName?.toString()
                    val text = event.text.joinToString(" ")
                    val desc = source?.contentDescription?.toString()
                    val resId = source?.viewIdResourceName
                    if (text.isNotBlank()) {
                        synchronized(demoRecordedEvents) {
                            demoRecordedEvents.add(
                                com.aniob.core.skills.RecordedDemoEvent(
                                    actionType = "type_text",
                                    resourceId = resId,
                                    text = source?.text?.toString(),
                                    contentDescription = desc,
                                    inputText = text,
                                    packageName = pkg
                                )
                            )
                        }
                    }
                    source?.recycle()
                }
            }
        }

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            event.className?.toString()?.takeIf { it.isNotBlank() }?.let { lastWindowClassName = it }
        }

        if (!isTaskActive) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_VIEW_SCROLLED -> {
                contentChangedSinceLastStep = true
                com.aniob.core.policy.AniobWaitForIdle.onContentChanged(sourceClass = event.className, ignoreVisualNoise = researchFastDeltaVerifyEnabled)
            }
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "AniobAccessibilityService interrupted.")
    }

    override fun onDestroy() {
        super.onDestroy()
        recycleLatestRefs()
        com.aniob.app.device.AniobClipboardWatcher.stop()
        instance = null
        isServiceConnected = false
        // Accessibility access dies mid-task: surface the loss so UX-6's recovery flow can react.
        AniobAccessibilityService.onServiceLost?.invoke(AniobAccessibilityService.isTaskActive)
        AniobAccessibilityService.isTaskActive = false
        try {
            bridgeServer?.stop()
            bridgeServer = null
        } catch (e: Exception) {
            Log.w(TAG, "Failed to stop bridgeServer", e)
        }
        serviceScope.cancel()
        notifySystemState()
    }

    /** Pushes the new connection truth into the reactive system state (UX-0 §1). */
    private fun notifySystemState() {
        try {
            com.aniob.app.AniobApplication.instance.systemState.onAccessibilityChanged(isServiceConnected)
        } catch (_: Exception) {
            // Application not initialised in this process (e.g. isolated test); safe to skip.
        }
    }

    /**
     * Reflex 5: onTrimMemory releases transient caches immediately (zero LLM).
     * Drops the cached screen so the next capture is fresh, and lets the
     * ViewModel (which owns the LiteRT engine) know we are under memory pressure.
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_LOW) {
            lastScreenState = null
            recycleLatestRefs()
            contentChangedSinceLastStep = true
            Log.i(TAG, "onTrimMemory level=$level -> cleared cached screen state (reflex, no LLM)")
        }
    }

    /**
     * Plan-1 implementation: multi-window traversal, batched IPC, rich semantics,
     * visibility parity with bounds clipping, and hard caps (75 depth / 8000 nodes).
     */
    override fun captureScreen(includeInvisible: Boolean): AniobScreenState {
        // The compact pipeline runs only for the two fast ablation conditions; baseline keeps the
        // existing raw traversal so the comparison measures pruning, not a refactor.
        if (fastObservationEnabled) return captureCompactScreen()
        return captureLegacyScreen(includeInvisible)
    }

    private fun captureLegacyScreen(includeInvisible: Boolean): AniobScreenState {
        val captureUptimeMs = android.os.SystemClock.uptimeMillis()
        val seqAtCaptureStart = windowEventSequence()
        recycleLatestRefs()
        val rawNodes = mutableListOf<AniobNode>()
        var primaryPackage = currentForegroundPackage().orEmpty()
        val displayMetrics = resources.displayMetrics
        val screenBounds = AniobRect(0, 0, displayMetrics.widthPixels, displayMetrics.heightPixels)

        val windowList = try {
            windows
        } catch (_: Exception) {
            emptyList<AccessibilityWindowInfo>()
        }

        if (windowList.isNotEmpty()) {
            val appWindows = windowList.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            val targetWindows = if (appWindows.isNotEmpty()) {
                windowList.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION || it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            } else {
                windowList
            }

            for (w in targetWindows) {
                val root = w.root ?: continue
                if (primaryPackage.isEmpty() && root.packageName != null) {
                    primaryPackage = root.packageName.toString()
                }
                val winRect = Rect()
                w.getBoundsInScreen(winRect)
                val windowClip = AniobRect(winRect.left, winRect.top, winRect.right, winRect.bottom).intersect(screenBounds)
                traverseNodeBounded(
                    node = root,
                    list = rawNodes,
                    depth = 0,
                    clipBounds = windowClip,
                    includeInvisible = includeInvisible
                )
                root.recycle()
            }
        } else {
            val root = rootInActiveWindow
            if (root != null) {
                primaryPackage = root.packageName?.toString().orEmpty()
                traverseNodeBounded(
                    node = root,
                    list = rawNodes,
                    depth = 0,
                    clipBounds = screenBounds,
                    includeInvisible = includeInvisible
                )
                root.recycle()
            }
        }

        // Apply TokenOptimizer rule: Max 60 actionable nodes with Set-of-Mark tags
        val optimizedNodes = AniobTokenOptimizer.optimize(rawNodes)
        val fusedIndex = AniobFusedIndex(optimizedNodes)

        val seqNow = seqAtCaptureStart
        val hasCustomSurface = rawNodes.any {
            it.className.contains("WebView", ignoreCase = true) ||
                it.className.contains("SurfaceView", ignoreCase = true) ||
                it.className.contains("Canvas", ignoreCase = true)
        }
        val eventChanged = (lastCapturedEventSeq != -1L && seqNow != lastCapturedEventSeq) || hasCustomSurface
        lastCapturedEventSeq = seqNow

        val waterfall = AniobScreenDiff.evaluateWaterfall(
            hasAccessibilityContentChanged = eventChanged || !researchFastDeltaVerifyEnabled,
            currentNodes = optimizedNodes,
            previousScreen = lastScreenState
        )

        val structuralSignature = optimizedNodes.filter { it.isClickable || it.isEditable || it.isScrollable || it.isChecked }
            .joinToString("|") { "${it.className}#${it.viewId}" }
        val legacyScreenHash = com.aniob.core.diff.AniobScreenDiff.computeScreenHash64(
            primaryPackage,
            lastWindowClassName,
            structuralSignature
        )

        val screenState = AniobScreenState(
            packageName = primaryPackage,
            activityName = lastWindowClassName,
            nodes = optimizedNodes,
            fusedIndex = fusedIndex,
            perceptionTier = AniobPerceptionTier.FAST,
            treeHash = waterfall.treeHash,
            screenshotBase64 = null,
            changedRegion = waterfall.changedRegion,
            isEventDrivenSkip = waterfall.waterfallLevelUsed == 1,
            screenHash = legacyScreenHash,
            observationKind = "legacy",
            windowEventSeq = seqNow,
            hasImeWindow = hasInputMethodWindow(windowList),
            interactionEvents = synchronized(recentInteractionEvents) { recentInteractionEvents.toList() },
            interactionStartUptimeMs = captureUptimeMs
        )
        lastScreenState = screenState
        return screenState
    }

    fun captureCurrentScreenState(): AniobScreenState = captureScreen(includeInvisible = false)

    // ---------------------------------------------------------------------------------------------
    // Compact observation (the two fast research conditions)
    // ---------------------------------------------------------------------------------------------

    /**
     * One hierarchical pass -> pure-JVM prune/merge -> sequential ids -> structural hash, keeping
     * a live node reference per surviving id. No bitmap is taken here; the caller decides with
     * `ObserveCapturePolicy` whether pixels are actually needed for this step.
     */
    private fun captureCompactScreen(): AniobScreenState =
        synchronized(compactCaptureLock) { captureCompactScreenLocked() }

    private fun captureCompactScreenLocked(): AniobScreenState {
        val captureUptimeMs = android.os.SystemClock.uptimeMillis()
        val seqAtCaptureStart = windowEventSequence()
        recycleLatestRefs()
        val refs = ArrayList<AccessibilityNodeInfo>(64)
        val roots = ArrayList<ObserveSnapshot>(2)
        var primaryPackage = currentForegroundPackage().orEmpty()
        val displayMetrics = resources.displayMetrics
        val screenBounds = AniobRect(0, 0, displayMetrics.widthPixels, displayMetrics.heightPixels)

        val windowList = try {
            windows
        } catch (_: Exception) {
            emptyList<AccessibilityWindowInfo>()
        }

        val rootsToRead = ArrayList<Pair<AccessibilityNodeInfo, AniobRect>>(2)
        if (windowList.isNotEmpty()) {
            val appWindows = windowList.filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            val targetWindows = if (appWindows.isNotEmpty()) {
                windowList.filter {
                    it.type == AccessibilityWindowInfo.TYPE_APPLICATION ||
                        it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
                }
            } else {
                windowList
            }
            for (w in targetWindows) {
                val root = w.root ?: continue
                if (primaryPackage.isEmpty()) root.packageName?.toString()?.let { primaryPackage = it }
                val winRect = Rect()
                w.getBoundsInScreen(winRect)
                val clip = AniobRect(winRect.left, winRect.top, winRect.right, winRect.bottom)
                    .intersect(screenBounds)
                rootsToRead.add(root to clip)
            }
        } else {
            rootInActiveWindow?.let { root ->
                primaryPackage = root.packageName?.toString().orEmpty()
                rootsToRead.add(root to screenBounds)
            }
        }

        try {
            for ((root, clip) in rootsToRead) {
                val snapshot = collectSnapshot(root, 0, clip, refs)
                if (snapshot != null) {
                    roots.add(snapshot)
                    if (snapshot.platformIndex < 0) recycleQuietly(root)
                } else {
                    recycleQuietly(root)
                }
            }

            // Activity identity comes from the last window-state event: it makes the hash
            // discriminate between screens that share a package and a structure.
            val observation = ObserveTreeCompactor.compact(roots, primaryPackage, lastWindowClassName)
            val used = HashSet<Int>(observation.nodes.size * 2)
            val byId = HashMap<Int, AccessibilityNodeInfo>(observation.nodes.size * 2)
            for (node in observation.nodes) {
                used.add(node.platformIndex)
                refs.getOrNull(node.platformIndex)?.let { byId[node.id] = it }
            }
            refs.forEachIndexed { index, ref -> if (index !in used) recycleQuietly(ref) }
            synchronized(refLock) { latestNodeRefs = byId }

            Log.d(
                TAG,
                "compact observe: ${observation.nodes.size} nodes (merged ${observation.mergedNodeCount}) " +
                    "hash=${observation.screenHash}"
            )
            val nodes = observation.nodes.map { it.toAniobNode() }
            val seqNow = seqAtCaptureStart
            val hasCustomSurface = nodes.any {
                it.className.contains("WebView", ignoreCase = true) ||
                    it.className.contains("SurfaceView", ignoreCase = true) ||
                    it.className.contains("Canvas", ignoreCase = true)
            } || observation.labeledInteractiveCount < 3
            val eventChanged = (lastCapturedEventSeq != -1L && seqNow != lastCapturedEventSeq) || hasCustomSurface
            lastCapturedEventSeq = seqNow

            val waterfall = AniobScreenDiff.evaluateWaterfall(
                hasAccessibilityContentChanged = eventChanged || !researchFastDeltaVerifyEnabled,
                currentNodes = nodes,
                previousScreen = lastScreenState
            )

            val screenState = AniobScreenState(
                packageName = primaryPackage,
                activityName = lastWindowClassName,
                nodes = nodes,
                fusedIndex = AniobFusedIndex(nodes),
                perceptionTier = AniobPerceptionTier.FAST,
                treeHash = waterfall.treeHash,
                screenshotBase64 = null,
                changedRegion = waterfall.changedRegion,
                isEventDrivenSkip = waterfall.waterfallLevelUsed == 1,
                screenHash = observation.screenHash,
                observationKind = "compact",
                windowEventSeq = seqNow,
                hasImeWindow = hasInputMethodWindow(windowList),
                interactionEvents = synchronized(recentInteractionEvents) { recentInteractionEvents.toList() },
                interactionStartUptimeMs = captureUptimeMs
            )
            lastScreenState = screenState
            return screenState
        } catch (e: Exception) {
            // A half-finished pass must not leak platform references.
            refs.forEach(::recycleQuietly)
            synchronized(refLock) { latestNodeRefs = emptyMap() }
            Log.w(TAG, "Compact observation failed; falling back to the raw traversal", e)
            return captureLegacyScreen(includeInvisible = false)
        }
    }

    /**
     * Builds the platform-neutral snapshot for one node. Nodes that cannot be acted on and carry
     * no content are traversed but not retained, so the reference list stays small.
     */
    private fun collectSnapshot(
        node: AccessibilityNodeInfo,
        depth: Int,
        clipBounds: AniobRect,
        refs: MutableList<AccessibilityNodeInfo>
    ): ObserveSnapshot? {
        if (depth > 75 || refs.size >= MAX_COMPACT_REFS) return null
        if (!node.isVisibleToUser) return null

        val rect = Rect()
        node.getBoundsInScreen(rect)
        val bounds = AniobRect(rect.left, rect.top, rect.right, rect.bottom).intersect(clipBounds)
        val text = node.text?.toString().orEmpty().sanitizeForXml()
        val description = node.contentDescription?.toString().orEmpty().sanitizeForXml()
        val errorText = node.error?.toString().orEmpty().sanitizeForXml()
        val tooltip = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            node.tooltipText?.toString().orEmpty().sanitizeForXml()
        } else ""
        val paneTitle = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            node.paneTitle?.toString().orEmpty().sanitizeForXml()
        } else ""
        val isHeading = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) node.isHeading else false
        // Placeholder hint of an editable field (API 26+); part of the field's identity when the
        // platform exposes it, never fabricated when it does not.
        val hintText = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            node.hintText?.toString().orEmpty().sanitizeForXml()
        } else ""

        val interactive = node.isClickable || node.isCheckable || node.isEditable || node.isScrollable
        val keep = interactive || text.isNotBlank() || description.isNotBlank() ||
            errorText.isNotBlank() || tooltip.isNotBlank() || paneTitle.isNotBlank() || isHeading

        val nextClip = if (node.isScrollable) bounds else clipBounds
        val children = ArrayList<ObserveSnapshot>(node.childCount)
        for (i in 0 until node.childCount) {
            val child = if (Build.VERSION.SDK_INT >= 33) {
                node.getChild(i, AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_HYBRID) ?: node.getChild(i)
            } else {
                node.getChild(i)
            } ?: continue
            val snapshot = collectSnapshot(child, depth + 1, nextClip, refs)
            if (snapshot != null) {
                children.add(snapshot)
                if (snapshot.platformIndex < 0) recycleQuietly(child)
            } else {
                recycleQuietly(child)
            }
        }

        val platformIndex = if (keep) {
            refs.add(node)
            refs.size - 1
        } else {
            -1
        }

        return ObserveSnapshot(
            className = node.className?.toString().orEmpty(),
            viewId = node.viewIdResourceName.orEmpty(),
            text = text,
            contentDescription = description,
            bounds = bounds,
            isVisible = true,
            isClickable = node.isClickable,
            isCheckable = node.isCheckable,
            isChecked = node.isChecked,
            isEditable = node.isEditable,
            isFocused = hasInputFocus(node),
            isScrollable = node.isScrollable,
            isSelected = node.isSelected,
            isEnabled = node.isEnabled,
            isPassword = node.isPassword,
            isHeading = isHeading,
            errorText = errorText,
            paneTitle = paneTitle,
            tooltip = tooltip,
            platformIndex = platformIndex,
            children = children
        )
    }

    private fun CompactNode.toAniobNode(): AniobNode = AniobNode(
        id = id,
        className = className,
        // The merged label is what the model sees, so text search and grounding both use it.
        text = label,
        viewId = viewId,
        bounds = bounds,
        contentDescription = contentDescription,
        isClickable = isClickable,
        isEditable = isEditable,
        isScrollable = isScrollable,
        isSelected = isSelected,
        isChecked = isChecked,
        isEnabled = isEnabled,
        isPassword = isPassword,
        errorText = errorText,
        isHeading = isHeading,
        paneTitle = paneTitle,
        tooltip = tooltip,
        markup = markup,
        isFocused = isFocused,
        isCheckable = isCheckable,
        hintText = hintText,
        associatedLabel = associatedLabel,
        sectionLabel = sectionLabel
    )

    /**
     * Runs [action] on the retained node behind [nodeId].
     *
     * Only a node that can actually perform the action is used; anything else (no compact capture,
     * a recycled handle, a non-clickable label) returns false so the caller falls back to the
     * coordinate gesture.
     */
    /**
     * True when the actual tap point (or the node's centre when no point is given) is covered by
     * a window above the node's own window — including the input-method window, which is checked
     * regardless of list order. A node with only a sliver visible is occluded for tapping
     * purposes: some-visible is not tappable.
     */
    private fun isNodeOccluded(node: AccessibilityNodeInfo, tapPoint: Pair<Int, Int>? = null): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) return false
        val wins = try { windows } catch (_: IllegalStateException) { null } catch (_: SecurityException) { null } ?: return false
        val rect = Rect()
        node.getBoundsInScreen(rect)
        val px = tapPoint?.first ?: rect.centerX()
        val py = tapPoint?.second ?: rect.centerY()
        val nodeIndex = wins.indexOfFirst { it.id == node.windowId }
        for ((index, window) in wins.withIndex()) {
            if (window.id == node.windowId) continue
            val winRect = Rect()
            window.getBoundsInScreen(winRect)
            if (window.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                if (winRect.contains(px, py)) return true
                continue
            }
            val aboveNode = nodeIndex < 0 || index < nodeIndex
            if (!aboveNode) continue
            if (window.type == AccessibilityWindowInfo.TYPE_APPLICATION ||
                window.type == AccessibilityWindowInfo.TYPE_SYSTEM
            ) {
                if (winRect.contains(px, py)) return true
            }
        }
        return false
    }

    /** Bounds of the visible input-method window, or null when no keyboard is up. */
    private fun imeWindowRect(): AniobRect? {
        val wins = try { windows } catch (_: IllegalStateException) { null } catch (_: SecurityException) { null }
            ?: return null
        val ime = wins.firstOrNull { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } ?: return null
        val rect = Rect()
        ime.getBoundsInScreen(rect)
        if (rect.isEmpty) return null
        return AniobRect(rect.left, rect.top, rect.right, rect.bottom)
    }

    private enum class NodeActionOutcome { DONE, NOT_CAPABLE, PERFORM_FAILED, OCCLUDED, STALE }

    private fun performNodeAction(nodeId: Int?, action: Int): Boolean =
        performNodeActionDetailed(nodeId, action) == NodeActionOutcome.DONE

    /**
     * Runs [action] on the retained node behind [nodeId] and reports exactly what happened, so
     * the caller can decide whether a second (gesture) channel is safe:
     * - [NodeActionOutcome.DONE] — the action ran and was accepted;
     * - [NodeActionOutcome.NOT_CAPABLE] — nothing ran (no handle, or neither the node nor a
     *   bounded clickable ancestor can perform it): a gesture is the first actual act;
     * - [NodeActionOutcome.PERFORM_FAILED] — the action ran but was refused: it may have
     *   landed anyway, so a fallback must pass the outward/stateful gate;
     * - [NodeActionOutcome.OCCLUDED] — refused because the tap point is covered; nothing ran,
     *   but a gesture there would hit the covering window instead;
     * - [NodeActionOutcome.STALE] — the retained handle no longer refreshes.
     *
     * When the grounded node itself cannot act (a label inside a clickable parent), the nearest
     * capable ancestor within [MAX_ANCESTOR_HOPS] acts instead — unless it is a whole-screen
     * container, which is never a legitimate actor for a specific control.
     */
    private fun performNodeActionDetailed(nodeId: Int?, action: Int): NodeActionOutcome {
        if (nodeId == null) return NodeActionOutcome.NOT_CAPABLE
        val node = currentObservedNode(nodeId) ?: return NodeActionOutcome.STALE
        val fresh = try { node.refresh() } catch (_: IllegalStateException) { false }
        if (!fresh) return NodeActionOutcome.STALE
        if (!node.isEnabled || !node.isVisibleToUser) return NodeActionOutcome.NOT_CAPABLE

        val capable = when (action) {
            AccessibilityNodeInfo.ACTION_CLICK -> node.isClickable
            AccessibilityNodeInfo.ACTION_LONG_CLICK -> node.isLongClickable
            else -> true
        }
        if (capable && com.aniob.core.perception.ObserveDispatchPolicy.preferNodeAction(nodeId, true, node.isEnabled)) {
            if (isNodeOccluded(node)) {
                Log.w(TAG, "performNodeAction on nodeId=$nodeId aborted: tap point occluded (B-3)")
                return NodeActionOutcome.OCCLUDED
            }
            val started = SystemClock.uptimeMillis()
            val performed = try {
                node.performAction(action)
            } catch (e: RuntimeException) {
                Log.w(TAG, "performAction($action) on id=$nodeId failed: ${e.message}")
                false
            }
            recordStageTiming("NODE_ACTION", started)
            return if (performed) NodeActionOutcome.DONE else NodeActionOutcome.PERFORM_FAILED
        }
        if (action != AccessibilityNodeInfo.ACTION_CLICK &&
            action != AccessibilityNodeInfo.ACTION_LONG_CLICK
        ) {
            return NodeActionOutcome.NOT_CAPABLE
        }
        // Bounded ancestor traversal: the clickable owner of a grounded label acts for it.
        val obtained = ArrayList<AccessibilityNodeInfo>()
        var actor: AccessibilityNodeInfo? = null
        var current = try { node.parent } catch (_: IllegalStateException) { null }
        var hops = 0
        while (current != null && hops++ < MAX_ANCESTOR_HOPS) {
            obtained.add(current)
            val actorCapable = try {
                when (action) {
                    AccessibilityNodeInfo.ACTION_CLICK -> current.isClickable
                    else -> current.isLongClickable
                } && current.isEnabled && current.isVisibleToUser
            } catch (_: IllegalStateException) {
                false
            }
            if (actorCapable) {
                if (!isOversizedActor(current)) actor = current
                break
            }
            current = try { current.parent } catch (_: IllegalStateException) { null }
        }
        if (actor == null) {
            obtained.forEach(::recycleQuietly)
            return NodeActionOutcome.NOT_CAPABLE
        }
        if (isNodeOccluded(actor)) {
            Log.w(TAG, "performNodeAction on nodeId=$nodeId aborted: ancestor tap point occluded (B-3)")
            obtained.forEach(::recycleQuietly)
            return NodeActionOutcome.OCCLUDED
        }
        val started = SystemClock.uptimeMillis()
        val performed = try {
            actor.performAction(action)
        } catch (e: Exception) {
            Log.w(TAG, "performAction($action) on id=$nodeId failed: ${e.message}")
            false
        }
        recordStageTiming("NODE_ACTION", started)
        obtained.forEach(::recycleQuietly)
        return if (performed) NodeActionOutcome.DONE else NodeActionOutcome.PERFORM_FAILED
    }

    /** Whole-screen-ish containers are never the actor for a specific grounded control. */
    private fun isOversizedActor(node: AccessibilityNodeInfo): Boolean {
        val metrics = resources.displayMetrics
        val screenArea = metrics.widthPixels.toLong() * metrics.heightPixels.toLong()
        if (screenArea <= 0L) return false
        val rect = Rect()
        node.getBoundsInScreen(rect)
        val area = rect.width().toLong() * rect.height().toLong()
        return area > screenArea * 3 / 5
    }

    /** The live node behind the most recent compact id, when one was retained. */
    private fun currentObservedNode(id: Int): AccessibilityNodeInfo? =
        synchronized(refLock) { latestNodeRefs[id] }

    private fun recycleLatestRefs() {
        val previous = synchronized(refLock) {
            val current = latestNodeRefs
            latestNodeRefs = emptyMap()
            current
        }
        previous.values.forEach(::recycleQuietly)
    }

    private fun recycleQuietly(node: AccessibilityNodeInfo) {
        try {
            node.recycle()
        } catch (_: Exception) {
            // Already recycled or the platform no longer owns it; nothing to do.
        }
    }

    private fun traverseNodeBounded(
        node: AccessibilityNodeInfo,
        list: MutableList<AniobNode>,
        depth: Int,
        clipBounds: AniobRect,
        includeInvisible: Boolean,
        sectionLabel: String = ""
    ) {
        if (depth > 75 || list.size >= 8000) return

        val isVisible = node.isVisibleToUser
        if (!isVisible && !includeInvisible) return

        val rect = Rect()
        node.getBoundsInScreen(rect)
        val rawBounds = AniobRect(rect.left, rect.top, rect.right, rect.bottom)
        val clippedBounds = rawBounds.intersect(clipBounds)

        // Extract rich semantics (Plan-1.6)
        val errorText = node.error?.toString().orEmpty().sanitizeForXml()
        val tooltip = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) node.tooltipText?.toString().orEmpty().sanitizeForXml() else ""
        val paneTitle = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) node.paneTitle?.toString().orEmpty().sanitizeForXml() else ""
        val isHeading = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) node.isHeading else false

        val sanitizedText = node.text?.toString().orEmpty().sanitizeForXml()
        val sanitizedDesc = node.contentDescription?.toString().orEmpty().sanitizeForXml()
        val hintText = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            node.hintText?.toString().orEmpty().sanitizeForXml()
        } else ""

        val nextClip = if (node.isScrollable) clippedBounds else clipBounds

        val aniobNode = AniobNode(
            id = list.size + 1,
            className = node.className?.toString().orEmpty(),
            text = sanitizedText,
            contentDescription = sanitizedDesc,
            viewId = node.viewIdResourceName.orEmpty(),
            bounds = clippedBounds,
            isClickable = node.isClickable,
            isEditable = node.isEditable,
            isFocused = hasInputFocus(node),
            isScrollable = node.isScrollable,
            isSelected = node.isSelected,
            isChecked = node.isChecked,
            isEnabled = node.isEnabled,
            isVisibleToUser = isVisible,
            isCheckable = node.isCheckable,
            isPassword = node.isPassword,
            errorText = errorText,
            isHeading = isHeading,
            paneTitle = paneTitle,
            tooltip = tooltip,
            hintText = hintText,
            sectionLabel = sectionLabel
        )
        list.add(aniobNode)

        // A heading governs the siblings that follow it (and their subtrees) until the next one.
        var childSection = if (isHeading && sanitizedText.isNotBlank()) sanitizedText else sectionLabel
        for (i in 0 until node.childCount) {
            // Batched IPC hint: on API 33+ descendants can be prefetched
            val child = if (Build.VERSION.SDK_INT >= 33) {
                node.getChild(i, AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_HYBRID) ?: node.getChild(i)
            } else {
                node.getChild(i)
            } ?: continue
            val childIsHeading = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) child.isHeading else false
            val childText = child.text?.toString().orEmpty().sanitizeForXml()
            traverseNodeBounded(child, list, depth + 1, nextClip, includeInvisible, childSection)
            if (childIsHeading && childText.isNotBlank()) childSection = childText
            child.recycle()
        }
    }

    private fun String.sanitizeForXml(): String =
        replace(XML_CONTROL_CHARS_REGEX, "").trim()

    /**
     * Real screenshot capture on Android 30+ using AccessibilityService.takeScreenshot.
     * Guarded with a bounded retry (max 1 retry after 300ms).
     * HardwareBuffer is released promptly.
     */
    suspend fun captureScreenshotAsync(): ScreenshotCaptureResult {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return ScreenshotCaptureResult(status = ScreenshotStatus.UNSUPPORTED_API)
        }
        var result = takeScreenshotInternal()
        if (result.status != ScreenshotStatus.SUCCESS) {
            delay(300L)
            result = takeScreenshotInternal()
            if (result.status != ScreenshotStatus.SUCCESS) {
                return ScreenshotCaptureResult(status = ScreenshotStatus.RETRY_EXHAUSTED)
            }
        }
        return result
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.R)
    private suspend fun takeScreenshotInternal(): ScreenshotCaptureResult =
        suspendCancellableCoroutine { continuation ->
            val bgExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
            try {
                takeScreenshot(
                    android.view.Display.DEFAULT_DISPLAY,
                    bgExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            try {
                                val hardwareBuffer = screenshot.hardwareBuffer
                                val colorSpace = screenshot.colorSpace
                                val timestamp = screenshot.timestamp
                                val wrapped = android.graphics.Bitmap.wrapHardwareBuffer(hardwareBuffer, colorSpace)
                                val copy = try {
                                    if (wrapped != null) {
                                        val maxDim = maxOf(wrapped.width, wrapped.height)
                                        if (maxDim > 1120) {
                                            val scale = 1120f / maxDim
                                            val targetW = (wrapped.width * scale).toInt().coerceAtLeast(1)
                                            val targetH = (wrapped.height * scale).toInt().coerceAtLeast(1)
                                            val scaled = android.graphics.Bitmap.createScaledBitmap(wrapped, targetW, targetH, true)
                                            val softwareCopy = scaled.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                                            if (scaled != softwareCopy) scaled.recycle()
                                            softwareCopy
                                        } else {
                                            wrapped.copy(android.graphics.Bitmap.Config.ARGB_8888, false)
                                        }
                                    } else null
                                } catch (t: Throwable) {
                                    Log.e(TAG, "Screenshot copy/downscale failed (BL-2): ${t.message}")
                                    null
                                } finally {
                                    wrapped?.recycle()
                                    hardwareBuffer.close()
                                }
                                if (copy != null) {
                                    if (continuation.isActive) continuation.resume(ScreenshotCaptureResult(copy, timestamp, ScreenshotStatus.SUCCESS))
                                    else copy.recycle()
                                } else {
                                    if (continuation.isActive) continuation.resume(ScreenshotCaptureResult(status = ScreenshotStatus.FAILED))
                                }
                            } catch (t: Throwable) {
                                Log.e(TAG, "Screenshot callback error: ${t.message}")
                                if (continuation.isActive) continuation.resume(ScreenshotCaptureResult(status = ScreenshotStatus.FAILED))
                            } finally {
                                bgExecutor.shutdown()
                            }
                        }

                        override fun onFailure(errorCode: Int) {
                            Log.w(TAG, "takeScreenshot failed with code $errorCode")
                            try {
                                if (continuation.isActive) continuation.resume(ScreenshotCaptureResult(status = ScreenshotStatus.FAILED))
                            } finally {
                                bgExecutor.shutdown()
                            }
                        }
                    }
                )
            } catch (t: Throwable) {
                Log.w(TAG, "takeScreenshot threw exception: ${t.message}")
                bgExecutor.shutdown()
                if (continuation.isActive) continuation.resume(ScreenshotCaptureResult(status = ScreenshotStatus.FAILED))
            }
        }

    fun findScrollableNode(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        return findScrollableRecursive(root)
    }

    private fun findScrollableRecursive(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isScrollable) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val result = findScrollableRecursive(child)
            if (result != null) return result
            child.recycle()
        }
        return null
    }

    /**
     * Executes an atomic action via dispatchGesture, node actions, or a system intent.
     *
     * Two contracts hold on every call:
     * 1. Gesture-bearing actions are gated on UI quiescence first — a 300ms Android animation is
     *    long enough for a follow-up tap to land on stale coordinates or be swallowed entirely.
     * 2. The target is grounded against a **fresh** capture taken right here, never the cached
     *    planning screen. A miss calls back `false` and logs `grounding_miss`; we never fall back
     *    to a guessed coordinate.
     */
    fun executeAction(action: AniobAction, expectedTreeHash: String? = null, callback: (Boolean) -> Unit) =
        executeActionTracked(action, expectedTreeHash, callback = callback)

    internal fun executeActionTracked(
        action: AniobAction,
        expectedTreeHash: String?,
        onTapDispatch: (AniobScreenState, AniobNode) -> Unit = { _, _ -> },
        onTargetRejected: (DispatchCommand.NoOp) -> Unit = {},
        callback: (Boolean) -> Unit
    ) {
        gateOnUiQuiescence(action)

        val liveScreen = try {
            captureCurrentScreenState()
        } catch (_: Exception) {
            if (expectedTreeHash != null || action is AniobAction.Tap) {
                callback(false)
                return
            }
            lastScreenState
        } ?: AniobScreenState(packageName = currentForegroundPackage().orEmpty())

        // InputText is excluded from this early gate: planDispatch below is its single authority
        // (it resolves labels/containers/search entries to editors and surfaces field ambiguity
        // explicitly, outcomes this generic check would collapse into a plain grounding miss).
        if (action is AniobAction.Tap || (expectedTreeHash != null && action !is AniobAction.InputText)) {
            val target = action.semanticTarget()
            if (target != null && com.aniob.core.execution.AniobActionExecutor.resolveTarget(action, liveScreen) == null) {
                val rejection = if (action is AniobAction.Tap && TapEvidence.unavailableTarget(target, liveScreen) != null)
                    DispatchCommand.NoOp("target_unavailable: tap target is disabled or hidden")
                else DispatchCommand.groundingMiss(target)
                onTargetRejected(rejection)
                Log.w(TAG, rejection.reason)
                callback(false)
                return
            }
        }

        val displayMetrics = resources.displayMetrics
        val width = displayMetrics.widthPixels
        val height = displayMetrics.heightPixels

        val resolveStartedUptimeMs = SystemClock.uptimeMillis()
        val plannedCommand = AniobActionExecutor.planDispatch(action, liveScreen, width, height)
        recordStageTiming("RESOLVE", resolveStartedUptimeMs)
        when (val command = plannedCommand) {
            is DispatchCommand.TapAt -> {
                val target = command.nodeId?.let(liveScreen::findNodeById)
                if (target == null || !TapEvidence.isActionable(target, liveScreen)) {
                    onTargetRejected(DispatchCommand.NoOp("target_unavailable: tap target is not actionable"))
                    callback(false)
                    return
                }
                val retained = currentObservedNode(target.id)
                if (retained != null) {
                    val fresh = try { retained.refresh() } catch (_: IllegalStateException) { false }
                    val rejected = when {
                        !fresh -> DispatchCommand.groundingMiss((action as AniobAction.Tap).target)
                        !retained.isEnabled || !retained.isVisibleToUser ||
                            isNodeOccluded(retained, command.x to command.y) ->
                            DispatchCommand.NoOp("target_unavailable: tap target is disabled, hidden or occluded")
                        else -> null
                    }
                    if (rejected != null) {
                        onTargetRejected(rejected)
                        callback(false)
                        return
                    }
                }
                spotlightOverlay.flash(command.x.toFloat(), command.y.toFloat())
                // Node action first (a retained handle from the compact observation). The gesture
                // fallback is re-grounded against the current hierarchy and is refused whenever
                // the first channel may already have fired on an outward or toggle control —
                // a second tap there would duplicate or undo the action.
                onTapDispatch(liveScreen.copy(windowEventSeq = windowEventSequence(),
                    interactionStartUptimeMs = SystemClock.uptimeMillis()), target)
                when (performNodeActionDetailed(command.nodeId, AccessibilityNodeInfo.ACTION_CLICK)) {
                    NodeActionOutcome.DONE -> callback(true)
                    NodeActionOutcome.OCCLUDED -> {
                        onTargetRejected(DispatchCommand.NoOp("target_unavailable: tap point is occluded"))
                        callback(false)
                    }
                    NodeActionOutcome.NOT_CAPABLE, NodeActionOutcome.STALE ->
                        fallbackTap(command, liveScreen, target, onTapDispatch, callback)
                    NodeActionOutcome.PERFORM_FAILED -> {
                        val label = target.associatedLabel.ifBlank { target.text.ifBlank { target.contentDescription } }
                        if (target.isCheckable || AniobGroundingResolver.mayBeOutward(label, target.viewId)) {
                            Log.w(TAG, "tap node action refused on '${command.targetDescription}'; " +
                                "not repeating through a gesture (may already have fired)")
                            callback(false)
                        } else {
                            fallbackTap(command, liveScreen, target, onTapDispatch, callback)
                        }
                    }
                }
            }

            is DispatchCommand.LongPressAt -> {
                spotlightOverlay.flash(command.x.toFloat(), command.y.toFloat())
                when (performNodeActionDetailed(command.nodeId, AccessibilityNodeInfo.ACTION_LONG_CLICK)) {
                    NodeActionOutcome.DONE -> callback(true)
                    NodeActionOutcome.OCCLUDED -> callback(false)
                    NodeActionOutcome.NOT_CAPABLE, NodeActionOutcome.STALE ->
                        dispatchLongPress(command.x.toFloat(), command.y.toFloat(), command.durationMs, callback)
                    NodeActionOutcome.PERFORM_FAILED -> {
                        // Same no-duplicate rule as taps: a refused long-press may have landed.
                        val target = command.nodeId?.let(liveScreen::findNodeById)
                        val label = target?.associatedLabel?.ifBlank { target.text.ifBlank { target.contentDescription } }
                        if (target?.isCheckable == true || AniobGroundingResolver.mayBeOutward(label, target?.viewId)) {
                            callback(false)
                        } else {
                            dispatchLongPress(command.x.toFloat(), command.y.toFloat(), command.durationMs, callback)
                        }
                    }
                }
            }

            is DispatchCommand.SetText -> {
                val node = liveScreen.findNodeById(command.nodeId)
                if (node != null) {
                    spotlightOverlay.flash(Rect(node.bounds.left, node.bounds.top, node.bounds.right, node.bounds.bottom))
                }
                setTextOnNode(command, liveScreen, callback)
            }

            is DispatchCommand.SwipeGesture -> {
                spotlightOverlay.flash(command.startX.toFloat(), command.startY.toFloat())
                dispatchGesturePath(command, callback)
            }

            is DispatchCommand.SystemIntent -> handleSystemIntent(action, command, callback)

            is DispatchCommand.NoOp -> {
                onTargetRejected(command)
                Log.w(TAG, command.reason)
                callback(false)
            }
        }
    }

    /**
     * Sets text on the node behind [DispatchCommand.SetText.nodeId].
     *
     * Compact captures keep a live reference per prompt id, so the common path is a direct
     * `performAction(ACTION_SET_TEXT)` with no second tree walk. The bounds search stays as the
     * fallback for raw captures and for a reference that went away between capture and dispatch.
     */
    private fun setTextOnNode(
        command: DispatchCommand.SetText,
        liveScreen: AniobScreenState,
        callback: (Boolean) -> Unit
    ) {
        // A tap-to-focus entry (fake search bar): the node named here is not an editor. Tap it,
        // observe which editor actually gains focus, and type only into that editor.
        if (command.tapEntryNodeId != null) {
            applyEntryTapThenType(command, liveScreen, callback)
            return
        }
        val cached = if (fastObservationEnabled) currentObservedNode(command.nodeId) else null
        if (cached != null) {
            applySetText(cached, command, callback)
            return
        }

        val root = rootInActiveWindow ?: return callback(false)
        try {
            val targetNode = liveScreen.findNodeById(command.nodeId) ?: return callback(false)
            val bounds = Rect(
                targetNode.bounds.left, targetNode.bounds.top,
                targetNode.bounds.right, targetNode.bounds.bottom
            )
            val viewId = targetNode.viewId
            applySetTextFresh({ findFreshNode(viewId, bounds) }, targetNode, command, callback)
        } finally {
            recycleQuietly(root)
        }
    }

    private fun hasInputFocus(node: AccessibilityNodeInfo): Boolean =
        try { node.isFocused } catch (_: IllegalStateException) { false }

    private fun hasInputMethodWindow(windowList: List<AccessibilityWindowInfo>? = null): Boolean = try {
        (windowList ?: windows)?.any { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD } == true
    } catch (_: IllegalStateException) { false } catch (_: SecurityException) { false }

    /** Short side of the display in px, for same-field geometry tolerances. */
    private fun screenShortSidePx(): Int {
        val metrics = resources.displayMetrics
        val short = minOf(metrics.widthPixels, metrics.heightPixels)
        return if (short > 0) short else 1080
    }

    /** Lightweight core view of a live node, for identity comparisons (class/view-id/geometry). */
    private fun AccessibilityNodeInfo.toCoreNode(): AniobNode {
        val rect = Rect()
        // A recycled/dead node keeps the zero rect: identity checks then see degenerate
        // geometry and refuse the match, which is the safe outcome for a stale node.
        try { getBoundsInScreen(rect) } catch (_: RuntimeException) { }
        return AniobNode(
            id = -1,
            className = try { className?.toString().orEmpty() } catch (_: RuntimeException) { "" },
            viewId = try { viewIdResourceName.orEmpty() } catch (_: RuntimeException) { "" },
            bounds = AniobRect(rect.left, rect.top, rect.right, rect.bottom),
            isClickable = try { isClickable } catch (_: RuntimeException) { false },
            isEditable = try { isEditable } catch (_: RuntimeException) { false },
            isEnabled = try { isEnabled } catch (_: RuntimeException) { false },
            isVisibleToUser = try { isVisibleToUser } catch (_: RuntimeException) { false },
            isPassword = try { isPassword } catch (_: RuntimeException) { false },
            isFocused = hasInputFocus(this)
        )
    }

    private fun isUsableEditable(node: AccessibilityNodeInfo): Boolean = try {
        node.isEditable && node.isEnabled && node.isVisibleToUser
    } catch (_: RuntimeException) {
        false
    }

    /**
     * The editable node currently holding input focus, or null. Ownership passes to the caller.
     * Some containers hold focus while an editor child carries it, so the search descends a
     * bounded distance into the focused subtree (never a whole-screen scan).
     */
    private fun focusedEditableNode(): AccessibilityNodeInfo? {
        val root = try { rootInActiveWindow } catch (_: RuntimeException) { null } ?: return null
        try {
            val focused = try { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } catch (_: RuntimeException) { null }
                ?: return null
            if (isUsableEditable(focused)) return focused
            val found = findFocusedEditableDescendant(focused, depth = 0, budget = intArrayOf(40))
            recycleQuietly(focused)
            return found
        } finally {
            recycleQuietly(root)
        }
    }

    private fun findFocusedEditableDescendant(
        node: AccessibilityNodeInfo,
        depth: Int,
        budget: IntArray
    ): AccessibilityNodeInfo? {
        if (depth > 3) return null
        for (i in 0 until node.childCount) {
            if (budget[0]-- <= 0) return null
            val child = try { node.getChild(i) } catch (_: RuntimeException) { null } ?: continue
            if (isUsableEditable(child) && hasInputFocus(child)) return child
            val nested = findFocusedEditableDescendant(child, depth + 1, budget)
            if (nested != null) {
                recycleQuietly(child)
                return nested
            }
            recycleQuietly(child)
        }
        return null
    }

    /**
     * Commits [DispatchCommand.SetText] onto a retained field handle.
     *
     * The commit happens only after the intended field is observed holding input focus
     * ([FieldFocusPolicy] over identity-checked re-resolutions) — never merely because time
     * passed or a keyboard is visible: an IME can be up while a *different* field has focus,
     * and typing then would land in the wrong box. Unconfirmed focus by the cap, or focus
     * landing on another field, refuses the write and reports failure honestly.
     */
    private fun applySetText(
        node: AccessibilityNodeInfo,
        command: DispatchCommand.SetText,
        callback: (Boolean) -> Unit
    ) {
        if (!isUsableEditable(node)) {
            callback(false)
            return
        }
        awaitFocusThenCommit(node.toCoreNode(), node, ownsTarget = false, command, callback)
    }

    /**
     * Focus-confirm-then-commit loop for one text dispatch. [original] is the intended field's
     * identity; [target] is a live handle to it. The actual write goes to a freshly obtained
     * focused handle when the verdict is COMMIT, so a replaced editor is written only when it
     * re-identifies as the same field — never a neighbour. Exactly one write is attempted
     * ([TextCommitGuard]); uncertain delivery is reported, never retried through another path.
     */
    private fun awaitFocusThenCommit(
        original: AniobNode,
        target: AccessibilityNodeInfo,
        ownsTarget: Boolean,
        command: DispatchCommand.SetText,
        callback: (Boolean) -> Unit
    ) {
        val guard = TextCommitGuard()
        val startedAt = SystemClock.uptimeMillis()
        var finished = false
        fun finish(ok: Boolean) {
            if (finished) return
            finished = true
            if (ownsTarget) recycleQuietly(target)
            callback(ok)
        }
        fun commitOn(handle: AccessibilityNodeInfo) {
            recordStageTiming("FOCUS_READY", startedAt)
            val commitStarted = SystemClock.uptimeMillis()
            val ok = commitTextGuarded(handle, command, guard)
            recordStageTiming("TEXT_COMMIT", commitStarted)
            if (handle !== target) recycleQuietly(handle)
            finish(ok)
        }
        fun check() {
            val focusedHandle = focusedEditableNode()
            if (focusedHandle != null) {
                when (FieldFocusPolicy.decide(original, focusedHandle.toCoreNode(), screenShortSidePx())) {
                    FieldFocusPolicy.Verdict.COMMIT -> {
                        commitOn(focusedHandle)
                        return
                    }
                    FieldFocusPolicy.Verdict.ABORT_WRONG_FIELD -> {
                        Log.w(TAG, "focus landed on a different field; refusing to type on '${command.targetDescription}'")
                        recycleQuietly(focusedHandle)
                        finish(false)
                        return
                    }
                    FieldFocusPolicy.Verdict.WAIT, FieldFocusPolicy.Verdict.ABORT_LOST ->
                        recycleQuietly(focusedHandle)
                }
            }
            val targetFocused = try {
                target.refresh() && hasInputFocus(target)
            } catch (_: IllegalStateException) {
                false
            }
            if (targetFocused) {
                commitOn(target)
                return
            }
            if (SystemClock.uptimeMillis() - startedAt >= FOCUS_WAIT_CAP_MS) {
                Log.w(TAG, "input focus not confirmed on '${command.targetDescription}'; refusing to type (no write sent)")
                finish(false)
                return
            }
            mainHandler.postDelayed({ check() }, FOCUS_POLL_MS)
        }

        val alreadyFocused = try {
            target.refresh() && hasInputFocus(target)
        } catch (_: IllegalStateException) {
            false
        }
        if (alreadyFocused) {
            commitOn(target)
            return
        }
        focusField(target)
        check()
    }

    /**
     * Commits text on a node re-resolved inside the focus window; the handle is recycled here.
     *
     * The re-resolved node must still re-identify as the intended field ([expected]) — same
     * class/view-id, near-same geometry — and be a usable editor. A bounds-only match that now
     * names a different widget after a transition is refused, never typed into.
     */
    private fun applySetTextFresh(
        locate: () -> AccessibilityNodeInfo?,
        expected: AniobNode,
        command: DispatchCommand.SetText,
        callback: (Boolean) -> Unit
    ) {
        val probe = try { locate() } catch (_: Exception) { null }
        if (probe == null) {
            Log.w(TAG, "field vanished before the commit on '${command.targetDescription}'")
            callback(false)
            return
        }
        if (!isUsableEditable(probe) ||
            !ActionTargetResolver.sameField(expected, probe.toCoreNode(), screenShortSidePx())
        ) {
            Log.w(TAG, "re-resolved node is not the intended field on '${command.targetDescription}'; refusing to type")
            recycleQuietly(probe)
            callback(false)
            return
        }
        awaitFocusThenCommit(expected, probe, ownsTarget = true, command, callback)
    }

    /**
     * Tap-to-focus entry path: [DispatchCommand.SetText.tapEntryNodeId] names a tappable search
     * entry, not an editor. Tapping it is expected to open the real editor and focus it; text
     * is committed only to a newly focused, usable, non-protected editor in the expected app —
     * never to the entry node, never to a field that already had focus, never on a timeout.
     */
    private fun applyEntryTapThenType(
        command: DispatchCommand.SetText,
        liveScreen: AniobScreenState,
        callback: (Boolean) -> Unit
    ) {
        val entryNode = liveScreen.findNodeById(command.tapEntryNodeId ?: command.nodeId) ?: run {
            callback(false)
            return
        }
        val beforeHandle = focusedEditableNode()
        val beforeCore = beforeHandle?.toCoreNode()
        if (beforeHandle != null) recycleQuietly(beforeHandle)

        val retained = if (fastObservationEnabled) currentObservedNode(entryNode.id) else null
        val retainedFresh = retained?.let {
            try { it.refresh() } catch (_: IllegalStateException) { false }
        } == true
        val handle = if (retainedFresh) retained else findFreshNode(
            entryNode.viewId,
            Rect(entryNode.bounds.left, entryNode.bounds.top, entryNode.bounds.right, entryNode.bounds.bottom)
        )
        if (handle == null) {
            Log.w(TAG, "input entry vanished before its tap on '${command.targetDescription}'")
            callback(false)
            return
        }
        if (isNodeOccluded(handle)) {
            Log.w(TAG, "input entry is occluded on '${command.targetDescription}'; not tapping")
            if (!retainedFresh) recycleQuietly(handle)
            callback(false)
            return
        }
        val nodeActionOk = try {
            handle.isClickable && handle.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        } catch (_: RuntimeException) {
            false
        }
        if (!nodeActionOk) {
            val rect = Rect()
            handle.getBoundsInScreen(rect)
            if (!rect.isEmpty) {
                // Gesture tap on the entry; the focus loop below judges whether it worked.
                dispatchTap(rect.centerX().toFloat(), rect.centerY().toFloat()) { }
            }
        }
        if (!retainedFresh) recycleQuietly(handle)

        val startedAt = SystemClock.uptimeMillis()
        var finished = false
        fun finish(ok: Boolean) {
            if (finished) return
            finished = true
            callback(ok)
        }
        fun checkEntryFocus() {
            val hand = focusedEditableNode()
            if (hand != null) {
                val core = hand.toCoreNode()
                val isNew = beforeCore == null ||
                    !ActionTargetResolver.sameField(beforeCore, core, screenShortSidePx())
                val pkg = try { hand.packageName?.toString() } catch (_: RuntimeException) { null }
                val pkgOk = liveScreen.packageName.isBlank() || pkg == liveScreen.packageName
                when {
                    hand.isPassword -> {
                        Log.w(TAG, "entry tap focused a protected field; refusing to type")
                        recycleQuietly(hand)
                        finish(false)
                        return
                    }
                    isNew && isUsableEditable(hand) && pkgOk -> {
                        recordStageTiming("FOCUS_READY", startedAt)
                        val commitStarted = SystemClock.uptimeMillis()
                        val ok = commitTextGuarded(hand, command, TextCommitGuard())
                        recordStageTiming("TEXT_COMMIT", commitStarted)
                        recycleQuietly(hand)
                        finish(ok)
                        return
                    }
                    else -> recycleQuietly(hand)
                }
            }
            if (SystemClock.uptimeMillis() - startedAt >= ENTRY_FOCUS_WAIT_CAP_MS) {
                Log.w(TAG, "entry tap produced no newly focused editor on '${command.targetDescription}'; not typing")
                finish(false)
                return
            }
            mainHandler.postDelayed({ checkEntryFocus() }, FOCUS_POLL_MS)
        }
        checkEntryFocus()
    }

    /** Best-effort focus raise for [node]: ACTION_FOCUS, then a tap when that did not take. */
    private fun focusField(node: AccessibilityNodeInfo) {
        try {
            if (hasInputFocus(node)) return
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            try { node.refresh() } catch (_: IllegalStateException) { }
            if (!hasInputFocus(node)) {
                // Some fields only take focus from a real tap (omnibox-style widgets).
                val clicked = node.isClickable && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                if (!clicked) {
                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    if (!rect.isEmpty) {
                        dispatchTap(rect.centerX().toFloat(), rect.centerY().toFloat()) { }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "focus attempt failed: ${e.message}")
        }
    }

    /** Fresh handle for a field across a delay: view id first, bounds as the fallback. */
    private fun findFreshNode(viewId: String, bounds: Rect): AccessibilityNodeInfo? {
        val root = try { rootInActiveWindow } catch (_: Exception) { null } ?: return null
        return try {
            val byId = if (viewId.isNotBlank()) {
                root.findAccessibilityNodeInfosByViewId(viewId)?.firstOrNull()
            } else null
            byId ?: findAccessibilityNodeByBounds(
                root,
                AniobRect(bounds.left, bounds.top, bounds.right, bounds.bottom)
            )
        } catch (_: Exception) {
            null
        } finally {
            recycleQuietly(root)
        }
    }

    /**
     * The single guarded write for one text dispatch. Returns true only when the platform
     * accepted [DispatchCommand.SetText.text] AND the read-back (where safe to perform) agrees.
     * An unconfirmed delivery is marked uncertain on the [guard] and reported as failure — the
     * write is never repeated through the same or another path within this dispatch, because
     * the text may already have landed; the next observation judges the real state.
     */
    private fun commitTextGuarded(
        node: AccessibilityNodeInfo,
        command: DispatchCommand.SetText,
        guard: TextCommitGuard
    ): Boolean {
        if (!guard.tryBegin()) return false
        try {
            if (command.clearFirst && !node.isPassword) {
                val clearArgs = Bundle()
                clearArgs.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "")
                // Preparatory clear: the guarded write below is the commit under test, and the
                // read-back compares the end state, so a refused clear is not itself fatal.
                node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, clearArgs)
            }
            val arguments = Bundle()
            arguments.putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                command.text
            )
            val delivered = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
            if (!delivered) {
                guard.markUncertain()
                Log.w(TAG, "ACTION_SET_TEXT not confirmed on '${command.targetDescription}'; " +
                    "treating delivery as uncertain and not retrying")
                return false
            }
            guard.markDone()
            if (command.submit && !pressImeAction(node)) {
                // The text is in; only the submit could not be delivered. The verifier judges the
                // screen instead of the typing being replayed.
                Log.w(TAG, "IME submit unavailable on '${command.targetDescription}'")
            }
            return readBackMatches(node, command)
        } catch (e: Exception) {
            guard.markUncertain()
            Log.w(TAG, "ACTION_SET_TEXT failed: ${e.message}")
            return false
        }
    }

    /**
     * Post-write read-back, used only to catch a definite mismatch. Protected fields are never
     * read back (their contents must not enter logs, telemetry or verification text), and an
     * unreadable field counts as neither match nor mismatch — the pipeline verifier judges it
     * from the next observation either way.
     */
    private fun readBackMatches(node: AccessibilityNodeInfo, command: DispatchCommand.SetText): Boolean {
        if (node.isPassword) return true
        val refreshed = try { node.refresh() } catch (_: IllegalStateException) { false }
        if (!refreshed) return true
        val actual = try { node.text?.toString() } catch (_: RuntimeException) { null } ?: return true
        val normActual = actual.filterNot { it.isWhitespace() }
        val normExpected = command.text.filterNot { it.isWhitespace() }
        if (normExpected.isEmpty()) return true
        val matches = if (command.clearFirst) {
            normActual == normExpected || normActual.endsWith(normExpected)
        } else {
            normActual.contains(normExpected)
        }
        if (!matches) {
            Log.w(TAG, "text read-back mismatch on '${command.targetDescription}'; reporting failure without rewriting")
        }
        return matches
    }

    /**
     * Presses the field's own IME action (search / go / enter) on API 30+, where the platform
     * exposes it as an accessibility action. Returns false when the node does not support it; the
     * caller keeps the typed text either way.
     */
    private fun pressImeAction(node: AccessibilityNodeInfo): Boolean {
        val imeEnter = AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id
        return try {
            val supported = try {
                node.actionList.any { it.id == imeEnter }
            } catch (_: Exception) {
                true
            }
            if (!supported) return false
            if (node.performAction(imeEnter)) return true
            // Some builds only honour the action after the field reports itself as focused.
            node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            node.performAction(imeEnter)
        } catch (e: Exception) {
            Log.w(TAG, "ACTION_IME_ENTER failed: ${e.message}")
            false
        }
    }

    /**
     * One `ACTION_SCROLL_FORWARD` on the largest scrollable container.
     *
     * Used by the pre-observe scroll: when a step's target could not be grounded, scrolling once
     * and re-reading the hierarchy is cheaper than asking the model to decide to scroll. The walk
     * is depth- and count-bounded, and only enabled, visible, scrollable nodes are performed on.
     */
    fun scrollForwardOnce(): Boolean {
        val root = try {
            rootInActiveWindow
        } catch (_: Exception) {
            null
        } ?: return false
        return try {
            val candidates = ArrayList<AccessibilityNodeInfo>(8)
            collectScrollable(root, candidates, 0)
            val target = candidates.maxByOrNull { node ->
                val bounds = Rect()
                node.getBoundsInScreen(bounds)
                bounds.width() * bounds.height()
            }
            val scrolled = target?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) ?: false
            if (scrolled) Log.i(TAG, "Pre-observe scroll: ACTION_SCROLL_FORWARD sent")
            scrolled
        } catch (e: Exception) {
            Log.w(TAG, "scrollForwardOnce failed: ${e.message}")
            false
        } finally {
            recycleQuietly(root)
        }
    }

    /**
     * Scrolls one specific container by about [dyPx]. [forward] reveals later content.
     *
     * The node's own `ACTION_SCROLL_FORWARD` / `ACTION_SCROLL_BACKWARD` is preferred: it cannot
     * leak into a neighbouring list. When the node is gone or refuses, a swipe is dispatched that
     * starts and ends inside the container's bounds. Must be called off the main thread, because
     * the gesture result is delivered there.
     */
    fun scrollNode(node: AniobNode, forward: Boolean, dyPx: Int): Boolean {
        val root = runCatching { rootInActiveWindow }.getOrNull()
        val target = root?.let { runCatching { findAccessibilityNodeByBounds(it, node.bounds) }.getOrNull() }
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
        else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        val viaAction = target != null && target.isScrollable &&
            runCatching { target.performAction(action) }.getOrDefault(false)
        if (target != null && target !== root) recycleQuietly(target)
        root?.let { recycleQuietly(it) }
        if (viaAction) return true

        val swipe = containerSwipe(node.bounds, forward, dyPx) ?: return false
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            dispatchGesturePath(swipe) {}
            return true
        }
        val done = java.util.concurrent.CountDownLatch(1)
        var completed = false
        val dispatched = runCatching { dispatchGesturePath(swipe) { ok -> completed = ok; done.countDown() } }.isSuccess
        if (!dispatched) return false
        done.await(CONTAINER_SWIPE_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        return completed
    }

    private fun collectScrollable(node: AccessibilityNodeInfo, out: MutableList<AccessibilityNodeInfo>, depth: Int) {
        if (depth > SCROLL_SEARCH_DEPTH || out.size >= SCROLL_SEARCH_NODES) return
        if (node.isScrollable && node.isEnabled && node.isVisibleToUser) out.add(node)
        for (i in 0 until node.childCount) {
            val child = try {
                node.getChild(i)
            } catch (_: Exception) {
                null
            } ?: continue
            collectScrollable(child, out, depth + 1)
            if (child !in out) recycleQuietly(child)
        }
    }

    private fun dispatchGesturePath(command: DispatchCommand.SwipeGesture, callback: (Boolean) -> Unit) {
        val path = Path()
        path.moveTo(command.startX.toFloat(), command.startY.toFloat())
        path.lineTo(command.endX.toFloat(), command.endY.toFloat())
        val stroke = GestureDescription.StrokeDescription(
            path,
            0L,
            command.durationMs.coerceAtLeast(1L)
        )
        dispatchGesture(
            GestureDescription.Builder().addStroke(stroke).build(),
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    callback(true)
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    callback(false)
                }
            },
            null
        )
    }

    private fun handleSystemIntent(
        action: AniobAction,
        command: DispatchCommand.SystemIntent,
        callback: (Boolean) -> Unit
    ) {
        when (command.name) {
            "OPEN_APP" -> {
                val packageName = command.argument.orEmpty()
                val activityClass = command.component
                    ?: com.aniob.core.knowledge.AniobAppRegistry.getInstance()
                        .byPackage(packageName)?.launchActivity
                        ?.substringAfter('/', "")
                val intent = buildOpenAppIntent(packageName = packageName, activityClass = activityClass)
                if (intent != null) {
                    // The single execution authority decides whether this dispatch actually happens:
                    // identical requests fired within the duplicate window are dropped, and the
                    // launch is recorded against whoever asked for it.
                    val gateway = (application as? com.aniob.app.AniobApplication)?.deviceActionGateway
                    if (gateway == null) {
                        startActivity(intent)
                        com.aniob.core.knowledge.AniobAppRegistry.getInstance().noteLaunch(packageName)
                        callback(true)
                    } else {
                        val outcome = gateway.execute(
                            taskId = null,
                            originAgent = "ACCESSIBILITY",
                            signature = com.aniob.core.execution.DeviceActionGateway.openAppSignature(packageName, activityClass),
                            requestedAction = "open_app",
                            resolvedApplication = packageName
                        ) {
                            startActivity(intent)
                            com.aniob.core.execution.DeviceActionGateway.DispatchResult(true, "launched $packageName")
                        }
                        if (outcome.ok) {
                            com.aniob.core.knowledge.AniobAppRegistry.getInstance().noteLaunch(packageName)
                        }
                        callback(outcome.ok)
                    }
                } else {
                    callback(false)
                }
            }
            "SYSTEM_KEY" -> {
                val key = (action as? AniobAction.SystemKey)?.key ?: (action as? AniobAction.PressKey)?.key
                // VOLUME_UP/DOWN used to fall through to BACK and navigate away from the app instead.
                val volume = when (key) {
                    KeyType.VOLUME_UP -> DeviceCommand.VOLUME_UP
                    KeyType.VOLUME_DOWN -> DeviceCommand.VOLUME_DOWN
                    else -> null
                }
                if (volume != null) {
                    runDeviceCommand(volume, mapOf("steps" to "1"), callback)
                } else {
                    val globalAction = when (key) {
                        KeyType.HOME -> GLOBAL_ACTION_HOME
                        KeyType.RECENTS -> GLOBAL_ACTION_RECENTS
                        else -> GLOBAL_ACTION_BACK
                    }
                    callback(performGlobalAction(globalAction))
                }
            }
            "DEVICE_CONTROL" -> {
                val device = action as? AniobAction.DeviceControl
                if (device == null) callback(false) else runDeviceCommand(device.command, device.args, callback)
            }
            "CLIPBOARD" -> {
                val clip = action as? AniobAction.Clipboard
                if (clip?.operation == ClipboardOp.SET && !clip.text.isNullOrEmpty()) {
                    runDeviceCommand(DeviceCommand.CLIPBOARD_SET, mapOf("text" to clip.text.orEmpty()), callback)
                } else {
                    runDeviceCommand(DeviceCommand.CLIPBOARD_GET, emptyMap(), callback)
                }
            }
            "GET_NOTIFICATIONS" -> runDeviceCommand(
                DeviceCommand.NOTIFICATION_LIST,
                command.argument?.let { mapOf("package" to it) } ?: emptyMap(),
                callback
            )
            "CONFIRM_WITH_USER" -> callback(true)
            "FINISH", "WAIT" -> callback(true)
            "TAKE_SCREENSHOT" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    takeScreenshot(
                        android.view.Display.DEFAULT_DISPLAY,
                        mainExecutor,
                        object : TakeScreenshotCallback {
                            override fun onSuccess(screenshot: ScreenshotResult) {
                                screenshot.hardwareBuffer.close()
                                callback(true)
                            }
                            override fun onFailure(errorCode: Int) {
                                Log.w(TAG, "TAKE_SCREENSHOT failed with code $errorCode")
                                callback(false)
                            }
                        }
                    )
                } else {
                    callback(false)
                }
            }
            "GET_INSTALLED_APPS" -> runDeviceCommand(DeviceCommand.INSTALLED_APPS, emptyMap(), callback)
            "GET_SCREEN_INFO", "GET_DEVICE_INFO" -> {
                Log.w(TAG, "Unsupported utility action: ${command.name}")
                callback(false)
            }
            "FAIL" -> callback(false)
            else -> callback(false)
        }
    }

    /**
     * Runs a direct device command off the UI loop's critical path and reports success. Commands that
     * drive this service (global actions, focused-field edits) run on the main thread; the rest
     * (file index, contacts) on the service's IO scope. The answer is parked in [lastDeviceResult].
     */
    private fun runDeviceCommand(command: DeviceCommand, args: Map<String, String>, callback: (Boolean) -> Unit) {
        val work = {
            val fingerprint = args.toSortedMap().entries.joinToString(",") { "${it.key}=${it.value}" }
            var captured: com.aniob.app.device.DeviceControlResult? = null
            val gateway = (application as? com.aniob.app.AniobApplication)?.deviceActionGateway
            val executed = if (gateway != null) {
                val outcome = gateway.execute(
                    taskId = null,
                    originAgent = "ACCESSIBILITY:DEVICE_COMMAND",
                    signature = com.aniob.core.execution.DeviceActionGateway.deviceCommandSignature(command.wire, fingerprint),
                    requestedAction = command.wire
                ) {
                    val result = com.aniob.app.device.AniobDeviceControl.execute(this, command, args, this)
                    captured = result
                    com.aniob.core.execution.DeviceActionGateway.DispatchResult(result.ok, result.message.take(300))
                }
                captured ?: com.aniob.app.device.DeviceControlResult(
                    ok = outcome.ok,
                    message = if (outcome.deduplicated) "That action was already dispatched moments ago." else outcome.record.detail,
                    informational = true
                )
            } else {
                com.aniob.app.device.AniobDeviceControl.execute(this, command, args, this)
            }
            lastDeviceResult = executed
            callback(executed.ok)
        }
        if (command.needsAccessibility) mainHandler.post(work) else serviceScope.launch { work() }
    }

    /**
     * Builds the launch intent for an app.
     *
     * An explicit component from the registry is preferred: it is the only form of launch that no
     * resolver/chooser dialog can intercept, so the step never lands on a "Open with…" sheet that
     * the UI-automation verifier would then read as the wrong package. `getLaunchIntentForPackage`
     * remains the fallback (and the null check the caller depends on).
     */
    private fun buildOpenAppIntent(packageName: String, activityClass: String?): android.content.Intent? {
        if (packageName.isBlank()) return null
        if (!activityClass.isNullOrBlank()) {
            val explicit = android.content.Intent().setClassName(packageName, activityClass)
            val resolvable = runCatching {
                packageManager.resolveActivity(explicit, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
            }.getOrNull()
            if (resolvable != null) {
                explicit.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                return explicit
            }
        }
        val implicit = runCatching { packageManager.getLaunchIntentForPackage(packageName) }.getOrNull()
            ?: return null
        implicit.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        return implicit
    }

    /**
     * Package currently owning the active window, read live. Used to detect an OEM background-kill
     * that invalidated our cached session before we reuse it.
     *
     * `rootInActiveWindow` is not the application foreground window on every device: a notification
     * shade, volume panel, IME or system alert owned by the System UI can hold it, which reported
     * `com.android.systemui` as "the foreground app" and let callers act on the wrong window. The
     * application window is identified instead — the active (or top-layer) TYPE_APPLICATION window —
     * and only then its root is read. Falls back to `rootInActiveWindow` when the window list is
     * unavailable so behaviour degrades to the old, never crashes.
     */
    fun currentForegroundPackage(): String? =
        try {
            val appWindows = windows
                ?.filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
                .orEmpty()
            val appWindow = appWindows.firstOrNull { it.isActive }
                ?: appWindows.maxByOrNull { it.layer }
            val root = appWindow?.root ?: rootInActiveWindow
            val packageName = root?.packageName?.toString()
            root?.recycle()
            appWindows.forEach { it.recycle() }
            packageName
        } catch (_: Exception) {
            runCatching {
                val root = rootInActiveWindow
                val packageName = root?.packageName?.toString()
                root?.recycle()
                packageName
            }.getOrNull()
        }

    private fun gateOnUiQuiescence(action: AniobAction) {
        // Suspending waitForIdle runs in the ViewModel; avoid blocking Thread.sleep in the service (BL-5).
        return
    }

    private fun dispatchLongPress(x: Float, y: Float, durationMs: Long, callback: (Boolean) -> Unit) {
        val path = Path()
        path.moveTo(x, y)
        val stroke = GestureDescription.StrokeDescription(path, 0, durationMs.coerceAtLeast(400L))
        val builder = GestureDescription.Builder().addStroke(stroke)
        dispatchGesture(builder.build(), object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                callback(true)
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                callback(false)
            }
        }, null)
    }

    /**
     * Gesture fallback for a tap whose node action could not run: the point is re-grounded
     * against the CURRENT hierarchy first ([AniobGroundingResolver.pickTapFallback] — smallest
     * safe control containing the point, still the intended control or its kin, never an
     * outward/stateful repeat, never under the keyboard). Nothing qualifying means no gesture
     * at all: the failure is reported honestly instead of tapping whatever happens to be there.
     */
    private fun fallbackTap(
        command: DispatchCommand.TapAt,
        liveScreen: AniobScreenState,
        intended: AniobNode,
        onTapDispatch: (AniobScreenState, AniobNode) -> Unit,
        callback: (Boolean) -> Unit
    ) {
        val metrics = resources.displayMetrics
        val imeRect = imeWindowRect()
        val picked = AniobGroundingResolver.pickTapFallback(
            x = command.x,
            y = command.y,
            screenWidth = metrics.widthPixels,
            screenHeight = metrics.heightPixels,
            nodes = liveScreen.nodes,
            intended = intended,
            imeRect = imeRect
        )
        if (picked == null) {
            Log.w(TAG, "tap fallback refused: no safe control re-grounded at (${command.x}, ${command.y}) " +
                "for '${command.targetDescription}'")
            callback(false)
            return
        }
        // The picked control is what will actually be tapped; verification judges that one.
        onTapDispatch(
            liveScreen.copy(
                windowEventSeq = windowEventSequence(),
                interactionStartUptimeMs = SystemClock.uptimeMillis()
            ),
            picked
        )
        dispatchTap(command.x.toFloat(), command.y.toFloat(), callback)
    }

    private fun dispatchTap(x: Float, y: Float, callback: (Boolean) -> Unit) {
        val started = SystemClock.uptimeMillis()
        val path = Path()
        path.moveTo(x, y)
        val stroke = GestureDescription.StrokeDescription(path, 0, 50)
        val builder = GestureDescription.Builder().addStroke(stroke)
        var reported = false
        fun report(ok: Boolean) {
            if (reported) return
            reported = true
            recordStageTiming("GESTURE", started)
            callback(ok)
        }
        val accepted = dispatchGesture(builder.build(), object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) {
                report(true)
            }
            override fun onCancelled(gestureDescription: GestureDescription?) {
                report(false)
            }
        }, null)
        if (!accepted) report(false)
    }

    private fun findAccessibilityNodeByBounds(root: AccessibilityNodeInfo, targetRect: AniobRect): AccessibilityNodeInfo? {
        val rect = Rect()
        root.getBoundsInScreen(rect)
        if (rect.left == targetRect.left && rect.top == targetRect.top && rect.right == targetRect.right && rect.bottom == targetRect.bottom) {
            return root
        }
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            val found = findAccessibilityNodeByBounds(child, targetRect)
            if (found != null) {
                if (found !== child) child.recycle()
                return found
            }
            child.recycle()
        }
        return null
    }
}
