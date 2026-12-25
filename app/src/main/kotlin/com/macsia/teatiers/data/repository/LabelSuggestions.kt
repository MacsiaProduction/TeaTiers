package com.macsia.teatiers.data.repository

import com.macsia.teatiers.domain.model.CatalogTea

// Same mixed-script substitutions as ocr-sidecar/name_match.py. Keep raw text as a second
// candidate and never auto-accept a match: the offline catalog may not contain the right tea.
private val glyphs = "ABEKMHOPCTXYWaceopxywu3690".zip("АВЕКМНОРСТХУШасеорхушизбао").toMap()
private val commonWords = setOf("чай", "tea", "茶")
private val separators = Regex("[^\\p{L}\\p{N}]+")

private fun words(text: String): List<String> =
    text.lowercase().replace('ё', 'е').split(separators).filter { it.isNotBlank() }

internal fun labelSuggestions(raw: String, corrected: String, catalog: List<CatalogTea>): List<String> {
    val labels = listOf(raw, corrected).flatMap { source ->
        val text = source.take(1024)
        val mapped = text.split(separators).joinToString(" ") { word ->
            if (word.any { it in 'А'..'я' } && word.none { it.isLetter() && it.code < 128 && it !in glyphs }) {
                word.map { glyphs[it] ?: it }.joinToString("")
            } else word
        }
        listOf(words(text), words(mapped))
    }.distinct()
    return catalog.mapNotNull { tea ->
        val score = tea.names.maxOfOrNull { alias ->
            val tokens = words(alias.name.take(100))
            if (tokens.isEmpty() || tokens.size > 8 || tokens.all { it in commonWords }) 0
            else labels.maxOf { label ->
                label.asSequence().windowed(tokens.size).maxOfOrNull { segment ->
                    when {
                        segment == tokens -> 100 + tokens.size
                        tokens.indices.all { i ->
                            val needle = tokens[i]
                            val word = segment[i]
                            word == needle || (needle.length in 4..20 && word.length in 4..20 &&
                                kotlin.math.abs(needle.length - word.length) <= 1 && levenshtein(needle, word) <= 1)
                        } -> 80 + tokens.size
                        else -> 0
                    }
                } ?: 0
            }
        } ?: 0
        if (score > 0 && tea.displayName.isNotBlank()) tea.displayName to score else null
    }.sortedByDescending { it.second }.map { it.first }.distinct().take(3)
}

/** Classic O(n·m) edit distance; fine at the word lengths tea-name fields actually have. */
internal fun levenshtein(a: String, b: String): Int {
    if (a.isEmpty()) return b.length
    if (b.isEmpty()) return a.length
    val dp = Array(a.length + 1) { IntArray(b.length + 1) }
    for (i in 0..a.length) dp[i][0] = i
    for (j in 0..b.length) dp[0][j] = j
    for (i in 1..a.length) {
        for (j in 1..b.length) {
            dp[i][j] = if (a[i - 1] == b[j - 1]) {
                dp[i - 1][j - 1]
            } else {
                1 + minOf(dp[i - 1][j], dp[i][j - 1], dp[i - 1][j - 1])
            }
        }
    }
    return dp[a.length][b.length]
}
