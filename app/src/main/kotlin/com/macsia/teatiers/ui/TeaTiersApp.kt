package com.macsia.teatiers.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.saveable.rememberSaveable
import com.macsia.teatiers.ui.board.AddTeaScreen
import com.macsia.teatiers.ui.board.AttributionsScreen
import com.macsia.teatiers.ui.board.BoardScreen
import com.macsia.teatiers.ui.board.BoardsScreen
import com.macsia.teatiers.ui.board.BrowseCatalogScreen
import com.macsia.teatiers.ui.board.MyTeasScreen
import com.macsia.teatiers.ui.board.SettingsScreen
import com.macsia.teatiers.ui.board.TeaDetailScreen
import com.macsia.teatiers.ui.board.TierEditorScreen
import com.macsia.teatiers.ui.nav.BackStackSaver
import com.macsia.teatiers.ui.nav.Destination

/**
 * Top-level destination host. Holds a small saveable back stack and renders the top entry;
 * system back pops it. A NavHost (navigation-compose) can replace this if the graph grows.
 */
@Composable
fun TeaTiersApp() {
    val backStack = rememberSaveable(saver = BackStackSaver) {
        mutableStateListOf<Destination>(Destination.Boards)
    }

    fun navigate(destination: Destination) {
        val current = backStack.last()
        if (current is Destination.TeaDetail && current.brew) {
            backStack[backStack.lastIndex] = current.copy(brew = false)
        }
        backStack.add(destination)
    }
    fun pop() {
        if (backStack.size > 1) backStack.removeAt(backStack.lastIndex)
    }

    Surface(color = MaterialTheme.colorScheme.background) {
        // R4-VIS-1: a fade between destinations instead of a hard one-frame cut — the app is otherwise
        // motion-conscious (spring drag, animated tier rows) but screen changes were the one un-designed
        // transition. Crossfade is direction-agnostic, so it looks right for both push and pop.
        // ponytail: a snappy fade, kept short. During the fade both screens compose, and sibling screens
        // sharing a hiltViewModel by class (Board/TierEditor, Add/Edit) briefly overlap on the same VM —
        // harmless on a screen fading to removal, and a short duration keeps that window tiny. Not worth
        // debouncing navigation for a couple of frames only reachable by fast repeated taps.
        Crossfade(targetState = backStack.last(), animationSpec = tween(180), label = "screen") { current ->
            when (current) {
                Destination.Boards ->
                BoardsScreen(
                    onOpenBoard = { navigate(Destination.Board(it)) },
                    openTea = { id, brew -> navigate(Destination.TeaDetail(id, brew)) },
                    addTea = { navigate(Destination.AddTea(it)) },
                    onOpenMyTeas = { navigate(Destination.MyTeas) },
                    onOpenBrowseCatalog = { navigate(Destination.BrowseCatalog) },
                    onOpenSettings = { navigate(Destination.Settings) },
                )

            Destination.BrowseCatalog ->
                BrowseCatalogScreen(
                    onBack = ::pop,
                    onAddToBoard = { boardId, catalogTeaId ->
                        navigate(Destination.AddTea(boardId, catalogTeaId))
                    },
                )

            Destination.MyTeas ->
                MyTeasScreen(
                    onBack = ::pop,
                    onOpenTea = { teaId -> navigate(Destination.TeaDetail(teaId)) },
                )

            Destination.Settings ->
                SettingsScreen(
                    onBack = ::pop,
                    onOpenAttributions = { navigate(Destination.Attributions) },
                )

            Destination.Attributions ->
                AttributionsScreen(onBack = ::pop)

            is Destination.Board ->
                BoardScreen(
                    boardId = current.boardId,
                    onBack = ::pop,
                    onOpenTea = { teaId -> navigate(Destination.TeaDetail(teaId)) },
                    onAddTea = { navigate(Destination.AddTea(current.boardId)) },
                    onAddAnother = { catalogTeaId ->
                        navigate(Destination.AddTea(current.boardId, catalogTeaId, forceNew = true))
                    },
                    onEditTiers = { navigate(Destination.TierEditor(current.boardId)) },
                )

            is Destination.TeaDetail ->
                TeaDetailScreen(
                    teaId = current.teaId,
                    startBrewing = current.brew,
                    openPack = { navigate(Destination.TeaDetail(it)) },
                    onBack = ::pop,
                    onEdit = { teaId -> navigate(Destination.EditTea(teaId)) },
                )

            is Destination.AddTea ->
                AddTeaScreen(
                    boardId = current.boardId,
                    onBack = ::pop,
                    onSaved = ::pop,
                    catalogTeaId = current.catalogTeaId,
                    forceNew = current.forceNew,
                )

            is Destination.EditTea ->
                AddTeaScreen(
                    boardId = null,
                    onBack = ::pop,
                    onSaved = ::pop,
                    teaId = current.teaId,
                )

            is Destination.TierEditor ->
                TierEditorScreen(
                    boardId = current.boardId,
                    onBack = ::pop,
                )
            }
        }
    }

    BackHandler(enabled = backStack.size > 1) { pop() }
}
