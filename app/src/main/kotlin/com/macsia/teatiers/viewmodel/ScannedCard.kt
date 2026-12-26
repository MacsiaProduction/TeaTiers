package com.macsia.teatiers.viewmodel

import com.macsia.teatiers.domain.model.TeaType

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
) {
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
        listOf("улун", "oolong", "乌龙", "烏龍").any(value::contains) -> TeaType.OOLONG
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

private val netWeight = Regex("""[净淨凈]含量\s*[:：]?\s*([1-9]\d{0,3}\s*(?:克|g))(?![\p{L}\d])""", RegexOption.IGNORE_CASE)

private fun printedWeight(raw: String) = netWeight.findAll(raw).map { it.groupValues[1] }
    .distinct().singleOrNull().orEmpty()

internal fun ScanUiState.Review.printedName(): String {
    val heading = text.trim().lineSequence().first().substringAfter(" • ")
    return printedChinese(heading, raw)
}

// The sidecar prepends a human-readable heading and optional quantities to the
// corrected transcript. Plain OCR and older servers can return just the transcript.
fun ScanUiState.Review.card(form: AddTeaForm): ScannedCard {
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
    val card = ScannedCard(
        name = title.take(NameMaxLength),
        chinese = names != null,
        nameRu = names?.nameRu.orEmpty(),
        pinyin = names?.pinyin.orEmpty(),
        generated = names?.generated ?: TeaNames(),
        origin = form.origin.ifBlank { printedOrigin(raw) },
        vendor = form.vendor.ifBlank { if (parts.size == 2 && !isRegion(parts.first())) parts.first() else "" },
        weight = printedWeight(raw),
        bags = printedBags(text),
        type = if (existing != null || form.type != TeaType.GREEN) form.type
        else labelType(title) ?: labelType(text) ?: TeaType.OTHER,
    )
    if (lines.size < 3) return card
    val values = lines[1].split(" · ").filter { it.firstOrNull()?.isDigit() == true && it.length <= 48 }
    fun fact(vararg endings: String) = values.firstOrNull { value ->
        endings.any { value.endsWith(it, ignoreCase = true) }
    }.orEmpty()
    return card.copy(
        weight = fact("г", "гр", "г.", "гр.", "g", "克").takeUnless { it.endsWith("bag", true) }.orEmpty().ifBlank { card.weight },
        bags = fact("пак.", "пак", "bag", "bags", "袋").ifBlank { card.bags },
        temperature = values.firstOrNull { '°' in it || '℃' in it }.orEmpty(),
        time = fact("минут", "минуты", "минуту", "минута", "мин", "мин.", "сек", "сек.", "секунд", "min", "sec", "分钟", "秒"),
        dose = fact("мл", "ml", "毫升"),
    )
}
