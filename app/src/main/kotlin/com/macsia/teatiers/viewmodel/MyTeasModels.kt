package com.macsia.teatiers.viewmodel

import com.macsia.teatiers.data.repository.levenshtein
import com.macsia.teatiers.domain.model.Board
import com.macsia.teatiers.domain.model.Tea
import com.macsia.teatiers.domain.model.TeaType
import com.macsia.teatiers.domain.model.Tasting
import com.macsia.teatiers.domain.model.averageRating
import java.text.Collator
import java.util.Locale

/** One row in the cross-board "my teas" list: the shared user-tea plus how many boards it sits on. */
data class MyTeaItem(val tea: Tea, val boardCount: Int)

/** Tier ranks belong to boards. Ratings here come only from the personal tasting journal. */
enum class MyTeasSortOption { NAME, TYPE, CREATED, RATING, LAST_TASTED, PRICE }

/** Immutable UI state for the "my teas" screen (decisions.md #27). */
data class MyTeasUiState(
    val query: String = "",
    val typeFilter: TeaType? = null,
    val sort: MyTeasSortOption = MyTeasSortOption.NAME,
    val items: List<MyTeaItem> = emptyList(),
    val typeCounts: Map<TeaType, Int> = emptyMap(),
    val unplacedCount: Int? = null,
    val unplacedOnly: Boolean = false,
    val totalCount: Int = 0,
    val filters: TeaFilters = TeaFilters(),
    val stats: CollectionStats = CollectionStats(),
    /** Whether the user has any teas at all — distinguishes "empty collection" from "no matches". */
    val collectionEmpty: Boolean = true,
    /** True until Room's first emission (UX3-P2-3) so the screen shows a spinner instead of flashing
     *  the "no teas yet" empty state on a cold start (indistinguishable from a real empty collection). */
    val loading: Boolean = true,
)

/**
 * Counts how many boards each user-tea sits on, keyed by `tea.id`. A tea removed from every board
 * (but not deleted) is simply absent from the map (count 0). Pure so it is unit-testable.
 */
fun placementCounts(boards: List<Board>): Map<String, Int> {
    val counts = HashMap<String, Int>()
    boards.forEach { board ->
        val placements = board.placements.values.flatten() + board.unranked
        placements.forEach { placement ->
            counts[placement.tea.id] = (counts[placement.tea.id] ?: 0) + 1
        }
    }
    return counts
}

/**
 * Filters + sorts the collection for display. Keeps teas matching [type] (when non-null) and whose
 * name, origin, or sample identity (vendor / product / harvest year) fuzzy-matches [query] (UX-F-3;
 * exact substring, or a close typo — those are the fields shown on the card, so two samples of the
 * same tea are findable by what distinguishes them, audit). Then orders by [sort] (UX-F-2) via a
 * [Collator] (UX-P2-5) so mixed Cyrillic/Latin/CJK names order correctly — SQLite's ASCII-only
 * collation already ruled out sorting in the DB, and a plain `.lowercase()` compare only fixes case,
 * still falling back to raw UTF-16 codepoint order across scripts. Pure so it is unit-testable
 * without Room or Compose.
 */
fun filterMyTeas(
    teas: List<Tea>,
    query: String,
    type: TeaType?,
    sort: MyTeasSortOption = MyTeasSortOption.NAME,
): List<Tea> {
    val needle = query.trim().lowercase()
    // ru-first (decisions.md #12): a Russian collator still orders Latin/CJK sensibly, just not by a
    // script-specific rule of its own — recreated per call since Collator is not guaranteed thread-safe.
    val collator = Collator.getInstance(Locale.forLanguageTag("ru")).apply { strength = Collator.SECONDARY }
    val byName: Comparator<Tea> = compareBy(collator) { it.displayName }
    val comparator = when (sort) {
        MyTeasSortOption.NAME -> byName
        // TeaType's declaration order is the GB/T 30766-2014 category order, not arbitrary — grouping
        // by it, then alphabetically within a group, is a meaningful "by type" ordering for free.
        MyTeasSortOption.TYPE -> compareBy<Tea> { it.type.ordinal }.then(byName)
        // Most recently added first (R4-F-1). Rows with no timestamp (pre-v9 / seed) sort last, then
        // by name, so the ordering stays stable and deterministic instead of clumping arbitrarily.
        MyTeasSortOption.CREATED ->
            compareByDescending<Tea> { it.createdAtEpochMs ?: Long.MIN_VALUE }.then(byName)
        MyTeasSortOption.RATING -> compareByDescending<Tea> { it.averageRating() }.then(byName)
        MyTeasSortOption.LAST_TASTED ->
            compareByDescending<Tea> { tea -> tea.tastings.maxOfOrNull { it.tastedAt } }.then(byName)
        MyTeasSortOption.PRICE -> compareBy<Tea> { it.inventory.per100g ?: Long.MAX_VALUE }.then(byName)
    }
    return teas
        .asSequence()
        .filter { type == null || it.type == type }
        .filter { needle.isEmpty() || it.matchesQuery(needle) }
        .sortedWith(comparator)
        .toList()
}

