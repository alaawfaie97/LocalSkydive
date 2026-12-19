package com.localskydive.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Context
import android.os.PowerManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

/**
 * Window safety & navigation policy adapted from Joyride's SkydiveWindows.
 * Core rule methods use pure Kotlin integer constants so they are directly unit-testable on the JVM.
 */
object WindowPolicy {
    // Mirror Android framework constants for pure-JVM unit testing.
    const val WINDOW_TYPE_APPLICATION = 1          // AccessibilityWindowInfo.TYPE_APPLICATION
    const val WINDOW_TYPE_INPUT_METHOD = 2         // AccessibilityWindowInfo.TYPE_INPUT_METHOD
    const val WINDOW_TYPE_SYSTEM = 3               // AccessibilityWindowInfo.TYPE_SYSTEM
    const val WINDOW_TYPE_ACCESSIBILITY_OVERLAY = 4 // AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY

    // Mirror AccessibilityEvent type constants for pure-JVM unit testing.
    const val EVENT_TYPE_VIEW_FOCUSED = 0x00000008         // AccessibilityEvent.TYPE_VIEW_FOCUSED
    const val EVENT_TYPE_WINDOW_STATE_CHANGED = 0x00000020 // AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
    const val EVENT_TYPE_WINDOW_CONTENT_CHANGED = 0x00000800 // AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
    const val EVENT_TYPE_WINDOWS_CHANGED = 0x00400000      // AccessibilityEvent.TYPE_WINDOWS_CHANGED

    const val INPUT_TYPE_MASK_CLASS = 0x0f         // InputType.TYPE_MASK_CLASS
    const val INPUT_TYPE_MASK_VARIATION = 0xff0    // InputType.TYPE_MASK_VARIATION
    const val INPUT_TYPE_CLASS_TEXT = 0x01         // InputType.TYPE_CLASS_TEXT

    const val SYSTEM_UI_PACKAGE = "com.android.systemui"

    private val PASSIVE_SYSTEM_CHROME_PACKAGES: Set<String> = setOf(
        SYSTEM_UI_PACKAGE,
        "com.samsung.android.app.cocktailbarservice"
    )

    data class WindowCandidate(
        val packageName: String,
        val windowType: Int,
        val isFocused: Boolean,
        val isActive: Boolean,
        val isSystemNavigationPanel: Boolean = false
    )

    val ALLOWED_SYSTEM_PANEL_IDS: List<String> = listOf(
        "notification_stack_scroller",
        "qs_panel",
        "quick_settings_panel",
        "volume_panel_expand_view_contents",
        "VolumePanel"
    )

    val PERMISSION_CONTROLLER_PACKAGES: Set<String> = setOf(
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller"
    )

    val PACKAGE_INSTALLER_PACKAGES: Set<String> = setOf(
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.samsung.android.packageinstaller"
    )

    val BLOCKED_PERMISSION_AND_INSTALLER_PACKAGES: Set<String> =
        PERMISSION_CONTROLLER_PACKAGES + PACKAGE_INSTALLER_PACKAGES

    private val SENSITIVE_INPUT_TYPES: Set<Int> = setOf(
        0x81, // TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_PASSWORD
        0x91, // TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        0xe1, // TYPE_CLASS_TEXT | TYPE_TEXT_VARIATION_WEB_PASSWORD
        0x12  // TYPE_CLASS_NUMBER | TYPE_NUMBER_VARIATION_PASSWORD
    )

    enum class BlockReason {
        NONE,
        KEYGUARD_LOCKED,
        SCREEN_OFF,
        NON_PRIMARY_DISPLAY,
        EMPTY_PACKAGE,
        SELF_PACKAGE,
        PERMISSION_CONTROLLER,
        PACKAGE_INSTALLER,
        SYSTEM_DIALOG_OR_NON_PANEL,
        UNSUPPORTED_WINDOW_TYPE
    }

    data class EvaluationResult(
        val allowed: Boolean,
        val reason: BlockReason = BlockReason.NONE
    )

    fun isPermissionControllerPackage(pkg: String?): Boolean {
        val norm = pkg?.trim()?.lowercase().orEmpty()
        return norm in PERMISSION_CONTROLLER_PACKAGES
    }

    fun isPackageInstallerPackage(pkg: String?): Boolean {
        val norm = pkg?.trim()?.lowercase().orEmpty()
        return norm in PACKAGE_INSTALLER_PACKAGES
    }

    fun isPermissionOrInstallerPackage(pkg: String?): Boolean {
        val norm = pkg?.trim()?.lowercase().orEmpty()
        return norm in BLOCKED_PERMISSION_AND_INSTALLER_PACKAGES
    }

