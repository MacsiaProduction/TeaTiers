package com.macsia.teatiers.ui.board

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.macsia.teatiers.R
import com.macsia.teatiers.domain.model.CatalogImage
import com.macsia.teatiers.domain.model.FlavorScore
import com.macsia.teatiers.domain.model.PhotoSource
import com.macsia.teatiers.domain.model.PurchaseLocation
import com.macsia.teatiers.domain.model.Tea
import com.macsia.teatiers.domain.model.TeaPhoto
import com.macsia.teatiers.ui.components.BoardChoice
import com.macsia.teatiers.ui.components.BoardPickerDialog
import com.macsia.teatiers.ui.components.EnrichmentStatus
import com.macsia.teatiers.ui.components.FlavorRadar
import com.macsia.teatiers.ui.components.FlavorStrip
import com.macsia.teatiers.ui.components.LiquorSwatch
import com.macsia.teatiers.ui.components.TypeChip
import com.macsia.teatiers.ui.theme.TeaTheme
import com.macsia.teatiers.viewmodel.CollectUiEvents
import com.macsia.teatiers.viewmodel.TeaDetailUiState
import com.macsia.teatiers.viewmodel.TeaDetailViewModel

private val ScreenInset = 16.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TeaDetailScreen(
    teaId: String,
    onBack: () -> Unit,
    onEdit: (String) -> Unit,
    modifier: Modifier = Modifier,
    viewModel: TeaDetailViewModel = hiltViewModel(),
    startBrewing: Boolean = false,
    openPack: (String) -> Unit = {},
) {
    LaunchedEffect(teaId) { viewModel.bind(teaId) }
    val observed by viewModel.uiState.collectAsStateWithLifecycle()
    // Both destinations briefly share a ViewModel during the navigation crossfade.
    val uiState = observed.takeUnless { it is TeaDetailUiState.Loaded && it.tea.id != teaId }
        ?: TeaDetailUiState.Loading
    val referenceFlavors by viewModel.referenceFlavors.collectAsStateWithLifecycle()
    val referenceImages by viewModel.referenceImages.collectAsStateWithLifecycle()
    val loaded = uiState as? TeaDetailUiState.Loaded
    val boards by viewModel.boards.collectAsStateWithLifecycle()
    var menuExpanded by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var buying by rememberSaveable(teaId) { mutableStateOf(false) }
    var packBoard by rememberSaveable(teaId) { mutableStateOf<String?>(null) }
    var showBoardPicker by remember { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }
    CollectUiEvents(viewModel.events, snackbarHostState)

    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(loaded?.tea?.displayName.orEmpty(), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.a11y_back),
                        )
                    }
                },
                actions = {
                    if (loaded != null) {
                        IconButton(onClick = { onEdit(teaId) }) {
                            Icon(
                                imageVector = Icons.Filled.Edit,
                                contentDescription = stringResource(R.string.a11y_edit_tea),
                            )
                        }
                        IconButton(onClick = { menuExpanded = true }) {
                            Icon(
                                imageVector = Icons.Filled.MoreVert,
                                contentDescription = stringResource(R.string.a11y_card_menu),
                            )
                        }
                        DropdownMenu(
                            expanded = menuExpanded,
                            onDismissRequest = { menuExpanded = false },
                        ) {
                            // UX3-P1-1: the discoverable path back onto a board for an orphaned tea.
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.action_add_to_board)) },
                                onClick = {
                                    menuExpanded = false
                                    showBoardPicker = true
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.action_delete_tea_forever)) },
                                onClick = {
                                    menuExpanded = false
                                    confirmDelete = true
                                },
                            )
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
    ) { innerPadding ->
        when (val state = uiState) {
            TeaDetailUiState.Loading ->
                Box(
                    Modifier.fillMaxSize().padding(innerPadding),
                    contentAlignment = Alignment.Center,
                ) { CircularProgressIndicator() }

            TeaDetailUiState.ReadError -> ReadFailure(viewModel::retryRead, Modifier.padding(innerPadding))
            TeaDetailUiState.NotFound ->
                Box(
                    Modifier.fillMaxSize().padding(innerPadding),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = stringResource(R.string.detail_not_found),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

            is TeaDetailUiState.Loaded ->
                TeaDetailBody(
                    tea = state.tea,
                    referenceFlavors = referenceFlavors,
                    referenceImages = referenceImages,
                    journal = {
                        TeaJournal(state.tea, viewModel::saveStock, viewModel::saveTasting,
                            viewModel::removeTasting, startBrewing) { buying = true }
                        val collection by viewModel.collection.collectAsStateWithLifecycle(emptyList())
                        PackHistory(state.tea, collection, viewModel::setReorder, openPack)
                    },
                    onUseReference = viewModel::useReferenceAsMyRating,
                    onRetryEnrichment = viewModel::retryEnrichment,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = ScreenInset, vertical = 8.dp),
                )
        }
    }

    if (buying) {
        BoardPickerDialog(
            title = stringResource(R.string.pack_where),
            boards = boards.map { BoardChoice(it.id, it.name) },
            emptyText = stringResource(R.string.detail_add_to_board_empty),
            onPick = { buying = false; packBoard = it },
            onDismiss = { buying = false },
        )
    }
    packBoard?.let { board ->
        loaded?.tea?.takeIf { it.id == teaId }?.let { source ->
            val weight = source.inventory.initialMg
            val stock = com.macsia.teatiers.domain.model.Inventory(
                com.macsia.teatiers.domain.model.TeaStatus.AVAILABLE, weight)
            StockEditor(stock, { packBoard = null }, newPack = true) { value ->
                val saved = viewModel.repurchase(source, board, value)
                packBoard = null
                openPack(saved)
            }
        }
    }
    if (showBoardPicker) {
        BoardPickerDialog(
            title = stringResource(R.string.detail_add_to_board_title),
            boards = boards.map { BoardChoice(it.id, it.name) },
            // No create-board button here: the tea already exists, so the empty case just asks the
            // user to make a board first rather than navigating away and losing context.
            emptyText = stringResource(R.string.detail_add_to_board_empty),
            onPick = { boardId ->
                showBoardPicker = false
                viewModel.addToBoard(boardId)
            },
            onDismiss = { showBoardPicker = false },
        )
    }

    if (confirmDelete) {
        val name = loaded?.tea?.displayName.orEmpty()
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.delete_tea_confirm_title)) },
            text = { Text(stringResource(R.string.delete_tea_confirm_message, name)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    viewModel.deleteTea(onDeleted = onBack)
                }) {
                    Text(stringResource(R.string.action_delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            },
        )
    }
}

