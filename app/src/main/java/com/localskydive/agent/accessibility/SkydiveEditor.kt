package com.localskydive.agent.accessibility

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import androidx.annotation.RequiresApi
import java.security.MessageDigest

/**
 * Safe focused-editor input controller adapted from Joyride's SkydiveEditor.
 *
 * - Never writes to passwords or sensitive input types (0x81, 0x91, 0xe1, 0x12).
 * - Never touches the user's clipboard unless [allowClipboardFallback] is explicitly true (defaults to false).
 * - Uses API 33+ InputMethod / InputConnection.commitText when available (guarded for minSdk 30).
 * - Preserves selection/caret when falling back to ACTION_SET_TEXT + ACTION_SET_SELECTION.
 * - Tab navigation only ever invokes IME_ACTION_NEXT — never Send, Go, or Done.
 */
object SkydiveEditor {
    const val MAX_TEXT_LENGTH = 8192

    // Mirror EditorInfo integer constants so navigation logic is pure-JVM unit-testable.
    const val IME_MASK_ACTION = 0x000000ff
    const val IME_ACTION_GO = 2
    const val IME_ACTION_SEARCH = 3
    const val IME_ACTION_SEND = 4
    const val IME_ACTION_NEXT = 5
    const val IME_ACTION_DONE = 6
    const val IME_ACTION_PREVIOUS = 7
    const val IME_FLAG_NAVIGATE_NEXT = 0x08000000
    const val IME_FLAG_NO_ENTER_ACTION = 0x40000000

    private val SINGLE_ALNUM_REGEX = Regex("^[a-zA-Z0-9]$")

    data class InputBinding(
        val windowId: Int,
        val packageName: String
    ) {
        fun matches(windowId: Int, pkg: String?, inputType: Int): Boolean {
            return this.windowId == windowId &&
                packageName.isNotBlank() &&
                packageName == pkg &&
                (inputType and WindowPolicy.INPUT_TYPE_MASK_CLASS) == WindowPolicy.INPUT_TYPE_CLASS_TEXT &&
                !isSensitiveInputType(inputType)
        }
    }

    data class FocusedEditableInfo(
        val windowId: Int,
        val packageName: String,
        val viewId: String,
        val hint: String,
        val textLength: Int,
        val selectionStart: Int,
        val selectionEnd: Int,
        val isPassword: Boolean,
        val isSensitive: Boolean,
        val inputType: Int,
        val imeConnected: Boolean,
        val imeOptions: Int
    )

    data class ParsedKeyChord(
        val key: String,
        val ctrl: Boolean,
        val shift: Boolean
    )

    /** Pure-Kotlin sensitive InputType check (password, visible password, web password, numeric password). */
    fun isSensitiveInputType(type: Int): Boolean = WindowPolicy.isSensitiveInputType(type)

    /**
     * Pure-Kotlin navigation safety policy matching Joyride's `navigation()`.
     * A Tab may advance the form (IME_ACTION_NEXT) but MUST NEVER activate Send, Go, Search, or Done.
     */
    fun resolveNavigationAction(key: String, imeOptions: Int): Int? {
        val action = imeOptions and IME_MASK_ACTION
        return when (key.trim().lowercase()) {
            "tab" -> IME_ACTION_NEXT.takeIf {
                action == IME_ACTION_NEXT || (imeOptions and IME_FLAG_NAVIGATE_NEXT) != 0
            }
            "enter", "return" -> action.takeIf {
                (imeOptions and IME_FLAG_NO_ENTER_ACTION) == 0 &&
                    (it == IME_ACTION_NEXT || it == IME_ACTION_PREVIOUS)
            }
            else -> null
        }
    }

    /**
     * Resolves an explicit Enter/Return IME action when `IME_FLAG_NO_ENTER_ACTION` is clear.
     * Returns null when caller should dispatch a literal `KEYCODE_ENTER` key event.
     */
    fun resolveEnterImeAction(imeOptions: Int): Int? {
        if ((imeOptions and IME_FLAG_NO_ENTER_ACTION) != 0) return null
        val action = imeOptions and IME_MASK_ACTION
        return action.takeIf { it in IME_ACTION_GO..IME_ACTION_PREVIOUS }
    }

