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

// Keep the legacy backup field intact on unrelated edits. Normalize only values that
// the older schema cannot represent after a change of status or pack size.
fun Inventory.editPurchase(status: TeaStatus?, weight: Long?, price: Long?): Inventory {
    val legacy = when (status) {
        TeaStatus.FINISHED -> 0L
        TeaStatus.WANTED -> null
        else -> remainingMg?.takeIf { (weight == null || it <= weight) && (status == null || it > 0) }
    }
    return Inventory(status, weight, legacy, price)
}

fun Tea.averageRating(): Double? =
    if (tastings.isEmpty()) null else tastings.sumOf { it.rating.toLong() }.toDouble() / tastings.size

fun Tea.latestRecipe(): String? = tastings.filter { it.brewing.isNotBlank() }.maxByOrNull { it.tastedAt }?.brewing

/** The label line is editable. Offer only recognizable brew directions, never the pack size. */
fun Tea.labelRecipe(): String? = notes?.lineSequence()?.mapNotNull { line ->
    val parts = line.split(" · ")
    val start = parts.indexOfFirst { temperature.matches(it) || duration.matches(it) }
    if (start < 0) null else parts.drop(start).take(3)
        .takeWhile { temperature.matches(it) || duration.matches(it) || dose.matches(it) }
        .joinToString(" · ").takeIf { it.length <= 400 }
}?.lastOrNull()

private val dose = Regex("""\d{1,3}(?:[.,]\d+)?\s*(?:г|g|克)(?:\s*(?:на|/)\s*\d{1,4}\s*(?:мл|ml|毫升))?""")
private val temperature = Regex("""[0-9]{2,3}(?:[-–][0-9]{2,3})?\s*(?:°[СC]|℃)""")
private val duration = Regex("""([0-9]{1,3})(?:[-–][0-9]{1,3})?\s*(мин(?:ут[ыа]?)?|сек(?:унд[ыа]?)?|с|秒|分钟|分鐘)\.?""")

fun brewSeconds(recipe: String): Int? {
    val time = recipe.split(" · ").firstNotNullOfOrNull { duration.matchEntire(it.trim()) } ?: return null
    val unit = time.groupValues[2]
    val seconds = time.groupValues[1].toInt() * if (unit.startsWith("мин") || unit.startsWith("分")) 60 else 1
    return seconds.takeIf { it in 1..3600 }
}

fun Tea.newPack(stock: Inventory): Tea = Tea(
    id = java.util.UUID.randomUUID().toString(), type = type, nameRu = nameRu, nameZh = nameZh,
    nameEn = nameEn, pinyin = pinyin, vendor = vendor, product = product, origin = origin,
    firstPackId = firstPackId ?: id, catalogTeaId = catalogTeaId, inventory = stock, notes = labelRecipe(),
)

/** Only explicit repurchases share a history. Same names can be unrelated blends. */
fun Tea.packHistory(collection: List<Tea>): List<Tea> = collection
    .filter { (it.firstPackId ?: it.id) == (firstPackId ?: id) }
    .sortedByDescending { it.createdAtEpochMs }
