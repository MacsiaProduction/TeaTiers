package com.macsia.teatiers.viewmodel

import com.macsia.teatiers.domain.model.TeaType
import kotlin.reflect.KProperty1

/** A local preview. Only explicitly reviewed fields go into the personal collection. */
data class ScannedCard(
    val name: String,
    val vendor: String,
    val type: TeaType,
    val weight: String = "",
    val bags: String = "",
    val temperature: String = "",
    val time: String = "",
    val dose: String = "",
    val chinese: Boolean = false,
    val nameRu: String = "",
    val pinyin: String = "",
    val origin: String = "",
    val generated: TeaNames = TeaNames(),
    val checkWeight: Boolean = false,
    val differences: String = "",
    val conflictingType: TeaType? = null,
) {
    val ready get() = name.isNotBlank() && (!checkWeight || weight.isBlank()) && differences.isEmpty() && conflictingType == null

    fun editTitle(value: String): ScannedCard {
        if (!chinese) return copy(name = value.take(NameMaxLength))
        val fields = AddTeaForm(nameRu = nameRu, pinyin = pinyin, generated = generated).withChineseName(value)
        return copy(name = fields.nameZh, nameRu = fields.nameRu, pinyin = fields.pinyin, generated = fields.generated)
    }

    fun applyTo(form: AddTeaForm): AddTeaForm {
        val label = name.trim().take(NameMaxLength)
        val facts = listOf(weight, bags, temperature, time, dose)
            .map(String::trim).filter(String::isNotEmpty).joinToString(" · ")
        val notes = when {
            facts.isBlank() || facts in form.notes.lines() -> form.notes
            form.notes.isBlank() -> facts
            else -> form.notes.trimEnd() + "\n" + facts
        }
        val updated = form.copy(
            type = type,
            vendor = vendor.trim(),
            notes = notes,
            origin = origin.trim(),
            catalogTeaId = form.catalogTeaId?.takeIf {
                label == listOf(form.nameRu, form.nameEn, form.pinyin, form.nameZh).firstOrNull(String::isNotBlank)?.trim()
            },
        )
        return when {
            chinese -> updated.copy(
                nameZh = label, nameRu = nameRu.trim(), pinyin = pinyin.trim(), generated = generated,
                catalogTeaId = form.catalogTeaId?.takeIf { label == form.nameZh && nameRu == form.nameRu },
            )
            form.nameRu.isNotBlank() -> updated.copy(nameRu = label)
            form.nameEn.isNotBlank() -> updated.copy(nameEn = label)
            form.pinyin.isNotBlank() -> updated.copy(pinyin = label)
            form.nameZh.isNotBlank() -> updated.copy(nameZh = label)
            label.any { it in 'А'..'я' || it == 'ё' || it == 'Ё' } -> updated.copy(nameRu = label)
            label.any { it in '\u3400'..'\u9fff' } -> updated.copy(nameZh = label)
            else -> updated.copy(nameEn = label)
        }
    }
}

private fun labelType(text: String): TeaType? {
    val value = text.lowercase().replace('ё', 'е')
    return when {
        listOf("пуэр", "пу-эр", "普洱", "pu-erh").any(value::contains) -> TeaType.PUER
        listOf("улун", "oolong", "乌龙", "烏龍", "铁观音", "鐵觀音").any(value::contains) -> TeaType.OOLONG
        listOf("зеленый", "green tea", "绿茶", "綠茶").any(value::contains) -> TeaType.GREEN
        listOf("белый чай", "white tea", "白茶").any(value::contains) -> TeaType.WHITE
        listOf("черный чай", "красный чай", "black tea", "红茶", "紅茶").any(value::contains) -> TeaType.BLACK
        listOf("желтый чай", "yellow tea", "黄茶").any(value::contains) -> TeaType.YELLOW
        value.contains("黑茶") -> TeaType.DARK
        else -> null
    }
}

// RapidOCR sometimes confuses п/н and и/н. Only accept one unambiguous bag count.
private val bagCount = Regex("""(?<![\d.,])\b([1-9]\d{0,2})\s*[пн]акет[ин]к(ов|а)?\b""", RegexOption.IGNORE_CASE)

