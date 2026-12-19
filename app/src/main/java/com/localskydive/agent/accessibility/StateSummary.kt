package com.localskydive.agent.accessibility

/**
 * v2.1.0 «State-first» — رأس حالة الهاتف الحتمي (مثل phone_state في Mobilerun):
 * الحزمة، عدد النوافذ، الكيبورد، العنصر المركّز، الحاويات القابلة للتمرير، حالة WebView، وعدد العقد.
 * يُحقن في أول رسالة المستخدم قبل الهدف بلا أي استدعاء LLM.
 */
object StateSummary {

    data class PhoneState(
        val packageName: String,
        val windows: Int,
        val imeOpen: Boolean,
        val focusedIndex: Int,
        val focusedLabel: String,
        val scrollableIndices: List<Int>,
        val elementCount: Int,
        val webViewRetryPending: Boolean,
        val displayId: Int
    )

    fun extract(snapshot: ScreenSnapshot): PhoneState {
        val focused = snapshot.elements.firstOrNull { it.isFocused && !it.isPassword }
            ?: snapshot.elements.firstOrNull { it.editable && !it.isPassword }
        val scrollables = snapshot.elements.filter { it.scrollable }.map { it.index }.take(6)
        return PhoneState(
            packageName = snapshot.packageName,
            windows = snapshot.activeWindowCount.coerceAtLeast(1),
            imeOpen = snapshot.imeVisible,
            focusedIndex = focused?.index ?: -1,
            focusedLabel = focused?.displayLabel?.replace('\n', ' ')?.take(28).orEmpty(),
            scrollableIndices = scrollables,
            elementCount = snapshot.elements.size,
            webViewRetryPending = snapshot.webViewNeedsRetry,
            displayId = snapshot.displayId
        )
    }

    /** سطر واحد مضغوط يُوضع أعلى رسالة المستخدم (State-first). */
    fun stateLine(snapshot: ScreenSnapshot): String {
        val s = extract(snapshot)
        return buildString {
            append("PhoneState: pkg=${s.packageName.ifBlank { "?" }} | win=${s.windows} | ime=${if (s.imeOpen) "OPEN" else "closed"} | focus=")
            if (s.focusedIndex >= 0) append("[${s.focusedIndex}] \"${s.focusedLabel}\"") else append("none")
            if (s.scrollableIndices.isNotEmpty()) append(" | scrollable=[${s.scrollableIndices.joinToString(",")}]")
            if (s.webViewRetryPending) append(" | webview=empty-retry")
            append(" | nodes=${s.elementCount}")
            if (s.displayId != 0) append(" | vd=#${s.displayId}")
        }
    }
}
