package com.macsia.teatiers.viewmodel

import com.macsia.teatiers.domain.model.FlavorDimension
import com.macsia.teatiers.domain.model.Tea
import com.macsia.teatiers.domain.model.TeaStatus

data class TeaFilters(
    val status: TeaStatus? = null,
    val ranges: Map<FlavorDimension, IntRange> = emptyMap(),
) {
    val count get() = ranges.size + if (status == null) 0 else 1

    fun matches(tea: Tea): Boolean =
        (status == null || status == tea.inventory.status) && ranges.all { (axis, range) ->
            tea.flavor.any { it.dimension == axis && it.intensity in range }
        }
}

data class CollectionStats(
    val size: Int = 0,
    val statusCounts: Map<TeaStatus?, Int> = emptyMap(),
    val sessions: Int = 0,
    val rated: Int = 0,
    val favoriteCount: Int = 0,
    val favoriteFlavors: List<Pair<FlavorDimension, Int>> = emptyList(),
    val remainingMg: Long? = null,
    val paidKopecks: Long? = null,
    val priced: Int = 0,
)

fun summarize(teas: List<Tea>): CollectionStats {
    val rated = teas.filter { it.tastings.isNotEmpty() }
    // One vote per sample, even if a single tea has been brewed hundreds of times.
    val favorites = rated.filter { tea -> tea.tastings.sumOf { it.rating.toLong() } >= 4L * tea.tastings.size }
    val counts = favorites.flatMap { tea ->
        tea.flavor.filter { it.intensity >= 3 }.map { it.dimension }.distinct()
    }.groupingBy { it }.eachCount()
    val paid = teas.mapNotNull { it.inventory.paidKopecks }
    val remaining = teas.mapNotNull { it.inventory.remainingMg }
    return CollectionStats(
        size = teas.size,
        statusCounts = teas.groupingBy { it.inventory.status }.eachCount(),
        sessions = rated.sumOf { it.tastings.size },
        rated = rated.size,
        favoriteCount = favorites.size,
        favoriteFlavors = counts.toList().sortedWith(compareByDescending<Pair<FlavorDimension, Int>> { it.second }
            .thenBy { it.first.ordinal }).take(3),
        remainingMg = remaining.takeIf { it.isNotEmpty() }?.sum(),
        paidKopecks = paid.takeIf { it.isNotEmpty() }?.sum(),
        priced = paid.size,
    )
}