@Composable
private fun TeaDetailBody(
    tea: Tea,
    referenceFlavors: List<FlavorScore>,
    referenceImages: List<CatalogImage>,
    journal: @Composable () -> Unit,
    onUseReference: () -> Unit,
    onRetryEnrichment: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val liquor = TeaTheme.colors.liquorByType[tea.type] ?: MaterialTheme.colorScheme.secondary

    Column(modifier, verticalArrangement = Arrangement.spacedBy(20.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            LiquorSwatch(type = tea.type, size = 64.dp)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                // R4-LOC-3: cap + ellipsize like every other name site (incl. this screen's own top bar);
                // otherwise a very long pasted/imported name wraps into a tall block beside the fixed swatch.
                Text(
                    text = tea.displayName,
                    style = MaterialTheme.typography.headlineMedium,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
                if (tea.secondaryName.isNotEmpty()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = tea.secondaryName,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                tea.nameEn?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            TypeChip(type = tea.type)
            tea.origin?.let {
                Spacer(Modifier.width(12.dp))
                Text(
                    text = it,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // Enrichment state + an inline retry (UX3-P1-4): the board card kept its retry in an overflow
        // menu, so a tea reached from My Teas or a direct link had no way to see or re-drive a stuck
        // resolve. Renders nothing once DONE / for a plain custom tea.
        EnrichmentStatus(state = tea.enrichmentState, onRetry = onRetryEnrichment, announceChanges = true)

        tea.shortBlurb?.let {
            Text(text = it, style = MaterialTheme.typography.bodyLarge)
        }

        if (tea.photos.isNotEmpty()) {
            Section(title = stringResource(R.string.detail_photos_title)) {
                PhotoGallery(photos = tea.photos, modifier = Modifier.fillMaxWidth())
            }
        } else if (referenceImages.isNotEmpty()) {
            // No user photos yet: fall back to the catalog's curated CC images (audit #9), shown with
            // attribution. Display-only — they are not copied onto the user-tea.
            Section(title = stringResource(R.string.detail_photos_title)) {
                PhotoGallery(
                    photos = referenceImages.mapIndexed { i, image ->
                        TeaPhoto(
                            id = "ref-$i",
                            uri = image.url,
                            position = i,
                            source = PhotoSource.CATALOG,
                            license = image.license,
                            sourceUrl = image.sourceUrl,
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                referenceImages.forEach { image ->
                    (image.license ?: image.sourceUrl)?.let { credit ->
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.catalog_detail_image_credit, credit),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        journal()

        // "Catalog reference vs my rating" (#23). Show the user's own profile and, for a
        // catalog-linked tea, the reference profile beside it. With no personal rating yet, offer
        // the reference as a one-tap starting point.
        if (tea.flavor.isNotEmpty() || referenceFlavors.isNotEmpty()) {
            Section(title = stringResource(R.string.detail_flavor_title)) {
                // Scale legend so the bars/radar aren't an unlabeled 0–5 mystery (audit). The
                // "mine vs reference" blocks are distinguished by their own headers, not colour alone.
                Text(
                    text = stringResource(R.string.flavor_scale_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                if (tea.flavor.isNotEmpty()) {
                    FlavorBlock(stringResource(R.string.detail_flavor_mine), tea.flavor, liquor)
                    if (referenceFlavors.isNotEmpty()) {
                        Spacer(Modifier.height(20.dp))
                        FlavorBlock(
                            stringResource(R.string.detail_flavor_reference),
                            referenceFlavors,
                            MaterialTheme.colorScheme.tertiary,
                        )
                    }
                } else {
                    FlavorBlock(
                        stringResource(R.string.detail_flavor_reference),
                        referenceFlavors,
                        MaterialTheme.colorScheme.tertiary,
                    )
                    Spacer(Modifier.height(4.dp))
                    TextButton(onClick = onUseReference) {
                        Text(stringResource(R.string.detail_flavor_use_reference))
                    }
                }
            }
        }

        tea.notes?.let {
            Section(title = stringResource(R.string.detail_notes_title)) {
                Text(text = it, style = MaterialTheme.typography.bodyMedium)
            }
        }

        Section(title = stringResource(R.string.detail_purchase_title)) {
            if (tea.purchaseLocations.isEmpty()) {
                Text(
                    text = stringResource(R.string.detail_purchase_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    tea.purchaseLocations.forEach { PurchaseRow(it) }
                }
            }
        }
    }
}

@Composable
private fun Section(title: String, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Text(text = title, style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(10.dp))
        content()
    }
}

/** One labeled flavor profile (radar when ≥3 axes, plus the strip) — used for both "mine" and the catalog reference. */
@Composable
private fun FlavorBlock(label: String, flavors: List<FlavorScore>, accent: Color) {
    Text(
        text = label,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(8.dp))
    if (flavors.size >= 3) {
        FlavorRadar(
            flavors = flavors,
            accent = accent,
            modifier = Modifier.fillMaxWidth().height(260.dp),
        )
        Spacer(Modifier.height(12.dp))
    }
    FlavorStrip(
        flavors = flavors,
        accent = accent,
        max = flavors.size,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun PurchaseRow(location: PurchaseLocation) {
    val context = LocalContext.current
    val (primary, secondary, uri) = when (location) {
        is PurchaseLocation.Marketplace -> Triple(
            location.label ?: stringResource(R.string.purchase_kind_marketplace),
            location.url,
            location.url,
        )
        is PurchaseLocation.FreeText -> Triple(location.label ?: location.text, location.text.takeIf { location.label != null }, null)
    }

    Surface(
        onClick = { if (uri != null) context.openExternalUrl(uri) },
        enabled = uri != null,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        // Role.Button only when the row actually opens a link (a plain free-text purchase is not a button).
        modifier = Modifier
            .fillMaxWidth()
            .then(if (uri != null) Modifier.semantics { role = Role.Button } else Modifier),
    ) {
        Row(
            modifier = Modifier.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = primary,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                secondary?.let {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = it,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            // A marketplace row leaves the app for the browser — show that, instead of looking
            // like a plain tappable card (audit). Free-text rows (uri null) carry no icon.
            if (uri != null) {
                Spacer(Modifier.width(12.dp))
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ExitToApp,
                    contentDescription = stringResource(R.string.a11y_open_link, primary),
                    tint = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}
