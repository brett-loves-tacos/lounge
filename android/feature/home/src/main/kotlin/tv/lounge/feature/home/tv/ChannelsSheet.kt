package tv.lounge.feature.home.tv

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Text
import kotlinx.coroutines.launch
import tv.lounge.core.ChannelInfo
import tv.lounge.design.LoungeIcons
import tv.lounge.design.LoungeTheme
import tv.lounge.design.R as DesignR
import tv.lounge.design.focusRim
import tv.lounge.design.lightGlow
import tv.lounge.feature.home.R
import tv.lounge.feature.home.requestWhenReady
import tv.lounge.feature.home.sheets.LocalSheetBack
import tv.lounge.feature.home.sheets.SheetFootnote
import tv.lounge.feature.home.sheets.SheetGroup
import tv.lounge.feature.home.sheets.SheetHeading
import tv.lounge.feature.home.sheets.SheetRow
import tv.lounge.feature.home.sheets.WHOLE
import tv.lounge.platform.COMBINED_CHANNEL_IDS
import tv.lounge.platform.STREAMING_CATALOG_REGIONS
import tv.lounge.platform.StreamingCatalogSpecs
import tv.lounge.platform.StreamingCatalogStatus

/**
 * Rows other apps publish to the TV provider and on-demand TMDB-backed streaming app catalogs;
 * each can be shown on the home screen. [channels] is null until read.
 */
