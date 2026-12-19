package com.localskydive.agent.accessibility

/**
 * v2.1.0 — «قراءة الشاشة بالتفصيل» (Deep Node Dump v2).
 *
 * حقول AccessibilityNodeInfo التي لا تُقرأ في الشجرة القديمة وكانت سبب عمى الوكيل في
 * Compose / Flutter / WebView (Chromium M150 صار يضع اسم حقل الويب في supplementalDescription)
 * / القوائم (collectionInfo + collectionItemInfo) / الأزرار الأيقونية (roleDescription / tooltip).
 *
 * كل الحقول هنا تُقرأ بأمان في SkydiveAccessibilityService عبر extras بمفاتيح AndroidX
 * (compileSdk 34 بلا ترقية) وعبر reflection للدوال الأحدث من API 34.
 * هذا الملف Kotlin نقي بلا أي اعتماديات أندرويد ليكون قابلاً للاختبار بوحدة JVM.
 */
data class NodeExtras(
    /** hintText: تسمية حقل الإدخال الفارغ (Compose/Flutter/WebView قبل M150). */
    val hint: String = "",
    val showingHint: Boolean = false,
    /** paneTitle: عنوان اللوحة/النشاط الحقيقي (BottomSheet / Dialog / Pane). */
    val paneTitle: String = "",
    /** stateDescription: حالة مكتوبة بلغة المستخدم («مفعّل»، «مقروء»، «3 من 10»). */
    val stateDescription: String = "",
    /** roleDescription: دور العنصر («زر»، «تبويب») — يفكّ أزرار الأيقونات بلا نص. */
    val roleDescription: String = "",
    /** supplementalDescription: اسم حقل الويب في Chromium M150+ (نقل من hintText). */
    val supplemental: String = "",
    /** containerTitle: عنوان الحاوية — يُقرأ من extras (Compat) على API < 34. */
    val containerTitle: String = "",
    /** androidx.compose.ui.semantics.testTag من extras (Compse بلا testTagsAsResourceId). */
    val testTag: String = "",
    val tooltip: String = "",
    val errorText: String = "",
    val isHeading: Boolean = false,
    val isDismissable: Boolean = false,
    val maxTextLength: Int = -1,
    val isMultiLine: Boolean = false,
    /** فئة inputType: text|email|number|phone|date (بدون كلمات المرور). */
    val inputKind: String = "",
    val collectionRows: Int = -1,
    val collectionCols: Int = -1,
    val itemRow: Int = -1,
    val itemCol: Int = -1,
    val itemRowSpan: Int = -1,
    val itemColSpan: Int = -1,
    val itemIsHeading: Boolean = false,
    /** أسماء إجراءات العقدة الفعلية (CLICK/SCROLL_FWD/SET_TEXT/DISMISS...) — تكشف الإجراء الصحيح. */
    val actions: List<String> = emptyList(),
    val importantForAccessibility: Boolean = true
) {
    val isEmpty: Boolean
        get() = hint.isBlank() && paneTitle.isBlank() && stateDescription.isBlank() &&
            roleDescription.isBlank() && supplemental.isBlank() && containerTitle.isBlank() &&
            testTag.isBlank() && tooltip.isBlank() && errorText.isBlank() &&
            !isHeading && !isDismissable && maxTextLength < 0 && !isMultiLine &&
            inputKind.isBlank() && collectionRows < 0 && collectionCols < 0 &&
            itemRow < 0 && itemCol < 0 && actions.isEmpty()

    /** كل النصوص القادمة من التطبيق الخارجي (قابلة للحقن) — تُفحص وتُعقَّم. */
    fun scannableText(): String = buildString {
        for (v in listOf(hint, paneTitle, stateDescription, roleDescription, supplemental,
            containerTitle, testTag, tooltip, errorText)) {
            if (v.isNotBlank()) {
                if (isNotEmpty()) append(' ')
                append(v)
            }
        }
    }

    companion object {
        // مفاتيح AndroidX الرسمية (AccessibilityNodeInfoCompat) — تُقرأ من node.extras.
        const val KEY_ROLE_DESCRIPTION = "AccessibilityNodeInfo.roleDescription"
        const val KEY_PANE_TITLE = "androidx.view.accessibility.AccessibilityNodeInfoCompat.PANE_TITLE_KEY"
        const val KEY_STATE_DESCRIPTION = "androidx.view.accessibility.AccessibilityNodeInfoCompat.STATE_DESCRIPTION_KEY"
        const val KEY_SUPPLEMENTAL_DESCRIPTION = "androidx.view.accessibility.AccessibilityNodeInfoCompat.SUPPLEMENTAL_DESCRIPTION_KEY"
        const val KEY_CONTAINER_TITLE = "androidx.view.accessibility.AccessibilityNodeInfoCompat.CONTAINER_TITLE_KEY"
        const val KEY_TOOLTIP_TEXT = "androidx.view.accessibility.AccessibilityNodeInfoCompat.TOOLTIP_TEXT_KEY"
        const val KEY_HINT_TEXT = "androidx.view.accessibility.AccessibilityNodeInfoCompat.HINT_TEXT_KEY"
        const val KEY_COMPOSE_TEST_TAG = "androidx.compose.ui.semantics.testTag"
    }
}

