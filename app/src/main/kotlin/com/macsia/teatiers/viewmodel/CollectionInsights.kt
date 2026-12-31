package com.macsia.teatiers.viewmodel

import com.macsia.teatiers.domain.model.FlavorDimension
import com.macsia.teatiers.domain.model.Tea
import com.macsia.teatiers.domain.model.FlavorScore
import com.macsia.teatiers.domain.model.TeaStatus
import com.macsia.teatiers.domain.model.averageRating

enum class TastingFilter { UNRATED, FAVORITES, RATED, REORDER }
enum class CollectionSlice { PRICED, UNTAGGED }

data class TeaFilters(
    val status: TeaStatus? = null,
    val ranges: Map<FlavorDimension, IntRange> = emptyMap(),
    val tasting: TastingFilter? = null,
    val slice: CollectionSlice? = null,
) {
    val count get() = ranges.size + listOfNotNull(status, tasting, slice).size

    fun matches(tea: Tea): Boolean =
        (status == null || status == tea.inventory.status) && matchesSlice(tea) && matchesTasting(tea) && ranges.all { (axis, range) ->
            tea.flavor.any { it.dimension == axis && it.intensity in range }
        }

    private fun matchesSlice(tea: Tea) = when (slice) {
        null -> true
        CollectionSlice.PRICED -> tea.inventory.paidKopecks != null
        CollectionSlice.UNTAGGED -> tea.inventory.status == null
    }

    private fun matchesTasting(tea: Tea) = when (tasting) {
        null -> true
        TastingFilter.REORDER -> tea.buyAgain
        TastingFilter.RATED -> tea.tastings.isNotEmpty()
        TastingFilter.UNRATED -> tea.tastings.isEmpty()
        TastingFilter.FAVORITES -> tea.isFavorite()
    }
}

private fun Tea.isFavorite() = (averageRating() ?: 0.0) >= 4.0

data class CollectionStats(
    val size: Int = 0,
    val statusCounts: Map<TeaStatus?, Int> = emptyMap(),
    val sessions: Int = 0,
    val rated: Int = 0,
    val favoriteCount: Int = 0,
    val favoriteFlavors: List<Pair<FlavorDimension, Int>> = emptyList(),
    val paidKopecks: Long? = null,
    val priced: Int = 0,
    val measured: Map<FlavorDimension, Int> = emptyMap(),
)

fun summarize(teas: List<Tea>): CollectionStats {
    val rated = teas.filter { it.tastings.isNotEmpty() }
    // One vote per sample, even if a single tea has been brewed hundreds of times.
    val favorites = rated.filter { it.isFavorite() }
    val counts = favorites.flatMap { tea ->
        tea.flavor.filter { it.intensity >= 3 }.map { it.dimension }.distinct()
    }.groupingBy { it }.eachCount()
    val paid = teas.mapNotNull { it.inventory.paidKopecks }
    return CollectionStats(
        size = teas.size,
        statusCounts = teas.groupingBy { it.inventory.status }.eachCount(),
        sessions = rated.sumOf { it.tastings.size },
        rated = rated.size,
        favoriteCount = favorites.size,
        favoriteFlavors = counts.toList().sortedWith(compareByDescending<Pair<FlavorDimension, Int>> { it.second }
            .thenBy { it.first.ordinal }).take(3),
        paidKopecks = paid.takeIf { it.isNotEmpty() }?.sum(),
        priced = paid.size,
        measured = favorites.flatMap { it.flavor.map(FlavorScore::dimension).distinct() }.groupingBy { it }.eachCount(),
    )
}

data class DailySelection(
    val size: Int = 0,
    val ready: List<Tea> = emptyList(),
    val recent: List<Tea> = emptyList(),
    val similar: Map<String, Tea> = emptyMap(),
) {
    val untried get() = ready.count { it.tastings.isEmpty() }
    fun options(selection: TastingFilter?): List<Tea> {
        val filter = TeaFilters(tasting = selection)
        return ready.filter(filter::matches).sortedBy { it.tastings.maxOfOrNull { entry -> entry.tastedAt } }
    }
}

fun dailySelection(teas: List<Tea>) = DailySelection(
    teas.size, teas.filter { it.inventory.status == TeaStatus.AVAILABLE },
    teas.filter { it.createdAtEpochMs != null }.sortedByDescending { it.createdAtEpochMs }.take(3),
    similar = similarToFavorites(teas),
)

// Recommend untried packs only. Missing scores never count as a measured zero.
private fun similarToFavorites(teas: List<Tea>): Map<String, Tea> {
    val loved = teas.filter { it.isFavorite() || it.buyAgain }
    if (loved.isEmpty()) return emptyMap()
    return buildMap {
        for (tea in teas) {
            if (tea.inventory.status != TeaStatus.AVAILABLE || tea.tastings.isNotEmpty() || tea.buyAgain) continue
            val scores = tea.flavor.associate { it.dimension to it.intensity }
            val match = loved.asSequence().filter { (it.firstPackId ?: it.id) != (tea.firstPackId ?: tea.id) }
                .mapNotNull { favorite ->
                    val differences = favorite.flavor.mapNotNull { score ->
                        scores[score.dimension]?.let { kotlin.math.abs(it - score.intensity) }
                    }
                    if (differences.size >= 2 && differences.all { it <= 1 }) favorite to differences else null
                }.sortedWith(compareByDescending<Pair<Tea, List<Int>>> { it.second.size }
                    .thenBy { it.second.sum() }).firstOrNull()
            if (match != null) put(tea.id, match.first)
        }
    }
}
