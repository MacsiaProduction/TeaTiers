package com.macsia.teatiers.viewmodel

import com.macsia.teatiers.domain.model.FlavorDimension
import com.macsia.teatiers.domain.model.Tea
import com.macsia.teatiers.domain.model.FlavorScore
import com.macsia.teatiers.domain.model.TeaStatus
import com.macsia.teatiers.domain.model.averageRating

enum class TastingFilter { UNRATED, FAVORITES, RATED }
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
)
