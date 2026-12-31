package com.macsia.teatiers.viewmodel

import com.macsia.teatiers.domain.model.TeaType
import com.macsia.teatiers.R
import kotlinx.serialization.Serializable

enum class ScanField(val label: Int) {
    NAME(R.string.field_names_section), VARIETY(R.string.scan_variety), TYPE(R.string.field_type), VENDOR(R.string.scan_brand),
    ORIGIN(R.string.scan_production), WEIGHT(R.string.scan_weight), BAGS(R.string.scan_bags),
    TEMPERATURE(R.string.scan_temperature), TIME(R.string.scan_time), DOSE(R.string.scan_dose),
}

@Serializable
data class Reading(val value: String, val photo: Int)


/** A local preview. Only explicitly reviewed fields go into the personal collection. */
@Serializable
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
    val sources: Map<ScanField, Int> = emptyMap(),
    val conflicts: Map<ScanField, List<Reading>> = emptyMap(),
    val keepPhotos: Boolean = false,
    val variety: String = "",
    val suggestedOrigin: String = "",
) {
    fun withoutUncertainWeight(): ScannedCard =
        if ((checkWeight && weight.isNotBlank()) || ScanField.WEIGHT in conflicts) {
            copy(weight = "", checkWeight = false, conflicts = conflicts - ScanField.WEIGHT)
        } else this

    val ready get() = name.isNotBlank() && (!checkWeight || weight.isBlank()) && conflicts.isEmpty()

    fun value(field: ScanField): String = when (field) {
        ScanField.NAME -> name
        ScanField.VARIETY -> variety
        ScanField.TYPE -> type.name
        ScanField.VENDOR -> vendor
        ScanField.ORIGIN -> origin
        ScanField.WEIGHT -> weight
        ScanField.BAGS -> bags
        ScanField.TEMPERATURE -> temperature
        ScanField.TIME -> time
        ScanField.DOSE -> dose
    }

    fun choose(field: ScanField, reading: Reading): ScannedCard {
        val text = reading.value
        val changed = when (field) {
            ScanField.NAME -> {
                val zh = text.any { it in '\u3400'..'\u9fff' }
                if (zh) copy(chinese = true).editTitle(text)
                else copy(chinese = false, name = text)
            }
            ScanField.TYPE -> copy(type = TeaType.valueOf(text))
            ScanField.VARIETY -> copy(variety = text)
            ScanField.VENDOR -> copy(vendor = text)
            ScanField.ORIGIN -> copy(origin = text)
            ScanField.WEIGHT -> copy(weight = text, checkWeight = false)
            ScanField.BAGS -> copy(bags = text)
            ScanField.TEMPERATURE -> copy(temperature = text)
            ScanField.TIME -> copy(time = text)
            ScanField.DOSE -> copy(dose = text)
        }
        return changed.copy(conflicts = conflicts - field, sources = sources + (field to reading.photo))
    }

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
            product = variety.trim(),
            notes = notes,
            reviewedPackMg = if (ready) packMilligrams(weight) else null,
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

// On a split headline the category can be legible above a mixed-script repeat.
// Require both copies. A lookalike token alone is not evidence of the tea type.
private val repeatedOolong = Regex(
    """\bчай\s+улун\s+([а-яё]{4,24})\s+[уy][лjn][уy][нh]\b""", RegexOption.IGNORE_CASE,
)

private fun splitTitle(raw: String) = repeatedOolong.findAll(raw)
    .map { it.groupValues[1].lowercase().replaceFirstChar(Char::uppercase) + " улун" }
    .distinct().singleOrNull()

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
    val title = names?.nameZh ?: existing ?: detected ?: splitTitle(raw) ?: suggestions.firstOrNull().orEmpty()
    val brewing = printedBrewing(raw)
    val verified = printedWeight(raw)
    val weak = possibleGrams(raw).takeIf { verified.isBlank() }.orEmpty()
    val card = ScannedCard(
        sources = buildMap {
            if (existing != null && (names == null || form.nameZh.isNotBlank())) put(ScanField.NAME, 0)
            if (existing != null || form.type != TeaType.GREEN) put(ScanField.TYPE, 0)
            if (form.origin.isNotBlank()) put(ScanField.ORIGIN, 0)
            if (form.product.isNotBlank()) put(ScanField.VARIETY, 0)
            if (form.vendor.isNotBlank()) put(ScanField.VENDOR, 0)
        },
        name = title.take(NameMaxLength),
        variety = form.product.ifBlank { printedVariety(title, raw) },
        suggestedOrigin = originHint(raw),
        chinese = names != null,
        nameRu = names?.nameRu.orEmpty(),
        pinyin = names?.pinyin.orEmpty(),
        generated = names?.generated ?: TeaNames(),
        origin = form.origin.ifBlank { printedOrigin(raw) },
        vendor = form.vendor.ifBlank { if (parts.size == 2 && !isRegion(parts.first())) parts.first() else "" },
        weight = verified.ifBlank { if (weak.isEmpty()) "" else "$weak г" },
        checkWeight = weak.isNotEmpty() || netWeight.findAll(raw).any { raw.getOrNull(it.range.last + 1) == '?' },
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

internal fun packMilligrams(text: String): Long? {
    val grams = Regex("""([0-9]+(?:[.,][0-9]{1,3})?)\s*(?:гр?\.?|g|克)""", RegexOption.IGNORE_CASE)
        .matchEntire(text.trim())?.groupValues?.get(1) ?: return null
    return runCatching { com.macsia.teatiers.domain.model.parseUnits(grams, 3) }
        .getOrNull()?.takeIf { it > 0 }
}

private fun sameWeight(a: String, b: String): Boolean {
    packMilligrams(a)?.let { return it == packMilligrams(b) }
    fun grams(value: String) = value.trim().lowercase().replace(Regex("""\s*(?:гр?\.?|g|克)$"""), "")
    return grams(a) == grams(b)
}

internal fun ScanUiState.Review.withEdits(edited: ScannedCard, transcript: String, form: AddTeaForm): ScanUiState.Review {
    val before = card(form)
    val changed = ScanField.entries.filter { before.value(it) != edited.value(it) }
    val clearedNow = changed.filter { edited.value(it).isBlank() }
    // A user correction has no source photo. Preserve the source of an explicit choice.
    val manual = changed.filter { it !in before.conflicts || it in edited.conflicts }
    val updated = edited.copy(sources = edited.sources + manual.associateWith { 0 })
    return copy(draft = updated, text = transcript, cleared = (cleared - changed.toSet()) + clearedNow)
}

fun ScanUiState.Review.append(page: ScanUiState.Review, form: AddTeaForm): ScanUiState.Review {
    var merged = card(form)
    val next = page.card(AddTeaForm())
    val number = if (page.photo == 1 && photo == 1) count + 1 else page.photo
    for (field in ScanField.entries) {
        val a = merged.value(field)
        val b = next.value(field)
        if (b.isBlank() || field in cleared || field == ScanField.TYPE && next.type == TeaType.OTHER) continue
        val source = merged.sources[field] ?: photo
        val candidate = Reading(b, number)
        if (a.isBlank() || field == ScanField.TYPE && merged.type == TeaType.OTHER && source != 0) {
            merged = merged.choose(field, candidate)
            if (field == ScanField.WEIGHT) merged = merged.copy(checkWeight = next.checkWeight)
            continue
        }
        fun same(value: String) = when (field) {
            ScanField.WEIGHT -> sameWeight(value, b)
            ScanField.NAME -> chineseKey(value).equals(chineseKey(b), true)
            else -> value.equals(b, true)
        }
        val choices = merged.conflicts[field] ?: listOf(Reading(a, source))
        if (!same(a) && choices.none { same(it.value) }) {
            merged = merged.copy(conflicts = merged.conflicts + (field to choices + candidate))
        }
    }
    return copy(
        text = (text + "\n\n" + page.text).take(SourceTextMaxLength),
        count = count + 1,
        draft = merged.copy(suggestedOrigin = listOf(merged.suggestedOrigin, next.suggestedOrigin)
            .filter(String::isNotBlank).distinct().singleOrNull().orEmpty()),
    )
}

/** A late result belongs to the same photo. User choices, including empty fields, win. */
internal fun ScanUiState.Review.refined(
    preview: ScanUiState.Review,
    detail: ScanUiState.Review,
    form: AddTeaForm,
): ScanUiState.Review {
    val before = preview.card(form)
    val current = card(form)
    val next = detail.card(form)
    var merged = current
    for (field in ScanField.entries) {
        val value = next.value(field)
        if (value.isBlank() || current.sources[field] == 0 || field in cleared ||
            current.value(field) != before.value(field) || field in current.conflicts) continue
        if (field == ScanField.TYPE && next.type == TeaType.OTHER) continue
        if (field == ScanField.WEIGHT && before.checkWeight && !current.checkWeight) continue
        if (field == ScanField.NAME) {
            val keepRu = current.nameRu != before.nameRu || form.nameRu.isNotBlank()
            val keepPy = current.pinyin != before.pinyin || form.pinyin.isNotBlank()
            if (current.chinese && !next.chinese) continue
            merged = merged.copy(
                name = next.name, chinese = next.chinese,
                nameRu = if (keepRu) current.nameRu else next.nameRu,
                pinyin = if (keepPy) current.pinyin else next.pinyin,
                generated = TeaNames(if (keepRu) "" else next.generated.ru, if (keepPy) "" else next.generated.pinyin),
            )
        } else {
            merged = merged.choose(field, Reading(value, photo))
            if (field == ScanField.WEIGHT) merged = merged.copy(checkWeight = next.checkWeight)
        }
    }
    return copy(draft = merged.copy(suggestedOrigin = next.suggestedOrigin.ifBlank { current.suggestedOrigin }),
        text = if (text == preview.text) detail.text else text, raw = detail.raw, suggestions = detail.suggestions)
}
