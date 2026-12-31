package com.macsia.teatiers.ui.board

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.macsia.teatiers.R
import com.macsia.teatiers.domain.model.TierTemplate
import com.macsia.teatiers.ui.components.LiquorSwatch
import com.macsia.teatiers.ui.components.TooltipIconButton
import com.macsia.teatiers.viewmodel.BoardSummary
import com.macsia.teatiers.viewmodel.BoardsViewModel
import com.macsia.teatiers.viewmodel.CollectUiEvents

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BoardsScreen(
    onOpenBoard: (String) -> Unit,
    onOpenMyTeas: () -> Unit,
    onOpenBrowseCatalog: () -> Unit,
    onOpenSettings: () -> Unit,
    modifier: Modifier = Modifier,
    viewModel: BoardsViewModel = hiltViewModel(),
    collection: com.macsia.teatiers.viewmodel.MyTeasViewModel = hiltViewModel(),
    openTea: (String, Boolean) -> Unit = { _, _ -> },
    addTea: (String) -> Unit = {},
) {
    val today by collection.today.collectAsStateWithLifecycle()
    val collectionFailed by collection.teasFailed.collectAsStateWithLifecycle()
    val boards by viewModel.boards.collectAsStateWithLifecycle()
    val failed by viewModel.readFailed.collectAsStateWithLifecycle()
    val loading by viewModel.loading.collectAsStateWithLifecycle()
    val showIntro by viewModel.showIntro.collectAsStateWithLifecycle()
    val hasSampleBoards by viewModel.hasSampleBoards.collectAsStateWithLifecycle()
    var showCreateDialog by rememberSaveable { mutableStateOf(false) }
    var showClearSampleConfirm by rememberSaveable { mutableStateOf(false) }
    var boardToDelete by remember { mutableStateOf<BoardSummary?>(null) }
    var boardToRename by remember { mutableStateOf<BoardSummary?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }
    CollectUiEvents(viewModel.events, snackbarHostState)
    // Open a board the moment it's created so the user lands on it ready to add teas (audit P2).
    LaunchedEffect(Unit) { viewModel.createdBoard.collect(onOpenBoard) }

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.boards_title)) },
                actions = {
                    // Icon-only actions with reused glyphs (Search=My Teas, List=Catalog): a tooltip
                    // reveals each label on long-press/hover so they aren't guesswork (R4-JRN-1).
                    TooltipIconButton(
                        label = stringResource(R.string.a11y_my_teas_open),
                        icon = Icons.Filled.Search,
                        onClick = onOpenMyTeas,
                    )
                    if (com.macsia.teatiers.BuildConfig.CATALOG_BASE_URL.isNotEmpty()) TooltipIconButton(
                        label = stringResource(R.string.a11y_browse_catalog_open),
                        icon = Icons.AutoMirrored.Filled.List,
                        onClick = onOpenBrowseCatalog,
                    )
                    TooltipIconButton(
                        label = stringResource(R.string.a11y_settings_open),
                        icon = Icons.Filled.Settings,
                        onClick = onOpenSettings,
                    )
                },
            )
        },
        floatingActionButton = {
            FloatingActionButton(onClick = { showCreateDialog = true }) {
                Icon(
                    imageVector = Icons.Filled.Add,
                    contentDescription = stringResource(R.string.a11y_boards_create),
                )
            }
        },
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
    ) { innerPadding ->
        if (failed && boards.isEmpty()) {
            ReadFailure(viewModel::retryReads, Modifier.padding(innerPadding))
        } else if (loading && boards.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize().padding(innerPadding),
                contentAlignment = Alignment.Center,
            ) { CircularProgressIndicator() }
        } else if (boards.isEmpty() && today.size == 0 && !collectionFailed) {
            EmptyBoards(
                onCreate = { showCreateDialog = true },
                modifier = Modifier.fillMaxSize().padding(innerPadding),
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize().padding(innerPadding),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 96.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (failed || collectionFailed) item { ReadFailure(viewModel::retryReads) }
                if (!failed && !collectionFailed && (today.size > 0 || boards.isNotEmpty())) {
                    item(key = "inbox") { PurchaseInbox() }
                    item(key = "daily") {
                        TodayCard(today, boards, openTea, addTea) { group, order ->
                            collection.showGroup(group, order)
                            onOpenMyTeas()
                        }
                    }
                }
                if (showIntro) {
                    item(key = "intro") {
                        IntroCard(onDismiss = viewModel::dismissIntro, onRestore = onOpenSettings)
                    }
                }
                // UX2-P1-10: independent of showIntro, so this stays reachable after the one-time
                // card above is dismissed — otherwise a new user has no way back to clear samples.
                if (hasSampleBoards) {
                    item(key = "clear-samples") {
                        TextButton(onClick = { showClearSampleConfirm = true }) {
                            Text(stringResource(R.string.boards_clear_sample_data))
                        }
                    }
                }
                items(boards, key = { it.id }) { summary ->
                    BoardSummaryCard(
                        summary = summary,
                        onClick = { onOpenBoard(summary.id) },
                        onRename = { boardToRename = summary },
                        onDelete = { boardToDelete = summary },
                    )
                }
            }
        }
    }

    if (showCreateDialog) {
        CreateBoardDialog(
            onCreate = { label, template ->
                viewModel.createBoard(label, template)
                showCreateDialog = false
            },
            onDismiss = { showCreateDialog = false },
        )
    }

    boardToDelete?.let { board ->
        AlertDialog(
            onDismissRequest = { boardToDelete = null },
            title = { Text(stringResource(R.string.board_delete_confirm_title)) },
            text = { Text(stringResource(R.string.board_delete_confirm_message, board.name)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.deleteBoard(board.id)
                    boardToDelete = null
                }) { Text(stringResource(R.string.board_delete_confirm_action)) }
            },
            dismissButton = {
                TextButton(onClick = { boardToDelete = null }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }

    boardToRename?.let { board ->
        RenameBoardDialog(
            initialName = board.name,
            onRename = { name ->
                viewModel.renameBoard(board.id, name)
                boardToRename = null
            },
            onDismiss = { boardToRename = null },
        )
    }

    if (showClearSampleConfirm) {
        AlertDialog(
            onDismissRequest = { showClearSampleConfirm = false },
            title = { Text(stringResource(R.string.boards_clear_sample_data_confirm_title)) },
            text = { Text(stringResource(R.string.boards_clear_sample_data_confirm_message)) },
            confirmButton = {
                TextButton(onClick = {
                    viewModel.clearSampleData()
                    showClearSampleConfirm = false
                }) { Text(stringResource(R.string.boards_clear_sample_data_confirm_action)) }
            },
            dismissButton = {
                TextButton(onClick = { showClearSampleConfirm = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun BoardSummaryCard(
    summary: BoardSummary,
    onClick: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val countText = boardQuantity(R.plurals.tea_count, summary.teaCount, summary.teaCount)
    // The tappable area (title + count + swatches) is one merged TalkBack node that opens the board;
    // the trailing overflow is a separate "more options" button (delete lives there).
    val a11yLabel = stringResource(R.string.a11y_board_summary, summary.name, countText)
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(verticalAlignment = Alignment.Top) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clickable(role = Role.Button, onClick = onClick)
                    .semantics(mergeDescendants = true) { contentDescription = a11yLabel }
                    .padding(20.dp),
            ) {
                Text(
                    text = summary.name,
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = countText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (summary.signatureTypes.isNotEmpty()) {
                    Spacer(Modifier.height(14.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        summary.signatureTypes.forEach { type ->
                            LiquorSwatch(
                                type = type,
                                size = 18.dp,
                                ringColor = MaterialTheme.colorScheme.surface,
                                ringWidth = 2.dp,
                            )
                        }
                    }
                }
            }
            Box {
                IconButton(onClick = { menuOpen = true }) {
                    Icon(
                        imageVector = Icons.Filled.MoreVert,
                        contentDescription = stringResource(R.string.a11y_board_more),
                    )
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_rename)) },
                        onClick = {
                            menuOpen = false
                            onRename()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.board_delete)) },
                        onClick = {
                            menuOpen = false
                            onDelete()
                        },
                    )
                }
            }
        }
    }
}