    fun isSensitiveInputType(inputType: Int): Boolean {
        return (inputType and (INPUT_TYPE_MASK_CLASS or INPUT_TYPE_MASK_VARIATION)) in SENSITIVE_INPUT_TYPES
    }

    fun isAllowedSystemPanelId(viewIdResourceName: String?): Boolean {
        if (viewIdResourceName.isNullOrBlank()) return false
        val id = viewIdResourceName.substringAfterLast('/')
        return ALLOWED_SYSTEM_PANEL_IDS.any { allowed ->
            id == allowed || viewIdResourceName == "$SYSTEM_UI_PACKAGE:id/$allowed"
        }
    }

    /**
     * Pure-Kotlin navigation allowance rule mirroring Joyride's `navigationAllowed()`.
     * Allows normal app windows and explicitly allowlisted SystemUI panels (notifications,
     * quick settings, volume panel). Blocks permission controllers, package installers,
     * SystemUI dialogs, and unsupported window types.
     */
    fun navigationAllowed(
        type: Int,
        pkg: String?,
        isSystemNavigationPanel: Boolean = false
    ): Boolean {
        val normPkg = pkg?.trim()?.lowercase().orEmpty()
        if (normPkg.isEmpty()) return false
        if (isPermissionOrInstallerPackage(normPkg)) return false
        if (type != WINDOW_TYPE_APPLICATION && type != WINDOW_TYPE_SYSTEM) return false
        return when (normPkg) {
            SYSTEM_UI_PACKAGE -> isSystemNavigationPanel
            else -> type == WINDOW_TYPE_APPLICATION
        }
    }

    /**
     * Full policy evaluation including keyguard lock, screen interactivity, display ID,
     * self-package filtering, and specific block reason for diagnostics or user handoff.
     */
    fun evaluateWindow(
        type: Int,
        pkg: String?,
        selfPackage: String? = null,
        isSystemNavigationPanel: Boolean = false,
        isKeyguardLocked: Boolean = false,
        isInteractive: Boolean = true,
        displayId: Int = 0
    ): EvaluationResult {
        if (isKeyguardLocked) return EvaluationResult(false, BlockReason.KEYGUARD_LOCKED)
        if (!isInteractive) return EvaluationResult(false, BlockReason.SCREEN_OFF)
        if (displayId != 0) return EvaluationResult(false, BlockReason.NON_PRIMARY_DISPLAY)
        val normPkg = pkg?.trim()?.lowercase().orEmpty()
        if (normPkg.isEmpty()) return EvaluationResult(false, BlockReason.EMPTY_PACKAGE)
        if (!selfPackage.isNullOrBlank() && normPkg == selfPackage.trim().lowercase()) {
            return EvaluationResult(false, BlockReason.SELF_PACKAGE)
        }
        if (isPermissionControllerPackage(normPkg)) {
            return EvaluationResult(false, BlockReason.PERMISSION_CONTROLLER)
        }
        if (isPackageInstallerPackage(normPkg)) {
            return EvaluationResult(false, BlockReason.PACKAGE_INSTALLER)
        }
        if (type != WINDOW_TYPE_APPLICATION && type != WINDOW_TYPE_SYSTEM) {
            return EvaluationResult(false, BlockReason.UNSUPPORTED_WINDOW_TYPE)
        }
        if (normPkg == SYSTEM_UI_PACKAGE) {
            return if (isSystemNavigationPanel) {
                EvaluationResult(true, BlockReason.NONE)
            } else {
                EvaluationResult(false, BlockReason.SYSTEM_DIALOG_OR_NON_PANEL)
            }
        }
        return if (type == WINDOW_TYPE_APPLICATION) {
            EvaluationResult(true, BlockReason.NONE)
        } else {
            EvaluationResult(false, BlockReason.UNSUPPORTED_WINDOW_TYPE)
        }
    }

    /**
     * Determines whether a window should be excluded from the captured UI element tree.
     * Note: permission/installer and SystemUI dialog windows are intentionally NOT skipped
     * so SafetyGuard and the VLM can see and report them (then hand off to the user).
     */
    fun shouldSkipWindowForTreeCapture(
        windowType: Int,
        pkg: String?,
        selfPackage: String?,
        totalWindowsOnDisplay: Int
    ): Boolean {
        if (windowType == WINDOW_TYPE_ACCESSIBILITY_OVERLAY) return true
        if (windowType == WINDOW_TYPE_INPUT_METHOD) return true
        if (!selfPackage.isNullOrBlank() &&
            !pkg.isNullOrBlank() &&
            pkg.equals(selfPackage, ignoreCase = true) &&
            totalWindowsOnDisplay > 1
        ) {
            return true
        }
        return false
    }

