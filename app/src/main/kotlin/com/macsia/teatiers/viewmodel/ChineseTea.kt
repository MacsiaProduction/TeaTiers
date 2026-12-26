package com.macsia.teatiers.viewmodel

import com.macsia.teatiers.domain.model.CatalogTea

// Normalise lookup keys only. Store exactly the printed form, including traditional characters.
private val simplified = "紅鳳慶雲縣產國龍烏鐵觀綠黃銀針東單叢門巖華臺灣廣陳餅葉蘭壽貢頂淨駿種臨滄凈詳區製處".zip(
    "红凤庆云县产国龙乌铁观绿黄银针东单丛门岩华台湾广陈饼叶兰寿贡顶净骏种临沧净详区制处",
).toMap()
internal fun chineseKey(value: String) = value.filterNot(Char::isWhitespace).map { simplified[it] ?: it }.joinToString("")
private val han = Regex("""[\u3400-\u9fff]+""")

// Unihan 17 kMandarin, first reading. The single-character fallback is a suggestion, not a word
// segmenter. See scripts/unihan-readings.py and assets/licenses/Unicode-LICENSE.txt.
private object Readings {
    val table by lazy {
        val values = arrayOfNulls<String>(0xa000 - 0x3400)
        checkNotNull(javaClass.getResourceAsStream("/mandarin.txt")).bufferedReader().useLines { rows ->
            rows.forEach { row ->
                val syllable = row.substringBefore(' ')
                for (ch in row.substringAfter(' ')) values[ch.code - 0x3400] = syllable
            }
        }
        values
    }
}

private fun pinyin(text: String): String {
    if (!han.matches(text)) return ""
    val result = mutableListOf<String>()
    for ((index, ch) in text.withIndex()) {
        val reading = when {
            text.startsWith("六安", index) -> "lù"
            text.startsWith("单丛", index) -> "dān"
            text.startsWith("大红袍", index) -> "dà"
            else -> Readings.table[ch.code - 0x3400] ?: return ""
        }
        result += reading
    }
    return result.joinToString(" ").takeIf { it.length <= NameMaxLength }.orEmpty()
}

private val teas = mapOf(
    "滇红金针" to "Дянь Хун «Золотые иглы»", "云南滇红茶" to "Юньнаньский Дянь Хун",
    "六安瓜片" to "Луань Гуапянь", "工夫红茶" to "Красный чай Гунфу",
    "滇红" to "Дянь Хун", "滇红茶" to "Дянь Хун", "滇红工夫红茶" to "Дянь Хун Гунфу",
    "金芽工夫红茶" to "Красный чай Гунфу «Золотые почки»", "金芽红茶" to "Красный чай «Золотые почки»",
    "金针" to "Золотые иглы", "金针滇红工夫红茶" to "Дянь Хун Гунфу «Золотые иглы»",
    "凤庆红茶" to "Красный чай Фэнцин", "凤庆滇红茶" to "Фэнцин Дянь Хун",
    "龙井" to "Лунцзин", "龙井茶" to "Лунцзин", "西湖龙井" to "Сиху Лунцзин",
    "碧螺春" to "Билочунь", "铁观音" to "Тегуаньинь", "安溪铁观音" to "Аньси Тегуаньинь",
    "大红袍" to "Да Хун Пао", "武夷岩茶" to "Уишаньский утёсный чай", "凤凰单丛" to "Фэнхуан Даньцун",
    "金骏眉" to "Цзинь Цзюнь Мэй", "正山小种" to "Чжэн Шань Сяо Чжун", "祁门红茶" to "Кимун",
    "白毫银针" to "Бай Хао Инь Чжэнь", "白牡丹" to "Бай Му Дань", "寿眉" to "Шоу Мэй",
    "茉莉花茶" to "Жасминовый чай", "普洱" to "Пуэр", "普洱茶" to "Пуэр",
    "普洱生茶" to "Шэн пуэр", "普洱熟茶" to "Шу пуэр", "生普洱" to "Шэн пуэр", "熟普洱" to "Шу пуэр",
    "绿茶" to "Зелёный чай", "红茶" to "Красный чай", "白茶" to "Белый чай", "黑茶" to "Тёмный чай",
    "黄茶" to "Жёлтый чай", "乌龙茶" to "Улун", "乌龙" to "Улун", "奶香乌龙" to "Молочный улун",
)

@kotlinx.serialization.Serializable
data class TeaNames(val ru: String = "", val pinyin: String = "")

internal fun chineseNames(zh: String, catalog: CatalogTea? = null): TeaNames {
    val lookup = chineseKey(zh)
    if (!han.matches(lookup)) return TeaNames()
    val exact = catalog?.takeIf { row ->
        row.verificationStatus.equals("verified", true) &&
            row.names.any { it.locale.startsWith("zh") && chineseKey(it.name) == lookup }
    }
    return TeaNames(
        exact?.nameRu?.takeIf { it.isNotBlank() } ?: teas[lookup].orEmpty(),
        exact?.pinyin?.takeIf { it.isNotBlank() } ?: pinyin(lookup),
    )
}