private val ToneMarks = Regex("""\p{M}+""")
private val PinyinSeparators = Regex("""[\s'’\-]+""")

private fun String.pinyinKey(): String = java.text.Normalizer
    .normalize(lowercase(), java.text.Normalizer.Form.NFD)
    .replace(ToneMarks, "").replace(PinyinSeparators, "")

internal fun Tea.matchesQuery(needle: String): Boolean {
    val fields = listOfNotNull(nameRu, nameEn, nameZh, pinyin, vendor, origin, product, batch, grade)
    val category = when (type) {
        TeaType.GREEN -> "зелёный зеленый green 绿茶"
        TeaType.BLACK -> "красный black 红茶"
        TeaType.DARK -> "чёрный черный dark 黑茶"
        TeaType.PUER -> "пуэр puer 普洱"
        TeaType.WHITE -> "белый white 白茶"
        TeaType.YELLOW -> "жёлтый желтый yellow 黄茶"
        TeaType.OOLONG -> "улун oolong 乌龙茶"
        TeaType.HERBAL -> "травяной herbal"
        TeaType.BLENDED -> "купаж blended"
        TeaType.OTHER -> "другое other"
    }
    val latin = pinyin.orEmpty().pinyinKey()
    val compact = needle.pinyinKey()
    if (compact.isNotEmpty() && compact in latin) return true
    val chinese = (fields + category).map(::chineseKey)
    return needle.split(Whitespace).all { word ->
        val noteWord = word.noteKey()
        val folded = word.pinyinKey()
        val key = chineseKey(word)
        (folded.isNotEmpty() && folded in latin) ||
            category.contains(word) ||
            harvestYear?.toString()?.contains(word) == true ||
            (if (word.any { it in '\u3400'..'\u9fff' }) chinese.any { key in it }
            else fields.any { field ->
                if (word.any(Char::isDigit)) field.contains(word, ignoreCase = true)
                else fuzzyContains(field, word)
            }) || journalFields().any { it.replace('ё', 'е', ignoreCase = true).contains(noteWord, true) }
    }
}

private fun String.noteKey() = lowercase().replace('ё', 'е')

private fun Tea.journalFields(): Sequence<String> = sequence {
    notes?.let { yield(it) }
    for (entry in tastings) {
        yield(entry.note)
        yield(entry.brewing)
    }
}

internal data class JournalMatch(val excerpt: String, val entry: Tasting?, val full: String)

/** Keep the actual source with the excerpt. A hit can be older than the three visible entries. */
internal fun Tea.journalMatches(query: String): List<JournalMatch> {
    val words = query.trim().noteKey().split(Whitespace).filter { it.length >= 2 || it.any { c -> c in '一'..'鿿' } }
    if (words.isEmpty()) return emptyList()
    fun match(field: String, entry: Tasting?): JournalMatch? {
        val text = field.trim().replace(Whitespace, " ")
        val key = text.noteKey()
        val index = words.firstNotNullOfOrNull { word -> key.indexOf(word).takeIf { it >= 0 } } ?: return null
        val start = (index - 20).coerceIn(0, text.length)
        val end = (start + 100).coerceAtMost(text.length)
        val excerpt = (if (start > 0) "…" else "") + text.substring(start, end) + (if (end < text.length) "…" else "")
        return JournalMatch(excerpt, entry, field)
    }
    return buildList {
        notes?.let { match(it, null)?.let(::add) }
        tastings.forEach { entry ->
            (match(entry.note, entry) ?: match(entry.brewing, entry))?.let(::add)
        }
    }
}

private val Whitespace = Regex("\\s+")

/**
 * Case-insensitive substring match, with a word-level typo-tolerance fallback (UX-F-3): the catalog
 * search is server-side trigram-fuzzy, but a personal collection is small enough that a plain
 * Levenshtein check per word is plenty — no trigram index needed. Only engages for a 3+ character
 * [needle] (a 1-2 char query is either an exact prefix or, for CJK, already a complete meaningful
 * token per [isSearchableQuery]'s reasoning — fuzzy noise isn't worth it at that length).
 */
private fun fuzzyContains(field: String?, needle: String): Boolean {
    if (field.isNullOrBlank()) return false
    val haystack = field.lowercase()
    if (haystack.contains(needle)) return true
    if (needle.length < 3) return false
    val maxDistance = if (needle.length <= 5) 1 else 2
    return haystack.split(Whitespace).any { word ->
        kotlin.math.abs(needle.length - word.length) <= maxDistance && levenshtein(needle, word) <= maxDistance
    }
}