    /**
     * True for unfocused, non-active, non-panel TYPE_SYSTEM chrome windows (status bar,
     * navigation bar, Samsung Edge Panel handle) that are permanently present on display 0
     * and must NOT pollute foreground package resolution, window count, or UI trees.
     * Focused SystemUI dialogs and active notification/QS/volume panels still return false
     * so SafetyGuard and the VLM see them normally.
     */
    fun isPassiveSystemChrome(
        windowType: Int,
        pkg: String?,
        isFocused: Boolean,
        isActive: Boolean,
        isSystemNavigationPanel: Boolean = false
    ): Boolean {
        if (windowType != WINDOW_TYPE_SYSTEM) return false
        if (isFocused || isActive || isSystemNavigationPanel) return false
        val normPkg = pkg?.trim()?.lowercase().orEmpty()
        return normPkg.isEmpty() || normPkg in PASSIVE_SYSTEM_CHROME_PACKAGES
    }

    /**
     * Selects the true foreground package from the live display windows using a single
     * consistent priority order across tree capture, event tracking, and freshness checks.
     * Never promotes passive unfocused TYPE_SYSTEM bars above an application window.
     */
    fun selectForegroundPackage(
        windows: List<WindowCandidate>,
        selfPackage: String
    ): String {
        if (windows.isEmpty()) return ""
        val normSelf = selfPackage.trim().lowercase()
        var bestPkg = ""
        var bestScore = 0
        for (w in windows) {
            if (w.windowType == WINDOW_TYPE_ACCESSIBILITY_OVERLAY ||
                w.windowType == WINDOW_TYPE_INPUT_METHOD
            ) {
                continue
            }
            val rawPkg = w.packageName.trim()
            if (rawPkg.isEmpty()) continue
            if (isPassiveSystemChrome(
                    windowType = w.windowType,
                    pkg = rawPkg,
                    isFocused = w.isFocused,
                    isActive = w.isActive,
                    isSystemNavigationPanel = w.isSystemNavigationPanel
                )
            ) {
                continue
            }
            val isSelf = normSelf.isNotEmpty() && rawPkg.equals(normSelf, ignoreCase = true)
            val score = when {
                w.isFocused && w.windowType == WINDOW_TYPE_APPLICATION && !isSelf -> 7
                w.isFocused && w.windowType == WINDOW_TYPE_SYSTEM -> 6
                w.isActive && w.windowType == WINDOW_TYPE_APPLICATION && !isSelf -> 5
                w.isFocused && w.windowType == WINDOW_TYPE_APPLICATION && isSelf -> 4
                w.windowType == WINDOW_TYPE_APPLICATION && !isSelf -> 3
                w.windowType == WINDOW_TYPE_SYSTEM && w.isSystemNavigationPanel -> 2
                w.windowType == WINDOW_TYPE_APPLICATION && isSelf -> 1
                else -> 0
            }
            if (score > bestScore) {
                bestScore = score
                bestPkg = rawPkg
            }
        }
        return bestPkg
    }

    /**
     * Guards raw AccessibilityEvent package updates so TYPE_WINDOW_CONTENT_CHANGED ticks,
     * self-package overlays, and passive SystemUI / Samsung Edge notifications never
     * poison currentPackageName. SystemUI may only become foreground via live focused-window
     * resolution ([selectForegroundPackage]).
     */
    fun shouldAcceptEventPackage(
        eventType: Int,
        pkg: String?,
        selfPackage: String?
    ): Boolean {
        if (eventType != EVENT_TYPE_WINDOW_STATE_CHANGED) return false
        val normPkg = pkg?.trim()?.lowercase().orEmpty()
        if (normPkg.isEmpty()) return false
        if (!selfPackage.isNullOrBlank() && normPkg == selfPackage.trim().lowercase()) return false
        if (normPkg in PASSIVE_SYSTEM_CHROME_PACKAGES) return false
        return true
    }