object DeepReading {

    // AccessibilityNodeInfo action ids (API 21+) — قيم ثابتة لتجنب اعتماد android في الاختبارات.
    private val ACTION_NAMES: Map<Int, String> = mapOf(
        16 to "CLICK",
        32 to "LONG_CLICK",
        4096 to "SCROLL_FWD",
        8192 to "SCROLL_BACK",
        262144 to "EXPAND",
        524288 to "COLLAPSE",
        1048576 to "DISMISS",
        2097152 to "SET_TEXT",
        16384 to "COPY",
        32768 to "PASTE",
        65536 to "CUT",
        131072 to "SET_SEL",
        4 to "SELECT",
        8 to "CLEAR_SEL"
    )

    /** اسم قصير لإجراء AccessibilityAction id — أو "" إذا كان غير مفيد للبرومبت. */
    fun actionName(actionId: Int): String = ACTION_NAMES[actionId] ?: ""

    /**
     * فئة inputType (TYPE_MASK_CLASS=0xF): 1=text, 2=number, 3=phone, 4=datetime
     * + variation email (0x20) / uri (0x10) لحقول النص. لا يُستدعى لحقول كلمات المرور.
     */
    fun inputKind(inputType: Int): String {
        return when (inputType and 0x0000000F) {
            1 -> when (inputType and 0x00000FF0) {
                0x20 -> "email"
                0x10 -> "uri"
                else -> "text"
            }
            2 -> "number"
            3 -> "phone"
            4 -> "date"
            else -> ""
        }
    }

    fun isWebViewClassName(className: String?): Boolean {
        if (className.isNullOrBlank()) return false
        return className.endsWith("WebView", ignoreCase = true) ||
            className.contains("webkit.WebView", ignoreCase = true)
    }

    /**
     * يبني لاحقة البرومبت المضغوطة لحقول Node Dump v2: `{h=Email sup=… st=… role=… pane=… tag=…}`
     * مع تقليم كل قيمة وتحديد سقف كلي حتى لا يتضخم البرومبت أبداً.
     */
    fun promptExtras(
        el: UiElement,
        sanitize: (String) -> String = { it },
        maxLen: Int = 108
    ): String {
        val n = el.node
        if (n.isEmpty) return ""
        val parts = ArrayList<String>(8)
        fun add(key: String, raw: String, cap: Int) {
            val v = clean(raw, cap, sanitize)
            if (v.isNotBlank()) parts.add("$key=$v")
        }
        if (n.hint.isNotBlank() && (el.editable || el.text.isBlank() || n.showingHint)) add("h", n.hint, 30)
        add("sup", n.supplemental, 34)
        add("st", n.stateDescription, 28)
        add("role", n.roleDescription, 24)
        add("pane", n.paneTitle, 30)
        add("box", n.containerTitle, 24)
        if (n.testTag.isNotBlank() && (el.viewId.isBlank() || el.viewId == "0_resource_name_obfuscated")) {
            add("tag", n.testTag, 26)
        }
        if (n.tooltip.isNotBlank() && el.displayLabel.isBlank()) add("tip", n.tooltip, 26)
        add("err", n.errorText, 26)
        if (el.editable) {
            if (n.maxTextLength > 0) parts.add("max=${n.maxTextLength}")
            if (n.isMultiLine) parts.add("ml")
        }
        if (n.inputKind.isNotBlank()) parts.add("in=${n.inputKind}")
        if (n.collectionRows > 0 || n.collectionCols > 0) {
            parts.add("list=${n.collectionRows.coerceAtLeast(0)}x${n.collectionCols.coerceAtLeast(0)}")
        }
        if (n.itemRow >= 0 || n.itemCol >= 0) {
            val span = if (n.itemRowSpan > 1 || n.itemColSpan > 1) {
                "/${n.itemRowSpan.coerceAtLeast(1)}x${n.itemColSpan.coerceAtLeast(1)}"
            } else ""
            parts.add("rc=${n.itemRow.coerceAtLeast(0)},${n.itemCol.coerceAtLeast(0)}$span")
        }
        if (n.actions.isNotEmpty() && !el.clickable) parts.add("act=${n.actions.joinToString("/")}")
        if (n.isDismissable) parts.add("dismiss")
        if (parts.isEmpty()) return ""
        var s = "{" + parts.joinToString(" ") + "}"
        if (s.length > maxLen) s = s.take((maxLen - 1).coerceAtLeast(1)) + "}"
        return s
    }

    private fun clean(raw: String, cap: Int, sanitize: (String) -> String): String {
        val single = raw.replace('\n', ' ').replace('\r', ' ').trim().take(cap.coerceAtLeast(1))
        if (single.isBlank()) return ""
        return sanitize(single).replace('\n', ' ').trim().take(cap.coerceAtLeast(1))
    }
}
