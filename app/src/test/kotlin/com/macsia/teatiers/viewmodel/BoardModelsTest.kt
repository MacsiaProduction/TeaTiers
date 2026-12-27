package com.macsia.teatiers.viewmodel

import com.macsia.teatiers.domain.model.Board
import com.macsia.teatiers.domain.model.Placement
import com.macsia.teatiers.domain.model.Tea
import com.macsia.teatiers.domain.model.TeaType
import com.macsia.teatiers.domain.model.Tier
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class BoardModelsTest {

    @Test
    fun `board search preserves ranking and matches notes and both Chinese scripts`() {
        val first = Placement("first", Tea(id = "a", nameZh = "滇紅茶", pinyin = "diān hóng chá", type = TeaType.BLACK))
        val second = Placement("second", Tea(id = "b", nameRu = "Второй", notes = "Лес и мёд", type = TeaType.OOLONG))
        val board = BoardUiState("A", listOf(TierWithPlacements(Tier("s", "S", 0), listOf(first))), listOf(second))
        val before = board.toShareText("unranked")
        assertEquals(listOf(first, second), board.search("  ").map { it.placement })
        assertEquals("S", board.search("滇红茶").single().tier?.label)
        assertEquals(first, board.search("dianhong").single().placement)
        assertEquals(BoardSearchHit(second, null), board.search("МЁД").single())
        assertEquals(emptyList<BoardSearchHit>(), board.search("unrelated"))
        assertEquals(before, board.toShareText("unranked"))
    }

    private fun place(boardId: String, id: String, type: TeaType): Placement =
        Placement(placementId = "$boardId-$id", tea = Tea(id = id, nameRu = id, type = type))

    @Test
    fun `toUiState orders tiers by position and attaches placements`() {
        val board = Board(
            id = "b",
            name = "Board",
            tiers = listOf(Tier(id = "a", label = "A", position = 1), Tier(id = "s", label = "S", position = 0)),
            placements = mapOf("s" to listOf(place("b", "t1", TeaType.GREEN))),
            unranked = emptyList(),
        )

        val ui = board.toUiState()

        assertEquals(listOf("s", "a"), ui.tiers.map { it.tier.id })
        assertEquals(listOf("t1"), ui.tiers.first().placements.map { it.tea.id })
        assertEquals(emptyList<String>(), ui.tiers[1].placements.map { it.tea.id })
    }

    @Test
    fun `toSummary counts every placement and keeps distinct tea types in encounter order`() {
        val board = Board(
            id = "b",
            name = "Board",
            tiers = listOf(Tier(id = "s", label = "S", position = 0)),
            placements = mapOf(
                "s" to listOf(place("b", "t1", TeaType.GREEN), place("b", "t2", TeaType.GREEN)),
            ),
            unranked = listOf(place("b", "t3", TeaType.BLACK)),
        )

        val summary = board.toSummary()

        assertEquals(3, summary.teaCount)
        assertEquals(listOf(TeaType.GREEN, TeaType.BLACK), summary.signatureTypes)
    }

    @Test
    fun `toShareText lists non-empty tiers then unranked, skipping empty tiers`() {
        val ui = BoardUiState(
            boardName = "My board",
            tiers = listOf(
                TierWithPlacements(
                    Tier(id = "s", label = "S", position = 0),
                    listOf(place("b", "Жасмин", TeaType.GREEN), place("b", "Лунцзин", TeaType.GREEN)),
                ),
                TierWithPlacements(Tier(id = "a", label = "A", position = 1), emptyList()),
            ),
            unranked = listOf(place("b", "Шу", TeaType.PUER)),
        )

        assertEquals(
            "My board\nS: Жасмин, Лунцзин\nБез ранга: Шу",
            ui.toShareText("Без ранга"),
        )
    }
}