internal fun printedChinese(title: String, raw: String): String {
    val candidate = title.trim().removePrefix("品名：").removePrefix("品名:").trim()
    val lookup = chineseKey(candidate)
    if (!han.matches(lookup)) {
        // Without a sidecar heading, accept a single unambiguous Chinese tea in a mixed line.
        return han.findAll(candidate).map { it.value }.filter { chineseKey(it) in teas }.distinct().singleOrNull().orEmpty()
    }
    if (lookup.length > 40 || lookup.startsWith("产地") || isRegion(lookup) && lookup !in teas) return ""
    // A longer claim such as 正宗凤庆滇红茶 must not mask a standalone 滇紅茶 on the same pack.
    val variants = han.findAll(raw).map { it.value }.filter { chineseKey(it) == lookup }.distinct().toList()
    return variants.singleOrNull() ?: candidate
}

private val regions = mapOf(
    "中国" to "Китай", "云南" to "Юньнань", "临沧" to "Линьцан", "凤庆" to "Фэнцин",
    "普洱" to "Пуэр", "西双版纳" to "Сишуанбаньна", "勐海" to "Мэнхай", "福建" to "Фуцзянь",
    "武夷山" to "Уишань", "安溪" to "Аньси", "福鼎" to "Фудин", "浙江" to "Чжэцзян",
    "杭州" to "Ханчжоу", "西湖" to "Сиху", "安徽" to "Аньхой", "祁门" to "Цимэнь",
    "广东" to "Гуандун", "潮州" to "Чаочжоу", "四川" to "Сычуань", "台湾" to "Тайвань",
)
internal fun isRegion(value: String) = chineseKey(value) in regions

private val originClaim = Regex("""(?:^|[\s，,；;。])(?:原料产地|原产地|产地|生产地|产区)\s*[:：]?\s*([\u3400-\u9fff]{2,36})""")
private val nextField = Regex("""净含量|制造商|生产商|生产厂家|生产日期|生产地址|厂址|配料|保质期|等级|品牌|品名""")

// Only explicit production claims. A cultivar, brand, packing address or catalog region is not
// evidence of where this particular batch was produced. Keep unfamiliar places in Chinese.
internal fun printedOrigin(text: String): String {
    val normalized = text.map { simplified[it] ?: it }.joinToString("")
    val claims = originClaim.findAll(normalized).mapNotNull { match ->
        val value = match.groupValues[1].split(nextField, limit = 2).first()
        if (value.length < 2 || value.startsWith("址") || value.startsWith("不详") || value.contains("公司") || value.contains("集团")) return@mapNotNull null
        val parts = mutableListOf<String>()
        var rest = value
        while (rest.isNotEmpty()) {
            val place = regions.keys.firstOrNull { rest.startsWith(it) } ?: break
            parts += regions.getValue(place)
            rest = rest.drop(place.length).dropWhile { it in "省市县区" }
        }
        val start = requireNotNull(match.groups[1]).range.first
        val original = text.substring(start, start + value.length)
        if (rest.isEmpty()) parts.joinToString(", ") + " · " + original else original
    }
    return (claims.toList() + westernOrigins(text)).distinct().singleOrNull().orEmpty()
}

internal fun AddTeaForm.withChineseName(value: String, catalog: CatalogTea? = null): AddTeaForm {
    val zh = value.take(NameMaxLength)
    val next = chineseNames(zh, catalog)
    val fillRu = nameRu.isBlank() || nameRu == generated.ru
    val fillPinyin = pinyin.isBlank() || pinyin == generated.pinyin
    return copy(
        nameZh = zh,
        nameRu = if (fillRu) next.ru else nameRu,
        pinyin = if (fillPinyin) next.pinyin else pinyin,
        generated = TeaNames(if (fillRu) next.ru else "", if (fillPinyin) next.pinyin else ""),
        catalogTeaId = catalogTeaId?.takeIf { nameZh == zh },
    )
}

private val westernClaim = Regex(
    """(?:^|[\s,;])(?:регион производства|место производства|страна происхождения|произведено в|region of origin|country of origin|grown in|origin)\s*[:：-]?\s*([\p{L}-]+)""",
    RegexOption.IGNORE_CASE,
)
private val originNames = mapOf(
    "yunnan" to "Юньнань", "fujian" to "Фуцзянь", "fengqing" to "Фэнцин",
    "china" to "Китай", "китае" to "Китай", "юньнани" to "Юньнань", "фуцзяни" to "Фуцзянь",
)

private fun westernOrigins(text: String) = westernClaim.findAll(text).mapNotNull {
    val label = it.groupValues[1]
    originNames[label.lowercase()] ?: regions.values.firstOrNull { name -> name.equals(label, true) }
}.toList()

// A geographic label is a lead for the owner, never a production claim on its own.
internal fun originHint(raw: String): String {
    val normalized = raw.map { simplified[it] ?: it }.joinToString("")
    if (originClaim.containsMatchIn(normalized) || westernClaim.containsMatchIn(raw)) return ""
    return regions.keys.filter { place ->
        place != "普洱" && Regex("""(?:正宗|正品)$place(?:滇红茶|红茶|乌龙茶|白茶|绿茶)""").containsMatchIn(normalized)
    }.singleOrNull()?.let { regions.getValue(it) + " · " + it }.orEmpty()
}

internal fun printedVariety(title: String, raw: String): String {
    val key = chineseKey(title)
    if (!han.matches(key) || key.endsWith("茶")) return ""
    return han.findAll(raw).map { it.value }.filter {
        val label = chineseKey(it)
        label in teas && label.endsWith("茶") && !label.contains(key) && !key.contains(label)
    }.distinct().singleOrNull().orEmpty()
}
