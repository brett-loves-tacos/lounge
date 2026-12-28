package tv.lounge.feature.home.tv

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import tv.lounge.core.RowSize
import tv.lounge.core.Tile
import tv.lounge.core.TileKind
import tv.lounge.design.Dimens
import tv.lounge.design.Lights
import tv.lounge.design.LoungeIcons
import tv.lounge.design.LoungeTheme
import tv.lounge.design.Swap
import tv.lounge.design.focusRim
import tv.lounge.design.glowRoom
import tv.lounge.design.sounds
import tv.lounge.feature.home.LocalLargeTiles
import tv.lounge.feature.home.LocalTileMenus
import tv.lounge.feature.home.PhoneTextInput
import tv.lounge.feature.home.R
import tv.lounge.feature.home.TileView
import tv.lounge.feature.home.isBack
import tv.lounge.feature.home.pivotSpec
import tv.lounge.feature.home.requestWhenReady
import tv.lounge.feature.home.search.plain
import tv.lounge.feature.home.tilePress
import tv.lounge.feature.home.tileSize
import tv.lounge.feature.home.trapFocus
import tv.lounge.platform.ArtworkFetcher
import tv.lounge.platform.CombinedCatalogItem
import tv.lounge.platform.StreamingMediaKind
import tv.lounge.platform.traktWatchlistAction
import java.io.File
import java.util.Locale

