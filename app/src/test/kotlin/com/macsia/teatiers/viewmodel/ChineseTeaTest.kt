package com.macsia.teatiers.viewmodel

import com.macsia.teatiers.domain.model.CatalogName
import com.macsia.teatiers.domain.model.CatalogTea
import com.macsia.teatiers.domain.model.TeaType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ChineseTeaTest {
    @Test
    fun `traditional glyphs on the pack survive a simplified heading and a round trip`() {
        val raw = "滇紅茶 正宗凤庆滇红茶\n產地：雲南省\n淨含量：150克"
        val card = ScanUiState.Review("凤庆 • 滇红茶\n150克\n$raw", raw = raw).card(AddTeaForm())
        val form = card.applyTo(AddTeaForm()).toTea().toForm()
        assertEquals("滇紅茶", form.nameZh)
        assertEquals("Дянь Хун", form.nameRu)
        assertEquals("diān hóng chá", form.pinyin)
        assertEquals("Юньнань · 雲南省", form.origin)
        assertEquals("", form.vendor)
        assertEquals("150克", form.notes)
    }

    @Test
    fun `brand and nested production claim are distinct`() {
        val card = ScanUiState.Review("凤牌 • 金芽工夫红茶\n100克\n产地：云南省临沧市凤庆县 净含量100克").card(AddTeaForm())
        assertEquals("凤牌", card.vendor)
        assertEquals("Юньнань, Линьцан, Фэнцин · 云南省临沧市凤庆县", card.origin)
        assertEquals("jīn yá gōng fū hóng chá", card.pinyin)
        assertEquals("Красный чай Гунфу «Золотые почки»", card.nameRu)
    }

    @Test
    fun `do not infer origin from a name logo factory address or conflicting claims`() {
        for (text in listOf("凤庆红茶", "正宗凤庆滇红茶", "凤牌 • 滇紅茶", "生产地址：云南省", "厂址：凤庆县",
            "产地：云南省\n产地：福建省", "净含量：100克")) {
            assertEquals("", printedOrigin(text), text)
        }
        assertEquals("南投縣", printedOrigin("產地：南投縣"))
    }

    @Test
    fun `editing recalculates only generated fields and preserves manual edits`() {
        val form = AddTeaForm(nameRu = "Мой чай", vendor = "Мой магазин", origin = "Мой регион", pinyin = "моё чтение")
        val card = ScanUiState.Review("凤牌 • 滇紅茶\n产地：云南省").card(form).editTitle("龍井")
        assertEquals(form.copy(nameZh = "龍井"), card.applyTo(form))
        val auto = AddTeaForm().withChineseName("滇紅茶").withChineseName("龍井")
        assertEquals("Лунцзин", auto.nameRu)
        assertEquals("lóng jǐng", auto.pinyin)
        val edited = auto.copy(nameRu = "Свой перевод").withChineseName("六安瓜片")
        assertEquals("Свой перевод", edited.nameRu)
        assertEquals("lù ān guā piàn", edited.pinyin)
        assertEquals("", edited.withChineseName("").pinyin)
    }

    @Test
    fun `flat OCR recognises net weight variants but never guesses from detached numbers`() {
        fun scan(text: String) = ScanUiState.Review(text).card(AddTeaForm())
        assertEquals("60克", scan("凤庆红茶\n60 凤庆红茶 凈含量：60克").weight)
        assertEquals("", scan("金芽工夫红茶\n1 100 金芽工夫红茶 产地： 云南省凤庆县 净含量：1").weight)
        assertEquals("", scan("滇紅茶\n淨含量：150克 净含量：80克").weight)
        assertEquals("Пуэр", scan("普洱").nameRu)
        assertEquals("滇紅茶", scan("Black tea 滇紅茶 150g").name)
    }

    @Test
    fun `unknown names keep their characters and readings without a fabricated translation`() {
        val card = ScanUiState.Review("春风明月茶").card(AddTeaForm())
        assertEquals("", card.nameRu)
        assertEquals("chūn fēng míng yuè chá", card.pinyin)
        assertEquals("春风明月茶", card.applyTo(AddTeaForm()).toTea().nameZh)
    }

    @Test
    fun `only a verified matching catalog record overrides the glossary`() {
        val exact = CatalogTea(1, type = TeaType.BLACK, originCountry = "CN", brand = null, verificationStatus = "verified",
            names = listOf(CatalogName("zh-Hans", "滇红茶", true), CatalogName("ru", "Юньнаньский красный чай", true)))
        assertEquals("Юньнаньский красный чай", chineseNames("滇紅茶", exact).ru)
        assertEquals("Дянь Хун", chineseNames("滇紅茶", exact.copy(verificationStatus = "unverified")).ru)
        assertEquals("Да Хун Пао", chineseNames("大紅袍", exact).ru)
    }
}