    fun parseKeyChord(rawChord: String): ParsedKeyChord? {
        val trimmed = rawChord.trim()
        if (trimmed.isEmpty()) return null
        val lower = trimmed.lowercase()
        val parts = lower.split('+').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return null
        val ctrl = parts.dropLast(1).contains("ctrl") || parts.dropLast(1).contains("control")
        val shift = parts.dropLast(1).contains("shift")
        val baseKey = if (parts.size == 1 && trimmed.length == 1) trimmed else parts.last()
        return ParsedKeyChord(key = baseKey, ctrl = ctrl, shift = shift)
    }

    fun getFocusedEditableInfo(service: SkydiveAccessibilityService): FocusedEditableInfo? {
        val (node, ownsNode) = findFocusedNode(service, allowFallbackFirstEditable = false)
        val imeSnapshot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Api33InputMethodBridge.readImeSnapshot(service)
        } else {
            null
        }
        try {
            if (node == null) {
                if (imeSnapshot != null && imeSnapshot.connected) {
                    val info = imeSnapshot
                    val sensitive = isSensitiveInputType(info.inputType)
                    return FocusedEditableInfo(
                        windowId = service.getInputBinding()?.windowId ?: -1,
                        packageName = info.packageName,
                        viewId = "",
                        hint = "",
                        textLength = -1,
                        selectionStart = -1,
                        selectionEnd = -1,
                        isPassword = sensitive,
                        isSensitive = sensitive,
                        inputType = info.inputType,
                        imeConnected = true,
                        imeOptions = info.imeOptions
                    )
                }
                return null
            }
            if (!node.refresh()) return null
            val inputType = node.inputType
            val sensitive = node.isPassword || isSensitiveInputType(inputType)
            val textLen = if (sensitive || node.isShowingHintText) 0 else node.text?.length ?: 0
            val hint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                node.hintText?.toString().orEmpty()
            } else {
                ""
            }
            return FocusedEditableInfo(
                windowId = node.windowId,
                packageName = node.packageName?.toString().orEmpty(),
                viewId = node.viewIdResourceName?.substringAfterLast('/').orEmpty(),
                hint = hint,
                textLength = textLen,
                selectionStart = node.textSelectionStart,
                selectionEnd = node.textSelectionEnd,
                isPassword = node.isPassword,
                isSensitive = sensitive,
                inputType = inputType,
                imeConnected = imeSnapshot?.connected == true,
                imeOptions = imeSnapshot?.imeOptions ?: 0
            )
        } finally {
            if (ownsNode) safeRecycle(node)
        }
    }

    /**
     * Inserts [text] into the currently focused editable field safely.
     * Clipboard fallback is disabled by default to protect the user's clipboard contents.
     */
    fun typeText(
        service: SkydiveAccessibilityService,
        text: String,
        targetWindowId: Int = -1,
        allowClipboardFallback: Boolean = false,
        requireSelection: Boolean = false,
        afterDelete: Boolean = false
    ): Boolean {
        if (text.isEmpty() || text.length > MAX_TEXT_LENGTH) return false
        if (!WindowPolicy.isDeviceInteractiveAndUnlocked(service)) return false

        val (node, ownsNode) = findFocusedNode(
            service = service,
            allowFallbackFirstEditable = targetWindowId < 0 && !requireSelection
        )
        try {
            // Keyboard-only editor with an active verified InputBinding (API 33+ only).
            if (node == null) {
                if (requireSelection || Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                    return false
                }
                val binding = service.getInputBinding() ?: return false
                val targetId = if (targetWindowId >= 0) targetWindowId else binding.windowId
                return Api33InputMethodBridge.commitTextIfBound(service, binding, targetId, text)
            }

            if (!node.refresh()) return false
            if (targetWindowId >= 0 && node.windowId != targetWindowId) return false
            if (!node.isEnabled || !node.isEditable) return false
            if (node.isPassword || isSensitiveInputType(node.inputType)) return false

            // Ensure focus before editing when fallback found an unfocused editable node.
            if (!node.isFocused) {
                node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                if (!node.refresh() || !node.isEditable || node.isPassword || isSensitiveInputType(node.inputType)) {
                    return false
                }
            }

            val nodePkg = node.packageName?.toString().orEmpty()
            if (WindowPolicy.isPermissionOrInstallerPackage(nodePkg)) return false

            val existing = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
            val selStartRaw = node.textSelectionStart
            val selEndRaw = node.textSelectionEnd
            val start = minOf(selStartRaw, selEndRaw)
            val end = maxOf(selStartRaw, selEndRaw)
            if (requireSelection) {
                if (afterDelete) {
                    if (existing.isNotEmpty()) return false
                } else if (existing.isEmpty() || start != 0 || end != existing.length) {
                    return false
                }
            }

            // Prefer API 33+ InputConnection.commitText() when bound to this exact package and non-sensitive.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val imeStatus = Api33InputMethodBridge.tryCommitText(service, nodePkg, text)
                when (imeStatus) {
                    ImeCommitResult.SENSITIVE_OR_MISMATCH -> return false
                    ImeCommitResult.COMMITTED -> return true
                    ImeCommitResult.UNAVAILABLE -> Unit // Fall through to ACTION_SET_TEXT
                }
            }

            // Selection-preserving ACTION_SET_TEXT + ACTION_SET_SELECTION.
            if (start >= 0 && end <= existing.length && (node.text != null || end == 0)) {
                val result = existing.replaceRange(start, end, text)
                val setOk = node.performAction(
                    AccessibilityNodeInfo.ACTION_SET_TEXT,
                    Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, result)
                    }
                )
                if (setOk) {
                    val cursorPos = (start + text.length).coerceAtMost(result.length)
                    node.performAction(
                        AccessibilityNodeInfo.ACTION_SET_SELECTION,
                        Bundle().apply {
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursorPos)
                            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursorPos)
                        }
                    )
                    return true
                }
            } else if (!requireSelection && existing.isEmpty() && node.text == null && start <= 0) {
                val setOk = node.performAction(
                    AccessibilityNodeInfo.ACTION_SET_TEXT,
                    Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                    }
                )
                if (setOk) return true
            }

            // Optional clipboard fallback — OFF by default for privacy & clipboard safety.
            if (allowClipboardFallback && !requireSelection) {
                val cm = service.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    ?: return false
                cm.setPrimaryClip(ClipData.newPlainText("skydive_input", text))
                return node.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            }
            return false
        } finally {
            if (ownsNode) safeRecycle(node)
        }
    }

    /**
     * Dispatches editor editing/navigation keys safely:
     * ctrl+a, backspace, delete, left, right, up, down, home, end, tab (IME_ACTION_NEXT only),
     * enter/return (IME action or KEYCODE_ENTER), or single alphanumeric characters.
     */
    fun sendKey(
        service: SkydiveAccessibilityService,
        rawChord: String,
        targetWindowId: Int = -1
    ): Boolean {
        val parsed = parseKeyChord(rawChord) ?: return false
        if (!WindowPolicy.isDeviceInteractiveAndUnlocked(service)) return false

        val (node, ownsNode) = findFocusedNode(service, allowFallbackFirstEditable = false)
        try {
            // Keyboard-only editor with verified InputBinding (API 33+): allow explicit field navigation only.
            if (node == null) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
                val binding = service.getInputBinding() ?: return false
                val targetId = if (targetWindowId >= 0) targetWindowId else binding.windowId
                return Api33InputMethodBridge.performNavigationIfBound(service, binding, targetId, parsed.key)
            }

            if (!node.refresh()) return false
            if (targetWindowId >= 0 && node.windowId != targetWindowId) return false
            if (!node.isEnabled || !node.isFocused || !node.isEditable) return false
            if (node.isPassword || isSensitiveInputType(node.inputType)) return false

            val nodePkg = node.packageName?.toString().orEmpty()
            val existing = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()

            if (parsed.ctrl && parsed.key == "a") {
                if (existing.isEmpty()) return false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val imeResult = Api33InputMethodBridge.trySelectAll(service, nodePkg)
                    if (imeResult == ImeCommitResult.SENSITIVE_OR_MISMATCH) return false
                    if (imeResult == ImeCommitResult.COMMITTED) return true
                }
                return node.performAction(
                    AccessibilityNodeInfo.ACTION_SET_SELECTION,
                    Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, existing.length)
                    }
                )
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val imeResult = Api33InputMethodBridge.trySendKey(service, nodePkg, parsed)
                when (imeResult) {
                    ImeCommitResult.SENSITIVE_OR_MISMATCH -> return false
                    ImeCommitResult.COMMITTED -> return true
                    ImeCommitResult.UNAVAILABLE -> Unit // Fall back to node actions where safe
                }
            }

            // Safe accessibility-node fallback when API 33+ InputConnection is unavailable.
            return sendKeyNodeFallback(node, existing, parsed)
        } finally {
            if (ownsNode) safeRecycle(node)
        }
    }

    /**
     * API 33+ — إرسال البحث داخل الحقل المركّز عبر القائمة الحالية:
     * `InputConnection.performEditorAction(IME_ACTION_SEARCH)` مع تحقق كامل قبل الإرسال:
     * - الحقل: مركّز + قابل للتحرير + مرئي + مفعّل + ليس كلمة مرور/نوع إدخال حسّاس + ليس نص تلميح.
     * - النص: غير فارغ، ومطابق للنص المتوقع (إن مُرِّر) بنفس البصمة (SHA-256) بعد إعادة القراءة.
     * - الـIME: متصل بنفس الحزمة، إجراء الإدخال = IME_ACTION_SEARCH بلا actionId/actionLabel مخصّصين.
     * مبني على `submitSearch` من EditorInput.kt (Freedive · MIT).
     */
    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    fun submitViaInputConnection(
        service: SkydiveAccessibilityService,
        expectedText: String? = null,
        targetWindowId: Int = -1
    ): Boolean {
        if (!WindowPolicy.isDeviceInteractiveAndUnlocked(service)) return false
        val (node, ownsNode) = findFocusedNode(service, allowFallbackFirstEditable = false)
        try {
            if (node == null) return false
            if (!node.refresh()) return false
            if (targetWindowId >= 0 && node.windowId != targetWindowId) return false
            if (!node.isEnabled || !node.isEditable || !node.isFocused) return false
            if (!node.isVisibleToUser || node.isPassword || isSensitiveInputType(node.inputType)) return false
            if (node.isShowingHintText) return false
            val nodePkg = node.packageName?.toString().orEmpty()
            if (nodePkg.isBlank() || WindowPolicy.isPermissionOrInstallerPackage(nodePkg)) return false
            val fieldText = node.text?.toString()?.trim().orEmpty()
            if (fieldText.isEmpty()) return false
            if (expectedText != null && !searchTextMatches(fieldText, expectedText)) return false
            val digestBefore = searchTextDigest(fieldText)

            val ime = try {
                service.inputMethod
            } catch (_: Throwable) {
                null
            } ?: return false
            val info = ime.currentInputEditorInfo ?: return false
            if (!ime.currentInputStarted) return false
            if (info.packageName != nodePkg) return false
            if (isSensitiveInputType(info.inputType)) return false
            if (!isSearchImeAction(info.imeOptions, info.actionId, info.actionLabel)) return false
            if (!hasFocusedInput(service, node)) return false
            val conn = ime.currentInputConnection ?: return false

            // تحقق طزاجة أخير قبل الإرسال: النص لم يتغيّر وربط الـIME ما زال نفسه.
            if (!node.refresh()) return false
            val nowText = node.text?.toString()?.trim().orEmpty()
            if (nowText.isEmpty() || searchTextDigest(nowText) != digestBefore) return false
            if (expectedText != null && !searchTextMatches(nowText, expectedText)) return false
            val currentIme = try {
                service.inputMethod
            } catch (_: Throwable) {
                null
            } ?: return false
            if (currentIme.currentInputEditorInfo !== info) return false
            return try {
                conn.performEditorAction(EditorInfo.IME_ACTION_SEARCH)
                true
            } catch (_: Throwable) {
                false
            }
        } finally {
            if (ownsNode) safeRecycle(node)
        }
    }

    private fun hasFocusedInput(service: AccessibilityService, node: AccessibilityNodeInfo): Boolean {
        val active = try {
            service.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        } catch (_: Throwable) {
            null
        } ?: return false
        val same = active == node
        if (active !== node) {
            @Suppress("DEPRECATION")
            try {
                active.recycle()
            } catch (_: Throwable) {
            }
        }
        return same
    }

    /** هل إجراء الإدخال الحالي هو "بحث" خالص (بلا actionId/actionLabel مخصّصين)؟ — نقي للاختبار. */
    fun isSearchImeAction(imeOptions: Int, actionId: Int, actionLabel: CharSequence?): Boolean =
        (imeOptions and IME_MASK_ACTION) == IME_ACTION_SEARCH && actionId == 0 && actionLabel.isNullOrEmpty()

    /** بصمة SHA-256 للنص المُطبَّع (لمقارنة الاستعلام المراجَع قبل الإرسال حتى مع تعديل بنفس الطول). */
    fun searchTextDigest(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.trim().toByteArray(Charsets.UTF_8))
        val hex = "0123456789abcdef"
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) {
            val v = b.toInt() and 0xff
            sb.append(hex[v ushr 4])
            sb.append(hex[v and 0x0f])
        }
        return sb.toString()
    }

    fun searchTextMatches(fieldText: String, expected: String): Boolean =
        fieldText.trim() == expected.trim()

    private fun sendKeyNodeFallback(
        node: AccessibilityNodeInfo,
        existing: String,
        parsed: ParsedKeyChord
    ): Boolean {
        val rawStart = node.textSelectionStart
        val rawEnd = node.textSelectionEnd
        val start = minOf(rawStart, rawEnd)
        val end = maxOf(rawStart, rawEnd)
        val hasValidTextAndSel = node.text != null && start >= 0 && end <= existing.length

        return when (parsed.key) {
            "backspace" -> {
                if (!hasValidTextAndSel) return false
                val delStart = if (start == end) (start - 1).coerceAtLeast(0) else start
                if (delStart == end) return true
                val updated = existing.removeRange(delStart, end)
                applySetTextWithCaret(node, updated, delStart)
            }
            "delete" -> {
                if (!hasValidTextAndSel) return false
                val delEnd = if (start == end) (end + 1).coerceAtMost(existing.length) else end
                if (start == delEnd) return true
                val updated = existing.removeRange(start, delEnd)
                applySetTextWithCaret(node, updated, start)
            }
            "home" -> node.performAction(
                AccessibilityNodeInfo.ACTION_SET_SELECTION,
                Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, 0)
                }
            )
            "end" -> node.performAction(
                AccessibilityNodeInfo.ACTION_SET_SELECTION,
                Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, existing.length)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, existing.length)
                }
            )
            "left" -> {
                if (!hasValidTextAndSel) return false
                val pos = (start - 1).coerceAtLeast(0)
                node.performAction(
                    AccessibilityNodeInfo.ACTION_SET_SELECTION,
                    Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, pos)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, pos)
                    }
                )
            }
            "right" -> {
                if (!hasValidTextAndSel) return false
                val pos = (end + 1).coerceAtMost(existing.length)
                node.performAction(
                    AccessibilityNodeInfo.ACTION_SET_SELECTION,
                    Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, pos)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, pos)
                    }
                )
            }
            "enter", "return" -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
                } else {
                    false
                }
            }
            else -> {
                if (SINGLE_ALNUM_REGEX.matches(parsed.key) && hasValidTextAndSel) {
                    val updated = existing.replaceRange(start, end, parsed.key)
                    applySetTextWithCaret(node, updated, start + parsed.key.length)
                } else {
                    false
                }
            }
        }
    }

    private fun applySetTextWithCaret(
        node: AccessibilityNodeInfo,
        updated: String,
        caret: Int
    ): Boolean {
        val ok = node.performAction(
            AccessibilityNodeInfo.ACTION_SET_TEXT,
            Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, updated)
            }
        )
        if (ok) {
            val safeCaret = caret.coerceIn(0, updated.length)
            node.performAction(
                AccessibilityNodeInfo.ACTION_SET_SELECTION,
                Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, safeCaret)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, safeCaret)
                }
            )
        }
        return ok
    }

    private fun findFocusedNode(
        service: SkydiveAccessibilityService,
        allowFallbackFirstEditable: Boolean
    ): Pair<AccessibilityNodeInfo?, Boolean> {
        val focusedWinRoot = try {
            service.windows?.firstOrNull { it.isFocused }?.root
        } catch (_: Throwable) {
            null
        }
        val activeRoot = focusedWinRoot ?: try {
            service.rootInActiveWindow
        } catch (_: Throwable) {
            null
        } ?: return null to false

        var keepRoot = false
        try {
            val direct = try {
                activeRoot.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            } catch (_: Throwable) {
                null
            }
            if (direct != null && direct.isEditable) {
                if (direct === activeRoot) {
                    keepRoot = true
                }
                return direct to true
            }
            if (direct != null && direct !== activeRoot) {
                safeRecycle(direct)
            }
            if (allowFallbackFirstEditable) {
                val fallback = findFirstEditable(activeRoot, depth = 0)
                if (fallback != null) {
                    if (fallback === activeRoot) {
                        keepRoot = true
                    }
                    return fallback to true
                }
            }
            return null to false
        } finally {
            if (!keepRoot) {
                safeRecycle(activeRoot)
            }
        }
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo?, depth: Int): AccessibilityNodeInfo? {
        if (node == null || depth > 24) return null
        if (node.isEditable && node.isVisibleToUser && node.isEnabled) return node
        for (i in 0 until node.childCount) {
            val child = try {
                node.getChild(i)
            } catch (_: Throwable) {
                null
            } ?: continue
            val found = findFirstEditable(child, depth + 1)
            if (found != null) {
                if (found !== child) safeRecycle(child)
                return found
            }
            safeRecycle(child)
        }
        return null
    }

    private fun safeRecycle(node: AccessibilityNodeInfo?) {
        try {
            @Suppress("DEPRECATION")
            node?.recycle()
        } catch (_: Throwable) {
        }
    }

    internal enum class ImeCommitResult {
        COMMITTED,
        SENSITIVE_OR_MISMATCH,
        UNAVAILABLE
    }

    internal data class ImeSnapshot(
        val connected: Boolean,
        val packageName: String,
        val inputType: Int,
        val imeOptions: Int
    )

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    internal object Api33InputMethodBridge {
        fun createInputMethod(
            service: AccessibilityService,
            onBindingUpdated: (InputBinding?) -> Unit
        ): InputMethod = object : InputMethod(service) {
            override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
                super.onStartInput(attribute, restarting)
                val focused = try {
                    service.windows?.firstOrNull { it.isFocused }
                } catch (_: Throwable) {
                    null
                }
                val binding = if (focused != null && focused.isActive && !attribute.packageName.isNullOrBlank()) {
                    InputBinding(focused.id, attribute.packageName)
                } else {
                    null
                }
                onBindingUpdated(binding)
            }

            override fun onFinishInput() {
                super.onFinishInput()
                onBindingUpdated(null)
            }
        }

        fun readImeSnapshot(service: AccessibilityService): ImeSnapshot? {
            val ime = try {
                service.inputMethod
            } catch (_: Throwable) {
                null
            } ?: return null
            val info = ime.currentInputEditorInfo ?: return ImeSnapshot(false, "", 0, 0)
            val connected = ime.currentInputStarted && ime.currentInputConnection != null
            return ImeSnapshot(
                connected = connected,
                packageName = info.packageName.orEmpty(),
                inputType = info.inputType,
                imeOptions = info.imeOptions
            )
        }

        fun commitTextIfBound(
            service: AccessibilityService,
            binding: InputBinding,
            targetWindowId: Int,
            text: String
        ): Boolean {
            val ime = service.inputMethod ?: return false
            val info = ime.currentInputEditorInfo ?: return false
            if (!ime.currentInputStarted) return false
            if (!binding.matches(targetWindowId, info.packageName, info.inputType)) return false
            val conn = ime.currentInputConnection ?: return false
            return try {
                conn.commitText(text, 1, null)
                true
            } catch (_: Throwable) {
                false
            }
        }

        fun performNavigationIfBound(
            service: AccessibilityService,
            binding: InputBinding,
            targetWindowId: Int,
            key: String
        ): Boolean {
            val ime = service.inputMethod ?: return false
            val info = ime.currentInputEditorInfo ?: return false
            if (!ime.currentInputStarted) return false
            if (!binding.matches(targetWindowId, info.packageName, info.inputType)) return false
            val action = resolveNavigationAction(key, info.imeOptions) ?: return false
            val conn = ime.currentInputConnection ?: return false
            return try {
                conn.performEditorAction(action)
                true
            } catch (_: Throwable) {
                false
            }
        }

        fun tryCommitText(
            service: AccessibilityService,
            expectedPackage: String,
            text: String
        ): ImeCommitResult {
            val ime = try {
                service.inputMethod
            } catch (_: Throwable) {
                null
            } ?: return ImeCommitResult.UNAVAILABLE
            val info = ime.currentInputEditorInfo ?: return ImeCommitResult.UNAVAILABLE
            if (isSensitiveInputType(info.inputType)) {
                return ImeCommitResult.SENSITIVE_OR_MISMATCH
            }
            if (!info.packageName.isNullOrBlank() && expectedPackage.isNotBlank() && info.packageName != expectedPackage) {
                return ImeCommitResult.SENSITIVE_OR_MISMATCH
            }
            if (!ime.currentInputStarted) return ImeCommitResult.UNAVAILABLE
            val conn = ime.currentInputConnection ?: return ImeCommitResult.UNAVAILABLE
            return try {
                conn.commitText(text, 1, null)
                ImeCommitResult.COMMITTED
            } catch (_: Throwable) {
                ImeCommitResult.UNAVAILABLE
            }
        }

        fun trySelectAll(
            service: AccessibilityService,
            expectedPackage: String
        ): ImeCommitResult {
            val ime = try {
                service.inputMethod
            } catch (_: Throwable) {
                null
            } ?: return ImeCommitResult.UNAVAILABLE
            val info = ime.currentInputEditorInfo ?: return ImeCommitResult.UNAVAILABLE
            if (isSensitiveInputType(info.inputType) ||
                (!info.packageName.isNullOrBlank() && expectedPackage.isNotBlank() && info.packageName != expectedPackage)
            ) {
                return ImeCommitResult.SENSITIVE_OR_MISMATCH
            }
            if (!ime.currentInputStarted) return ImeCommitResult.UNAVAILABLE
            val conn = ime.currentInputConnection ?: return ImeCommitResult.UNAVAILABLE
            return try {
                conn.performContextMenuAction(android.R.id.selectAll)
                ImeCommitResult.COMMITTED
            } catch (_: Throwable) {
                ImeCommitResult.UNAVAILABLE
            }
        }

        fun trySendKey(
            service: AccessibilityService,
            expectedPackage: String,
            parsed: ParsedKeyChord
        ): ImeCommitResult {
            val ime = try {
                service.inputMethod
            } catch (_: Throwable) {
                null
            } ?: return ImeCommitResult.UNAVAILABLE
            val info = ime.currentInputEditorInfo ?: return ImeCommitResult.UNAVAILABLE
            if (isSensitiveInputType(info.inputType) ||
                (!info.packageName.isNullOrBlank() && expectedPackage.isNotBlank() && info.packageName != expectedPackage)
            ) {
                return ImeCommitResult.SENSITIVE_OR_MISMATCH
            }
            if (!ime.currentInputStarted) return ImeCommitResult.UNAVAILABLE
            val conn = ime.currentInputConnection ?: return ImeCommitResult.UNAVAILABLE

            if (parsed.key == "tab") {
                val action = resolveNavigationAction("tab", info.imeOptions) ?: return ImeCommitResult.UNAVAILABLE
                return try {
                    conn.performEditorAction(action)
                    ImeCommitResult.COMMITTED
                } catch (_: Throwable) {
                    ImeCommitResult.UNAVAILABLE
                }
            }
            val keyCode = when (parsed.key) {
                "backspace" -> KeyEvent.KEYCODE_DEL
                "delete" -> KeyEvent.KEYCODE_FORWARD_DEL
                "left" -> KeyEvent.KEYCODE_DPAD_LEFT
                "right" -> KeyEvent.KEYCODE_DPAD_RIGHT
                "up" -> KeyEvent.KEYCODE_DPAD_UP
                "down" -> KeyEvent.KEYCODE_DPAD_DOWN
                "home" -> KeyEvent.KEYCODE_MOVE_HOME
                "end" -> KeyEvent.KEYCODE_MOVE_END
                "enter", "return" -> {
                    val imeAction = resolveEnterImeAction(info.imeOptions)
                    if (imeAction != null) {
                        return try {
                            conn.performEditorAction(imeAction)
                            ImeCommitResult.COMMITTED
                        } catch (_: Throwable) {
                            ImeCommitResult.UNAVAILABLE
                        }
                    }
                    KeyEvent.KEYCODE_ENTER
                }
                else -> {
                    if (!SINGLE_ALNUM_REGEX.matches(parsed.key)) return ImeCommitResult.UNAVAILABLE
                    return try {
                        conn.commitText(parsed.key, 1, null)
                        ImeCommitResult.COMMITTED
                    } catch (_: Throwable) {
                        ImeCommitResult.UNAVAILABLE
                    }
                }
            }
            val meta = (if (parsed.ctrl) KeyEvent.META_CTRL_ON else 0) or
                (if (parsed.shift) KeyEvent.META_SHIFT_ON else 0)
            val now = SystemClock.uptimeMillis()
            return try {
                conn.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, meta))
                conn.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, meta))
                ImeCommitResult.COMMITTED
            } catch (_: Throwable) {
                ImeCommitResult.UNAVAILABLE
            }
        }
    }
}