/**
 * Full-screen poster grid for all deduplicated combined Movies or Shows recommendations,
 * ordered newest-first, with a service filter pill and search bar.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun StreamingCatalogScreen(
    mediaKind: StreamingMediaKind,
    items: List<CombinedCatalogItem>,
    visibleState: MutableTransitionState<Boolean>,
    onOpenItem: (CombinedCatalogItem) -> Unit,
    onClose: () -> Unit,
    covered: Boolean = false,
    heldTileId: () -> String? = { null },
    onTileLongPress: ((Tile, Rect, FocusRequester) -> Unit)? = null,
    posterPathLoader: (suspend (String) -> String?)? = null,
) {
    val context = LocalContext.current
    val colors = LoungeTheme.colors
    val motion = LoungeTheme.motion
    val sounds = LoungeTheme.sounds
    val scope = rememberCoroutineScope()
    val leaving = !visibleState.targetState
    val gridState = rememberLazyGridState()
    val largeTiles = LocalLargeTiles.current
    val columns = if (largeTiles) LARGE_COLUMNS else STANDARD_COLUMNS
    val tileSize = tileSize(TileKind.POSTER, if (largeTiles) RowSize.L else RowSize.M)

    var field by rememberSaveable(mediaKind, stateSaver = TextFieldValue.Saver) { mutableStateOf(TextFieldValue("")) }
    val query = field.text.trim()
    val fieldFocus = remember { FocusRequester() }
    var selectedService by rememberSaveable(mediaKind) { mutableStateOf<String?>(null) }

    PhoneTextInput(active = !leaving && !covered) { text ->
        field = TextFieldValue(field.text + text, TextRange(field.text.length + text.length))
        fieldFocus.requestFocus()
    }
    val held = rememberUpdatedState(heldTileId)
    val roomDim = remember { derivedStateOf { held.value() != null } }

    val services = remember(items) {
        items.flatMap { it.services }.distinct().sortedBy { it.lowercase(Locale.US) }
    }
    LaunchedEffect(services) {
        if (selectedService != null && selectedService !in services) selectedService = null
    }

    val shown = remember(items, selectedService, query) {
        filterCatalogItems(items, selectedService, query)
    }

    val tvArt = remember(context) { ArtworkFetcher(context, File(context.cacheDir, "tvart")) }
    val catalogArt = remember(context) { ArtworkFetcher(context, File(context.cacheDir, "catalog_art")) }
    val resolvedPosters = remember { mutableStateMapOf<String, String>() }

    // Seed any poster already cached on disk immediately.
    LaunchedEffect(shown) {
        withContext(Dispatchers.IO) {
            for (item in shown) {
                val uri = item.posterUri ?: continue
                if (item.posterPath != null) {
                    resolvedPosters.putIfAbsent(uri, item.posterPath!!)
                    continue
                }
                if (uri in resolvedPosters) continue
                val cached = tvArt.cached(uri) ?: catalogArt.cached(uri)
                if (cached != null) resolvedPosters[uri] = cached
            }
        }
    }

    // Lazily download posters for visible rows and upcoming items.
    LaunchedEffect(shown, gridState, posterPathLoader) {
        snapshotFlow { gridState.layoutInfo.visibleItemsInfo.map { it.index } }
            .distinctUntilChanged()
            .collect { visible ->
                val maxIdx = (visible.maxOrNull() ?: (columns * 2)) + PREFETCH_AHEAD
                val needed = shown.asSequence()
                    .take((maxIdx + 1).coerceAtMost(shown.size))
                    .mapNotNull { it.posterUri }
                    .distinct()
                    .filter { it !in resolvedPosters }
                    .toList()
                if (needed.isEmpty()) return@collect
                val gate = Semaphore(POSTER_FETCH_CONCURRENCY)
                coroutineScope {
                    needed.map { uri ->
                        async(Dispatchers.IO) {
                            gate.withPermit {
                                val path = posterPathLoader?.invoke(uri)
                                    ?: tvArt.cached(uri)
                                    ?: catalogArt.fetch(uri)
                                if (path != null) resolvedPosters[uri] = path
                            }
                        }
                    }.awaitAll()
                }
            }
    }

    val requesters = remember { ArrayList<FocusRequester>() }
    fun requester(index: Int): FocusRequester {
        while (requesters.size <= index) requesters += FocusRequester()
        return requesters[index]
    }
    var focusedIndex by remember { mutableIntStateOf(-1) }
    val focusedItem by remember(shown) { derivedStateOf { shown.getOrNull(focusedIndex) } }

    LaunchedEffect(selectedService, query) { gridState.scrollToItem(0) }

    suspend fun focusTile(index: Int) {
        if (shown.isEmpty()) {
            fieldFocus.requestWhenReady()
            return
        }
        val i = index.coerceIn(0, shown.lastIndex)
        gridState.scrollToItem(i)
        requester(i).requestWhenReady()
    }

    val rise = with(LocalDensity.current) { 10.dp.roundToPx() }
    val pivotPx = with(LocalDensity.current) { (Dimens.glowRoom * 2).toPx() }
    val screenTitle = stringResource(
        if (mediaKind == StreamingMediaKind.MOVIES) R.string.catalog_screen_movies_title else R.string.catalog_screen_shows_title,
    )
    var headerPx by remember { mutableIntStateOf(0) }
    val headerHeight = maxOf(HeaderHeight, with(LocalDensity.current) { headerPx.toDp() })

    AnimatedVisibility(visibleState, enter = fadeIn(motion.timed(180)), exit = fadeOut(motion.settle())) {
        Box(
            Modifier
                .fillMaxSize()
                .background(colors.velvet)
                .onPreviewKeyEvent { e ->
                    if (covered || !e.isBack() || e.type != KeyEventType.KeyUp) return@onPreviewKeyEvent false
                    when {
                        query.isNotEmpty() -> field = TextFieldValue("")
                        selectedService != null -> selectedService = null
                        else -> onClose()
                    }
                    true
                }
                .trapFocus(leaving)
                .focusGroup()
                .semantics { paneTitle = screenTitle },
        ) {
            Box(Modifier.fillMaxSize().padding(start = Dimens.safeX, end = Dimens.safeX, top = headerHeight + FadeHeight)) {
                if (shown.isEmpty()) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        Icon(LoungeIcons.Guide, contentDescription = null, tint = colors.dust, modifier = Modifier.size(32.dp))
                        Text(
                            if (query.isEmpty()) stringResource(R.string.catalog_screen_empty) else stringResource(R.string.catalog_screen_no_match, query),
                            style = LoungeTheme.typography.meta,
                            color = colors.dust,
                        )
                    }
                } else {
                    CompositionLocalProvider(
                        LocalBringIntoViewSpec provides pivotSpec(pivotPx),
                    ) {
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(columns),
                            state = gridState,
                            horizontalArrangement = Arrangement.spacedBy(Dimens.gutter),
                            verticalArrangement = Arrangement.spacedBy(Dimens.gutter),
                            contentPadding = PaddingValues(top = Dimens.glowRoom, bottom = 420.dp),
                            modifier = Modifier
                                .glowRoom()
                                .fillMaxSize()
                                .focusGroup(),
                        ) {
                            itemsIndexed(shown, key = { _, item -> item.id }) { index, item ->
                                val heldHere = remember(item.id) { derivedStateOf { held.value() == item.id } }
                                val lights = remember { derivedStateOf { if (roomDim.value) Lights.Dimmed else Lights.Rested } }
                                val localPoster = item.posterPath ?: item.posterUri?.let { resolvedPosters[it] }
                                val tile = remember(item, localPoster) { item.toPosterTile(localPoster) }
                                val canMenu = onTileLongPress != null && traktWatchlistAction(item.id, item.intentUri) != null
                                val isFocused = focusedIndex == index
                                Column(
                                    modifier = Modifier.width(tileSize.width),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    CompositionLocalProvider(LocalTileMenus provides canMenu) {
                                        TileView(
                                            tile = tile,
                                            kind = TileKind.POSTER,
                                            size = tileSize,
                                            lights = lights,
                                            rowName = screenTitle,
                                            focusRequester = requester(index),
                                            onFocused = { focused, _ ->
                                                if (focused && !covered) {
                                                    if (focusedIndex != index) sounds?.tick()
                                                    focusedIndex = index
                                                }
                                            },
                                            onClick = { onOpenItem(item) },
                                            onLongPress = { bounds ->
                                                if (canMenu) onTileLongPress?.invoke(tile, bounds, requester(index))
                                            },
                                            held = heldHere.value,
                                        )
                                    }
                                    Text(
                                        text = if (item.year != null) "${item.title} (${item.year})" else item.title,
                                        style = LoungeTheme.typography.caption,
                                        color = if (isFocused) colors.limelight else colors.dust,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            AnimatedVisibility(
                visibleState,
                enter = fadeIn(motion.timed(180, delayMs = 60)) + slideInVertically(motion.timed(180, delayMs = 60)) { rise },
                exit = fadeOut(motion.settle()),
            ) {
                Column(Modifier.fillMaxWidth()) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = HeaderHeight)
                            .onSizeChanged { headerPx = it.height }
                            .background(colors.velvet)
                            .padding(start = Dimens.safeX, end = Dimens.safeX, top = Dimens.safeY, bottom = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Top,
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(screenTitle, style = LoungeTheme.typography.displayL, color = colors.limelight, modifier = Modifier.semantics { heading() })
                            Text(
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                text = when {
                                    items.isEmpty() -> stringResource(R.string.catalog_screen_empty)
                                    query.isNotEmpty() && shown.isEmpty() -> stringResource(R.string.catalog_screen_no_match, query)
                                    query.isNotEmpty() -> stringResource(R.string.catalog_screen_matching, shown.size, items.size, query)
                                    selectedService != null -> pluralStringResource(
                                        if (mediaKind == StreamingMediaKind.MOVIES) R.plurals.catalog_screen_filtered_movies else R.plurals.catalog_screen_filtered_shows,
                                        shown.size,
                                        shown.size,
                                        items.size,
                                        selectedService!!,
                                    )
                                    else -> pluralStringResource(
                                        if (mediaKind == StreamingMediaKind.MOVIES) R.plurals.catalog_screen_count_movies else R.plurals.catalog_screen_count_shows,
                                        items.size,
                                        items.size,
                                    )
                                },
                                style = LoungeTheme.typography.meta,
                                color = colors.dust,
                            )
                            val detailLine = focusedItem?.let { cur ->
                                listOfNotNull(
                                    cur.year?.toString(),
                                    cur.genres.take(2).joinToString(", ").takeIf { it.isNotEmpty() },
                                    cur.services.joinToString(", ").takeIf { it.isNotEmpty() },
                                ).joinToString(" · ")
                            }.orEmpty()
                            Text(
                                text = detailLine.ifEmpty { stringResource(R.string.catalog_screen_hint) },
                                style = LoungeTheme.typography.caption,
                                color = colors.dust,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Row(Modifier.padding(top = 8.dp).focusGroup(), horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (services.isNotEmpty()) {
                                ServiceFilterPill(
                                    selected = selectedService,
                                    services = services,
                                    onSelect = { next ->
                                        sounds?.tick()
                                        selectedService = next
                                    },
                                )
                            }
                            CatalogSearchField(
                                field = field,
                                onChange = { field = it },
                                focusRequester = fieldFocus,
                                onDown = { scope.launch { focusTile(0) } },
                            )
                        }
                    }
                    Box(Modifier.fillMaxWidth().height(FadeHeight).background(Brush.verticalGradient(0f to colors.velvet, 1f to colors.velvet.copy(alpha = 0f))))
                }
            }
        }
    }
    LaunchedEffect(Unit) { requester(0).requestWhenReady() }
}

@Composable
private fun ServiceFilterPill(
    selected: String?,
    services: List<String>,
    onSelect: (String?) -> Unit,
) {
    val colors = LoungeTheme.colors
    var focused by remember { mutableStateOf(false) }
    val options: List<String?> = remember(services) { listOf(null) + services }
    val idx = options.indexOf(selected).coerceAtLeast(0)
    val next = { onSelect(options[(idx + 1) % options.size]) }
    val allLabel = stringResource(R.string.catalog_screen_all_services)
    val label = selected ?: allLabel
    val spoken = stringResource(R.string.catalog_screen_filter_service_spoken, label)
    Row(
        Modifier
            .clip(RoundedCornerShape(24.dp))
            .background(if (focused) colors.curtainEdge else colors.curtain)
            .focusRim(colors, { if (focused) 1f else 0f }, 24.dp)
            .onFocusChanged { focused = it.isFocused }
            .tilePress(next, null, clickLabel = spoken)
            .focusable()
            .semantics { role = Role.Button; contentDescription = spoken }
            .height(48.dp)
            .padding(horizontal = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(LoungeIcons.Guide, contentDescription = null, tint = if (focused) colors.houselight else colors.dust, modifier = Modifier.size(22.dp))
        Swap(label, rise = 0.dp, shiftX = 8.dp, durationMs = 180) { value ->
            Text(value, style = LoungeTheme.typography.title, color = colors.limelight, maxLines = 1)
        }
        Text("\u21bb", style = LoungeTheme.typography.meta, color = if (focused) colors.houselight else colors.dust)
    }
}

@Composable
private fun CatalogSearchField(
    field: TextFieldValue,
    onChange: (TextFieldValue) -> Unit,
    focusRequester: FocusRequester,
    onDown: () -> Unit,
) {
    val colors = LoungeTheme.colors
    var focused by remember { mutableStateOf(false) }
    val find = stringResource(R.string.catalog_screen_find)
    Column(
        Modifier
            .width(360.dp)
            .focusRim(colors, { if (focused) 1f else 0f }, 8.dp)
            .onPreviewKeyEvent { e ->
                if (e.key == Key.DirectionDown && e.type == KeyEventType.KeyDown) {
                    onDown()
                    true
                } else {
                    false
                }
            },
    ) {
        Row(Modifier.height(48.dp).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(LoungeIcons.Search, contentDescription = null, tint = if (focused) colors.houselight else colors.dust, modifier = Modifier.size(24.dp))
            Box(Modifier.weight(1f)) {
                if (field.text.isEmpty()) Text(find, style = LoungeTheme.typography.title, color = colors.dust, maxLines = 1, overflow = TextOverflow.Ellipsis)
                BasicTextField(
                    value = field,
                    onValueChange = onChange,
                    singleLine = true,
                    textStyle = LoungeTheme.typography.title.copy(color = colors.limelight),
                    cursorBrush = SolidColor(colors.houselight),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { onDown() }),
                    modifier = Modifier
                        .fillMaxWidth()
                        .focusRequester(focusRequester)
                        .onFocusChanged { focused = it.isFocused }
                        .semantics { contentDescription = find },
                )
            }
        }
        Box(Modifier.fillMaxWidth().height(2.dp).background(if (focused) colors.houselight else colors.curtainEdge))
    }
}

internal fun filterCatalogItems(
    items: List<CombinedCatalogItem>,
    selectedService: String?,
    query: String,
): List<CombinedCatalogItem> {
    val byService = if (selectedService == null) items else items.filter { selectedService in it.services }
    val words = plain(query).split(' ').filter { it.isNotEmpty() }
    if (words.isEmpty()) return byService
    return byService.filter { item ->
        val name = plain(item.title)
        words.all { name.contains(it) }
    }
}

private fun CombinedCatalogItem.toPosterTile(localPoster: String?): Tile = Tile(
    id = id,
    kind = TileKind.POSTER,
    title = title,
    subtitle = year?.toString(),
    artworkPath = localPoster,
    iconPath = null,
    lightArgb = 0xFFE8C99Bu,
    progress = null,
    badge = null,
    action = intentUri,
    pinned = false,
    stagePinned = false,
    borrowedArt = false,
    artTitle = null,
    openedRank = null,
    installedRank = null,
    provider = null,
    providerName = null,
)

private const val STANDARD_COLUMNS = 7
private const val LARGE_COLUMNS = 6
private const val PREFETCH_AHEAD = 21
private const val POSTER_FETCH_CONCURRENCY = 4
private val HeaderHeight = 196.dp
private val FadeHeight = 40.dp
