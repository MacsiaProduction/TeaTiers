package com.macsia.teatiers.domain.model

import androidx.annotation.StringRes
import com.macsia.teatiers.R
import java.math.BigDecimal
import java.math.RoundingMode

enum class TeaStatus(@StringRes val label: Int) {
    WANTED(R.string.stock_wanted),
    AVAILABLE(R.string.stock_available),
    FINISHED(R.string.stock_finished),
}

data class Inventory(
    val status: TeaStatus? = null,
    val initialMg: Long? = null,
    val remainingMg: Long? = null,
    val paidKopecks: Long? = null,
) {
    init {
        require(initialMg == null || initialMg in 1..MAX_UNITS)
        require(remainingMg == null || remainingMg in 0..(initialMg ?: MAX_UNITS))
        require(paidKopecks == null || paidKopecks in 0..MAX_UNITS)
        require(status != TeaStatus.FINISHED || remainingMg == 0L)
        require(status != TeaStatus.AVAILABLE || remainingMg != 0L)
        require(status != TeaStatus.WANTED || (remainingMg == null && paidKopecks == null))
    }

    val per100g: Long?
        get() = if (paidKopecks != null && initialMg != null)
            (paidKopecks * 100_000 + initialMg / 2) / initialMg else null
}

private const val MAX_UNITS = 999_999_999L

fun Long.units(scale: Int): String =
    BigDecimal.valueOf(this, scale).stripTrailingZeros().toPlainString().replace('.', ',')

fun parseUnits(input: String, scale: Int): Long? {
    val text = input.trim().replace(',', '.')
    if (text.isEmpty()) return null
    require(text.length <= 16 && text.matches(Regex("[0-9]+([.][0-9]{1,$scale})?")))
    val units = BigDecimal(text).movePointRight(scale).setScale(0, RoundingMode.UNNECESSARY)
    require(units <= BigDecimal.valueOf(MAX_UNITS))
    return units.longValueExact()
}

data class Tasting(
    val id: String,
    val tastedAt: Long,
    val rating: Int,
    val brewing: String,
    val note: String,
) {
    init {
        require(id.isNotBlank() && id.length <= 100 && tastedAt > 0 && rating in 1..5)
        require(brewing.length <= 400 && note.length <= 4000)
    }
}

/** A one-time adjustment on creation. A later journal edit never replays it. */
data class StockUse(val beforeMg: Long, val usedMg: Long) {
    init { require(usedMg in 1..beforeMg && beforeMg <= MAX_UNITS) }

    val afterMg get() = beforeMg - usedMg

    fun applyTo(stock: Inventory): Inventory {
        check(stock.remainingMg == beforeMg)
        return stock.copy(
            remainingMg = afterMg,
            status = if (afterMg == 0L) TeaStatus.FINISHED else TeaStatus.AVAILABLE,
        )
    }
}

fun Tea.averageRating(): Double? =
    if (tastings.isEmpty()) null else tastings.sumOf { it.rating.toLong() }.toDouble() / tastings.size

fun Tea.latestRecipe(): String? = tastings.filter { it.brewing.isNotBlank() }.maxByOrNull { it.tastedAt }?.brewing
