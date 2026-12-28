package tv.lounge.collector.tvprovider

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.database.Cursor
import android.media.tv.TvContract
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.tvprovider.media.tv.Channel
import androidx.tvprovider.media.tv.PreviewProgram
import androidx.tvprovider.media.tv.Program
import androidx.tvprovider.media.tv.TvContractCompat
import androidx.tvprovider.media.tv.WatchNextProgram
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel as WorkChannel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import tv.lounge.core.ProgramKind
import tv.lounge.core.ProgramRecord
import tv.lounge.core.WatchNextType
import tv.lounge.platform.COMBINED_MOVIES_CHANNEL_ID
import tv.lounge.platform.COMBINED_ROW_PREVIEW_LIMIT
import tv.lounge.platform.COMBINED_SHOWS_CHANNEL_ID
import tv.lounge.platform.CombinedCatalogItem
import tv.lounge.platform.CombinedCatalogState
import tv.lounge.platform.StreamingCatalogSpecs
import tv.lounge.platform.StreamingMediaKind
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

/**
 * Reads Watch Next, other apps' preview channels and programmes, and TIF channels with their
 * schedule under READ_TV_LISTINGS. Artwork is copied to local files. What ends up on screen is the
 * core's decision. A table is read again when the provider says it changed; the rest is kept
 * from the read before.
 */