/**
 * One-time first-run explainer (audit: onboarding). A new user lands on seeded sample boards with
 * no context for the S–F tier idea; this card supplies it and notes the boards are editable
 * examples. Dismissible, persisted via [BoardsViewModel.dismissIntro] so it shows only once.
 */
@Composable
private fun IntroCard(onDismiss: () -> Unit, onRestore: () -> Unit, modifier: Modifier = Modifier) {
    Surface(
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(20.dp)) {
            Text(
                text = stringResource(R.string.boards_intro_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Spacer(Modifier.height(8.dp))
            Text(
                text = stringResource(R.string.boards_intro_body),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Spacer(Modifier.height(12.dp))
            TextButton(onClick = onRestore) { Text(stringResource(R.string.restore_onboarding)) }
            TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) {
                Text(stringResource(R.string.boards_intro_dismiss))
            }
        }
    }
}

@Composable
private fun EmptyBoards(
    onCreate: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(horizontal = 32.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = stringResource(R.string.boards_empty_title),
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(8.dp))
        Text(
            text = stringResource(R.string.boards_empty_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(20.dp))
        Button(onClick = onCreate) {
            Text(stringResource(R.string.boards_empty_action))
        }
    }
}

@Composable
private fun CreateBoardDialog(
    onCreate: (label: String, template: TierTemplate) -> Unit,
    onDismiss: () -> Unit,
) {
    // Label is Saveable so a rotation mid-typing does not erase user input. Template is plain
    // remember: the dialog's lifecycle is short-lived enough that re-defaulting to F-S on rotation
    // is acceptable, and skipping a Saver avoids a per-enum custom adapter.
    var label by rememberSaveable { mutableStateOf("") }
    var template by remember { mutableStateOf(TierTemplate.F_TO_S) }
    val canCreate = label.trim().isNotEmpty()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.boards_create_title)) },
        text = {
            Column(
                modifier = Modifier.imePadding(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it },
                    label = { Text(stringResource(R.string.boards_create_name_label)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = stringResource(R.string.boards_create_template_label),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TemplateOption(
                    selected = template == TierTemplate.F_TO_S,
                    title = stringResource(R.string.tier_template_f_s),
                    hint = stringResource(R.string.tier_template_f_s_hint),
                    onSelect = { template = TierTemplate.F_TO_S },
                )
                TemplateOption(
                    selected = template == TierTemplate.ONE_TO_TEN,
                    title = stringResource(R.string.tier_template_one_to_ten),
                    hint = stringResource(R.string.tier_template_one_to_ten_hint),
                    onSelect = { template = TierTemplate.ONE_TO_TEN },
                )
                TemplateOption(
                    selected = template == TierTemplate.BLANK,
                    title = stringResource(R.string.tier_template_blank),
                    hint = stringResource(R.string.tier_template_blank_hint),
                    onSelect = { template = TierTemplate.BLANK },
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onCreate(label.trim(), template) },
                enabled = canCreate,
            ) { Text(stringResource(R.string.action_create)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@Composable
private fun RenameBoardDialog(
    initialName: String,
    onRename: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    // Keyed on the board's current name so reopening for a different board re-seeds the field
    // (and a rotation mid-typing keeps the edit).
    var name by rememberSaveable(initialName) { mutableStateOf(initialName) }
    val canSave = name.trim().isNotEmpty()

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.board_rename_title)) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.boards_create_name_label)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().imePadding(),
            )
        },
        confirmButton = {
            TextButton(onClick = { onRename(name.trim()) }, enabled = canSave) {
                Text(stringResource(R.string.action_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) }
        },
    )
}

@Composable
private fun TemplateOption(
    selected: Boolean,
    title: String,
    hint: String,
    onSelect: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Spacer(Modifier.width(8.dp))
        Column {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = hint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