private fun printedBags(text: String): String = bagCount.findAll(text)
    .map { it.groupValues[1] + " пакетик" + it.groupValues[2].lowercase() }
    .distinct().singleOrNull().orEmpty()

private val netWeight = Regex("""(?:[净淨凈]含量(?:[（(]Net\s*Wt[）)])?|称重[^\d]{0,5})\s*[:：]?\s*([1-9]\d{0,3}\s*(?:克|g))(?![\p{L}\d])""", RegexOption.IGNORE_CASE)

private fun printedWeight(raw: String) = netWeight.findAll(raw).map { it.groupValues[1] }
    .distinct().singleOrNull().orEmpty()

// A damaged unit is only a suggestion. Never use a price or a brewing ratio as net weight.
private val damagedUnit = Regex("""(?:^|\s)([1-9]\d{1,3})\s*(?:rp|гp|рп|r|f)\.?(?=\s|$)(?!\s*(?:на|/|per)\s*\d)""", RegexOption.IGNORE_CASE)
private val teaLabel = Regex("""\b(?:чай|улун|пуэр|tea)\b|茶""", RegexOption.IGNORE_CASE)
private val price = Regex("""цен[аы]|скидк|руб|₽|price|°\s*[fF]""", RegexOption.IGNORE_CASE)

private fun possibleGrams(raw: String): String {
    if (!teaLabel.containsMatchIn(raw) || price.containsMatchIn(raw)) return ""
    return damagedUnit.findAll(raw).map { it.groupValues[1] }.distinct().singleOrNull().orEmpty()
}

// Read only explicit brewing directions. A date, shelf life or storage temperature isn't a recipe.
private val brew = Regex("""(?:冲泡|沖泡|用|水温|水溫)\s*[:：]?\s*([5-9]\d|100)(?:\s*[-–—~～至]\s*([5-9]\d|100))?\s*(?:°?\s*[CС]|℃)[^。；\n\d]{0,12}泡\s*([1-9]\d{0,2})\s*(秒|分钟|分鐘)""")

private fun printedBrewing(raw: String): Pair<String, String>? = brew.findAll(raw).mapNotNull { match ->
    val (low, high, duration, unit) = match.destructured
    if (high.isNotBlank() && high.toInt() < low.toInt()) return@mapNotNull null
    val temp = if (high.isBlank()) low else "$low–$high"
    val suffix = if (unit == "秒") "сек" else "мин"
    "$temp °C" to "$duration $suffix"
}.distinct().singleOrNull()

internal fun ScanUiState.Review.printedName(): String {
    val heading = text.trim().lineSequence().first().substringAfter(" • ")
    return printedChinese(heading, raw)
}

// The sidecar prepends a human-readable heading and optional quantities to the
// corrected transcript. Plain OCR and older servers can return just the transcript.
fun ScanUiState.Review.card(form: AddTeaForm): ScannedCard {
    draft?.let { return it }
    val lines = text.trim().lines()
    val heading = lines.first().trim()
    val parts = heading.split(" • ", limit = 2)
    val existing = listOf(form.nameRu, form.nameEn, form.pinyin, form.nameZh).firstOrNull { it.isNotBlank() }
    val detected = parts.last().takeIf {
        it.length in 1..NameMaxLength && (lines.size > 1 || (it.length <= 60 && it.none(Char::isDigit)))
    }
    val zh = printedName()
    val names = if (zh.isBlank()) null else form.withChineseName(form.nameZh.ifBlank { zh }, exact)
    val title = names?.nameZh ?: existing ?: detected ?: suggestions.firstOrNull().orEmpty()
    val brewing = printedBrewing(raw)
    val verified = printedWeight(raw)
    val weak = possibleGrams(raw).takeIf { verified.isBlank() }.orEmpty()
    val card = ScannedCard(
        name = title.take(NameMaxLength),
        chinese = names != null,
        nameRu = names?.nameRu.orEmpty(),
        pinyin = names?.pinyin.orEmpty(),
        generated = names?.generated ?: TeaNames(),
        origin = form.origin.ifBlank { printedOrigin(raw) },
        vendor = form.vendor.ifBlank { if (parts.size == 2 && !isRegion(parts.first())) parts.first() else "" },
        weight = verified.ifBlank { if (weak.isEmpty()) "" else "$weak г" },
        checkWeight = weak.isNotEmpty(),
        bags = printedBags(text),
        temperature = brewing?.first.orEmpty(),
        time = brewing?.second.orEmpty(),
        type = if (existing != null || form.type != TeaType.GREEN) form.type
        else labelType(title) ?: labelType(text) ?: TeaType.OTHER,
    )
    if (lines.size < 3) return card
    val values = lines[1].split(" · ").filter { it.firstOrNull()?.isDigit() == true && it.length <= 48 }
    fun fact(vararg endings: String) = values.firstOrNull { value ->
        endings.any { value.endsWith(it, ignoreCase = true) }
    }.orEmpty()
    val stated = fact("г", "гр", "г.", "гр.", "g", "克").takeUnless { it.endsWith("bag", true) }.orEmpty()
    return card.copy(
        weight = verified.ifBlank { stated.ifBlank { card.weight } },
        checkWeight = card.checkWeight || (verified.isNotEmpty() && stated.isNotEmpty() && !sameWeight(verified, stated)),
        bags = fact("пак.", "пак", "bag", "bags", "袋").ifBlank { card.bags },
        temperature = card.temperature.ifBlank { values.firstOrNull { '°' in it || '℃' in it }.orEmpty() },
        time = card.time.ifBlank { fact("минут", "минуты", "минуту", "минута", "мин", "мин.", "сек", "сек.", "секунд", "min", "sec", "分钟", "秒") },
        dose = fact("мл", "ml", "毫升"),
    )
}

