package com.localskydive.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import com.localskydive.agent.engine.DrawDebugRecorder
import com.localskydive.agent.engine.PixelVerifier
import com.localskydive.agent.overlay.SkydiveOverlays
import com.localskydive.agent.overlay.TapIndicatorOverlay
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayOutputStream
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.coroutines.resume

class SkydiveAccessibilityService : AccessibilityService() {

    interface ServiceEventListener {
        fun onUserInterrupt(generation: Long, timestampMs: Long) {}
        fun onWindowChanged(windowGeneration: Long, packageName: String) {}
        fun onScreenOff(generation: Long) {}
        fun onServiceDisconnected() {}
    }

    data class CollectedList(
        val ok: Boolean,
        val items: List<String>,
        val scrolls: Int,
        val note: String,
        val stopReason: ListCollectStopReason = ListCollectStopReason.REACHED_END
    )

    data class CapturedScreenshot(
        val base64: String,
        val width: Int,
        val height: Int,
        val generation: Long,
        val windowGeneration: Long,
        val capturedAtMs: Long
    )

    @Volatile
    var currentPackageName: String = ""
        private set

    @Volatile
    var interactionGeneration: Long = 0L
        private set

    @Volatile
    var windowGeneration: Long = 0L
        private set

    @Volatile
    var lastUserTouchMs: Long = 0L
        private set

    private val genLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<ServiceEventListener>()
    private val attachedOverlays: MutableSet<View> = Collections.newSetFromMap(WeakHashMap())

    @Volatile
    private var legacyListener: ServiceEventListener? = null

    @Volatile
    private var inputBinding: SkydiveEditor.InputBinding? = null

    @Volatile
    private var screenOffReceiverRegistered = false

    @Volatile
    private var disconnectNotified = false

    private val gestureController by lazy {
        SkydiveGesture(
            service = this,
            screenSizeProvider = ::getScreenSize
        )
    }