    /**
     * Matches specific SystemUI panel contents (notification shade, QS panel, volume panel),
     * because SystemUI also owns security/confirmation dialogs that must NOT be navigated blindly.
     * Does NOT recycle [root]; caller retains ownership.
     */
    fun isNavigationPanel(root: AccessibilityNodeInfo?): Boolean {
        if (root == null) return false
        val directIds = listOf(
            "notification_stack_scroller",
            "qs_panel",
            "quick_settings_panel",
            "volume_panel_expand_view_contents"
        )
        for (id in directIds) {
            val found = try {
                root.findAccessibilityNodeInfosByViewId("$SYSTEM_UI_PACKAGE:id/$id")
            } catch (_: Throwable) {
                null
            }
            if (!found.isNullOrEmpty()) {
                for (n in found) {
                    if (n !== root) {
                        try {
                            @Suppress("DEPRECATION")
                            n.recycle()
                        } catch (_: Throwable) {
                        }
                    }
                }
                return true
            }
        }

        // Compose exposes VolumePanel on a virtual node that findAccessibilityNodeInfosByViewId can miss.
        // Bounded BFS near the root avoids walking unrelated dialogs.
        val pending = ArrayDeque<Pair<AccessibilityNodeInfo, Boolean>>()
        pending.add(root to false)
        var remaining = 24
        var matched = false
        while (pending.isNotEmpty()) {
            val (node, owned) = pending.removeFirst()
            if (!matched && node.viewIdResourceName == "$SYSTEM_UI_PACKAGE:id/VolumePanel") {
                matched = true
            }
            if (!matched) {
                val limit = minOf(node.childCount, remaining)
                for (i in 0 until limit) {
                    remaining--
                    val child = try {
                        node.getChild(i)
                    } catch (_: Throwable) {
                        null
                    }
                    if (child != null) {
                        pending.addLast(child to true)
                    }
                }
            }
            if (owned) {
                try {
                    @Suppress("DEPRECATION")
                    node.recycle()
                } catch (_: Throwable) {
                }
            }
        }
        return matched
    }

    fun isKeyguardLocked(context: Context): Boolean {
        return try {
            val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
            km?.isKeyguardLocked ?: false
        } catch (_: Throwable) {
            false
        }
    }

    fun isScreenInteractive(context: Context): Boolean {
        return try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.isInteractive ?: true
        } catch (_: Throwable) {
            true
        }
    }

    fun isDeviceInteractiveAndUnlocked(context: Context): Boolean {
        return !isKeyguardLocked(context) && isScreenInteractive(context)
    }

    fun evaluateLiveWindow(
        service: AccessibilityService,
        window: AccessibilityWindowInfo,
        requirePrimaryDisplay: Boolean = true
    ): EvaluationResult {
        val root = try {
            window.root
        } catch (_: Throwable) {
            null
        }
        return try {
            val pkg = root?.packageName?.toString()
            val isPanel = if (pkg == SYSTEM_UI_PACKAGE) isNavigationPanel(root) else false
            evaluateWindow(
                type = window.type,
                pkg = pkg,
                selfPackage = service.packageName,
                isSystemNavigationPanel = isPanel,
                isKeyguardLocked = isKeyguardLocked(service),
                isInteractive = isScreenInteractive(service),
                displayId = if (requirePrimaryDisplay) window.displayId else 0
            )
        } finally {
            try {
                @Suppress("DEPRECATION")
                root?.recycle()
            } catch (_: Throwable) {
            }
        }
    }

    fun evaluateFocusedWindow(service: AccessibilityService): EvaluationResult {
        if (isKeyguardLocked(service)) return EvaluationResult(false, BlockReason.KEYGUARD_LOCKED)
        if (!isScreenInteractive(service)) return EvaluationResult(false, BlockReason.SCREEN_OFF)
        val focused = try {
            service.windows
                ?.filter {
                    it.displayId == 0 &&
                        it.isFocused &&
                        it.type != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
                        it.type != AccessibilityWindowInfo.TYPE_INPUT_METHOD
                }
                ?.sortedByDescending { if (it.type == AccessibilityWindowInfo.TYPE_APPLICATION) 1 else 0 }
                ?.firstOrNull()
        } catch (_: Throwable) {
            null
        }
        if (focused != null) {
            return evaluateLiveWindow(service, focused, requirePrimaryDisplay = true)
        }
        val root = try {
            service.rootInActiveWindow
        } catch (_: Throwable) {
            null
        } ?: return EvaluationResult(false, BlockReason.EMPTY_PACKAGE)
        return try {
            val pkg = root.packageName?.toString()
            val isPanel = if (pkg == SYSTEM_UI_PACKAGE) isNavigationPanel(root) else false
            evaluateWindow(
                type = WINDOW_TYPE_APPLICATION,
                pkg = pkg,
                selfPackage = service.packageName,
                isSystemNavigationPanel = isPanel,
                isKeyguardLocked = false,
                isInteractive = true,
                displayId = 0
            )
        } finally {
            try {
                @Suppress("DEPRECATION")
                root.recycle()
            } catch (_: Throwable) {
            }
        }
    }
}