@Composable
fun ChannelsSheet(
    channels: List<ChannelInfo>?,
    onToggle: (ChannelInfo) -> Unit,
    firstFocus: FocusRequester,
    enabledStreamingChannels: Set<Long> = emptySet(),
    onToggleStreamingChannel: (Long, Boolean) -> Unit = { _, _ -> },
    tmdbApiKey: String = "",
    tmdbRegion: String = "US",
    catalogStatus: StreamingCatalogStatus = StreamingCatalogStatus(),
    onSaveTmdbApiKey: (String) -> Unit = {},
    onCycleRegion: (String) -> Unit = {},
    onRefresh: () -> Unit = {},
    combineStreamingCatalogs: Boolean = false,
    onSetCombineStreamingCatalogs: (Boolean) -> Unit = {},
    onSetAllStreamingServices: (Boolean) -> Unit = {},
) {
    val colors = LoungeTheme.colors
    val nativeChannels = remember(channels) {
        channels?.filter { it.id !in StreamingCatalogSpecs.byId && it.id !in COMBINED_CHANNEL_IDS }
    }
    val loadedStreamingById = remember(channels) {
        channels.orEmpty().filter { it.id in StreamingCatalogSpecs.byId }.associateBy { it.id }
    }
    val effectiveEnabled = remember(enabledStreamingChannels, loadedStreamingById) {
        enabledStreamingChannels + loadedStreamingById.values.filter { it.enabled }.map { it.id }
    }
    var expandedService by remember { mutableStateOf<String?>(null) }

    SheetHeading(stringResource(R.string.sheets_channels_title), stringResource(R.string.sheets_channels_heading_subtitle))
    if (channels == null) {
        Text(stringResource(R.string.sheets_loading), style = LoungeTheme.typography.meta, color = colors.dust)
    } else if (!nativeChannels.isNullOrEmpty()) {
        SheetGroup(stringResource(R.string.sheets_channels_native_group))
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            nativeChannels.forEachIndexed { i, ch ->
                SheetRow(
                    icon = LoungeIcons.Guide,
                    title = ch.name,
                    subtitle = pluralStringResource(R.plurals.sheets_channels_programmes, ch.programmes.toInt(), ch.programmes.toInt()),
                    value = stringResource(if (ch.enabled) DesignR.string.common_on else DesignR.string.common_off),
                    accent = if (ch.enabled) colors.signal else colors.dust,
                    onClick = { onToggle(ch) },
                    focusRequester = if (i == 0) firstFocus else null,
                )
            }
            if (combineStreamingCatalogs) {
                Text(
                    stringResource(R.string.sheets_channels_native_combined_note),
                    style = LoungeTheme.typography.caption,
                    color = colors.dust,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
        Spacer(Modifier.height(12.dp))
    }

    val keyFirst = nativeChannels.isNullOrEmpty() && tmdbApiKey.isBlank()
    val layoutFirst = nativeChannels.isNullOrEmpty() && tmdbApiKey.isNotBlank()

    SheetGroup(stringResource(R.string.sheets_channels_streaming_group))
    if (tmdbApiKey.isBlank()) {
        TmdbKeyField(
            savedKey = tmdbApiKey,
            onSave = onSaveTmdbApiKey,
            focusRequester = if (keyFirst) firstFocus else remember { FocusRequester() },
        )
        Spacer(Modifier.height(12.dp))
    }
    if (catalogStatus.loading) {
        Text(
            stringResource(R.string.sheets_channels_loading_catalog),
            style = LoungeTheme.typography.caption,
            color = colors.dust,
            modifier = Modifier.padding(bottom = 8.dp),
        )
    }
    catalogStatus.error?.let { err ->
        Text(
            err,
            style = LoungeTheme.typography.caption,
            color = colors.ember,
            modifier = Modifier.padding(bottom = 8.dp),
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SheetRow(
            icon = LoungeIcons.Rows,
            title = stringResource(R.string.sheets_channels_layout_title),
            subtitle = stringResource(
                if (combineStreamingCatalogs) R.string.sheets_channels_layout_combined_subtitle else R.string.sheets_channels_layout_separate_subtitle,
            ),
            subtitleLines = WHOLE,
            value = stringResource(
                if (combineStreamingCatalogs) R.string.sheets_channels_layout_combined else R.string.sheets_channels_layout_separate,
            ),
            accent = if (combineStreamingCatalogs) colors.signal else colors.dust,
            onClick = { onSetCombineStreamingCatalogs(!combineStreamingCatalogs) },
            onCycle = { onSetCombineStreamingCatalogs(!combineStreamingCatalogs) },
            focusRequester = if (layoutFirst) firstFocus else null,
        )
        val enabledServiceCount = remember(effectiveEnabled) {
            StreamingCatalogSpecs.services.count { service ->
                service.categories.any { (service.baseChannelId - it.offset) in effectiveEnabled }
            }
        }
        val allDefaultOn = remember(effectiveEnabled) {
            StreamingCatalogSpecs.defaultCombinedChannelIds.all { it in effectiveEnabled }
        }
        SheetRow(
            icon = LoungeIcons.Apps,
            title = stringResource(R.string.sheets_channels_all_services_title),
            subtitle = when {
                allDefaultOn -> stringResource(R.string.sheets_channels_all_services_subtitle_all_on)
                combineStreamingCatalogs && enabledServiceCount == 0 -> stringResource(R.string.sheets_channels_all_services_subtitle_combined_auto)
                else -> stringResource(R.string.sheets_channels_all_services_subtitle_default)
            },
            subtitleLines = WHOLE,
            value = when {
                allDefaultOn -> stringResource(DesignR.string.common_on)
                enabledServiceCount == 0 -> stringResource(DesignR.string.common_off)
                else -> stringResource(R.string.sheets_channels_all_services_count, enabledServiceCount, StreamingCatalogSpecs.services.size)
            },
            accent = if (allDefaultOn || enabledServiceCount > 0) colors.signal else colors.dust,
            onClick = { onSetAllStreamingServices(!allDefaultOn) },
        )
        StreamingCatalogSpecs.servicesAlphabetical.forEach { service ->
            val onCount = service.categories.count { (service.baseChannelId - it.offset) in effectiveEnabled }
            val isExpanded = expandedService == service.slug
            SheetRow(
                icon = LoungeIcons.Guide,
                title = service.displayName,
                subtitle = service.categories.joinToString(", ") { it.label },
                value = if (onCount == 0) stringResource(DesignR.string.common_off) else pluralStringResource(R.plurals.sheets_channels_service_on, onCount, onCount),
                accent = if (onCount > 0) colors.signal else colors.dust,
                onClick = { expandedService = if (isExpanded) null else service.slug },
            )
            if (isExpanded) {
                Column(
                    modifier = Modifier.padding(start = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    service.categories.forEach { cat ->
                        val chId = service.baseChannelId - cat.offset
                        val enabled = chId in effectiveEnabled
                        val loaded = loadedStreamingById[chId]
                        val sub = when {
                            loaded != null -> pluralStringResource(R.plurals.sheets_channels_programmes, loaded.programmes.toInt(), loaded.programmes.toInt())
                            enabled && catalogStatus.loading -> stringResource(R.string.sheets_channels_loading_row)
                            tmdbApiKey.isBlank() -> stringResource(R.string.sheets_channels_needs_tmdb_key)
                            else -> stringResource(R.string.sheets_channels_loads_when_on)
                        }
                        SheetRow(
                            icon = null,
                            title = cat.label,
                            subtitle = sub,
                            value = stringResource(if (enabled) DesignR.string.common_on else DesignR.string.common_off),
                            accent = if (enabled) colors.signal else colors.dust,
                            onClick = { onToggleStreamingChannel(chId, !enabled) },
                        )
                    }
                }
            }
        }
    }

    Spacer(Modifier.height(16.dp))
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (tmdbApiKey.isNotBlank()) {
            TmdbKeyField(
                savedKey = tmdbApiKey,
                onSave = onSaveTmdbApiKey,
                focusRequester = remember { FocusRequester() },
            )
        }
        fun stepRegion(by: Int) {
            val idx = STREAMING_CATALOG_REGIONS.indexOf(tmdbRegion).let { if (it < 0) 0 else it }
            onCycleRegion(STREAMING_CATALOG_REGIONS[(idx + by).mod(STREAMING_CATALOG_REGIONS.size)])
        }
        SheetRow(
            icon = LoungeIcons.Network,
            title = stringResource(R.string.sheets_channels_region_title),
            subtitle = stringResource(R.string.sheets_channels_region_subtitle),
            subtitleLines = WHOLE,
            value = tmdbRegion,
            onClick = { stepRegion(1) },
            onCycle = ::stepRegion,
        )
        SheetRow(
            icon = LoungeIcons.Refresh,
            title = stringResource(R.string.sheets_channels_refresh_title),
            subtitle = stringResource(R.string.sheets_channels_refresh_subtitle),
            subtitleLines = WHOLE,
            onClick = onRefresh,
        )
    }

    SheetFootnote(stringResource(R.string.sheets_channels_footnote))
    LaunchedEffect(channels != null) { if (channels != null) firstFocus.requestWhenReady() }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TmdbKeyField(
    savedKey: String,
    onSave: (String) -> Unit,
    focusRequester: FocusRequester,
) {
    val colors = LoungeTheme.colors
    val visuals = LoungeTheme.visuals
    val scope = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    val editor = remember { FocusRequester() }
    var field by remember(savedKey) { mutableStateOf("") }
    var focused by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var pressed by remember { mutableStateOf(false) }
    val imeVisible = WindowInsets.isImeVisible
    var imeSeen by remember { mutableStateOf(false) }
    var keyboardLeft by remember { mutableStateOf(false) }

    fun commit() {
        val next = field.trim()
        if (next.isNotEmpty() && next != savedKey) {
            onSave(next)
            field = ""
        }
    }

    fun stopEditing() {
        commit()
        editing = false
        keyboard?.hide()
        scope.launch { focusRequester.requestWhenReady() }
    }

    LaunchedEffect(editing, imeVisible) {
        if (!editing) {
            imeSeen = false
            return@LaunchedEffect
        }
        if (imeVisible) {
            imeSeen = true
        } else if (imeSeen) {
            keyboardLeft = true
            stopEditing()
            kotlinx.coroutines.delay(400)
            keyboardLeft = false
        }
    }

    val sheetBack = LocalSheetBack.current
    DisposableEffect(editing, keyboardLeft) {
        val handler = { if (editing) stopEditing(); true }
        if (editing || keyboardLeft) sheetBack.handler = handler
        onDispose { if (sheetBack.handler === handler) sheetBack.handler = null }
    }

    val label = stringResource(R.string.sheets_channels_tmdb_key_label)
    val hasKey = savedKey.isNotBlank()
    val placeholder = if (hasKey) stringResource(R.string.sheets_channels_tmdb_key_saved) else stringResource(R.string.sheets_channels_tmdb_key_placeholder)
    val state = when {
        field.isNotEmpty() -> null
        hasKey -> stringResource(R.string.sheets_channels_tmdb_key_saved)
        else -> stringResource(R.string.sheets_channels_tmdb_key_empty)
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = LoungeTheme.typography.caption, color = colors.dust)
        Box(
            Modifier
                .fillMaxWidth()
                .height(56.dp)
                .lightGlow(colors.houselight, if (focused) visuals.glowAlpha * 0.8f else 0f, cornerRadius = 12.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(if (focused) colors.curtainEdge else colors.velvet)
                .focusRim(colors, { if (focused) 1f else 0f }, 12.dp)
                .focusRequester(focusRequester)
                .onFocusChanged {
                    if (focused && !it.isFocused && !editing) commit()
                    focused = it.isFocused
                }
                .onPreviewKeyEvent { e ->
                    val ok = e.key == Key.DirectionCenter || e.key == Key.Enter || e.key == Key.NumPadEnter
                    if (editing || !ok) return@onPreviewKeyEvent false
                    when (e.type) {
                        KeyEventType.KeyDown -> pressed = true
                        KeyEventType.KeyUp -> if (pressed) {
                            pressed = false
                            editing = true
                            scope.launch { if (editor.requestWhenReady()) keyboard?.show() }
                        }
                    }
                    true
                }
                .focusable()
                .semantics {
                    contentDescription = label
                    state?.let { stateDescription = it }
                }
                .padding(horizontal = 16.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (field.isEmpty()) Text(placeholder, style = LoungeTheme.typography.title, color = colors.dust, maxLines = 1, overflow = TextOverflow.Ellipsis)
            BasicTextField(
                value = field,
                onValueChange = { field = it },
                singleLine = true,
                textStyle = LoungeTheme.typography.title.copy(color = colors.limelight),
                cursorBrush = SolidColor(colors.houselight),
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(
                    imeAction = ImeAction.Done,
                    keyboardType = KeyboardType.Password,
                    showKeyboardOnFocus = false,
                ),
                keyboardActions = KeyboardActions(onDone = { stopEditing() }),
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(editor)
                    .focusProperties { canFocus = editing }
                    .onPreviewKeyEvent { e -> editing && e.key == Key.Back && e.type == KeyEventType.KeyDown }
                    .onFocusChanged {
                        if (editing && !it.isFocused) {
                            commit()
                            editing = false
                        }
                    }
                    .semantics { contentDescription = label },
            )
        }
        Text(stringResource(R.string.sheets_channels_streaming_hint), style = LoungeTheme.typography.caption, color = colors.dust)
    }
}