private fun sameWeight(a: String, b: String): Boolean {
    fun grams(value: String) = value.trim().lowercase().replace(Regex("""\s*(?:гр?\.?|g|克)$"""), "")
    return grams(a) == grams(b)
}

internal fun ScanUiState.Review.withEdits(edited: ScannedCard, transcript: String, form: AddTeaForm): ScanUiState.Review {
    val before = card(form)
    val fields = listOf(
        ScannedCard::name, ScannedCard::vendor, ScannedCard::origin, ScannedCard::weight,
        ScannedCard::bags, ScannedCard::temperature, ScannedCard::time, ScannedCard::dose,
    )
    val removed = fields.filter { it.get(before).isNotBlank() && it.get(edited).isBlank() }
    return copy(draft = edited, text = transcript, cleared = cleared + removed)
}

// Keep the first side's identity and edits. Later sides can supply missing facts.
fun ScanUiState.Review.append(page: ScanUiState.Review, form: AddTeaForm): ScanUiState.Review {
    val first = card(form)
    val next = page.card(AddTeaForm())
    val differences = mutableListOf(first.differences)
    fun merge(field: KProperty1<ScannedCard, String>): String {
        val a = field.get(first)
        val b = field.get(next)
        if (a.isBlank()) return if (field in cleared) "" else b
        val same = if (field == ScannedCard::weight) sameWeight(a, b) else a.equals(b, true)
        if (b.isNotBlank() && !same) differences += "$a / $b"
        return a
    }
    val base = if (first.name.isBlank() && ScannedCard::name !in cleared && next.name.isNotBlank()) next else first
    if (first.name.isNotBlank() && next.name.isNotBlank() && page.text.contains('\n') &&
        !chineseKey(first.name).equals(chineseKey(next.name), true)
    ) differences += "${first.name} / ${next.name}"
    val combined = base.copy(
        vendor = merge(ScannedCard::vendor),
        origin = merge(ScannedCard::origin),
        weight = merge(ScannedCard::weight),
        checkWeight = if (first.weight.isBlank()) next.checkWeight else first.checkWeight,
        bags = merge(ScannedCard::bags),
        temperature = merge(ScannedCard::temperature),
        time = merge(ScannedCard::time),
        dose = merge(ScannedCard::dose),
        conflictingType = first.conflictingType ?: next.type.takeIf {
            it != TeaType.OTHER && base.type != TeaType.OTHER && it != base.type
        },
        differences = differences.filter(String::isNotBlank).distinct().joinToString(" · "),
    )
    return copy(
        text = (text + "\n\n" + page.text).take(SourceTextMaxLength),
        count = count + 1,
        draft = combined,
    )
}