class TvProviderCollector internal constructor(
    private val context: Context,
    private val artwork: TvArtwork,
    private val nuvioResolver: NuvioLinkResolver = NoOpNuvioLinkResolver,
    private val isNuvioInstalled: () -> Boolean = { false },
    private val tmdbApiKeyRef: AtomicReference<String> = AtomicReference(""),
) {
    private constructor(context: Context, keyRef: AtomicReference<String>) : this(
        context = context,
        artwork = CachedTvArtwork(context),
        nuvioResolver = NuvioTitleResolver(tmdbApiKey = { keyRef.get() }),
        isNuvioInstalled = { NUVIO_PACKAGES.any { pkg -> isPackageInstalled(context, pkg) } },
        tmdbApiKeyRef = keyRef,
    )

    constructor(context: Context) : this(context, AtomicReference(""))

    fun setTmdbApiKey(key: String) {
        tmdbApiKeyRef.set(key.trim())
    }

    private val resolver = context.contentResolver
    /** Provider reads are serialized; downloads never hold this mutex. It also guards [kept]. */
    private val collecting = Mutex()
    private val kept = Listings()
    /** The tables the provider has said changed since they were last read. */
    private val changed = java.util.EnumSet.noneOf(Table::class.java)
    private val appLabels = java.util.concurrent.ConcurrentHashMap<String, String>()

    private val _combinedCatalog = MutableStateFlow(CombinedCatalogState())
    val combinedCatalog: StateFlow<CombinedCatalogState> = _combinedCatalog.asStateFlow()

    private val nuvioUrisByItemId = java.util.concurrent.ConcurrentHashMap<String, String>()

    fun resolvedNuvioUri(itemId: String): String? = nuvioUrisByItemId[itemId]

    fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, TvContractCompat.PERMISSION_READ_TV_LISTINGS) == PackageManager.PERMISSION_GRANTED

    /**
     * Prompts installed TV apps that listen for [TvContractCompat.ACTION_INITIALIZE_PROGRAMS]
     * to publish their preview channels and programmes. Failures are logged and ignored.
     */
    fun requestChannelInitialization() {
        val query = Intent(TvContractCompat.ACTION_INITIALIZE_PROGRAMS)
        val receivers = runCatching { context.packageManager.queryBroadcastReceivers(query, 0) }.getOrDefault(emptyList())
        receivers.forEach { info ->
            val activityInfo = info.activityInfo ?: return@forEach
            val intent = Intent(TvContractCompat.ACTION_INITIALIZE_PROGRAMS).apply {
                setClassName(activityInfo.packageName, activityInfo.name)
            }
            runCatching { context.sendBroadcast(intent) }
                .onFailure { Log.d(TAG, "initialize programs for ${activityInfo.packageName}: ${it.message}") }
        }
    }

    /**
     * Everything the provider has, using only artwork already on disk. Schedule entries cover
     * one hour back to [scheduleHours] ahead. [snapshots] fills in missing artwork separately.
     */
    suspend fun snapshot(nowMs: Long = System.currentTimeMillis(), scheduleHours: Int = 6): List<ProgramRecord> = withContext(Dispatchers.IO) {
        collecting.withLock {
            val drafts = collect(nowMs, scheduleHours, everything = true)
            val paths = cachedPaths(drafts)
            drafts.map { it.toRecord(paths) }
        }
    }

    /**
     * Each request carries the preview channels enabled in Lounge, and reads again the tables
     * [changes] has noted since the last read, or every table when it has noted none. Metadata and
     * cached art are published first; four workers then fill in missing artwork and republish in
     * batches. A late image only ever dresses the latest listings.
     */
    fun snapshots(requests: Flow<Set<Long>>): Flow<List<ProgramRecord>> =
        snapshots(requests, flowOf(emptyList()))

    /**
     * As [snapshots], also merging [catalog] streaming app preview rows and enriching their deep
     * links with any matching native Watch Next or preview entries from the same app.
     */
    fun snapshots(
        requests: Flow<Set<Long>>,
        catalog: Flow<List<ExternalPreview>>,
    ): Flow<List<ProgramRecord>> =
        snapshots(requests, catalog, flowOf(false))

    /**
     * As [snapshots], optionally combining all enabled streaming catalogs and installed-app
     * movie/show preview channels into two deduplicated, newest-first Movies and Shows rows.
     */
    fun snapshots(
        requests: Flow<Set<Long>>,
        catalog: Flow<List<ExternalPreview>>,
        combineMode: Flow<Boolean>,
    ): Flow<List<ProgramRecord>> = channelFlow {
        val state = Mutex()
        var combining = false
        var rawNative = emptyList<Draft>()
        var rawCatalog = emptyList<ExternalPreview>()
        var drafts = emptyList<Draft>()
        var paths = emptyMap<String, String>().toMutableMap()
        val resolvedLinks = mutableMapOf<String, String>()
        var previous: List<ProgramRecord>? = null
        val pending = ArrayDeque<String>()
        val inFlight = mutableSetOf<String>()
        val wakeWorkers = WorkChannel<Unit>(4)
        val pendingLinks = ArrayDeque<Draft>()
        val inFlightLinks = mutableSetOf<String>()
        val wakeLinkWorkers = WorkChannel<Unit>(4)
        val artChanged = WorkChannel<Unit>(WorkChannel.CONFLATED)

        fun rebuildDraftsLocked() {
            if (!combining) {
                _combinedCatalog.value = CombinedCatalogState()
                drafts = rawNative + enrichCatalogDrafts(rawCatalog, rawNative)
                return
            }
            val mergeableNative = rawNative.filter { it.kind == ProgramKind.PREVIEW && it.resolveToNuvio }
            val passThroughNative = rawNative.filterNot { it.kind == ProgramKind.PREVIEW && it.resolveToNuvio }
            val combined = buildCombinedCatalog(
                externalCatalog = rawCatalog,
                nativePreviews = mergeableNative,
                resolvedLinks = resolvedLinks,
                paths = paths,
                serviceLabelForPackage = ::serviceLabelForPackage,
            )
            _combinedCatalog.value = combined
            drafts = passThroughNative +
                combinedRowDrafts(combined.movies, COMBINED_MOVIES_CHANNEL_ID, "Movies", "combined:movie:") +
                combinedRowDrafts(combined.shows, COMBINED_SHOWS_CHANNEL_ID, "Shows", "combined:show:")
        }

        // Called under state so an older artwork publication cannot overtake newer metadata.
        suspend fun publish() {
            if (combining) {
                val cur = _combinedCatalog.value
                _combinedCatalog.value = CombinedCatalogState(
                    movies = cur.movies.map { it.copy(posterPath = it.posterUri?.let(paths::get) ?: it.posterPath) },
                    shows = cur.shows.map { it.copy(posterPath = it.posterUri?.let(paths::get) ?: it.posterPath) },
                )
            }
            val records = drafts.map { it.toRecord(paths, intentOverride = resolvedLinks[it.id]) }
            val nextUris = HashMap<String, String>()
            for (r in records) {
                val u = r.intentUri
                if (u != null && u.startsWith("nuvio://")) nextUris[r.id] = u
            }
            nuvioUrisByItemId.clear()
            nuvioUrisByItemId.putAll(nextUris)
            if (records != previous) {
                send(records)
                previous = records
            }
        }

        launch {
            for (change in artChanged) {
                delay(500)
                // Include all completions during this interval in a single publication.
                while (artChanged.tryReceive().isSuccess) { }
                state.withLock { publish() }
            }
        }
        val workers = List(4) {
            launch {
                for (wake in wakeWorkers) {
                    while (true) {
                        val uri = state.withLock {
                            pending.removeFirstOrNull()?.also { inFlight += it }
                        } ?: break
                        val path = try {
                            artwork.fetch(uri)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.w(TAG, "artwork download failed", e)
                            null
                        }
                        state.withLock {
                            inFlight -= uri
                            if (path != null && path != paths[uri] && drafts.any { uri in it.artUris() }) {
                                paths[uri] = path
                                artChanged.trySend(Unit)
                            }
                        }
                    }
                }
            }
        }
        val linkWorkers = List(4) {
            launch {
                for (wake in wakeLinkWorkers) {
                    while (true) {
                        val draft = state.withLock {
                            pendingLinks.removeFirstOrNull()?.also { inFlightLinks += it.id }
                        } ?: break
                        val uri = try {
                            nuvioResolver.resolve(draft.title, draft.year, draft.mediaKind)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.d(TAG, "Nuvio link resolve failed for ${draft.title}: ${e.message}")
                            null
                        }
                        state.withLock {
                            inFlightLinks -= draft.id
                            if (uri != null && rawNative.any { it.id == draft.id } && resolvedLinks[draft.id] != uri) {
                                resolvedLinks[draft.id] = uri
                                if (combining) rebuildDraftsLocked()
                                artChanged.trySend(Unit)
                            }
                        }
                    }
                }
            }
        }
        combine(requests, catalog, combineMode) { enabledChannels, externalCatalog, combine ->
            Triple(enabledChannels, externalCatalog, combine)
        }.collect { (enabledChannels, externalCatalog, combine) ->
            try {
                val native = collecting.withLock { collect(System.currentTimeMillis(), 6) }
                val nuvioAvailable = isNuvioInstalled()
                state.withLock {
                    combining = combine
                    rawNative = native
                    rawCatalog = externalCatalog
                    paths = mutableMapOf()
                    resolvedLinks.clear()
                    pendingLinks.clear()
                    val linkCandidates = if (combine) {
                        native.filter { it.kind == ProgramKind.PREVIEW && it.resolveToNuvio } +
                            native.filter { it.kind == ProgramKind.WATCH_NEXT && it.watchNextType == WatchNextType.WATCHLIST && it.resolveToNuvio }
                    } else {
                        native
                    }
                    if (nuvioAvailable) {
                        for (d in linkCandidates) {
                            if (!d.resolveToNuvio || d.intentUri?.startsWith("nuvio://") == true) continue
                            val cached = nuvioResolver.cached(d.title, d.year, d.mediaKind)
                            if (cached != null) {
                                resolvedLinks[d.id] = cached
                            } else if (
                                ((d.kind == ProgramKind.WATCH_NEXT && d.watchNextType == WatchNextType.WATCHLIST) ||
                                    (d.kind == ProgramKind.PREVIEW && (combine || d.channelId in enabledChannels))) &&
                                d.id !in inFlightLinks &&
                                !nuvioResolver.isResolved(d.title, d.year, d.mediaKind)
                            ) {
                                pendingLinks.addLast(d)
                            }
                        }
                    }
                    rebuildDraftsLocked()
                    paths = cachedPaths(drafts).toMutableMap()
                    if (combine) rebuildDraftsLocked()
                    pending.clear()
                    pending.addAll(drafts.asSequence()
                        .filter { it.kind != ProgramKind.PREVIEW || it.channelId in enabledChannels || it.channelId == COMBINED_MOVIES_CHANNEL_ID || it.channelId == COMBINED_SHOWS_CHANNEL_ID }
                        .sortedBy { if (it.kind == ProgramKind.WATCH_NEXT) 0 else 1 }
                        .flatMap { it.artUris() }
                        .distinct()
                        .filter { it !in inFlight && artwork.cached(it, allowStale = false) == null }
                        .toList())
                    publish()
                    artwork.prune(paths.values)
                }
                repeat(4) { wakeWorkers.trySend(Unit) }
                if (nuvioAvailable) repeat(4) { wakeLinkWorkers.trySend(Unit) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "TV listings refresh", e)
            }
        }
        wakeWorkers.close()
        wakeLinkWorkers.close()
        workers.joinAll()
        linkWorkers.joinAll()
        artChanged.close()
    }.buffer(WorkChannel.CONFLATED).flowOn(Dispatchers.IO)

    private fun serviceLabelForPackage(pkg: String, fallbackChannelName: String?): String {
        if (pkg.isBlank()) return fallbackChannelName?.takeIf { it.isNotBlank() } ?: "TV App"
        StreamingCatalogSpecs.services.firstOrNull { pkg in it.packages }?.let { return it.displayName }
        return appLabels.computeIfAbsent(pkg) { p ->
            runCatching {
                val pm = context.packageManager
                pm.getApplicationLabel(pm.getApplicationInfo(p, 0)).toString()
            }.getOrNull()?.takeIf { it.isNotBlank() }
                ?: fallbackChannelName?.takeIf { it.isNotBlank() }
                ?: p
        }
    }

    private fun cachedPaths(drafts: List<Draft>): Map<String, String> =
        drafts.flatMap { it.artUris() }.distinct().mapNotNull { uri -> artwork.cached(uri)?.let { uri to it } }.toMap()

    /**
     * The listings, reading from the provider only the tables noted as changed, or all of them
     * when [everything], when none is noted or on the first read. The schedule is also read again
     * once its window has moved on. A table that fails to read keeps what it held and is read
     * again next time. Called with [collecting] held.
     */
    private fun collect(nowMs: Long, scheduleHours: Int, everything: Boolean = false): List<Draft> {
        if (!hasPermission()) {
            kept.clear()
            return emptyList()
        }
        val noted = synchronized(changed) { changed.toSet().also { changed.clear() } }
        val all = everything || noted.isEmpty() || !kept.read
        val failed = java.util.EnumSet.noneOf(Table::class.java)
        fun read(table: Table, block: () -> Unit) {
            try {
                block()
            } catch (e: RuntimeException) {
                Log.w(TAG, "reading $table", e)
                failed += table
            }
        }
        if (all || Table.WatchNext in noted) read(Table.WatchNext) { kept.watchNext = watchNext() }
        // The channels decide which previews and which schedule there are.
        val channels = all || Table.Channels in noted
        if (channels) read(Table.Channels) { kept.channels = channels() }
        if (channels || Table.Previews in noted) {
            // One channel that will not read does not cost the others their programmes.
            kept.previews = kept.channels.filter { it.isPreview() }.flatMap { ch ->
                runCatching { previewPrograms(ch) }.onFailure { Log.w(TAG, "preview ${ch.id}", it) }.getOrDefault(emptyList())
            }
        }
        if (channels || Table.Schedule in noted || nowMs - kept.scheduleReadAt > SCHEDULE_KEPT_MS) {
            read(Table.Schedule) {
                kept.schedule = schedule(kept.channels.filterNot { it.isPreview() }, nowMs - 3_600_000L, nowMs + scheduleHours * 3_600_000L)
                kept.scheduleReadAt = nowMs
            }
        }
        kept.read = true
        if (failed.isNotEmpty()) synchronized(changed) { changed += failed }
        val drafts = kept.watchNext + kept.previews + watchlistPreviews(kept.watchNext) +
            kept.channels.filterNot { it.isPreview() }.map { it.toDraft() } + kept.schedule
        Log.d(TAG, "TV listings: ${drafts.groupingBy { it.kind }.eachCount()}, read ${if (all) "in full" else noted.toString()}")
        return drafts
    }

    private fun Channel.isPreview(): Boolean = type == TvContractCompat.Channels.TYPE_PREVIEW

    /** Notes the table a changed row belongs to; a change that names no row is a change to them all. */
    internal fun note(uri: Uri?) {
        val table = when (uri?.pathSegments?.firstOrNull()) {
            "watch_next_program" -> Table.WatchNext
            "channel" -> Table.Channels
            "preview_program" -> Table.Previews
            "program" -> Table.Schedule
            else -> null
        }
        synchronized(changed) { if (table != null) changed += table else changed += Table.entries }
    }

    /**
     * Emits once on registering and then at each change, noting which table changed so the next
     * read takes only that one. Collected for as long as the access is granted, in front or not,
     * so a write made while a player was in front is known on the way back. It registers first so
     * a write between the refresh and observer setup cannot be missed.
     */
    fun changes(): Flow<Unit> = callbackFlow {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                note(uri)
                trySend(Unit)
            }
        }
        val uris = listOf(
            TvContractCompat.WatchNextPrograms.CONTENT_URI,
            TvContractCompat.Channels.CONTENT_URI,
            TvContractCompat.PreviewPrograms.CONTENT_URI,
            TvContractCompat.Programs.CONTENT_URI,
        )
        if (hasPermission()) {
            uris.forEach { uri ->
                runCatching { resolver.registerContentObserver(uri, true, observer) }
                    .onFailure { Log.w(TAG, "observe $uri", it) }
            }
            // Nothing was watching until now, so anything may have changed.
            note(null)
            trySend(Unit)
        }
        awaitClose { runCatching { resolver.unregisterContentObserver(observer) } }
    }

    private fun watchNext(): List<Draft> {
        val out = ArrayList<Draft>()
        val uri = TvContractCompat.WatchNextPrograms.CONTENT_URI
        resolver.query(uri, WatchNextProgram.PROJECTION, null, null, null)?.use { c ->
            c.readRows(uri) {
                val p = WatchNextProgram.fromCursor(c)
                if (!p.isBrowsable) return@readRows
                val title = p.title?.takeIf { it.isNotBlank() } ?: return@readRows
                val pkg = p.packageName ?: ""
                val season = p.seasonNumber?.takeIf { it.isNotBlank() }
                val episode = p.episodeNumber?.takeIf { it.isNotBlank() }
                val wnType = when (p.watchNextType) {
                    TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_CONTINUE -> WatchNextType.CONTINUE
                    TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_NEXT -> WatchNextType.NEXT
                    TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_NEW -> WatchNextType.NEW
                    TvContractCompat.WatchNextPrograms.WATCH_NEXT_TYPE_WATCHLIST -> WatchNextType.WATCHLIST
                    else -> WatchNextType.UNKNOWN
                }
                out += Draft(
                    id = watchNextId(p),
                    kind = ProgramKind.WATCH_NEXT,
                    pkg = pkg,
                    title = title,
                    subtitle = p.episodeTitle?.takeIf { it.isNotBlank() } ?: p.description?.takeIf { it.isNotBlank() },
                    season = season,
                    episode = episode,
                    watchNextType = wnType,
                    positionMs = p.lastPlaybackPositionMillis.takeIf { it > 0 }?.toLong(),
                    durationMs = p.durationMillis.takeIf { it > 0 }?.toLong(),
                    engagedMs = p.lastEngagementTimeUtcMillis.takeIf { it > 0 },
                    posterUri = p.posterArtUri?.toString(),
                    posterIsPortrait = isPortrait(p.posterArtAspectRatio),
                    thumbnailUri = p.thumbnailUri?.toString(),
                    logoUri = p.logoUri?.toString(),
                    intentUri = p.intentUri?.toString(),
                    releaseDate = releaseDateOf(p.releaseDate),
                    year = yearOf(p.releaseDate),
                    genres = genresOf(p.genre, p.canonicalGenres),
                    summary = summaryOf(p.longDescription, p.description),
                    mediaKind = mediaKindOf(p.type, season, episode),
                    resolveToNuvio = wnType == WatchNextType.WATCHLIST && isNuvioEligible(pkg, p.type),
                )
            }
        }
        return out
    }

    /**
     * The provider's row id changes whenever an app republishes an entry, so hiding one would not
     * stick; the app's own id for it does not, when the app gives one.
     */
    private fun watchNextId(p: WatchNextProgram): String {
        val own = p.internalProviderId?.takeIf { it.isNotBlank() }
        val pkg = p.packageName?.takeIf { it.isNotBlank() }
        return if (own != null && pkg != null) "wn:$pkg:$own" else "wn:${p.id}"
    }

    private fun channels(): List<Channel> {
        val out = ArrayList<Channel>()
        val uri = TvContractCompat.Channels.CONTENT_URI
        resolver.query(uri, Channel.PROJECTION, null, null, null)?.use { c ->
            c.readRows(uri) {
                val ch = Channel.fromCursor(c)
                // Preview rows are opt-in through Lounge's own channel settings. The system's
                // browsable flag reflects the stock launcher's choices, not Lounge's layout.
                if (ch.type == TvContractCompat.Channels.TYPE_PREVIEW || ch.isBrowsable) out += ch
            }
        }
        return out
    }

    private fun previewPrograms(ch: Channel): List<Draft> {
        val out = ArrayList<Draft>()
        val uri = TvContractCompat.buildPreviewProgramsUriForChannel(ch.id)
        resolver.query(uri, PreviewProgram.PROJECTION, null, null, null)?.use { c ->
            c.readRows(uri) {
                val p = PreviewProgram.fromCursor(c)
                if (!p.isBrowsable) return@readRows
                val title = p.title?.takeIf { it.isNotBlank() } ?: return@readRows
                val pkg = p.packageName ?: ch.packageName ?: ""
                val season = p.seasonNumber?.takeIf { it.isNotBlank() }
                val episode = p.episodeNumber?.takeIf { it.isNotBlank() }
                out += Draft(
                    id = "preview:${p.id}",
                    kind = ProgramKind.PREVIEW,
                    pkg = pkg,
                    title = title,
                    subtitle = p.episodeTitle?.takeIf { it.isNotBlank() } ?: p.description?.takeIf { it.isNotBlank() },
                    season = season,
                    episode = episode,
                    watchNextType = WatchNextType.UNKNOWN,
                    positionMs = p.lastPlaybackPositionMillis.takeIf { it > 0 }?.toLong(),
                    durationMs = p.durationMillis.takeIf { it > 0 }?.toLong(),
                    engagedMs = null,
                    posterUri = p.posterArtUri?.toString(),
                    posterIsPortrait = isPortrait(p.posterArtAspectRatio),
                    thumbnailUri = p.thumbnailUri?.toString(),
                    logoUri = p.logoUri?.toString(),
                    intentUri = p.intentUri?.toString(),
                    channelId = ch.id,
                    channelName = ch.displayName,
                    weight = p.weight,
                    releaseDate = releaseDateOf(p.releaseDate),
                    year = yearOf(p.releaseDate),
                    genres = genresOf(p.genre, p.canonicalGenres),
                    summary = summaryOf(p.longDescription, p.description),
                    mediaKind = mediaKindOf(p.type, season, episode),
                    resolveToNuvio = isNuvioEligible(pkg, p.type),
                )
            }
        }
        return out
    }

    private fun Channel.toDraft(): Draft = Draft(
        id = "chan:$id",
        kind = ProgramKind.CHANNEL,
        pkg = packageName ?: "",
        title = displayName?.takeIf { it.isNotBlank() } ?: displayNumber ?: context.getString(R.string.tv_provider_collector_channel, id),
        subtitle = description?.takeIf { it.isNotBlank() },
        season = null,
        episode = null,
        watchNextType = WatchNextType.UNKNOWN,
        positionMs = null,
        durationMs = null,
        engagedMs = null,
        posterUri = null,
        posterIsPortrait = false,
        thumbnailUri = null,
        logoUri = TvContract.buildChannelLogoUri(id).toString(),
        intentUri = TvContract.buildChannelUri(id).toString(),
        channelId = id,
        channelName = displayName,
        channelNumber = displayNumber,
        inputId = inputId,
    )

    /**
     * The schedule of [channels] between [fromMs] and [toMs], in one query for them all. A
     * provider that will not answer that is asked a channel at a time.
     */
    private fun schedule(channels: List<Channel>, fromMs: Long, toMs: Long): List<Draft> {
        if (channels.isEmpty()) return emptyList()
        val window = TvContract.Programs.CONTENT_URI.buildUpon()
            .appendQueryParameter(PARAM_START_TIME, fromMs.toString())
            .appendQueryParameter(PARAM_END_TIME, toMs.toString())
            .build()
        return try {
            schedule(window, channels.associateBy { it.id }, fromMs, toMs)
        } catch (e: RuntimeException) {
            Log.w(TAG, "schedule in one query", e)
            channels.flatMap { ch ->
                runCatching { schedule(TvContract.buildProgramsUriForChannel(ch.id, fromMs, toMs), mapOf(ch.id to ch), fromMs, toMs) }
                    .onFailure { Log.w(TAG, "schedule ${ch.id}", it) }
                    .getOrDefault(emptyList())
            }
        }
    }

    /** The programmes [uri] lists that air on one of [channels] between [fromMs] and [toMs]. */
    private fun schedule(uri: Uri, channels: Map<Long, Channel>, fromMs: Long, toMs: Long): List<Draft> {
        val out = ArrayList<Draft>()
        resolver.query(uri, Program.PROJECTION, null, null, null)?.use { c ->
            c.readRows(uri) {
                val p = Program.fromCursor(c)
                val ch = channels[p.channelId] ?: return@readRows
                // The provider is asked for this window; one that ignores the request is held to it here.
                if (p.endTimeUtcMillis < fromMs || p.startTimeUtcMillis > toMs) return@readRows
                val title = p.title?.takeIf { it.isNotBlank() } ?: return@readRows
                out += Draft(
                    id = "prog:${p.id}",
                    kind = ProgramKind.SCHEDULE,
                    pkg = ch.packageName ?: "",
                    title = title,
                    subtitle = p.episodeTitle?.takeIf { it.isNotBlank() } ?: p.description?.takeIf { it.isNotBlank() },
                    season = p.seasonNumber?.takeIf { it.isNotBlank() },
                    episode = p.episodeNumber?.takeIf { it.isNotBlank() },
                    watchNextType = WatchNextType.UNKNOWN,
                    positionMs = null,
                    durationMs = (p.endTimeUtcMillis - p.startTimeUtcMillis).takeIf { it > 0 },
                    engagedMs = null,
                    posterUri = p.posterArtUri?.toString(),
                    posterIsPortrait = false,
                    thumbnailUri = p.thumbnailUri?.toString(),
                    logoUri = null,
                    intentUri = TvContract.buildChannelUri(ch.id).toString(),
                    channelId = ch.id,
                    channelName = ch.displayName,
                    channelNumber = ch.displayNumber,
                    inputId = ch.inputId,
                    startMs = p.startTimeUtcMillis,
                    endMs = p.endTimeUtcMillis,
                )
            }
        }
        return out
    }

    /** One app's malformed metadata must not discard the other apps' rows in this table. */
    private inline fun Cursor.readRows(uri: Uri, read: () -> Unit) {
        while (moveToNext()) {
            try {
                read()
            } catch (e: RuntimeException) {
                Log.w(TAG, "Skipping malformed row $position in $uri", e)
            }
        }
    }

    private fun isPortrait(aspect: Int): Boolean = when (aspect) {
        TvContractCompat.PreviewPrograms.ASPECT_RATIO_2_3,
        TvContractCompat.PreviewPrograms.ASPECT_RATIO_1_1,
        TvContractCompat.PreviewPrograms.ASPECT_RATIO_MOVIE_POSTER,
        -> true
        else -> false
    }

    /** The provider's tables, as far as a change to one means reading it again. */
    private enum class Table { WatchNext, Channels, Previews, Schedule }

    /** What was last read from each table. */
    private class Listings {
        var watchNext: List<Draft> = emptyList()
        var channels: List<Channel> = emptyList()
        var previews: List<Draft> = emptyList()
        var schedule: List<Draft> = emptyList()
        var scheduleReadAt = 0L
        /** False until the first read, and again once the access is taken away. */
        var read = false

        fun clear() {
            watchNext = emptyList()
            channels = emptyList()
            previews = emptyList()
            schedule = emptyList()
            scheduleReadAt = 0L
            read = false
        }
    }

    /** A record before its artwork has been fetched. */
    internal class Draft(
        val id: String,
        val kind: ProgramKind,
        val pkg: String,
        val title: String,
        val subtitle: String?,
        val season: String?,
        val episode: String?,
        val watchNextType: WatchNextType,
        val positionMs: Long?,
        val durationMs: Long?,
        val engagedMs: Long?,
        val posterUri: String?,
        val posterIsPortrait: Boolean,
        val thumbnailUri: String?,
        val logoUri: String?,
        val intentUri: String?,
        val channelId: Long? = null,
        val channelName: String? = null,
        val channelNumber: String? = null,
        val inputId: String? = null,
        val startMs: Long? = null,
        val endMs: Long? = null,
        val weight: Int = 0,
        val year: Int? = null,
        val genres: List<String> = emptyList(),
        val summary: String? = null,
        val mediaKind: String? = null,
        val resolveToNuvio: Boolean = false,
        val releaseDate: String? = null,
        val serviceName: String? = null,
    ) {
        fun artUris(): List<String> = listOfNotNull(posterUri, thumbnailUri, logoUri)

        fun toRecord(paths: Map<String, String>, intentOverride: String? = null) =
            toRecord(posterUri?.let(paths::get), thumbnailUri?.let(paths::get), logoUri?.let(paths::get), intentOverride)

        fun toRecord(posterPath: String?, thumbnailPath: String?, logoPath: String?, intentOverride: String? = null) = ProgramRecord(
            id = id,
            kind = kind,
            `package` = pkg,
            title = title,
            subtitle = subtitle,
            season = season,
            episode = episode,
            watchNextType = watchNextType,
            positionMs = positionMs,
            durationMs = durationMs,
            engagedMs = engagedMs,
            posterPath = posterPath,
            posterIsPortrait = posterIsPortrait,
            thumbnailPath = thumbnailPath,
            logoPath = logoPath,
            intentUri = intentOverride ?: intentUri,
            channelId = channelId,
            channelName = channelName,
            channelNumber = channelNumber,
            inputId = inputId,
            startMs = startMs,
            endMs = endMs,
            weight = weight,
            year = year,
            genres = genres,
            summary = summary,
        )
    }

    internal companion object {
        /** The year in a release date, which apps write as "2019" or "2019-05-01". */
        fun yearOf(released: String?): Int? = released?.trim()?.take(4)?.toIntOrNull()

        private val ISO_DATE_REGEX = Regex("^\\d{4}-\\d{2}-\\d{2}$")

        /** Exact ISO-8601 date (`YYYY-MM-DD`) when present in [released], else null. */
        fun releaseDateOf(released: String?): String? =
            released?.trim()?.take(10)?.takeIf { ISO_DATE_REGEX.matches(it) }

        /** The genres an app names in its own words, or else the provider's fixed ones made readable. */
        fun genresOf(named: String?, canonical: Array<String>?): List<String> {
            val own = named.orEmpty().split(',', '/', '|').map { it.trim() }.filter { it.isNotEmpty() }
            if (own.isNotEmpty()) return own.take(4)
            return canonical.orEmpty().filter { it.isNotBlank() }.map { it.lowercase().replace('_', ' ').replaceFirstChar(Char::uppercase) }.take(4)
        }

        /** What an app says something is about: the longer text when it gives one. */
        fun summaryOf(long: String?, short: String?): String? = (long?.takeIf { it.isNotBlank() } ?: short?.takeIf { it.isNotBlank() })?.trim()?.take(600)

        const val TAG = "LoungeTv"
        /** The provider's query parameters for a window of programmes. */
        const val PARAM_START_TIME = "start_time"
        const val PARAM_END_TIME = "end_time"
        /** How long a schedule is kept before its window is read again. */
        const val SCHEDULE_KEPT_MS = 15 * 60_000L

        /** Synthesizes per-app "Watchlist" preview channels from Watch Next watchlist entries. */
        internal fun watchlistPreviews(watchNext: List<Draft>): List<Draft> {
            val byPkg = watchNext
                .filter { it.watchNextType == WatchNextType.WATCHLIST && it.pkg.isNotBlank() }
                .groupBy { it.pkg }
            if (byPkg.isEmpty()) return emptyList()
            val out = ArrayList<Draft>()
            byPkg.forEach { (pkg, entries) ->
                val chId = watchlistChannelId(pkg)
                entries.sortedByDescending { it.engagedMs ?: 0L }.forEachIndexed { index, item ->
                    out += Draft(
                        id = "preview:wl:${item.id}",
                        kind = ProgramKind.PREVIEW,
                        pkg = pkg,
                        title = item.title,
                        subtitle = item.subtitle,
                        season = item.season,
                        episode = item.episode,
                        watchNextType = WatchNextType.UNKNOWN,
                        positionMs = item.positionMs,
                        durationMs = item.durationMs,
                        engagedMs = item.engagedMs,
                        posterUri = item.posterUri,
                        posterIsPortrait = item.posterIsPortrait,
                        thumbnailUri = item.thumbnailUri,
                        logoUri = item.logoUri,
                        intentUri = item.intentUri,
                        channelId = chId,
                        channelName = "Watchlist",
                        weight = 1000 - index,
                        releaseDate = item.releaseDate,
                        year = item.year,
                        genres = item.genres,
                        summary = item.summary,
                        mediaKind = item.mediaKind,
                        resolveToNuvio = item.resolveToNuvio,
                    )
                }
            }
            return out
        }

        internal fun watchlistChannelId(pkg: String): Long {
            val digest = MessageDigest.getInstance("SHA-256").digest(pkg.toByteArray(Charsets.UTF_8))
            val bits = ((digest[0].toLong() and 0x3F) shl 24) or
                ((digest[1].toLong() and 0xFF) shl 16) or
                ((digest[2].toLong() and 0xFF) shl 8) or
                (digest[3].toLong() and 0xFF)
            return -2_000_000L - bits
        }

        /** Converts [catalog] items to [Draft]s, keeping each item's configured deep link (e.g. Nuvio). */
        internal fun enrichCatalogDrafts(catalog: List<ExternalPreview>, native: List<Draft>): List<Draft> {
            if (catalog.isEmpty()) return emptyList()
            return catalog.map { item ->
                Draft(
                    id = item.id,
                    kind = ProgramKind.PREVIEW,
                    pkg = item.pkg,
                    title = item.title,
                    subtitle = item.subtitle,
                    season = null,
                    episode = null,
                    watchNextType = WatchNextType.UNKNOWN,
                    positionMs = null,
                    durationMs = null,
                    engagedMs = null,
                    posterUri = item.posterUri,
                    posterIsPortrait = true,
                    thumbnailUri = item.thumbnailUri,
                    logoUri = null,
                    intentUri = item.intentUri,
                    channelId = item.channelId,
                    channelName = item.channelName,
                    weight = item.weight,
                    releaseDate = item.releaseDate,
                    year = item.year,
                    genres = item.genres,
                    summary = item.summary,
                    mediaKind = item.mediaType.takeIf { it.isNotBlank() }?.let { if (it == "tv") "series" else "movie" },
                    serviceName = item.serviceName.takeIf { it.isNotBlank() },
                )
            }
        }

        private val NUVIO_TMDB_REGEX = Regex("^nuvio://detail/(?:movie|series)/tmdb:(\\d+)$")

        internal fun combinedRowDrafts(
            items: List<CombinedCatalogItem>,
            channelId: Long,
            channelName: String,
            idPrefix: String,
        ): List<Draft> = items.take(COMBINED_ROW_PREVIEW_LIMIT).mapIndexed { index, item ->
            Draft(
                id = "$idPrefix${item.id}",
                kind = ProgramKind.PREVIEW,
                pkg = "",
                title = item.title,
                subtitle = item.services.takeIf { it.isNotEmpty() }?.joinToString(" · ") ?: item.subtitle,
                season = null,
                episode = null,
                watchNextType = WatchNextType.UNKNOWN,
                positionMs = null,
                durationMs = null,
                engagedMs = null,
                posterUri = item.posterUri,
                posterIsPortrait = true,
                thumbnailUri = item.thumbnailUri,
                logoUri = null,
                intentUri = item.intentUri,
                channelId = channelId,
                channelName = channelName,
                weight = 10_000 - index,
                year = item.year,
                genres = item.genres,
                summary = item.summary,
                mediaKind = if (item.mediaKind == StreamingMediaKind.SHOWS) "series" else "movie",
                releaseDate = item.releaseDate,
            )
        }

        private class MutableCombinedEntry(
            val id: String,
            val mediaKind: StreamingMediaKind,
            val title: String,
            var subtitle: String?,
            var posterUri: String?,
            var posterPath: String?,
            var thumbnailUri: String?,
            var intentUri: String,
            var releaseDate: String?,
            var year: Int?,
            var genres: List<String>,
            var summary: String?,
            val services: LinkedHashSet<String>,
            var weight: Int,
        ) {
            fun toItem(): CombinedCatalogItem = CombinedCatalogItem(
                id = id,
                mediaKind = mediaKind,
                title = title,
                subtitle = subtitle,
                posterUri = posterUri,
                posterPath = posterPath,
                thumbnailUri = thumbnailUri,
                intentUri = intentUri,
                releaseDate = releaseDate,
                year = year,
                genres = genres,
                summary = summary,
                services = services.sortedBy { it.lowercase(Locale.US) },
                weight = weight,
            )
        }

        private fun sortDateKey(releaseDate: String?, year: Int?): String = when {
            releaseDate != null -> releaseDate
            year != null -> "%04d-00-00".format(Locale.US, year)
            else -> ""
        }

        internal fun buildCombinedCatalog(
            externalCatalog: List<ExternalPreview>,
            nativePreviews: List<Draft>,
            resolvedLinks: Map<String, String> = emptyMap(),
            paths: Map<String, String> = emptyMap(),
            serviceLabelForPackage: (String, String?) -> String = { pkg, chName -> chName?.takeIf { it.isNotBlank() } ?: pkg },
        ): CombinedCatalogState {
            class Bucket {
                val entries = ArrayList<MutableCombinedEntry>()
                val byTmdbId = HashMap<Long, Int>()
                val byTitleYear = HashMap<Pair<String, Int>, Int>()
                val byTitle = HashMap<String, Int>()

                fun addOrMerge(
                    id: String,
                    kind: StreamingMediaKind,
                    tmdbId: Long?,
                    title: String,
                    subtitle: String?,
                    posterUri: String?,
                    thumbnailUri: String?,
                    intentUri: String,
                    releaseDate: String?,
                    year: Int?,
                    genres: List<String>,
                    summary: String?,
                    service: String?,
                    weight: Int,
                ) {
                    val normTitle = normalizedTitle(title)
                    val existingIdx = tmdbId?.let { byTmdbId[it] }
                        ?: (if (year != null) byTitleYear[normTitle to year] else null)
                        ?: byTitle[normTitle]?.takeIf { idx ->
                            val existingYear = entries[idx].year
                            year == null || existingYear == null || existingYear == year
                        }

                    val posterPath = posterUri?.let(paths::get)
                    if (existingIdx == null) {
                        val idx = entries.size
                        val services = LinkedHashSet<String>()
                        service?.takeIf { it.isNotBlank() }?.let { services += it }
                        entries += MutableCombinedEntry(
                            id = id,
                            mediaKind = kind,
                            title = title,
                            subtitle = subtitle,
                            posterUri = posterUri,
                            posterPath = posterPath,
                            thumbnailUri = thumbnailUri,
                            intentUri = intentUri,
                            releaseDate = releaseDate,
                            year = year,
                            genres = genres,
                            summary = summary,
                            services = services,
                            weight = weight,
                        )
                        if (tmdbId != null && tmdbId > 0L) byTmdbId[tmdbId] = idx
                        if (year != null) byTitleYear[normTitle to year] = idx
                        byTitle.putIfAbsent(normTitle, idx)
                        return
                    }

                    val existing = entries[existingIdx]
                    service?.takeIf { it.isNotBlank() }?.let { existing.services += it }
                    if (existing.releaseDate == null && releaseDate != null) {
                        existing.releaseDate = releaseDate
                    }
                    if (existing.year == null && year != null) {
                        existing.year = year
                        byTitleYear[normTitle to year] = existingIdx
                    }
                    if (tmdbId != null && tmdbId > 0L) byTmdbId.putIfAbsent(tmdbId, existingIdx)
                    if (existing.posterUri == null && posterUri != null) {
                        existing.posterUri = posterUri
                        existing.posterPath = posterPath
                    } else if (existing.posterPath == null && posterPath != null) {
                        existing.posterPath = posterPath
                    }
                    if (existing.thumbnailUri == null && thumbnailUri != null) existing.thumbnailUri = thumbnailUri
                    if (!existing.intentUri.startsWith("nuvio://") && intentUri.startsWith("nuvio://")) {
                        existing.intentUri = intentUri
                    }
                    if (existing.summary.isNullOrBlank() && !summary.isNullOrBlank()) existing.summary = summary
                    if (existing.genres.isEmpty() && genres.isNotEmpty()) existing.genres = genres
                    if (weight > existing.weight) existing.weight = weight
                }

                fun sortedItems(): List<CombinedCatalogItem> = entries
                    .map { it.toItem() }
                    .sortedWith(
                        compareByDescending<CombinedCatalogItem> { sortDateKey(it.releaseDate, it.year) }
                            .thenByDescending { it.weight }
                            .thenBy { it.title.lowercase(Locale.US) },
                    )
            }

            val movies = Bucket()
            val shows = Bucket()

            for (item in externalCatalog) {
                val kind = when {
                    item.mediaType == "tv" || item.intentUri.startsWith("nuvio://detail/series/") -> StreamingMediaKind.SHOWS
                    item.mediaType == "movie" || item.intentUri.startsWith("nuvio://detail/movie/") -> StreamingMediaKind.MOVIES
                    else -> continue
                }
                val tmdbId = item.tmdbId.takeIf { it > 0L }
                    ?: NUVIO_TMDB_REGEX.find(item.intentUri)?.groupValues?.getOrNull(1)?.toLongOrNull()
                val bucket = if (kind == StreamingMediaKind.SHOWS) shows else movies
                bucket.addOrMerge(
                    id = item.id,
                    kind = kind,
                    tmdbId = tmdbId,
                    title = item.title,
                    subtitle = item.subtitle,
                    posterUri = item.posterUri,
                    thumbnailUri = item.thumbnailUri,
                    intentUri = item.intentUri,
                    releaseDate = item.releaseDate,
                    year = item.year,
                    genres = item.genres,
                    summary = item.summary,
                    service = item.serviceName.takeIf { it.isNotBlank() },
                    weight = item.weight,
                )
            }

            for (draft in nativePreviews) {
                val effectiveIntent = resolvedLinks[draft.id] ?: draft.intentUri ?: continue
                val kind = when {
                    effectiveIntent.startsWith("nuvio://detail/series/") -> StreamingMediaKind.SHOWS
                    effectiveIntent.startsWith("nuvio://detail/movie/") -> StreamingMediaKind.MOVIES
                    draft.mediaKind == "series" -> StreamingMediaKind.SHOWS
                    draft.mediaKind == "movie" -> StreamingMediaKind.MOVIES
                    else -> continue
                }
                val tmdbId = NUVIO_TMDB_REGEX.find(effectiveIntent)?.groupValues?.getOrNull(1)?.toLongOrNull()
                val service = draft.serviceName ?: serviceLabelForPackage(draft.pkg, draft.channelName)
                val bucket = if (kind == StreamingMediaKind.SHOWS) shows else movies
                bucket.addOrMerge(
                    id = draft.id,
                    kind = kind,
                    tmdbId = tmdbId,
                    title = draft.title,
                    subtitle = draft.subtitle,
                    posterUri = draft.posterUri,
                    thumbnailUri = draft.thumbnailUri,
                    intentUri = effectiveIntent,
                    releaseDate = draft.releaseDate,
                    year = draft.year,
                    genres = draft.genres,
                    summary = draft.summary,
                    service = service,
                    weight = draft.weight,
                )
            }

            return CombinedCatalogState(movies = movies.sortedItems(), shows = shows.sortedItems())
        }

        internal fun normalizedTitle(title: String): String =
            title.trim().lowercase().replace(Regex("\\s+"), " ")

        private val NUVIO_PACKAGES = listOf("com.nuvio.tv", "com.nuvio.app")

        private val NON_NUVIO_PACKAGES = setOf(
            "com.google.android.youtube.tv",
            "com.google.android.youtube.tvmusic",
            "com.google.android.youtube.tvunplugged",
            "com.google.android.apps.youtube.kids",
            "com.liskovsoft.smarttubetv",
            "org.smarttube.stable",
            "org.smarttube.beta",
            "com.spotify.tv.android",
            "tv.twitch.android.app",
        )

        private val NON_NUVIO_PROGRAM_TYPES = setOf(
            TvContractCompat.PreviewPrograms.TYPE_CLIP,
            TvContractCompat.PreviewPrograms.TYPE_EVENT,
            TvContractCompat.PreviewPrograms.TYPE_CHANNEL,
            TvContractCompat.PreviewPrograms.TYPE_TRACK,
            TvContractCompat.PreviewPrograms.TYPE_ALBUM,
            TvContractCompat.PreviewPrograms.TYPE_ARTIST,
            TvContractCompat.PreviewPrograms.TYPE_PLAYLIST,
            TvContractCompat.PreviewPrograms.TYPE_STATION,
            TvContractCompat.PreviewPrograms.TYPE_GAME,
        )

        internal fun isNuvioEligible(pkg: String, programType: Int): Boolean {
            if (pkg in NON_NUVIO_PACKAGES) return false
            if (programType in NON_NUVIO_PROGRAM_TYPES) return false
            return true
        }

        internal fun mediaKindOf(programType: Int, season: String?, episode: String?): String? = when (programType) {
            TvContractCompat.PreviewPrograms.TYPE_MOVIE -> "movie"
            TvContractCompat.PreviewPrograms.TYPE_TV_SERIES,
            TvContractCompat.PreviewPrograms.TYPE_TV_SEASON,
            TvContractCompat.PreviewPrograms.TYPE_TV_EPISODE,
            -> "series"
            else -> if (!season.isNullOrBlank() || !episode.isNullOrBlank()) "series" else null
        }

        private fun isPackageInstalled(context: Context, pkg: String): Boolean = runCatching {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(pkg, PackageManager.PackageInfoFlags.of(0))
            true
        }.getOrDefault(false)
    }
}
