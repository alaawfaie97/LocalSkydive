package com.localskydive.agent.accessibility

enum class ListCollectStopReason {
    REACHED_END,
    HIT_MAX_ITEMS,
    HIT_MAX_SCROLLS,
    USER_INTERRUPTED,
    NO_SCROLLABLE
}

/**
 * v2.1.0 — «جامع القوائم» (scroll-and-collect, فكرة 8): يدمج عناصر الشاشة عبر تمريرات
 * ACTION_SCROLL_FORWARD المتعددة وينتج قائمة موحّدة بدون تكرار وبترتيب القراءة.
 *
 * - يدمج النصوص المكسّرة على نفس السطر (ReadingOrder.coalesceSameLine) في صف واحد.
 * - يطبّع عربي/إنجليزي (ScreenSnapshot.normalizeForMatch) لمنع التكرار بين التمريرات.
 * - يتجاهل الحقول السرية، شريط الحالة/التنقل، شريط الحروف الجانبي A-Z، مربعات البحث، وأزرار الواجهة المتكررة.
 * Kotlin نقي — قابل للاختبار.
 */
class ListCollectReconciler(private val maxItems: Int = 400) {

    private data class Entry(val label: String, val row: Int, val col: Int, val order: Int)

    private val seen = HashSet<String>()
    private val collected = ArrayList<Entry>()

    val size: Int get() = collected.size

    /**
     * العناصر بترتيب [CollectionItemInfo] (rowIndex/columnIndex) عند توفره — أدق من ترتيب Y
     * لأن موضع الصف في المحوّل يبقى ثابتاً بين التمريرات — وإلا فبترتيب القراءة.
     */
    fun items(): List<String> = collected
        .sortedWith(
            compareBy<Entry> { if (it.row >= 0) 0 else 1 }
                .thenBy { it.row }
                .thenBy { it.col }
                .thenBy { it.order }
        )
        .map { it.label }

    /**
     * يضيف عناصر تمريرة واحدة (لقطة شاشة) ويُرجع عدد العناصر الجديدة.
     * [screenW]/[screenH] أبعاد الشاشة بالبكسل.
     */
    fun addSnapshotElements(elements: List<UiElement>, screenW: Int, screenH: Int): Int {
        if (elements.isEmpty() || collected.size >= maxItems) return 0
        val w = screenW.coerceAtLeast(1)
        val h = screenH.coerceAtLeast(1)
        val screenArea = w.toLong() * h.toLong()
        val statusBarBottom = (h * 0.05f).toInt()
        val bottomNavTop = (h * 0.90f).toInt()
        val railMaxWidth = (w * 0.12f).toInt()
        val railRightStart = (w * 0.85f).toInt()
        val railLeftEnd = (w * 0.15f).toInt()

        val candidates = ArrayList<UiElement>()
        for (el in elements) {
            if (el.isPassword) continue
            if (el.editable) continue
            val raw = el.displayLabel.replace('\n', ' ').trim()
            if (raw.isBlank()) continue
            if (isTransientStatusText(raw)) continue
            if (el.bounds.bottom <= statusBarBottom && raw.length <= 12) continue
            // Skip bottom nav bar / tab chrome while preserving real bottom RecyclerView rows (itemRow >= 0).
            if (el.bounds.top >= bottomNavTop && el.node.itemRow < 0) continue
            if (el.scrollable) continue
            val bw = (el.bounds.right - el.bounds.left).coerceAtLeast(0)
            val bh = (el.bounds.bottom - el.bounds.top).coerceAtLeast(0)
            val area = bw.toLong() * bh.toLong()
            if (area <= 0L) continue
            // Skip narrow edge A-Z alphabet fast-scroll index rail (preserve real list items with itemRow >= 0).
            if (raw.length == 1 &&
                el.node.itemRow < 0 &&
                bw <= railMaxWidth &&
                (el.bounds.left >= railRightStart || el.bounds.right <= railLeftEnd)
            ) {
                continue
            }
            if (isStandaloneChromeLabel(raw)) continue
            // حاوية عملاقة بلا نص مباشر غالباً wrapper — نتجاهلها ونبقي الأبناء.
            if (area * 100 / screenArea > 50 && el.childCombinedLabel.isNotBlank() && raw == el.childCombinedLabel) continue
            candidates.add(el)
        }
        if (candidates.isEmpty()) return 0

        val readingItems = candidates.map {
            ReadingItem(
                index = it.index,
                left = it.bounds.left,
                top = it.bounds.top,
                right = it.bounds.right,
                bottom = it.bounds.bottom,
                label = it.displayLabel.replace('\n', ' ').trim()
            )
        }
        val rtl = ReadingOrder.detectRtl(readingItems.asSequence().map { it.label })
        // خريطة CollectionItemInfo (الصف الحقيقي في المحوّل) لكل عنصر — تُستخدم للترتيب النهائي.
        val collectionKey = HashMap<Int, Pair<Int, Int>>()
        for (el in candidates) {
            if (el.node.itemRow >= 0 || el.node.itemCol >= 0) {
                collectionKey[el.index] = el.node.itemRow.coerceAtLeast(0) to el.node.itemCol.coerceAtLeast(0)
            }
        }
        // يدمج النصوص المتجاورة على كل سطر (مع احترام اتجاه القراءة للعربية) ويرتّب الأسطر من الأعلى.
        val merged = ReadingOrder.coalesceSameLine(
            items = readingItems,
            maxGapPx = (w * 0.02f).toInt().coerceAtLeast(16),
            rtl = rtl
        )
        var added = 0
        for (line in merged) {
            if (collected.size >= maxItems) break
            val label = line.label.trim()
            if (label.isBlank()) continue
            val norm = ScreenSnapshot.normalizeForMatch(label)
            if (norm.isBlank() || norm.length < 1) continue
            if (!seen.add(norm)) continue
            val key = line.indices.mapNotNull { collectionKey[it] }
                .minWithOrNull(compareBy<Pair<Int, Int>> { it.first }.thenBy { it.second })
            collected.add(
                Entry(
                    label = label.take(120),
                    row = key?.first ?: -1,
                    col = key?.second ?: -1,
                    order = collected.size
                )
            )
            added++
        }
        return added
    }

    private fun isTransientStatusText(raw: String): Boolean {
        val t = raw.trim()
        if (t.length > 8) return false
        return Regex("""^(?:\d{1,2}:\d{2}(?:\s*[ap]m)?|\d{1,3}%|[45]g|lte|wi-?fi)$""", RegexOption.IGNORE_CASE).matches(t)
    }

    private fun isStandaloneChromeLabel(raw: String): Boolean {
        val norm = ScreenSnapshot.normalizeForMatch(raw)
        if (norm.isEmpty()) return false
        return norm in STANDALONE_CHROME_LABELS
    }

    companion object {
        private val STANDALONE_CHROME_LABELS: Set<String> = listOf(
            "back", "navigate up", "close", "search", "search friends", "cancel", "clear",
            "more options", "menu", "snap", "chat", "camera", "map", "stories", "spotlight",
            "my friends", "add friends", "find friends", "home", "recents", "overview",
            "رجوع", "العودة", "اغلاق", "إغلاق", "بحث", "البحث عن اصدقاء", "الغاء", "إلغاء",
            "خيارات اضافية", "المزيد", "سناب", "دردشة", "الكاميرا", "الخريطة", "القصص",
            "اصدقائي", "أصدقائي", "اضافة اصدقاء", "إضافة أصدقاء"
        ).map { ScreenSnapshot.normalizeForMatch(it) }.filter { it.isNotEmpty() }.toSet()
    }
}