    /**
     * t_684b3f7d: منفّذ خلفي لاستدعاء takeScreenshot من كود غير معلّق (حلقة الرجوع التلقائي) — لا نستخدم
     * mainExecutor هنا حتى لا يحدث deadlock حين يكون الخيط الرئيسي منتظراً بـCountDownLatch.
     */
    private val frameThumbExecutor: java.util.concurrent.ExecutorService by lazy {
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "skydive-frame-thumb").apply { isDaemon = true }
        }
    }

    /**
     * Serializes screenshot requests so `lastShotAcceptedAtMs` and `sharedFrame` are only accessed
     * under this mutex.
     */
    private val screenshotMutex = Mutex()
    private var lastShotAcceptedAtMs = 0L
    private var sharedFrame: SharedFrame? = null

    /** Human-readable reason for the most recent screenshot failure; empty after a successful capture. */
    @Volatile
    var lastScreenshotFailure: String = ""
        private set

    /**
     * Controls frame reuse and retry behavior for a screenshot request.
     *
     * @param reuseWithinMs Accept a cached frame up to this age instead of capturing a new one (0 = always fresh).
     * @param keepForReuse Retain a copy so a follow-up consumer on the same screen can reuse it.
     * @param maxWaitMs Maximum total wait when retrying system interval rejections (0 = no wait).
     */
    data class FrameRequest(
        val reuseWithinMs: Long = 0L,
        val keepForReuse: Boolean = false,
        val maxWaitMs: Long = ScreenshotRetryPolicy.DEFAULT_MAX_WAIT_MS
    )

    private class SharedFrame(
        val bitmap: Bitmap,
        val takenAtMs: Long,
        val interactionGen: Long,
        val windowGen: Long
    )

    private class ShotOutcome(val bitmap: Bitmap?, val errorCode: Int = 0)

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) {
                val gen = bumpInteractionGeneration()
                inputBinding = null
                gestureController.cancelActiveGesture()
                notifyScreenOff(gen)
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        disconnectNotified = false
        instance = this
        registerScreenOffReceiver()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        when (event.eventType) {
            AccessibilityEvent.TYPE_TOUCH_INTERACTION_START -> {
                val now = System.currentTimeMillis()
                lastUserTouchMs = now
                val gen = bumpInteractionGeneration()
                gestureController.cancelActiveGesture()
                notifyUserInterrupt(gen, now)
            }
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                // Ignore synthetic window updates caused by hiding/restoring our own screenshot overlay.
                if (SkydiveOverlays.isTogglingForScreenshot) return
                val eventPkg = event.packageName?.toString().orEmpty()
                if (eventPkg.isNotBlank() && eventPkg == packageName) return

                val resolvedPkg = resolveForegroundPackage(Display.DEFAULT_DISPLAY)
                val candidatePkg = when {
                    resolvedPkg.isNotBlank() && resolvedPkg != packageName -> resolvedPkg
                    WindowPolicy.shouldAcceptEventPackage(event.eventType, eventPkg, packageName) -> eventPkg
                    else -> ""
                }
                if (candidatePkg.isBlank()) return

                val prevPkg = currentPackageName
                val pkgChanged = candidatePkg != prevPkg
                val isRealWindowStateEvent =
                    event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                        WindowPolicy.shouldAcceptEventPackage(event.eventType, eventPkg, packageName)
                if (pkgChanged) {
                    currentPackageName = candidatePkg
                }
                if (pkgChanged || isRealWindowStateEvent) {
                    val wGen = bumpWindowGeneration()
                    notifyWindowChanged(wGen, currentPackageName)
                }
            }
            else -> {
                // Do not mutate currentPackageName on TYPE_WINDOW_CONTENT_CHANGED or view events:
                // SystemUI status bar, notifications, and Edge Panel emit frequent content events
                // that would otherwise poison currentPackageName to com.android.systemui.
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    override fun onCreateInputMethod(): InputMethod {
        return SkydiveEditor.Api33InputMethodBridge.createInputMethod(this) { binding ->
            inputBinding = binding
            bumpWindowGeneration()
        }
    }

    override fun onInterrupt() {
        bumpInteractionGeneration()
        gestureController.cancelActiveGesture()
        inputBinding = null
        notifyServiceDisconnected()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        cleanupOnDisconnect()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        cleanupOnDisconnect()
        super.onDestroy()
    }

    private fun cleanupOnDisconnect() {
        bumpInteractionGeneration()
        gestureController.cancelActiveGesture()
        inputBinding = null
        unregisterScreenOffReceiver()
        removeAllAttachedOverlays()
        if (instance === this) {
            instance = null
        }
        if (!disconnectNotified) {
            disconnectNotified = true
            notifyServiceDisconnected()
        }
    }

    fun getInputBinding(): SkydiveEditor.InputBinding? = inputBinding

    fun setServiceEventListener(listener: ServiceEventListener?) {
        legacyListener?.let { listeners.remove(it) }
        legacyListener = listener
        if (listener != null) {
            listeners.add(listener)
        }
    }

    fun addServiceEventListener(listener: ServiceEventListener) {
        listeners.add(listener)
    }

    fun removeServiceEventListener(listener: ServiceEventListener) {
        listeners.remove(listener)
        if (legacyListener === listener) legacyListener = null
    }

    private fun bumpInteractionGeneration(): Long = synchronized(genLock) {
        interactionGeneration++
        interactionGeneration
    }

    private fun bumpWindowGeneration(): Long = synchronized(genLock) {
        windowGeneration++
        windowGeneration
    }

    private fun notifyUserInterrupt(gen: Long, ts: Long) {
        for (l in listeners) {
            try {
                l.onUserInterrupt(gen, ts)
            } catch (_: Throwable) {
            }
        }
    }

    private fun notifyWindowChanged(wGen: Long, pkg: String) {
        for (l in listeners) {
            try {
                l.onWindowChanged(wGen, pkg)
            } catch (_: Throwable) {
            }
        }
    }

    private fun notifyScreenOff(gen: Long) {
        for (l in listeners) {
            try {
                l.onScreenOff(gen)
            } catch (_: Throwable) {
            }
        }
    }

    private fun notifyServiceDisconnected() {
        for (l in listeners) {
            try {
                l.onServiceDisconnected()
            } catch (_: Throwable) {
            }
        }
    }

    private fun registerScreenOffReceiver() {
        if (screenOffReceiverRegistered) return
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenOffReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                registerReceiver(screenOffReceiver, filter)
            }
            screenOffReceiverRegistered = true
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to register SCREEN_OFF receiver", e)
        }
    }

    private fun unregisterScreenOffReceiver() {
        if (!screenOffReceiverRegistered) return
        try {
            unregisterReceiver(screenOffReceiver)
        } catch (_: Throwable) {
        } finally {
            screenOffReceiverRegistered = false
        }
    }

    // --- TYPE_ACCESSIBILITY_OVERLAY helpers (used by SkydiveOverlays / TapIndicatorOverlay) ---

    fun getOverlayWindowManager(): WindowManager? {
        return getSystemService(WINDOW_SERVICE) as? WindowManager
    }

    fun attachOverlayView(view: View, params: WindowManager.LayoutParams): Boolean {
        val wm = getOverlayWindowManager() ?: return false
        params.type = WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        val block: () -> Boolean = {
            try {
                if (view.parent != null) {
                    wm.updateViewLayout(view, params)
                } else {
                    wm.addView(view, params)
                }
                synchronized(attachedOverlays) {
                    attachedOverlays.add(view)
                }
                true
            } catch (e: Throwable) {
                Log.w(TAG, "Failed to attach accessibility overlay", e)
                false
            }
        }
        return if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post { block() }
        }
    }

    fun removeOverlayView(view: View): Boolean {
        val wm = getOverlayWindowManager() ?: return false
        val block: () -> Boolean = {
            try {
                synchronized(attachedOverlays) {
                    attachedOverlays.remove(view)
                }
                if (view.parent != null) {
                    wm.removeViewImmediate(view)
                }
                true
            } catch (e: Throwable) {
                Log.w(TAG, "Failed to remove accessibility overlay", e)
                false
            }
        }
        return if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post { block() }
        }
    }

    private fun removeAllAttachedOverlays() {
        val snapshot = synchronized(attachedOverlays) {
            val copy = attachedOverlays.toList()
            attachedOverlays.clear()
            copy
        }
        if (snapshot.isEmpty()) return
        val wm = getOverlayWindowManager() ?: return
        val removeAll = {
            for (v in snapshot) {
                try {
                    if (v.parent != null) {
                        wm.removeViewImmediate(v)
                    }
                } catch (_: Throwable) {
                }
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            removeAll()
        } else {
            mainHandler.post(removeAll)
        }
    }

    // --- Window & device safety checks ---

    fun isKeyguardLocked(): Boolean = WindowPolicy.isKeyguardLocked(this)

    fun isScreenInteractive(): Boolean = WindowPolicy.isScreenInteractive(this)

    fun isDeviceUnlockedAndInteractive(): Boolean = WindowPolicy.isDeviceInteractiveAndUnlocked(this)

    fun evaluateActiveWindowPolicy(): WindowPolicy.EvaluationResult = WindowPolicy.evaluateFocusedWindow(this)

    /**
     * Resolves the true live foreground package on [displayId] using the same [WindowPolicy]
     * selection rules as multi-window snapshot capture (ignoring passive unfocused SystemUI
     * status/navigation bars, IMEs, and accessibility overlays).
     */
    fun resolveForegroundPackage(displayId: Int = Display.DEFAULT_DISPLAY): String {
        val displayWindows = try {
            windows?.filter { it.displayId == displayId }.orEmpty()
        } catch (_: Throwable) {
            emptyList()
        }
        if (displayWindows.isNotEmpty()) {
            val candidates = ArrayList<WindowPolicy.WindowCandidate>(displayWindows.size)
            for (win in displayWindows) {
                if (win.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ||
                    win.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
                ) {
                    continue
                }
                val root = try {
                    win.root
                } catch (_: Throwable) {
                    null
                }
                try {
                    var pkg = root?.packageName?.toString().orEmpty()
                    if (pkg.isBlank() && win.isFocused) {
                        val bound = inputBinding
                        if (bound != null && bound.windowId == win.id) {
                            pkg = bound.packageName
                        }
                    }
                    if (pkg.isBlank()) continue
                    val isPanel = win.type == AccessibilityWindowInfo.TYPE_SYSTEM &&
                        pkg == WindowPolicy.SYSTEM_UI_PACKAGE &&
                        root != null &&
                        WindowPolicy.isNavigationPanel(root)
                    candidates.add(
                        WindowPolicy.WindowCandidate(
                            packageName = pkg,
                            windowType = win.type,
                            isFocused = win.isFocused,
                            isActive = win.isActive,
                            isSystemNavigationPanel = isPanel
                        )
                    )
                } finally {
                    safeRecycle(root)
                }
            }
            val picked = WindowPolicy.selectForegroundPackage(candidates, selfPackage = packageName)
            if (picked.isNotBlank()) return picked
        }
        if (displayId != Display.DEFAULT_DISPLAY) return ""
        val activeRoot = try {
            rootInActiveWindow
        } catch (_: Throwable) {
            null
        }
        if (activeRoot != null) {
            try {
                val rootPkg = activeRoot.packageName?.toString().orEmpty()
                if (rootPkg.isNotBlank() && rootPkg != WindowPolicy.SYSTEM_UI_PACKAGE) {
                    return rootPkg
                }
                if (rootPkg == WindowPolicy.SYSTEM_UI_PACKAGE && WindowPolicy.isNavigationPanel(activeRoot)) {
                    return rootPkg
                }
            } finally {
                safeRecycle(activeRoot)
            }
        }
        return currentPackageName.takeIf { it != WindowPolicy.SYSTEM_UI_PACKAGE }.orEmpty()
    }

    /**
     * True ONLY when a SystemUI window (notification shade, QS panel, volume panel, or system
     * dialog) actually holds input focus on [displayId] and no foreign application window is focused.
     */
    fun isSystemUiActivelyFocused(displayId: Int = Display.DEFAULT_DISPLAY): Boolean {
        val displayWindows = try {
            windows?.filter { it.displayId == displayId }.orEmpty()
        } catch (_: Throwable) {
            emptyList()
        }
        if (displayWindows.isEmpty()) return false
        var systemUiFocused = false
        for (win in displayWindows) {
            if (win.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ||
                win.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
            ) {
                continue
            }
            if (!win.isFocused) continue
            val root = try {
                win.root
            } catch (_: Throwable) {
                null
            }
            try {
                val pkg = root?.packageName?.toString().orEmpty()
                if (win.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                    pkg.isNotBlank() &&
                    pkg != packageName &&
                    pkg != WindowPolicy.SYSTEM_UI_PACKAGE
                ) {
                    return false
                }
                if (win.type == AccessibilityWindowInfo.TYPE_SYSTEM &&
                    pkg == WindowPolicy.SYSTEM_UI_PACKAGE
                ) {
                    systemUiFocused = true
                }
            } finally {
                safeRecycle(root)
            }
        }
        return systemUiFocused
    }

    fun getScreenSize(): Pair<Int, Int> {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            Pair(bounds.width(), bounds.height())
        } else {
            @Suppress("DEPRECATION")
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            Pair(dm.widthPixels, dm.heightPixels)
        }
    }

    // --- Deep Multi-Window Screen Reading ---

    fun captureScreenSnapshot(): ScreenSnapshot {
        val (w, h) = getScreenSize()
        return captureMultiWindowSnapshot(displayId = Display.DEFAULT_DISPLAY, width = w, height = h)
    }

    /**
     * Captures the UI tree of ALL interactive windows residing on a specific VirtualDisplay ID (Android 11+).
     */
    fun captureScreenSnapshotForDisplay(displayId: Int, width: Int, height: Int): ScreenSnapshot {
        if (displayId <= 0 || Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return captureScreenSnapshot()
        }
        return captureMultiWindowSnapshot(displayId = displayId, width = width, height = height)
    }

    private fun captureMultiWindowSnapshot(displayId: Int, width: Int, height: Int): ScreenSnapshot {
        val genSnap = interactionGeneration
        val winGenSnap = windowGeneration
        val capturedAt = System.currentTimeMillis()

        val allDisplayWindows = try {
            windows?.filter { win -> win.displayId == displayId }.orEmpty()
        } catch (_: Throwable) {
            emptyList()
        }

        // Fallback to rootInActiveWindow if interactive windows list is empty (display 0 only).
        if (allDisplayWindows.isEmpty()) {
            if (displayId != Display.DEFAULT_DISPLAY) {
                return ScreenSnapshot(
                    packageName = "",
                    screenWidth = width,
                    screenHeight = height,
                    elements = emptyList(),
                    displayId = displayId,
                    generation = genSnap,
                    windowGeneration = winGenSnap,
                    capturedAtMs = capturedAt
                )
            }
            val root = try {
                rootInActiveWindow
            } catch (_: Throwable) {
                null
            } ?: return ScreenSnapshot(
                packageName = currentPackageName,
                screenWidth = width,
                screenHeight = height,
                elements = emptyList(),
                displayId = displayId,
                generation = genSnap,
                windowGeneration = winGenSnap,
                capturedAtMs = capturedAt
            )
            val pkg = root.packageName?.toString().orEmpty().ifBlank { currentPackageName }
            if (pkg.isNotBlank() && pkg != packageName && pkg != WindowPolicy.SYSTEM_UI_PACKAGE) {
                currentPackageName = pkg
            }
            val rawElements = mutableListOf<RawUiNode>()
            val fallbackFlags = TraversalFlags()
            try {
                traverseNodeTree(
                    root = root,
                    w = width,
                    h = height,
                    windowId = root.windowId,
                    windowType = WindowPolicy.WINDOW_TYPE_APPLICATION,
                    occludingRects = emptyList(),
                    out = rawElements,
                    flags = fallbackFlags
                )
            } finally {
                safeRecycle(root)
            }
            val cleaned = deduplicateAndReindex(rawElements, width, height)
            return ScreenSnapshot(
                packageName = pkg,
                screenWidth = width,
                screenHeight = height,
                elements = cleaned,
                displayId = displayId,
                generation = genSnap,
                windowGeneration = winGenSnap,
                capturedAtMs = capturedAt,
                focusedWindowId = cleaned.firstOrNull()?.windowId ?: -1,
                activeWindowCount = 1,
                windowsSummary = "app",
                webViewNeedsRetry = fallbackFlags.webViewNeedsRetry
            )
        }

        // Record IME presence and top edge without polluting app buttons with keyboard keys.
        var imeVisible = false
        var imeTopPx = -1
        for (win in allDisplayWindows) {
            if (win.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) {
                val rect = Rect()
                win.getBoundsInScreen(rect)
                if (rect.height() > 60 && rect.top < height) {
                    imeVisible = true
                    imeTopPx = if (imeTopPx < 0) rect.top else minOf(imeTopPx, rect.top)
                }
            }
        }

        // Sort frontmost/focused/active app windows FIRST, then focused SystemUI panels/dialogs;
        // unfocused TYPE_SYSTEM bars must never outrank TYPE_APPLICATION windows.
        val ordered = allDisplayWindows.sortedWith(
            compareByDescending<AccessibilityWindowInfo> { win ->
                when {
                    win.isFocused && win.type == AccessibilityWindowInfo.TYPE_APPLICATION -> 6
                    win.isActive && win.type == AccessibilityWindowInfo.TYPE_APPLICATION -> 5
                    win.isFocused && win.type == AccessibilityWindowInfo.TYPE_SYSTEM -> 4
                    win.type == AccessibilityWindowInfo.TYPE_APPLICATION -> 3
                    win.type == AccessibilityWindowInfo.TYPE_SYSTEM -> 2
                    else -> 0
                }
            }.thenByDescending { it.layer }
        )

        // Count only TYPE_APPLICATION windows so our own Activity isn't falsely skipped merely
        // because status/navigation bars or TYPE_ACCESSIBILITY_OVERLAY exist on the display.
        val appWindowCount = allDisplayWindows.count {
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION
        }

        val rawElements = mutableListOf<RawUiNode>()
        val traversalFlags = TraversalFlags()
        val occludingRects = mutableListOf<Rect>()
        val summaryParts = mutableListOf<String>()
        var detectedPkg = ""
        var selfFallbackPkg = ""
        var focusedWinId = -1
        var includedWindowCount = 0
        val screenArea = width.coerceAtLeast(1).toLong() * height.coerceAtLeast(1).toLong()

        for (win in ordered) {
            if (win.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY ||
                win.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD
            ) {
                continue
            }
            val root = try {
                win.root
            } catch (_: Throwable) {
                null
            }
            try {
                val rootPkg = root?.packageName?.toString().orEmpty()
                val effectiveCountForSelfCheck = if (win.type == AccessibilityWindowInfo.TYPE_APPLICATION) {
                    appWindowCount
                } else {
                    if (appWindowCount > 0) appWindowCount + 1 else 1
                }
                if (WindowPolicy.shouldSkipWindowForTreeCapture(
                        windowType = win.type,
                        pkg = rootPkg,
                        selfPackage = packageName,
                        totalWindowsOnDisplay = effectiveCountForSelfCheck
                    )
                ) {
                    continue
                }
                if (root == null) {
                    if (win.isFocused) {
                        if (focusedWinId < 0) focusedWinId = win.id
                        val bound = inputBinding
                        if (detectedPkg.isBlank() && bound != null && bound.windowId == win.id) {
                            detectedPkg = bound.packageName
                        }
                    }
                    continue
                }

                val isSysPanel = win.type == AccessibilityWindowInfo.TYPE_SYSTEM &&
                    rootPkg == WindowPolicy.SYSTEM_UI_PACKAGE &&
                    WindowPolicy.isNavigationPanel(root)
                if (WindowPolicy.isPassiveSystemChrome(
                        windowType = win.type,
                        pkg = rootPkg,
                        isFocused = win.isFocused,
                        isActive = win.isActive,
                        isSystemNavigationPanel = isSysPanel
                    )
                ) {
                    continue
                }

                if (focusedWinId < 0 && win.isFocused) {
                    focusedWinId = win.id
                }
                if (rootPkg.isNotBlank()) {
                    if (rootPkg != packageName) {
                        if (detectedPkg.isBlank()) detectedPkg = rootPkg
                    } else if (selfFallbackPkg.isBlank()) {
                        selfFallbackPkg = rootPkg
                    }
                }

                val winRect = Rect()
                win.getBoundsInScreen(winRect)
                val winArea = winRect.width().coerceAtLeast(0).toLong() * winRect.height().coerceAtLeast(0).toLong()
                val isDialogLike = win.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                    winArea in 1L..((screenArea * 88L) / 100L)

                val tag = when {
                    WindowPolicy.isPermissionControllerPackage(rootPkg) -> "permission"
                    WindowPolicy.isPackageInstallerPackage(rootPkg) -> "installer"
                    isSysPanel -> "syspanel"
                    win.type == AccessibilityWindowInfo.TYPE_SYSTEM -> "sysdialog"
                    isDialogLike && win.isFocused -> "dialog"
                    win.isFocused -> "app*"
                    else -> "app"
                }
                if (summaryParts.size < 4) summaryParts.add(tag)

                if (rawElements.size < MAX_RAW_ELEMENTS) {
                    val beforeSize = rawElements.size
                    traverseNodeTree(
                        root = root,
                        w = width,
                        h = height,
                        windowId = win.id,
                        windowType = win.type,
                        occludingRects = occludingRects,
                        out = rawElements,
                        flags = traversalFlags
                    )
                    if (rawElements.size > beforeSize) {
                        includedWindowCount++
                    }
                }

                // Treat focused modal dialogs / SystemUI panels as occluding layers for lower windows behind them.
                if (win.isFocused && (isDialogLike || isSysPanel) && winRect.width() > 60 && winRect.height() > 60) {
                    occludingRects.add(Rect(winRect))
                }
            } finally {
                safeRecycle(root)
            }
            if (rawElements.size >= MAX_RAW_ELEMENTS) break
        }

        if (imeVisible && summaryParts.size < 5) summaryParts.add("ime")
        if (detectedPkg.isBlank()) {
            detectedPkg = when {
                selfFallbackPkg.isNotBlank() -> selfFallbackPkg
                displayId == Display.DEFAULT_DISPLAY ->
                    currentPackageName.takeIf { it != WindowPolicy.SYSTEM_UI_PACKAGE }.orEmpty()
                else -> ""
            }
        } else if (displayId == Display.DEFAULT_DISPLAY &&
            detectedPkg != packageName &&
            (detectedPkg != WindowPolicy.SYSTEM_UI_PACKAGE || isSystemUiActivelyFocused(displayId))
        ) {
            currentPackageName = detectedPkg
        }
        val cleaned = deduplicateAndReindex(rawElements, width, height)
        return ScreenSnapshot(
            packageName = detectedPkg,
            screenWidth = width,
            screenHeight = height,
            elements = cleaned,
            displayId = displayId,
            generation = genSnap,
            windowGeneration = winGenSnap,
            capturedAtMs = capturedAt,
            focusedWindowId = focusedWinId,
            imeVisible = imeVisible,
            imeTopPx = imeTopPx,
            activeWindowCount = maxOf(includedWindowCount, if (cleaned.isNotEmpty()) 1 else 0),
            windowsSummary = summaryParts.joinToString(","),
            webViewNeedsRetry = traversalFlags.webViewNeedsRetry
        )
    }

    /** v2.1.0: أعلام تُجمع أثناء تجوال الشجرة (تُستخدم بواسطة ScreenSnapshot). */
    private class TraversalFlags {
        var webViewNeedsRetry: Boolean = false
    }

    private class RawUiNode(
        val tempId: Int,
        val text: String,
        val contentDescription: String,
        val className: String,
        val viewId: String,
        val bounds: Rect,
        val clickable: Boolean,
        val editable: Boolean,
        val scrollable: Boolean,
        val isPassword: Boolean,
        val windowId: Int,
        val windowType: Int,
        val isFocused: Boolean,
        val isEnabled: Boolean,
        val isChecked: Boolean,
        val isSelected: Boolean,
        val longClickable: Boolean,
        val clickableAncestorTempId: Int,
        val actionableBounds: Rect?,
        val childCombinedLabel: String,
        val depth: Int,
        val nodeExtras: NodeExtras = NodeExtras()
    ) {
        val displayLabel: String
            get() = when {
                isPassword -> "••••"
                text.isNotBlank() && contentDescription.isNotBlank() && text != contentDescription ->
                    "$text ($contentDescription)"
                text.isNotBlank() -> text
                contentDescription.isNotBlank() -> contentDescription
                childCombinedLabel.isNotBlank() -> childCombinedLabel
                else -> ""
            }
    }

    /**
     * v2.1.0 Node Dump v2: يقرأ حقول AccessibilityNodeInfo الإضافية بأمان (كل حقل داخل try/catch):
     * hintText/isShowingHintText · paneTitle · stateDescription · roleDescription (extras/reflection) ·
     * supplementalDescription (Chromium M150) · containerTitle · Compose testTag · tooltipText · error ·
     * isHeading · isDismissable · maxTextLength · isMultiLine · inputType class · collectionInfo/ItemInfo ·
     * actionList. حقول كلمات المرور لا تُقرأ إطلاقاً.
     */
    @Suppress("DEPRECATION")
    private fun readNodeExtras(node: AccessibilityNodeInfo, isPassword: Boolean): NodeExtras {
        val important = try { node.isImportantForAccessibility } catch (_: Throwable) { true }
        if (isPassword) return NodeExtras(importantForAccessibility = important)
        val extras = try { node.extras } catch (_: Throwable) { null }
        fun ex(key: String): String = try {
            extras?.getString(key)?.trim().orEmpty()
        } catch (_: Throwable) {
            ""
        }
        fun reflectedString(method: String): String = try {
            val m = node.javaClass.getMethod(method)
            (m.invoke(node) as? CharSequence)?.toString()?.trim().orEmpty()
        } catch (_: Throwable) {
            ""
        }

        val hint = (try { node.hintText?.toString()?.trim().orEmpty() } catch (_: Throwable) { "" })
            .ifBlank { ex(NodeExtras.KEY_HINT_TEXT) }
        val showingHint = try { node.isShowingHintText } catch (_: Throwable) { false }
        val paneTitle = (try { node.paneTitle?.toString()?.trim().orEmpty() } catch (_: Throwable) { "" })
            .ifBlank { ex(NodeExtras.KEY_PANE_TITLE) }
        val stateDirect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try { node.stateDescription?.toString()?.trim().orEmpty() } catch (_: Throwable) { "" }
        } else {
            ""
        }
        val stateDesc = stateDirect.ifBlank { ex(NodeExtras.KEY_STATE_DESCRIPTION) }
        val role = ex(NodeExtras.KEY_ROLE_DESCRIPTION).ifBlank { reflectedString("getRoleDescription") }
        val supplemental = ex(NodeExtras.KEY_SUPPLEMENTAL_DESCRIPTION)
            .ifBlank { reflectedString("getSupplementalDescription") }
        val containerTitle = ex(NodeExtras.KEY_CONTAINER_TITLE).ifBlank { reflectedString("getContainerTitle") }
        val tooltip = (try { node.tooltipText?.toString()?.trim().orEmpty() } catch (_: Throwable) { "" })
            .ifBlank { ex(NodeExtras.KEY_TOOLTIP_TEXT) }
        val errorText = try { node.error?.toString()?.trim().orEmpty() } catch (_: Throwable) { "" }
        val heading = try { node.isHeading } catch (_: Throwable) { false }
        val dismissable = try { node.isDismissable } catch (_: Throwable) { false }
        val maxLen = try { node.maxTextLength } catch (_: Throwable) { -1 }
        val multiLine = try { node.isMultiLine } catch (_: Throwable) { false }
        val inputKind = DeepReading.inputKind(try { node.inputType } catch (_: Throwable) { 0 })
        val coll = try { node.collectionInfo } catch (_: Throwable) { null }
        val item = try { node.collectionItemInfo } catch (_: Throwable) { null }
        val actions = try {
            node.actionList
                ?.mapNotNull { action -> DeepReading.actionName(action.id).ifBlank { null } }
                ?.distinct()
                ?.take(6)
                .orEmpty()
        } catch (_: Throwable) {
            emptyList()
        }
        return NodeExtras(
            hint = hint.take(60),
            showingHint = showingHint,
            paneTitle = paneTitle.take(60),
            stateDescription = stateDesc.take(60),
            roleDescription = role.take(48),
            supplemental = supplemental.take(80),
            containerTitle = containerTitle.take(60),
            testTag = ex(NodeExtras.KEY_COMPOSE_TEST_TAG).take(60),
            tooltip = tooltip.take(60),
            errorText = errorText.take(60),
            isHeading = heading,
            isDismissable = dismissable,
            maxTextLength = maxLen,
            isMultiLine = multiLine,
            inputKind = inputKind,
            collectionRows = coll?.rowCount ?: -1,
            collectionCols = coll?.columnCount ?: -1,
            itemRow = item?.rowIndex ?: -1,
            itemCol = item?.columnIndex ?: -1,
            itemRowSpan = item?.rowSpan ?: -1,
            itemColSpan = item?.columnSpan ?: -1,
            itemIsHeading = item?.isHeading ?: false,
            actions = actions,
            importantForAccessibility = important
        )
    }

    private fun traverseNodeTree(
        root: AccessibilityNodeInfo,
        w: Int,
        h: Int,
        windowId: Int,
        windowType: Int,
        occludingRects: List<Rect>,
        out: MutableList<RawUiNode>,
        flags: TraversalFlags = TraversalFlags()
    ) {
        fun collectChildLabels(
            node: AccessibilityNodeInfo,
            depth: Int,
            snippets: MutableList<String>,
            seenNorm: MutableSet<String>
        ) {
            if (depth > 5 || snippets.size >= 6) return
            var totalLen = snippets.sumOf { it.length }
            if (totalLen >= 80) return
            for (i in 0 until node.childCount) {
                if (snippets.size >= 6 || totalLen >= 80) return
                val child = try {
                    node.getChild(i)
                } catch (_: Throwable) {
                    null
                } ?: continue
                try {
                    if (!child.isVisibleToUser) continue
                    // Do not absorb a separate nested clickable button's label into the parent row.
                    if (child.isClickable || child.isEditable) continue
                    val childSensitive = child.isPassword || SkydiveEditor.isSensitiveInputType(child.inputType)
                    if (childSensitive) continue
                    val t = child.text?.toString()?.replace('\n', ' ')?.trim().orEmpty()
                    val d = child.contentDescription?.toString()?.replace('\n', ' ')?.trim().orEmpty()
                    val candidate = when {
                        t.isNotBlank() -> t
                        d.isNotBlank() -> d
                        else -> ""
                    }
                    if (candidate.isNotBlank()) {
                        val norm = ScreenSnapshot.normalizeForMatch(candidate)
                        if (norm.isNotEmpty() && seenNorm.add(norm)) {
                            val clipped = candidate.take(40)
                            snippets.add(clipped)
                            totalLen += clipped.length
                        }
                    } else {
                        collectChildLabels(child, depth + 1, snippets, seenNorm)
                    }
                } finally {
                    safeRecycle(child)
                }
            }
        }

        fun traverse(
            node: AccessibilityNodeInfo?,
            depth: Int,
            ancestorClickableTempId: Int,
            ancestorActionableBounds: Rect?
        ) {
            if (node == null || depth > MAX_TRAVERSAL_DEPTH || out.size >= MAX_RAW_ELEMENTS) return
            if (!node.isVisibleToUser) return

            // v2.1.0: WebView يبني شجرته «كسولاً» (lazy) — إن ظهر بلا أبناء نطلب إعادة قراءة واحدة مؤجلة.
            val rawClassName = try { node.className?.toString().orEmpty() } catch (_: Throwable) { "" }
            if (DeepReading.isWebViewClassName(rawClassName)) {
                val zeroChildren = try { node.childCount == 0 } catch (_: Throwable) { false }
                if (zeroChildren) flags.webViewNeedsRetry = true
            }

            val rect = Rect()
            node.getBoundsInScreen(rect)
            val widthPx = rect.width()
            val heightPx = rect.height()
            val onScreen = widthPx > 0 && heightPx > 0 &&
                rect.right > 0 && rect.bottom > 0 && rect.left < w && rect.top < h

            val isOccluded = onScreen && occludingRects.any { occ ->
                occ.contains(rect.centerX(), rect.centerY())
            }

            val rawText = node.text?.toString()?.trim().orEmpty()
            val rawDesc = node.contentDescription?.toString()?.trim().orEmpty()
            val clickable = node.isClickable
            val longClickable = node.isLongClickable
            val editable = node.isEditable
            val scrollable = node.isScrollable
            val isPassword = node.isPassword || SkydiveEditor.isSensitiveInputType(node.inputType)
            val nodeExtras = readNodeExtras(node, isPassword)
            val isFocused = node.isFocused
            val isEnabled = node.isEnabled
            val isChecked = node.isChecked
            val isSelected = node.isSelected

            // Promote descendant text onto unlabeled clickable containers (Compose / React Native / messaging apps).
            var promotedLabel = ""
            if (onScreen && !isOccluded && !isPassword && (clickable || longClickable) &&
                rawText.isBlank() && rawDesc.isBlank() && node.childCount > 0
            ) {
                val snippets = mutableListOf<String>()
                collectChildLabels(node, 0, snippets, HashSet())
                if (snippets.isNotEmpty()) {
                    promotedLabel = snippets.joinToString(" · ").take(84)
                }
            }

            val shouldEmit = onScreen && !isOccluded && (
                rawText.isNotBlank() ||
                    rawDesc.isNotBlank() ||
                    promotedLabel.isNotBlank() ||
                    clickable ||
                    editable ||
                    longClickable
                )

            var nextAncestorId = ancestorClickableTempId
            var nextAncestorBounds = ancestorActionableBounds

            if (shouldEmit) {
                val tempId = out.size
                val isContainerActionable = clickable || editable || longClickable
                val effActionableBounds = when {
                    isContainerActionable -> Rect(rect)
                    ancestorActionableBounds != null -> Rect(ancestorActionableBounds)
                    else -> null
                }
                out.add(
                    RawUiNode(
                        tempId = tempId,
                        text = rawText,
                        contentDescription = rawDesc,
                        className = rawClassName.substringAfterLast('.'),
                        viewId = node.viewIdResourceName?.substringAfterLast('/') ?: "",
                        bounds = Rect(rect),
                        clickable = clickable,
                        editable = editable,
                        scrollable = scrollable,
                        isPassword = isPassword,
                        windowId = windowId,
                        windowType = windowType,
                        isFocused = isFocused,
                        isEnabled = isEnabled,
                        isChecked = isChecked,
                        isSelected = isSelected,
                        longClickable = longClickable,
                        clickableAncestorTempId = if (isContainerActionable) -1 else ancestorClickableTempId,
                        actionableBounds = effActionableBounds,
                        childCombinedLabel = promotedLabel,
                        depth = depth,
                        nodeExtras = nodeExtras
                    )
                )
                if (clickable || editable || longClickable) {
                    nextAncestorId = tempId
                    nextAncestorBounds = Rect(rect)
                }
            }

            // Skip recursing strictly outside the display when the container has meaningful size.
            if (widthPx > 0 && heightPx > 0 &&
                (rect.right <= -w / 8 || rect.bottom <= -h / 8 || rect.left >= w + w / 8 || rect.top >= h + h / 8)
            ) {
                return
            }

            val childCount = node.childCount
            for (i in 0 until childCount) {
                if (out.size >= MAX_RAW_ELEMENTS) break
                val child = try {
                    node.getChild(i)
                } catch (_: Throwable) {
                    null
                } ?: continue
                try {
                    traverse(child, depth + 1, nextAncestorId, nextAncestorBounds)
                } finally {
                    safeRecycle(child)
                }
            }
        }

        traverse(root, 0, -1, null)
    }

    /**
     * Removes redundant nested identical nodes (same bounds & label, or duplicate text rows
     * already promoted onto their clickable ancestor), then compacts to MAX_ELEMENTS with
     * remapped clickableAncestorIndex pointers.
     */
    private fun deduplicateAndReindex(
        raw: List<RawUiNode>,
        screenWidth: Int,
        screenHeight: Int
    ): List<UiElement> {
        if (raw.isEmpty()) return emptyList()
        val rawById = raw.associateBy { it.tempId }
        val kept = mutableListOf<RawUiNode>()
        val seenBoundsLabel = HashMap<String, Int>() // key -> index in kept
        val droppedToSurvivorTempId = HashMap<Int, Int>()

        for (node in raw) {
            if (kept.size >= MAX_ELEMENTS) break
            val normLabel = if (node.isPassword) "*" else ScreenSnapshot.normalizeForMatch(node.displayLabel)
            val lB = node.bounds.left / 8
            val tB = node.bounds.top / 8
            val rB = node.bounds.right / 8
            val bB = node.bounds.bottom / 8
            val actionKey = "${if (node.clickable) 1 else 0}${if (node.editable) 1 else 0}"
            val exactKey = "${node.windowId}|$lB,$tB,$rB,$bB|$normLabel|$actionKey"

            val existingIdx = seenBoundsLabel[exactKey]
            if (existingIdx != null) {
                val existing = kept[existingIdx]
                // Prefer the node with a real viewId or direct text over a promoted wrapper.
                val newIsBetter = (node.text.isNotBlank() && existing.text.isBlank()) ||
                    (node.viewId.isNotBlank() && node.viewId != "0_resource_name_obfuscated" &&
                        (existing.viewId.isBlank() || existing.viewId == "0_resource_name_obfuscated"))
                if (newIsBetter) {
                    droppedToSurvivorTempId[existing.tempId] = node.tempId
                    kept[existingIdx] = node
                } else {
                    droppedToSurvivorTempId[node.tempId] = existing.tempId
                }
                continue
            }

            // Skip redundant non-clickable child label whose clickable ancestor ALREADY carries the exact same label.
            if (!node.clickable && !node.editable && !node.longClickable &&
                node.clickableAncestorTempId >= 0 &&
                normLabel.isNotEmpty() &&
                (node.viewId.isBlank() || node.viewId == "0_resource_name_obfuscated")
            ) {
                val ancestor = rawById[node.clickableAncestorTempId]
                if (ancestor != null) {
                    val ancNorm = if (ancestor.isPassword) "*" else ScreenSnapshot.normalizeForMatch(ancestor.displayLabel)
                    if (ancNorm == normLabel) {
                        continue
                    }
                }
            }

            seenBoundsLabel[exactKey] = kept.size
            kept.add(node)
        }

        // Build tempId -> final index map (following survivor redirects for deduplicated ancestors).
        val finalIndexByTempId = HashMap<Int, Int>(kept.size)
        kept.forEachIndexed { idx, node -> finalIndexByTempId[node.tempId] = idx }
        fun resolveFinalAncestor(tempId: Int): Int {
            var cur = tempId
            var guard = 0
            while (cur >= 0 && guard < 8) {
                finalIndexByTempId[cur]?.let { return it }
                cur = droppedToSurvivorTempId[cur] ?: return -1
                guard++
            }
            return -1
        }

        return kept.mapIndexed { idx, n ->
            val clampedRect = Rect(
                n.bounds.left.coerceIn(0, screenWidth.coerceAtLeast(1)),
                n.bounds.top.coerceIn(0, screenHeight.coerceAtLeast(1)),
                n.bounds.right.coerceIn(0, screenWidth.coerceAtLeast(1)),
                n.bounds.bottom.coerceIn(0, screenHeight.coerceAtLeast(1))
            )
            UiElement(
                index = idx,
                text = n.text,
                contentDescription = n.contentDescription,
                className = n.className,
                viewId = n.viewId,
                bounds = clampedRect,
                clickable = n.clickable,
                editable = n.editable,
                scrollable = n.scrollable,
                isPassword = n.isPassword,
                windowId = n.windowId,
                windowType = n.windowType,
                isFocused = n.isFocused,
                isEnabled = n.isEnabled,
                isChecked = n.isChecked,
                isSelected = n.isSelected,
                longClickable = n.longClickable,
                clickableAncestorIndex = if (n.clickableAncestorTempId >= 0) {
                    resolveFinalAncestor(n.clickableAncestorTempId)
                } else {
                    -1
                },
                actionableBounds = n.actionableBounds,
                childCombinedLabel = n.childCombinedLabel,
                depth = n.depth,
                node = n.nodeExtras
            )
        }
    }

    // --- Actions & Gestures ---

    suspend fun tapAt(x: Float, y: Float, durationMs: Long = 60L): Boolean {
        val (w, h) = getScreenSize()
        val safeX = x.coerceIn(1f, (w - 1).coerceAtLeast(1).toFloat())
        val safeY = y.coerceIn(1f, (h - 1).coerceAtLeast(1).toFloat())

        // Visual target ripple (prefers TYPE_ACCESSIBILITY_OVERLAY via TapIndicatorOverlay).
        TapIndicatorOverlay.showTap(this, safeX, safeY)
        return gestureController.tapAt(safeX, safeY, durationMs)
    }

    /** نقرة بلا انتظار — الوحيدة المسموحة من كود غير suspend على الخيط الرئيسي (راجع [SkydiveGesture.tapNoWait]). */
    fun tapNoWait(x: Float, y: Float): Boolean = gestureController.tapNoWait(x, y)

    suspend fun longPressAt(x: Float, y: Float, durationMs: Long = 650L): Boolean {
        val (w, h) = getScreenSize()
        val safeX = x.coerceIn(1f, (w - 1).coerceAtLeast(1).toFloat())
        val safeY = y.coerceIn(1f, (h - 1).coerceAtLeast(1).toFloat())
        TapIndicatorOverlay.showTap(this, safeX, safeY)
        return gestureController.longPressAt(safeX, safeY, durationMs)
    }

    suspend fun swipePath(
        points: List<Pair<Float, Float>>,
        durationMs: Long = 350L,
        addAntiFlingSettle: Boolean = false,
        startTimeMs: Long = 0L
    ): Boolean = gestureController.swipePath(points, durationMs, addAntiFlingSettle, startTimeMs)

    suspend fun dragBetween(
        fromX: Float,
        fromY: Float,
        toX: Float,
        toY: Float,
        durationMs: Long = 380L,
        holdBeforeMoveMs: Long = 0L
    ): Boolean = gestureController.dragBetween(fromX, fromY, toX, toY, durationMs, holdBeforeMoveMs)

    /**
     * Freedive Phase 5 — ضربة قلم متصلة (Path منحنيات Cubic Bézier جاهزة بإحداثيات الشاشة) داخل كانفس
     * تطبيق رسم خارجي. نفس مسار [SkydiveGesture.inkStroke] (تحقق من حركة الضربة قبلها في المنفّذ).
     */
    suspend fun inkStrokePath(path: Path, durationMs: Long): Boolean =
        gestureController.inkStroke(path, durationMs)

    suspend fun dragPhase(
        gestureId: Long,
        phase: String,
        x: Float,
        y: Float,
        durationMs: Long = 32L
    ): Boolean = gestureController.dragPhaseSuspend(gestureId, phase, x, y, durationMs)

    /**
     * Freedive Phase 1 — سحب عنصر إلى عنصر عبر Native Drag (API 32+) مع fallback لسحب بالمسار.
     * راجع [SkydiveGesture.dragElementToElement].
     */
    suspend fun dragElementToElement(
        from: UiElement,
        to: UiElement,
        durationMs: Long = 380L
    ): SkydiveGesture.DragMode = gestureController.dragElementToElement(from, to, durationMs)

    suspend fun dragElementToElement(
        from: UiElement,
        to: UiElement,
        fallbackFromX: Float,
        fallbackFromY: Float,
        fallbackToX: Float,
        fallbackToY: Float,
        durationMs: Long = 380L
    ): SkydiveGesture.DragMode = gestureController.dragElementToElement(
        from, to, fallbackFromX, fallbackFromY, fallbackToX, fallbackToY, durationMs
    )

    fun cancelActiveGesture(gestureId: Long? = null) = gestureController.cancelActiveGesture(gestureId)

    suspend fun findElementAndTap(query: String, snapshot: ScreenSnapshot? = null): UiElement? {
        val snap = snapshot ?: captureScreenSnapshot()
        val match = snap.findBestMatch(query, requireActionable = true) ?: return null
        val target = snap.findClickableTarget(match)
        val ok = tapAt(target.tapCenterX.toFloat(), target.tapCenterY.toFloat())
        return if (ok) target else null
    }

    /**
     * Direct AccessibilityNodeInfo ACTION_CLICK fallback for self-healing when a gesture tap
     * is blocked or produces no screen change.
     */
    fun performNodeClickFallback(el: UiElement): Boolean {
        val targetBounds = el.effectiveBounds
        val roots = mutableListOf<AccessibilityNodeInfo>()
        try {
            val winList = windows
            if (!winList.isNullOrEmpty()) {
                for (w in winList) {
                    if (el.windowId < 0 || w.id == el.windowId) {
                        w.root?.let { roots.add(it) }
                    }
                }
            }
        } catch (_: Throwable) {
        }
        if (roots.isEmpty()) {
            rootInActiveWindow?.let { roots.add(it) }
        }
        var clicked = false
        try {
            for (root in roots) {
                if (clicked) break
                val match = findMatchingLiveNode(root, targetBounds, el.viewId, el.text, el.contentDescription, 0)
                if (match != null) {
                    try {
                        var cur: AccessibilityNodeInfo? = match
                        var owned = cur !== root
                        var depth = 0
                        while (cur != null && depth < 6) {
                            if (cur.isClickable && cur.isEnabled) {
                                clicked = cur.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                                break
                            }
                            val parent = try {
                                cur.parent
                            } catch (_: Throwable) {
                                null
                            }
                            if (owned) safeRecycle(cur)
                            cur = parent
                            owned = cur !== null && cur !== root
                            depth++
                        }
                        if (cur != null && owned) safeRecycle(cur)
                    } catch (_: Throwable) {
                    }
                }
            }
        } finally {
            roots.forEach { safeRecycle(it) }
        }
        return clicked
    }

    private fun findMatchingLiveNode(
        node: AccessibilityNodeInfo,
        targetBounds: Rect,
        viewId: String,
        text: String,
        desc: String,
        depth: Int
    ): AccessibilityNodeInfo? {
        if (depth > MAX_TRAVERSAL_DEPTH) return null
        val rect = Rect()
        node.getBoundsInScreen(rect)
        if (ScreenSnapshot.boundsIoU(rect, targetBounds) > 0.78) {
            val idMatch = viewId.isBlank() || node.viewIdResourceName?.endsWith(viewId) == true
            val textMatch = text.isBlank() || node.text?.toString()?.trim() == text
            val descMatch = desc.isBlank() || node.contentDescription?.toString()?.trim() == desc
            if (idMatch && textMatch && descMatch) return node
        }
        for (i in 0 until node.childCount) {
            val child = try {
                node.getChild(i)
            } catch (_: Throwable) {
                null
            } ?: continue
            val found = findMatchingLiveNode(child, targetBounds, viewId, text, desc, depth + 1)
            if (found != null) {
                if (found !== child) safeRecycle(child)
                return found
            }
            safeRecycle(child)
        }
        return null
    }

    suspend fun tapSendButtonIfVisible(): Boolean {
        val snapshot = captureScreenSnapshot()
        val sendNode = snapshot.elements.firstOrNull { el ->
            val id = el.viewId.lowercase()
            val lbl = el.displayLabel.lowercase().trim()
            id == "send" || id.endsWith("_send") || id.contains("send_btn") ||
                lbl == "send" || lbl == "إرسال" || lbl == "ارسال"
        } ?: return false
        val target = snapshot.findClickableTarget(sendNode)
        return tapAt(target.tapCenterX.toFloat(), target.tapCenterY.toFloat())
    }

    suspend fun scroll(
        direction: String,
        distanceFraction: Float = 0.34f,
        durationMs: Long = 320L
    ): Boolean {
        val (w, h) = getScreenSize()
        val cx = w / 2f
        val half = (distanceFraction.coerceIn(0.20f, 0.65f)) / 2f
        val (startX, startY, endX, endY) = when (direction.lowercase()) {
            "down" -> floatArrayOf(cx, h * (0.52f + half), cx, h * (0.52f - half))
            "up" -> floatArrayOf(cx, h * (0.48f - half), cx, h * (0.48f + half))
            "left" -> floatArrayOf(w * 0.78f, h / 2f, w * 0.22f, h / 2f)
            "right" -> floatArrayOf(w * 0.22f, h / 2f, w * 0.78f, h / 2f)
            else -> floatArrayOf(cx, h * (0.52f + half), cx, h * (0.52f - half))
        }
        // Tiny settle segment kills RecyclerView fling inertia so lists stop where the finger stops.
        return gestureController.swipePath(
            points = listOf(startX to startY, endX to endY),
            durationMs = durationMs,
            addAntiFlingSettle = true
        )
    }

    @JvmOverloads
    fun typeText(text: String, allowClipboardFallback: Boolean = false): Boolean {
        return SkydiveEditor.typeText(
            service = this,
            text = text,
            targetWindowId = -1,
            allowClipboardFallback = allowClipboardFallback
        )
    }

    fun sendEditorKey(key: String, targetWindowId: Int = -1): Boolean {
        return SkydiveEditor.sendKey(
            service = this,
            rawChord = key,
            targetWindowId = targetWindowId
        )
    }

    /**
     * Freedive Phase 1 — إرسال البحث داخل الحقل المركّز عبر
     * InputConnection.performEditorAction(IME_ACTION_SEARCH) على API 33+ فقط
     * بعد التحقق من الحقل والنص (لا يفعل شيئاً على الأجهزة الأقدم).
     */
    fun submitViaInputConnection(expectedText: String? = null, targetWindowId: Int = -1): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        return SkydiveEditor.submitViaInputConnection(this, expectedText, targetWindowId)
    }

    fun getFocusedEditableInfo(): SkydiveEditor.FocusedEditableInfo? {
        return SkydiveEditor.getFocusedEditableInfo(this)
    }

    fun performGlobalActionSafe(actionName: String): Boolean {
        val actionId = when (actionName.trim().lowercase()) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents", "overview" -> GLOBAL_ACTION_RECENTS
            "notifications", "notification_shade" -> GLOBAL_ACTION_NOTIFICATIONS
            "quick_settings", "qs" -> GLOBAL_ACTION_QUICK_SETTINGS
            "power_dialog" -> GLOBAL_ACTION_POWER_DIALOG
            "lock_screen", "lock" -> GLOBAL_ACTION_LOCK_SCREEN
            "take_screenshot", "screenshot" -> GLOBAL_ACTION_TAKE_SCREENSHOT
            else -> return false
        }
        if (actionId != GLOBAL_ACTION_LOCK_SCREEN && isKeyguardLocked()) {
            return false
        }
        return try {
            performGlobalAction(actionId)
        } catch (e: Throwable) {
            Log.w(TAG, "performGlobalAction failed for $actionName", e)
            false
        }
    }

    // --- Screenshots & Adaptive Region Zoom ---

    suspend fun captureScreenshotBase64(
        maxWidth: Int = 540,
        jpegQuality: Int = 68,
        somSnapshot: ScreenSnapshot? = null,
        nativeFrameSink: ((Bitmap) -> Unit)? = null,
        frame: FrameRequest = FrameRequest()
    ): String? = captureScreenshotWithEpoch(maxWidth, jpegQuality, somSnapshot, nativeFrameSink, frame)?.base64

    /**
     * 🖌️ v2.1.0 — لقطة مصغّرة (64×64 افتراضياً) لمقارنة البكسل قبل/بعد إيماءات الرسم.
     * الرسم على الكانفس (Samsung Notes / PENUP) لا يغيّر شجرة إمكانية الوصول إطلاقاً، فهذه اللقطة
     * هي الدليل البديل الذي يمرّر إلى PixelVerifier.compare (مع استثناء صفوف شريط الحالة).
     */
    suspend fun captureVerificationThumb(
        sampleWidth: Int = 64,
        sampleHeight: Int = 64
    ): PixelVerifier.Thumb? {
        val w = sampleWidth.coerceIn(8, 128)
        val h = sampleHeight.coerceIn(8, 128)
        val full = captureSoftwareBitmap() ?: return null
        try {
            val scaled = Bitmap.createScaledBitmap(full, w, h, true)
            if (scaled !== full && !full.isRecycled) full.recycle()
            val pixels = IntArray(w * h)
            scaled.getPixels(pixels, 0, w, 0, 0, w, h)
            if (!scaled.isRecycled) scaled.recycle()
            return PixelVerifier.thumbFromArgb(pixels, w, h)
        } catch (e: Throwable) {
            Log.w(TAG, "captureVerificationThumb failed", e)
            try {
                if (!full.isRecycled) full.recycle()
            } catch (_: Throwable) {
            }
            return null
        }
    }

    /**
     * t_684b3f7d: إطار مصغّر رخيص (48×48 افتراضياً) للتحقق من «هل تغيّرت الشاشة بعد Back؟» من كود
     * non-blocking fallback loop on the main thread). Accessibility trees may occasionally stay unchanged
     * تبقى مطابقة حرفياً بعد Back بينما الشاشة المرئية تغيّرت — الفريم هو الدليل.
     *
     * takeScreenshot يُستدعى بـ[frameThumbExecutor] الخلفي + CountDownLatch (لا mainExecutor) حتى لا
     * يحدث deadlock مع الخيط الرئيسي المنتظر. يُرجع null عند تعذّر الالتقاط/المهلة (المنفّذ يرجع لسلوك
     * الشجرة). التكلفة: لقطة واحدة ثم تصغيرها لـ[sampleSize]² وتحرير الأصل فوراً.
     */
    fun captureFrameThumbBlocking(
        sampleSize: Int = 48,
        timeoutMs: Long = 1200L
    ): PixelVerifier.Thumb? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        val n = sampleSize.coerceIn(16, 128)
        val latch = java.util.concurrent.CountDownLatch(1)
        val holder = java.util.concurrent.atomic.AtomicReference<Bitmap?>(null)
        val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                frameThumbExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        try {
                            val hwBuffer = screenshot.hardwareBuffer
                            val hwBitmap = Bitmap.wrapHardwareBuffer(hwBuffer, screenshot.colorSpace)
                            hwBuffer.close()
                            if (hwBitmap != null) {
                                val swBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, true)
                                hwBitmap.recycle()
                                if (timedOut.get()) {
                                    if (swBitmap != null && !swBitmap.isRecycled) swBitmap.recycle()
                                } else {
                                    holder.set(swBitmap)
                                }
                            }
                        } catch (_: Throwable) {
                        } finally {
                            latch.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        latch.countDown()
                    }
                }
            )
            if (!latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                timedOut.set(true)
                holder.getAndSet(null)?.let { b ->
                    try {
                        if (!b.isRecycled) b.recycle()
                    } catch (_: Throwable) {
                    }
                }
                return null
            }
        } catch (_: Throwable) {
            timedOut.set(true)
            return null
        }
        val full = holder.getAndSet(null) ?: return null
        return try {
            val scaled = Bitmap.createScaledBitmap(full, n, n, true)
            if (scaled !== full && !full.isRecycled) full.recycle()
            val pixels = IntArray(n * n)
            scaled.getPixels(pixels, 0, n, 0, 0, n, n)
            if (!scaled.isRecycled) scaled.recycle()
            PixelVerifier.thumbFromArgb(pixels, n, n)
        } catch (_: Throwable) {
            try {
                if (!full.isRecycled) full.recycle()
            } catch (_: Throwable) {
            }
            null
        }
    }

    /**
     * 🖌️ v2.1.2 — إطار تشخيص رسم محفوظ: لقطة مصغّرة (أكبر بُعد ≤ [maxDim] — 360px افتراضيًا) بثلاث صور:
     * ARGB (لإحصاء bbox داخل/خارج) + بايتات JPEG (للحفظ في `filesDir/run_debug/draw_<ts>_before|after.jpg`).
     * تُستخدم لآخر 3 إيماءات رسم فقط — لنرى بعيننا هل ظهر خط على كانفس PENUP/Samsung Notes.
     */
    suspend fun captureDrawDebugFrame(
        maxDim: Int = DrawDebugRecorder.MAX_DIM_PX,
        jpegQuality: Int = DrawDebugRecorder.JPEG_QUALITY
    ): DrawDebugRecorder.Frame? {
        // Diagnostic frame only: do not delay drawing if the system rejects it.
        val full = captureSoftwareBitmap(FrameRequest(maxWaitMs = 0L)) ?: return null
        return try {
            val limit = maxDim.coerceIn(32, 720)
            val scale = minOf(
                limit.toFloat() / full.width.toFloat(),
                limit.toFloat() / full.height.toFloat(),
                1f
            )
            val w = (full.width * scale).toInt().coerceAtLeast(1)
            val h = (full.height * scale).toInt().coerceAtLeast(1)
            val scaled = if (w != full.width || h != full.height) {
                Bitmap.createScaledBitmap(full, w, h, true).also {
                    if (it !== full && !full.isRecycled) full.recycle()
                }
            } else full
            val pixels = IntArray(w * h)
            scaled.getPixels(pixels, 0, w, 0, 0, w, h)
            val out = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(25, 95), out)
            if (!scaled.isRecycled) scaled.recycle()
            DrawDebugRecorder.Frame(w, h, pixels, out.toByteArray())
        } catch (e: Throwable) {
            Log.w(TAG, "captureDrawDebugFrame failed", e)
            try {
                if (!full.isRecycled) full.recycle()
            } catch (_: Throwable) {
            }
            null
        }
    }

    suspend fun captureRawScreenshotBase64(
        maxWidth: Int = 720,
        jpegQuality: Int = 78
    ): String? = captureScreenshotWithEpoch(maxWidth, jpegQuality, somSnapshot = null)?.base64

    /**
     * t_c367c780 — لقطة أثر كاملة الدقة فقط (بلا تحجيم/SoM) تُمرَّر لـ[onBitmap] (تأخذ نسختها وتحرّرها)،
     * تُستخدم لخطوات لم تلتقط فيها الحلقة صورة للموديل (skipNextScreenshot / Vision OFF / zoom crop).
     */
    suspend fun captureTraceNativeFrame(onBitmap: (Bitmap) -> Unit): Boolean {
        val bmp = captureSoftwareBitmap(FrameRequest(reuseWithinMs = TRACE_REUSE_MS, maxWaitMs = 0L)) ?: return false
        return try {
            onBitmap(bmp)
            true
        } catch (_: Throwable) {
            false
        } finally {
            try {
                if (!bmp.isRecycled) bmp.recycle()
            } catch (_: Throwable) {
            }
        }
    }

    suspend fun captureScreenshotWithEpoch(
        maxWidth: Int = 540,
        jpegQuality: Int = 68,
        somSnapshot: ScreenSnapshot? = null,
        nativeFrameSink: ((Bitmap) -> Unit)? = null,
        frame: FrameRequest = FrameRequest()
    ): CapturedScreenshot? {
        val swBitmap = captureSoftwareBitmap(frame) ?: return null
        // t_c367c780: تمرير اللقطة الكاملة (native) لطالب الأثر (يأخذ نسخة قابلة للتعديل ويكتبها بالخلفية).
        if (nativeFrameSink != null) {
            try {
                nativeFrameSink(swBitmap)
            } catch (_: Throwable) {
            }
        }
        val gen = interactionGeneration
        val winGen = windowGeneration
        val ts = System.currentTimeMillis()
        return try {
            val scaled = if (swBitmap.width > maxWidth && maxWidth > 0) {
                val ratio = maxWidth.toFloat() / swBitmap.width.toFloat()
                val targetH = (swBitmap.height * ratio).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(swBitmap, maxWidth, targetH, true).also {
                    if (it !== swBitmap) swBitmap.recycle()
                }
            } else {
                swBitmap
            }
            val working = if (somSnapshot != null) {
                val mutable = if (scaled.isMutable) scaled else {
                    scaled.copy(Bitmap.Config.ARGB_8888, true).also { scaled.recycle() }
                }
                drawSetOfMarkBadgesOnBitmap(mutable, somSnapshot)
                mutable
            } else {
                scaled
            }
            val outW = working.width
            val outH = working.height
            val out = ByteArrayOutputStream()
            working.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(25, 95), out)
            working.recycle()
            CapturedScreenshot(
                base64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP),
                width = outW,
                height = outH,
                generation = gen,
                windowGeneration = winGen,
                capturedAtMs = ts
            )
        } catch (e: Throwable) {
            Log.w(TAG, "Screenshot encode failed", e)
            try {
                if (!swBitmap.isRecycled) swBitmap.recycle()
            } catch (_: Throwable) {
            }
            null
        }
    }

    /**
     * Captures a high-resolution cropped region of the screen so the VLM can inspect crowded
     * icon bars or tiny Arabic labels. Accepts normalized coordinates in either `0f..1f` OR
     * `0f..1000f` (auto-detected when any coordinate exceeds 1.5f).
     */
    suspend fun captureCroppedRegionBase64(
        leftNorm: Float,
        topNorm: Float,
        rightNorm: Float,
        bottomNorm: Float,
        maxWidth: Int = 720,
        jpegQuality: Int = 82,
        somSnapshot: ScreenSnapshot? = null,
        nativeFrameSink: ((Bitmap) -> Unit)? = null,
        frame: FrameRequest = FrameRequest()
    ): String? {
        val full = captureSoftwareBitmap(frame) ?: return null
        if (nativeFrameSink != null) {
            try {
                nativeFrameSink(full)
            } catch (_: Throwable) {
            }
        }
        return try {
            val scaleFactor = if (maxOf(leftNorm, topNorm, rightNorm, bottomNorm) > 1.5f) 1000f else 1f
            var l = (leftNorm / scaleFactor).coerceIn(0f, 1f)
            var t = (topNorm / scaleFactor).coerceIn(0f, 1f)
            var r = (rightNorm / scaleFactor).coerceIn(0f, 1f)
            var b = (bottomNorm / scaleFactor).coerceIn(0f, 1f)
            if (r < l) {
                val tmp = l; l = r; r = tmp
            }
            if (b < t) {
                val tmp = t; t = b; b = tmp
            }
            // Guarantee a usable minimum crop window (at least 8% of each axis).
            if (r - l < 0.08f) {
                val mid = (l + r) / 2f
                l = (mid - 0.04f).coerceIn(0f, 0.92f)
                r = (l + 0.08f).coerceAtMost(1f)
            }
            if (b - t < 0.08f) {
                val mid = (t + b) / 2f
                t = (mid - 0.04f).coerceIn(0f, 0.92f)
                b = (t + 0.08f).coerceAtMost(1f)
            }

            val cropLeft = (l * full.width).toInt().coerceIn(0, (full.width - 1).coerceAtLeast(0))
            val cropTop = (t * full.height).toInt().coerceIn(0, (full.height - 1).coerceAtLeast(0))
            val cropRight = (r * full.width).toInt().coerceIn(cropLeft + 1, full.width)
            val cropBottom = (b * full.height).toInt().coerceIn(cropTop + 1, full.height)
            val cropW = (cropRight - cropLeft).coerceAtLeast(1)
            val cropH = (cropBottom - cropTop).coerceAtLeast(1)

            val cropped = Bitmap.createBitmap(full, cropLeft, cropTop, cropW, cropH)
            if (cropped !== full) full.recycle()

            val targetW = if (maxWidth > 0 && cropped.width > maxWidth) maxWidth else cropped.width
            val targetH = if (targetW != cropped.width) {
                (cropped.height * (targetW.toFloat() / cropped.width.toFloat())).toInt().coerceAtLeast(1)
            } else {
                cropped.height
            }
            val working = if (targetW != cropped.width) {
                Bitmap.createScaledBitmap(cropped, targetW, targetH, true).also {
                    if (it !== cropped) cropped.recycle()
                }
            } else {
                cropped
            }
            val mutable = if (somSnapshot != null) {
                val m = if (working.isMutable) working else {
                    working.copy(Bitmap.Config.ARGB_8888, true).also { working.recycle() }
                }
                drawSetOfMarkBadgesOnRegion(
                    bitmap = m,
                    snapshot = somSnapshot,
                    cropLeftNorm = l,
                    cropTopNorm = t,
                    cropRightNorm = r,
                    cropBottomNorm = b
                )
                m
            } else {
                working
            }

            val out = ByteArrayOutputStream()
            mutable.compress(Bitmap.CompressFormat.JPEG, jpegQuality.coerceIn(30, 95), out)
            mutable.recycle()
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } catch (e: Throwable) {
            Log.w(TAG, "Cropped screenshot failed", e)
            try {
                if (!full.isRecycled) full.recycle()
            } catch (_: Throwable) {
            }
            null
        }
    }

    /**
     * v2.1.0 «جامع القوائم» (scroll-and-collect): يمرّر الحاوية القابلة للتمرير عبر
     * AccessibilityNodeInfo.performAction(ACTION_SCROLL_FORWARD) (مع سحب احتياطي إن لم يدعمها التطبيق)
     * ويجمع عناصر كل تمريرة في قائمة موحّدة بلا تكرار (ListCollectReconciler). يتوقف عند عدم ظهور
     * عناصر جديدة مرتين متتاليتين، أو بلوغ maxScrolls، أو لمس المستخدم للشاشة.
     */
    suspend fun collectScrollableList(maxScrolls: Int = 6, maxItems: Int = 400): CollectedList {
        val startGen = interactionGeneration
        val (w, h) = getScreenSize()
        val limit = maxScrolls.coerceIn(1, 12)
        val cap = maxItems.coerceIn(10, 800)
        val reconciler = ListCollectReconciler(cap)
        var scrolls = 0
        var zeroNewStreak = 0
        var usedNodeAction = false
        var stopReason = ListCollectStopReason.HIT_MAX_SCROLLS
        for (pass in 0..limit) {
            if (interactionGeneration != startGen) {
                return CollectedList(
                    ok = false,
                    items = reconciler.items(),
                    scrolls = scrolls,
                    note = "توقف الجمع: المستخدم لمس الشاشة",
                    stopReason = ListCollectStopReason.USER_INTERRUPTED
                )
            }
            val snap = captureScreenSnapshot()
            if (snap.elements.isEmpty() && pass == 0) {
                return CollectedList(
                    ok = false,
                    items = emptyList(),
                    scrolls = 0,
                    note = "شجرة الواجهة فارغة — لا يمكن جمع القائمة",
                    stopReason = ListCollectStopReason.NO_SCROLLABLE
                )
            }
            val added = reconciler.addSnapshotElements(snap.elements, w, h)
            if (reconciler.size >= cap) {
                stopReason = ListCollectStopReason.HIT_MAX_ITEMS
                break
            }
            if (pass > 0 && added == 0) {
                zeroNewStreak++
                if (zeroNewStreak >= 2) {
                    stopReason = ListCollectStopReason.REACHED_END
                    break
                }
            } else {
                zeroNewStreak = 0
            }
            if (pass >= limit) {
                stopReason = ListCollectStopReason.HIT_MAX_SCROLLS
                break
            }
            val acted = performScrollForwardOnScrollableNode()
            if (acted) {
                usedNodeAction = true
            } else {
                // Fallback: نفس مسار السحب الهادئ المعتمد (بلا قفز/Fling).
                scroll("down", distanceFraction = 0.44f, durationMs = 480L)
            }
            scrolls++
            delay(430L)
        }
        val items = reconciler.items()
        if (items.isEmpty()) {
            return CollectedList(
                ok = false,
                items = emptyList(),
                scrolls = scrolls,
                note = "لم يُعثر على عناصر نصية قابلة للجمع",
                stopReason = ListCollectStopReason.NO_SCROLLABLE
            )
        }
        val mode = if (usedNodeAction) "ACTION_SCROLL_FORWARD" else "سحب احتياطي"
        val reasonTag = when (stopReason) {
            ListCollectStopReason.REACHED_END -> "وصل لنهاية القائمة"
            ListCollectStopReason.HIT_MAX_ITEMS -> "بلغ حد العناصر ($cap)"
            ListCollectStopReason.HIT_MAX_SCROLLS -> "بلغ حد التمريرات ($limit)"
            ListCollectStopReason.USER_INTERRUPTED -> "توقف بلمسة المستخدم"
            ListCollectStopReason.NO_SCROLLABLE -> "لا توجد قائمة قابلة للتمرير"
        }
        return CollectedList(
            ok = true,
            items = items,
            scrolls = scrolls,
            note = "جُمع ${items.size} عنصر بعد $scrolls تمرير ($mode · $reasonTag)",
            stopReason = stopReason
        )
    }

    /**
     * يبحث في شجرة النافذة النشطة عن أكبر عقدة isScrollable قابلة للتمرير (لها أبناء)
     * وينفّذ عليها ACTION_SCROLL_FORWARD. تُرجع false إن لم توجد أو رفض التطبيق الإجراء
     * (حينها يعود الجامع إلى سحب الإيماءة).
     */
    private fun performScrollForwardOnScrollableNode(): Boolean {
        val roots = ArrayList<AccessibilityNodeInfo>(2)
        try {
            val ws = try { windows } catch (_: Throwable) { null }
            val focusedApps = ws.orEmpty()
                .filter {
                    it.displayId == Display.DEFAULT_DISPLAY &&
                        it.type == AccessibilityWindowInfo.TYPE_APPLICATION
                }
                .sortedWith(
                    compareByDescending<AccessibilityWindowInfo> { it.isFocused }
                        .thenByDescending { it.isActive }
                        .thenByDescending { it.layer }
                )
            for (w in focusedApps) {
                val r = try { w.root } catch (_: Throwable) { null } ?: continue
                val rPkg = r.packageName?.toString().orEmpty()
                if (rPkg == packageName && focusedApps.size > 1) {
                    safeRecycle(r)
                    continue
                }
                roots.add(r)
            }
            if (roots.isEmpty()) {
                rootInActiveWindow?.let { roots.add(it) }
            }
        } catch (_: Throwable) {
        }
        if (roots.isEmpty()) return false
        val owned = ArrayList<AccessibilityNodeInfo>()
        var best: AccessibilityNodeInfo? = null
        var bestArea = -1L
        try {
            for (root in roots) {
                val queue = java.util.ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
                queue.add(root to 0)
                var visited = 0
                while (queue.isNotEmpty() && visited < 140) {
                    val pair = queue.poll() ?: break
                    val node = pair.first
                    val depth = pair.second
                    visited++
                    try {
                        if (node.isVisibleToUser && node.isScrollable && node.childCount > 0) {
                            val r = Rect()
                            node.getBoundsInScreen(r)
                            val area = r.width().coerceAtLeast(0).toLong() * r.height().coerceAtLeast(0).toLong()
                            if (area > bestArea) {
                                bestArea = area
                                best = node
                            }
                        }
                    } catch (_: Throwable) {
                    }
                    if (depth < 12) {
                        val count = try { node.childCount } catch (_: Throwable) { 0 }
                        for (i in 0 until count) {
                            val child = try { node.getChild(i) } catch (_: Throwable) { null } ?: continue
                            owned.add(child)
                            queue.add(child to depth + 1)
                        }
                    }
                }
            }
            val target = best ?: return false
            return try {
                target.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            } catch (_: Throwable) {
                false
            }
        } finally {
            for (n in owned) {
                if (roots.none { it === n }) safeRecycle(n)
            }
            for (r in roots) safeRecycle(r)
        }
    }

    /** Releases any retained shared screenshot frame. */
    suspend fun releaseSharedFrame() {
        screenshotMutex.withLock { dropSharedFrame() }
    }

    private suspend fun captureSoftwareBitmap(request: FrameRequest = FrameRequest()): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        return screenshotMutex.withLock {
            val now = SystemClock.elapsedRealtime()
            val shared = sharedFrame
            if (shared != null && ScreenshotRetryPolicy.canReuse(
                    ageMs = now - shared.takenAtMs,
                    reuseWithinMs = request.reuseWithinMs,
                    sameInteraction = shared.interactionGen == interactionGeneration,
                    sameWindow = shared.windowGen == windowGeneration
                )
            ) {
                // Callers recycle the returned bitmap, so hand out a copy when keeping the frame.
                val copy = if (request.keepForReuse) copyOrNull(shared.bitmap) else null
                if (copy != null) return@withLock copy
                sharedFrame = null
                return@withLock shared.bitmap
            }
            dropSharedFrame()
            val interactionGen = interactionGeneration
            val windowGen = windowGeneration
            val fresh = takeScreenshotWithRetry(request.maxWaitMs)
            if (fresh != null && request.keepForReuse) {
                copyOrNull(fresh)?.let { copy ->
                    sharedFrame = SharedFrame(copy, SystemClock.elapsedRealtime(), interactionGen, windowGen)
                }
            }
            fresh
        }
    }

    private fun copyOrNull(bitmap: Bitmap): Bitmap? = try {
        bitmap.copy(Bitmap.Config.ARGB_8888, true)
    } catch (_: Throwable) {
        null
    }

    private fun dropSharedFrame() {
        val old = sharedFrame ?: return
        sharedFrame = null
        if (!old.bitmap.isRecycled) old.bitmap.recycle()
    }

    private suspend fun takeScreenshotWithRetry(maxWaitMs: Long): Bitmap? {
        var attempt = 0
        var waitedMs = 0L
        while (true) {
            val requestedAt = SystemClock.elapsedRealtime()
            val outcome = withTimeoutOrNull(SCREENSHOT_REPLY_TIMEOUT_MS) { takeScreenshotOnce() }
                ?: ShotOutcome(null, ScreenshotRetryPolicy.ERROR_NO_REPLY)
            if (outcome.bitmap != null) {
                lastShotAcceptedAtMs = requestedAt
                lastScreenshotFailure = ""
                return outcome.bitmap
            }
            val waitMs = ScreenshotRetryPolicy.nextDelayMs(
                errorCode = outcome.errorCode,
                attempt = attempt,
                sinceAcceptedMs = if (lastShotAcceptedAtMs > 0L) requestedAt - lastShotAcceptedAtMs else -1L,
                waitedMs = waitedMs,
                maxWaitMs = maxWaitMs
            )
            if (waitMs < 0L) {
                lastScreenshotFailure = ScreenshotRetryPolicy.describe(outcome.errorCode)
                Log.w(TAG, "takeScreenshot failed: code=${outcome.errorCode} attempts=${attempt + 1} waited=${waitedMs}ms")
                return null
            }
            delay(waitMs)
            waitedMs += waitMs
            attempt++
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun takeScreenshotOnce(): ShotOutcome = suspendCancellableCoroutine { cont ->
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val swBitmap = try {
                            val hwBuffer = screenshot.hardwareBuffer
                            val hwBitmap = Bitmap.wrapHardwareBuffer(hwBuffer, screenshot.colorSpace)
                            hwBuffer.close()
                            hwBitmap?.copy(Bitmap.Config.ARGB_8888, true).also { hwBitmap?.recycle() }
                        } catch (_: Throwable) {
                            null
                        }
                        when {
                            !cont.isActive -> swBitmap?.recycle()
                            swBitmap == null ->
                                cont.resume(ShotOutcome(null, ScreenshotRetryPolicy.ERROR_EMPTY_BUFFER))
                            else -> cont.resume(ShotOutcome(swBitmap))
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        if (cont.isActive) cont.resume(ShotOutcome(null, errorCode))
                    }
                }
            )
        } catch (e: Throwable) {
            Log.w(TAG, "takeScreenshot request failed", e)
            if (cont.isActive) cont.resume(ShotOutcome(null, ScreenshotRetryPolicy.ERROR_EXCEPTION))
        }
    }

    private fun safeRecycle(node: AccessibilityNodeInfo?) {
        try {
            @Suppress("DEPRECATION")
            node?.recycle()
        } catch (_: Throwable) {
        }
    }

    companion object {
        private const val TAG = "SkydiveA11yService"
        private const val SCREENSHOT_REPLY_TIMEOUT_MS = 3_000L
        private const val TRACE_REUSE_MS = 600L
        private const val MAX_TRAVERSAL_DEPTH = 36
        private const val MAX_RAW_ELEMENTS = 420
        private const val MAX_ELEMENTS = 220

        @Volatile
        var instance: SkydiveAccessibilityService? = null
            private set

        fun isRunning(): Boolean = instance != null

        fun drawSetOfMarkBadgesOnBitmap(bitmap: Bitmap, snapshot: ScreenSnapshot) {
            drawSetOfMarkBadgesOnRegion(
                bitmap = bitmap,
                snapshot = snapshot,
                cropLeftNorm = 0f,
                cropTopNorm = 0f,
                cropRightNorm = 1f,
                cropBottomNorm = 1f
            )
        }

        /**
         * Draws crisp, high-contrast Set-of-Mark numbered badges scaled proportionally to bitmap size,
         * with collision-avoiding placement so adjacent badges never obscure each other.
         */
        fun drawSetOfMarkBadgesOnRegion(
            bitmap: Bitmap,
            snapshot: ScreenSnapshot,
            cropLeftNorm: Float,
            cropTopNorm: Float,
            cropRightNorm: Float,
            cropBottomNorm: Float
        ) {
            val canvas = Canvas(bitmap)
            val screenW = snapshot.screenWidth.coerceAtLeast(1).toFloat()
            val screenH = snapshot.screenHeight.coerceAtLeast(1).toFloat()
            val cropL = cropLeftNorm * screenW
            val cropT = cropTopNorm * screenH
            val cropW = ((cropRightNorm - cropLeftNorm) * screenW).coerceAtLeast(1f)
            val cropH = ((cropBottomNorm - cropTopNorm) * screenH).coerceAtLeast(1f)
            val sx = bitmap.width.toFloat() / cropW
            val sy = bitmap.height.toFloat() / cropH

            // Scale strokes and label typography cleanly for both 540px previews and 900px zooms.
            val uiScale = (bitmap.width / 540f).coerceIn(0.85f, 1.85f)
            val strokeW = 2f * uiScale
            val badgeOutlineW = 1.5f * uiScale
            val fontSize = 13.5f * uiScale
            val padH = 4.5f * uiScale
            val badgeH = 18.5f * uiScale
            val cornerR = 4.5f * uiScale

            val outerBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(175, 15, 23, 42)
                style = Paint.Style.STROKE
                strokeWidth = strokeW + 1.4f * uiScale
            }
            val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = strokeW
            }
            val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
            }
            val badgeBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(245, 15, 23, 42)
                style = Paint.Style.STROKE
                strokeWidth = badgeOutlineW
            }
            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = fontSize
                typeface = Typeface.DEFAULT_BOLD
            }
            val fontMetrics = textPaint.fontMetrics
            val textBaselineOffset = (badgeH - (fontMetrics.bottom - fontMetrics.top)) / 2f - fontMetrics.top

            val placedBadges = mutableListOf<RectF>()
            val items = snapshot.interactiveElementsForSom(ScreenSnapshot.DEFAULT_SOM_MAX_COUNT)
            val maxBmpX = bitmap.width.toFloat()
            val maxBmpY = bitmap.height.toFloat()

            for (el in items) {
                val rawL = (el.bounds.left - cropL) * sx
                val rawT = (el.bounds.top - cropT) * sy
                val rawR = (el.bounds.right - cropL) * sx
                val rawB = (el.bounds.bottom - cropT) * sy
                if (rawR <= 2f || rawB <= 2f || rawL >= maxBmpX - 2f || rawT >= maxBmpY - 2f) continue

                val left = rawL.coerceIn(0f, maxBmpX)
                val top = rawT.coerceIn(0f, maxBmpY)
                val right = rawR.coerceIn(0f, maxBmpX)
                val bottom = rawB.coerceIn(0f, maxBmpY)
                if (right - left < 6f || bottom - top < 6f) continue

                when {
                    el.editable -> {
                        boxPaint.color = Color.argb(215, 245, 158, 11) // Amber
                        badgeBgPaint.color = Color.argb(242, 217, 119, 6)
                    }
                    el.isChecked || el.isSelected -> {
                        boxPaint.color = Color.argb(210, 16, 185, 129) // Emerald
                        badgeBgPaint.color = Color.argb(242, 5, 150, 105)
                    }
                    else -> {
                        boxPaint.color = Color.argb(200, 0, 229, 255) // Cyan
                        badgeBgPaint.color = Color.argb(242, 220, 38, 38) // High-contrast red
                    }
                }

                canvas.drawRect(left, top, right, bottom, outerBoxPaint)
                canvas.drawRect(left, top, right, bottom, boxPaint)

                val label = "${el.index}"
                val badgeW = (textPaint.measureText(label) + padH * 2f).coerceAtLeast(badgeH)

                val badgeRect = pickBestBadgeRect(
                    left = left,
                    top = top,
                    right = right,
                    bottom = bottom,
                    badgeW = badgeW,
                    badgeH = badgeH,
                    maxX = maxBmpX,
                    maxY = maxBmpY,
                    placed = placedBadges
                )
                placedBadges.add(badgeRect)

                canvas.drawRoundRect(badgeRect, cornerR, cornerR, badgeBgPaint)
                canvas.drawRoundRect(badgeRect, cornerR, cornerR, badgeBorderPaint)
                canvas.drawText(label, badgeRect.left + padH, badgeRect.top + textBaselineOffset, textPaint)
            }
        }

        private fun pickBestBadgeRect(
            left: Float,
            top: Float,
            right: Float,
            bottom: Float,
            badgeW: Float,
            badgeH: Float,
            maxX: Float,
            maxY: Float,
            placed: List<RectF>
        ): RectF {
            val candidates = listOf(
                // Above top-left (keeps small icon text unobstructed)
                left to (top - badgeH - 1f),
                // Inside top-left
                left to top,
                // Top-right inside / above
                (right - badgeW) to (top - badgeH - 1f),
                (right - badgeW) to top,
                // Bottom-left / below
                left to (bottom + 1f),
                left to (bottom - badgeH),
                // Bottom-right / below
                (right - badgeW) to (bottom + 1f),
                (right - badgeW) to (bottom - badgeH)
            )
            var bestRect: RectF? = null
            var bestOverlap = Float.MAX_VALUE
            val maxLeft = (maxX - badgeW).coerceAtLeast(0f)
            val maxTop = (maxY - badgeH).coerceAtLeast(0f)

            for ((rawX, rawY) in candidates) {
                val bx = rawX.coerceIn(0f, maxLeft)
                val by = rawY.coerceIn(0f, maxTop)
                val cand = RectF(bx, by, bx + badgeW, by + badgeH)
                var overlap = 0f
                for (p in placed) {
                    val ox = (minOf(cand.right, p.right) - maxOf(cand.left, p.left)).coerceAtLeast(0f)
                    val oy = (minOf(cand.bottom, p.bottom) - maxOf(cand.top, p.top)).coerceAtLeast(0f)
                    overlap += ox * oy
                }
                if (overlap == 0f) return cand
                if (overlap < bestOverlap) {
                    bestOverlap = overlap
                    bestRect = cand
                }
            }
            return bestRect ?: RectF(left.coerceIn(0f, maxLeft), top.coerceIn(0f, maxTop),
                left.coerceIn(0f, maxLeft) + badgeW, top.coerceIn(0f, maxTop) + badgeH)
        }
    }
}
