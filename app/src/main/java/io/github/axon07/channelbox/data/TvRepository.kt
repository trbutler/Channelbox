package io.github.axon07.channelbox.data

import android.database.sqlite.SQLiteFullException
import android.util.Xml
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import java.io.IOException

sealed interface RefreshState {
    data object Idle : RefreshState
    /** [background]: channels are ready and only the guide is still loading – the app can be used. */
    data class Running(val message: String, val background: Boolean = false) : RefreshState
    data class Failed(val message: String) : RefreshState
    data class Done(val channels: Int, val programmes: Int) : RefreshState
}

class TvRepository(
    private val db: AppDatabase,
    private val settings: SettingsStore,
    private val http: OkHttpClient,
) {
    private val mutex = Mutex()

    /** Signed-in Stalker portals, shared with playback (see [StreamResolver]). */
    val stalker = StalkerSessions(http) { kotlinx.coroutines.runBlocking { settings.current().playlists } }
    private val _state = MutableStateFlow<RefreshState>(RefreshState.Idle)
    val state: StateFlow<RefreshState> = _state.asStateFlow()

    /** Result of the last load of each playlist: "" = loaded, otherwise the error. */
    private val _playlistErrors = MutableStateFlow<Map<String, String>>(emptyMap())
    val playlistErrors: StateFlow<Map<String, String>> = _playlistErrors.asStateFlow()

    val channels: Flow<List<ChannelEntity>> = db.channels().observeAll()
    /** Favourite channel ids in your order. */
    val favoriteOrder: Flow<List<String>> = db.channels().observeFavorites()
    val favorites: Flow<Set<String>> = favoriteOrder.map { it.toSet() }

    fun programs(from: Long, to: Long): Flow<List<ProgramEntity>> = db.programs().observeWindow(from, to)

    suspend fun allChannels(): List<ChannelEntity> = db.channels().getAll()

    suspend fun hasChannels(): Boolean = db.channels().any()

    /** The saved channel by id, or – when the provider's links changed – by name in the same playlist. */
    suspend fun findChannel(id: String, name: String?, playlistId: String?): ChannelEntity? =
        db.channels().byId(id) ?: name?.let { db.channels().byName(it, playlistId) }

    suspend fun searchPrograms(query: String, from: Long): List<ProgramEntity> = db.programs().search(query, from)

    suspend fun showings(epgId: String, title: String, from: Long): List<ProgramEntity> = db.programs().showings(epgId, title, from)

    // ---- Your changes to channels, groups and categories ----------------------------------------

    val overrides: Flow<List<OverrideEntity>> = db.overrides().observeAll()

    suspend fun putOverrides(items: List<OverrideEntity>) {
        val (empty, keep) = items.partition { it.isEmpty }
        if (keep.isNotEmpty()) db.overrides().put(keep)
        empty.forEach { db.overrides().delete(it.id) }
    }

    suspend fun resetEdits() {
        db.overrides().resetEdits()
        db.overrides().deleteEmpty()
    }

    // ---- Movies & TV shows --------------------------------------------------------------------

    val vod: VodDao get() = db.vod()

    /** Goes up when the movies & shows or watch positions change; the library re-reads its lists then. */
    private val _vodVersion = MutableStateFlow(0)
    val vodVersion: StateFlow<Int> = _vodVersion.asStateFlow()
    fun vodChanged() = _vodVersion.update { it + 1 }

    /** Goes up when a watch position is saved: only "Continue watching" needs re-reading then. */
    private val _progressVersion = MutableStateFlow(0)
    val progressVersion: StateFlow<Int> = _progressVersion.asStateFlow()

    suspend fun saveProgress(p: VodProgressEntity) {
        db.vod().saveProgress(p)
        _progressVersion.update { it + 1 }
    }

    suspend fun clearProgress(id: String) {
        db.vod().clearProgress(id)
        _progressVersion.update { it + 1 }
    }

    /** Episodes of a show: from the playlist (M3U) or fetched from the provider (Xtream). */
    /** Signed-in Jellyfin session, reused for opening shows. */
    @Volatile private var jellyfinSession: JellyfinClient.Session? = null

    suspend fun episodes(show: VodEntity): List<VodEntity> {
        val key = show.seriesKey ?: return emptyList()
        if (show.id.startsWith("jfseries:")) {
            val client = JellyfinClient(http, settings.current().jellyfin)
            val session = jellyfinSession ?: client.signIn().also { jellyfinSession = it }
            return try {
                client.episodes(session, JellyfinClient.PLAYLIST_ID, key)
            } catch (e: IOException) {
                // The sign-in may have expired: once more with a fresh one.
                client.episodes(client.signIn().also { jellyfinSession = it }, JellyfinClient.PLAYLIST_ID, key)
            }
        }
        if (StalkerLoader.isShow(show)) {
            val p = settings.current().playlists.firstOrNull { it.id == show.playlistId } ?: return emptyList()
            return withContext(Dispatchers.IO) { StalkerLoader.episodes(stalker.client(p), show) }
        }
        if (show.id.startsWith("xseries:")) {
            val p = settings.current().playlists.firstOrNull { it.id == show.playlistId } ?: return emptyList()
            return XtreamClient(http).episodes(XtreamClient.Login(p.xtServer, p.xtUser, p.xtPass), p.id, key)
        }
        return db.vod().episodes(key)
    }

    suspend fun setFavorite(channelId: String, favorite: Boolean) {
        if (favorite) addFavorites(listOf(channelId))
        else db.channels().removeFavorite(channelId)
    }

    /** Adds channels to the end of Favourites (ones already there stay where they are). */
    suspend fun addFavorites(ids: List<String>) = db.withTransaction {
        val start = db.channels().lastFavoritePosition() + 1
        db.channels().addFavorites(ids.mapIndexed { i, id -> FavoriteEntity(id, start + i) })
    }

    suspend fun removeFavorites(ids: List<String>) = db.withTransaction {
        ids.chunked(500).forEach { db.channels().removeFavorites(it) }
    }

    /** Saves the order of Favourites. */
    suspend fun setFavoriteOrder(ids: List<String>) = db.withTransaction {
        ids.forEachIndexed { i, id -> db.channels().setFavoritePosition(id, i) }
    }

    /**
     * Deletes everything a removed playlist stored on the device (channels, movies & shows, watch
     * positions) and gives the space back. Favourites and recordings are kept.
     */
    suspend fun forgetPlaylist(playlistId: String) = withContext(Dispatchers.IO) {
        mutex.withLock {
            db.withTransaction {
                db.channels().deleteForPlaylist(playlistId)
                db.vod().deleteProgressForPlaylist(playlistId)
                db.vod().deleteForPlaylist(playlistId)
            }
            _playlistErrors.value = _playlistErrors.value - playlistId
            vodChanged()
            compact(force = true)
        }
    }

    /** Removes movies & shows (and channels) left behind by playlists that no longer exist. */
    suspend fun dropRemovedPlaylists() = withContext(Dispatchers.IO) {
        mutex.withLock {
            val current = settings.current()
            val ids = current.playlists.map { it.id }
            val vodIds = ids + if (current.jellyfin.ready) listOf(JellyfinClient.PLAYLIST_ID) else emptyList()
            val sql = db.openHelper.writableDatabase
            val before = db.vod().count(VodKind.MOVIE) + db.vod().count(VodKind.SERIES)
            db.runInTransaction {
                if (vodIds.isEmpty()) {
                    sql.execSQL("DELETE FROM vod")
                }
                if (ids.isNotEmpty()) {
                    val marks = ids.joinToString(",") { "?" }
                    val vodMarks = vodIds.joinToString(",") { "?" }
                    sql.execSQL("DELETE FROM vod WHERE playlistId NOT IN ($vodMarks)", vodIds.toTypedArray())
                    sql.execSQL("DELETE FROM channels WHERE IFNULL(playlistId, 'main') NOT IN ($marks)", ids.toTypedArray())
                }
            }
            if (db.vod().count(VodKind.MOVIE) + db.vod().count(VodKind.SERIES) != before) {
                vodChanged()
                compact(force = true)
            }
        }
    }

    /**
     * Deletes every saved channel, movie & show and guide entry so the next reload starts from
     * scratch. Favourites, recordings, watch positions and your own names/numbers are kept.
     */
    suspend fun clearSavedData() = withContext(Dispatchers.IO) {
        mutex.withLock {
            db.withTransaction {
                db.channels().clear()
                db.programs().clear()
                db.vod().deleteOtherPlaylists(emptyList())
            }
            _playlistErrors.value = emptyMap()
            settings.setLastRefresh(0L)
            vodChanged()
            compact(force = true)
        }
    }

    /**
     * SQLite keeps the file at its biggest size after rows are deleted, so a huge playlist that was
     * replaced or removed would keep holding the space. This rewrites the file to its real size when
     * there's a lot to gain (or always, with [force]). Needs free space while it runs; skipped if short.
     */
    private fun compact(force: Boolean = false) {
        try {
            val sql = db.openHelper.writableDatabase
            fun pragma(name: String): Long = sql.query("PRAGMA $name").use { if (it.moveToFirst()) it.getLong(0) else 0L }
            val free = pragma("freelist_count") * pragma("page_size")
            if (free < COMPACT_MIN_BYTES && !(force && free > 0)) return
            _state.value = RefreshState.Running("Freeing up storage…")
            sql.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
            sql.execSQL("VACUUM")
            sql.query("PRAGMA wal_checkpoint(TRUNCATE)").use { it.moveToFirst() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Busy or not enough room to rewrite – the space is reused by the next load anyway.
        } finally {
            if (_state.value is RefreshState.Running) _state.value = RefreshState.Idle
        }
    }

    /** Reloads every enabled playlist and the TV guide. Returns true when at least one playlist loaded. */
    /**
     * Reloads every playlist, then the guide. [onChannels] runs as soon as the channels (and movies &
     * shows) are saved, so the app can go to the guide while the TV guide keeps loading behind it.
     */
    /** [quick]: the channel list only – no guide, no movies & shows (short Custom intervals). */
    suspend fun refresh(onChannels: suspend () -> Unit = {}, forceVod: Boolean = false, only: String? = null, quick: Boolean = false): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            vodWritten = false
            quickReload = quick
            try {
                refreshLocked(onChannels, forceVod, only)
            } finally {
                // Movies & shows lists re-read only when they were actually reloaded.
                if (vodWritten) vodChanged()
            }
        }
    }

    /** Set while a reload rewrites movies & shows. */
    @Volatile private var vodWritten = false

    // Runs on an IO thread: Room's blocking calls (movies & shows are written while streaming) aren't
    // allowed on the main thread.
    /**
     * [only]: load just this playlist (one you added or edited) – the others keep their channels,
     * movies & shows and numbers as they are, and only its guides are loaded.
     */
    private suspend fun refreshLocked(onChannels: suspend () -> Unit, forceVod: Boolean, only: String? = null): Boolean {
        return try {
            settings.migrateGuides()
            val s = settings.current()
            // CB-18 beta: remember favourite ids and their channel numbers before the
            // reload - a playlist change can rewrite a channel's id (its stream URL),
            // and favourites keyed by the old id would silently drop out of the list.
            val favIdsBefore: List<String> = try { db.channels().observeFavorites().first() } catch (e: Exception) { emptyList() }
            val favNumberById: Map<String, Int> = try {
                val byId = db.channels().getAll().associateBy { it.id }
                favIdsBefore.mapNotNull { id ->
                    val n = byId[id]?.number ?: Regex("tune/(\\d+)").find(id)?.groupValues?.get(1)?.toIntOrNull()
                    n?.let { id to it }
                }.toMap()
            } catch (e: Exception) { emptyMap() }
            // Movies & shows are huge and change slowly: background reloads fetch them once a day.
            // A reload you start (or a new/changed playlist) always fetches them.
            val vodDue = !quickReload && (forceVod || System.currentTimeMillis() - s.lastVodRefresh > VOD_REFRESH_MS)
            val sources = s.playlists.filter { it.enabled }
            val jellyfin = s.jellyfin
            // Jellyfin set to replace the provider's movies & shows: don't load the provider's.
            val providerVod = !jellyfin.replacesProvider
            if (sources.isEmpty()) {
                db.channels().clear()
                db.programs().clear()
                db.vod().deleteOtherPlaylists(emptyList())
                _state.value = RefreshState.Idle
                compact()
                return false
            }

            // Anything still stored for a playlist that's gone or off is dropped first, so it can't
            // show up under the remaining playlists, even if this load fails or is cut short.
            val keepIds = sources.map { it.id }
            db.channels().deleteOtherPlaylists(keepIds)
            db.vod().deleteOtherPlaylists(keepIds + if (jellyfin.ready) listOf(JellyfinClient.PLAYLIST_ID) else emptyList())

            val lineup = Lineup() // live channels, numbered as they arrive
            val kept = ArrayList<ChannelEntity>() // last good channels of playlists that failed this time
            val discovered = HashMap<String, List<String>>() // playlist → the guide links it came with
            val failures = ArrayList<String>()
            val errors = HashMap<String, String>()
            val partial = only != null && sources.any { it.id == only } && db.channels().any()
            if (partial) _playlistErrors.value.forEach { (id, e) -> if (id != only) errors[id] = e }
            sources.forEachIndexed { index, p ->
                if (partial && p.id != only) {
                    // Not the one being added or edited: keep what it has, in its place in the numbering
                    // (one that has nothing saved yet is loaded after all).
                    val existing = db.channels().forPlaylist(p.id)
                    if (existing.isNotEmpty()) {
                        existing.forEach { lineup.addExisting(it.copy(playlistId = p.id)) }
                        s.playlistGuides[p.id]?.let { discovered[p.id] = it }
                        return@forEachIndexed
                    }
                }
                val label = if (sources.size > 1 && !partial) "${p.displayName} (${index + 1} of ${sources.size})"
                else if (sources.size > 1) p.displayName else "channels"
                _state.value = RefreshState.Running("Loading $label…")
                val start = lineup.size
                // Wanted but not due: last time's movies & shows stay as they are (none saved yet: load them).
                val wantVod = p.includeVod && providerVod
                val loadVod = wantVod && (vodDue || !db.vod().hasPlaylist(p.id))
                try {
                    val writer = VodWriter(db, p.id)
                    var live = 0
                    var entries = 0
                    val guides: List<String>
                    if (p.type == SourceType.STALKER) {
                        val client = stalker.client(p)
                        _state.value = RefreshState.Running("Connecting to ${p.displayName}…")
                        client.connect()
                        _state.value = RefreshState.Running("Loading $label…")
                        val list = StalkerLoader.channels(client, p.id) { n ->
                            _state.value = RefreshState.Running("Loading $label… $n channels")
                        }
                        list.forEach { lineup.add(p.id, it) }
                        live = list.size
                        guides = listOf(StalkerLoader.guideUrl(p.id))
                        if (loadVod) {
                            _state.value = RefreshState.Running("Loading movies & shows from ${p.displayName}…")
                            try {
                                StalkerLoader.vod(client, p.id, writer::add) { n ->
                                    _state.value = RefreshState.Running("Loading movies & shows from ${p.displayName}… $n")
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                // Live TV still works without the portal's movies & shows.
                            }
                        }
                    } else if (p.type == SourceType.XTREAM) {
                        val login = XtreamClient.Login(p.xtServer, p.xtUser, p.xtPass)
                        val playlist = XtreamClient(http).load(login)
                        playlist.channels.forEach { lineup.add(p.id, it) }
                        live = playlist.channels.size
                        // Like TiviMate: the server's xmltv.php guide only.
                        guides = playlist.epgUrls
                        if (loadVod) {
                            _state.value = RefreshState.Running("Loading movies & shows from ${p.displayName}…")
                            XtreamClient(http).loadVod(login, p.id, writer) { n ->
                                _state.value = RefreshState.Running("Loading movies & shows from ${p.displayName}… $n")
                            }
                        }
                    } else {
                        // Streamed: live channels are kept, files (movies, episodes) are saved to
                        // Movies & TV Shows as they arrive, so huge lists don't have to fit in memory.
                        val builder = VodBuilder(p.id)
                        // An Xtream link underneath? Take movies & shows from the provider's API, like a
                        // login would: real posters, plots and ratings instead of episode stills.
                        var filesFromApi = false
                        val vodFromApi: suspend (XtreamClient.Login) -> Unit = { login ->
                            _state.value = RefreshState.Running("Loading movies & shows from ${p.displayName}…")
                            XtreamClient(http).loadVod(login, p.id, writer) { n ->
                                _state.value = RefreshState.Running("Loading movies & shows from ${p.displayName}… $n")
                            }
                            filesFromApi = writer.count > 0
                        }
                        // 1) The playlist link itself is an Xtream get.php link.
                        val linkLogin = if (loadVod) XtreamClient.Login.fromM3uUrl(p.m3uUrl) else null
                        if (linkLogin != null) {
                            vodFromApi(linkLogin)
                            _state.value = RefreshState.Running("Loading $label…")
                        }
                        // 2) Otherwise the movie/episode links may carry the login (…/series/USER/PASS/1.mp4):
                        //    skip those entries and ask the API after the download.
                        var entryLogin: XtreamClient.Login? = null
                        var skippedFiles = 0
                        guides = http.download(p.m3uUrl) { input ->
                            M3uParser.parse(maybeGunzip(input).bufferedReader()) { ch ->
                                val kind = VodClassifier.kind(ch.url, ch.name)
                                if (kind == VodClassifier.Kind.LIVE) {
                                    lineup.add(p.id, ch)
                                    live++
                                } else if (loadVod && !filesFromApi) {
                                    if (linkLogin == null && entryLogin == null && skippedFiles == 0 && builder.isEmpty) {
                                        entryLogin = XtreamClient.Login.fromStreamUrl(ch.url)
                                    }
                                    if (entryLogin != null) skippedFiles++
                                    else builder.add(ch, kind).forEach(writer::add)
                                }
                                if (++entries % 5_000 == 0) _state.value = RefreshState.Running("Loading $label… $entries entries")
                            }
                        }
                        val login = entryLogin
                        if (login != null) {
                            vodFromApi(login)
                            if (!filesFromApi && skippedFiles > 0) {
                                // The API gave nothing: read the playlist's own movie & show entries after all.
                                _state.value = RefreshState.Running("Loading movies & shows from ${p.displayName}…")
                                val again = VodBuilder(p.id)
                                http.download(p.m3uUrl) { input ->
                                    M3uParser.parse(maybeGunzip(input).bufferedReader()) { ch ->
                                        val kind = VodClassifier.kind(ch.url, ch.name)
                                        if (kind != VodClassifier.Kind.LIVE) again.add(ch, kind).forEach(writer::add)
                                    }
                                }
                            }
                        }
                    }
                    if (p.type == SourceType.M3U && live > 0) addXtreamArchive(p, lineup, start)
                    // Skipped this time: keep the saved list (finish() would drop what wasn't re-sent).
                    if (loadVod || !wantVod) {
                        writer.finish()
                        vodWritten = true
                    }
                    if (live == 0 && writer.count == 0 && !(wantVod && !loadVod && db.vod().hasPlaylist(p.id))) {
                        throw IOException(
                            if (entries > 0 && !p.includeVod) "only movies & shows – turn on \"Include movies & shows\""
                            else "no channels in the playlist"
                        )
                    }
                    discovered[p.id] = guides
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Throwable) {
                    // Also catches running out of memory, so one huge playlist can't crash the app.
                    lineup.rollback(start)
                    val why = when (e) {
                        is OutOfMemoryError -> "too big for this device's memory"
                        is SQLiteFullException -> {
                            // Don't leave a half-saved list filling the device.
                            runCatching { db.vod().deleteForPlaylist(p.id) }
                            "not enough storage on this device – turn off \"Include movies & shows\" for this playlist"
                        }
                        else -> e.message ?: e.javaClass.simpleName
                    }
                    failures += "${p.displayName}: $why"
                    errors[p.id] = why
                    kept += db.channels().forPlaylist(p.id).map { it.copy(playlistId = p.id) }
                    s.playlistGuides[p.id]?.let { discovered[p.id] = it }
                }
            }
            _playlistErrors.value = errors
            if (failures.size == sources.size && kept.isEmpty()) throw IOException(failures.joinToString("\n"))

            val entities = lineup.finish(kept)
            db.channels().replaceAll(entities)
            // CB-18 beta: re-point favourites whose channel id changed in this reload
            // (matched by channel number) so they survive playlist URL changes.
            try {
                val newIds = entities.map { it.id }.toSet()
                val byNumber = entities.associateBy { it.number }
                favIdsBefore.forEachIndexed { i, oldId ->
                    if (oldId !in newIds) {
                        val target = favNumberById[oldId]?.let { byNumber[it] }
                        if (target != null) {
                            db.channels().removeFavorite(oldId)
                            db.channels().addFavorite(FavoriteEntity(target.id, i))
                        }
                    }
                }
            } catch (e: Exception) { }

            // Your Jellyfin library, next to (or instead of) the provider's movies & shows.
            if (jellyfin.ready && (vodDue || !db.vod().hasPlaylist(JellyfinClient.PLAYLIST_ID))) {
                vodWritten = true
                _state.value = RefreshState.Running("Loading movies & shows from Jellyfin…")
                try {
                    val client = JellyfinClient(http, jellyfin)
                    val session = client.signIn().also { jellyfinSession = it }
                    val writer = VodWriter(db, JellyfinClient.PLAYLIST_ID)
                    client.load(session, JellyfinClient.PLAYLIST_ID, writer) { n ->
                        _state.value = RefreshState.Running("Loading movies & shows from Jellyfin… $n")
                    }
                    writer.finish()
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Keep last time's Jellyfin titles; say what went wrong in Settings.
                    errors[JellyfinClient.PLAYLIST_ID] = e.message ?: e.javaClass.simpleName
                    _playlistErrors.value = errors
                }
            }

            // Movies & shows of playlists that were removed or turned off (and Jellyfin, if it's off).
            db.vod().deleteOtherPlaylists(sources.map { it.id } + if (jellyfin.ready) listOf(JellyfinClient.PLAYLIST_ID) else emptyList())
            // Channels and movies & shows are in: usable now, even if the guide takes a while (or the
            // app is closed before it finishes – it won't redo everything on the next start).
            settings.setLastRefresh(System.currentTimeMillis())
            if (vodDue && !partial) settings.setLastVodRefresh(System.currentTimeMillis())
            if (vodWritten) vodChanged()
            runCatching { onChannels() }

            var programmes = 0
            settings.setPlaylistGuides(discovered)
            settings.syncProviderSources(discovered, s.playlists)
            val now = settings.current()
            // "Update on playlists change" off: the guide waits for its own update (unless there's none yet).
            val hasGuide = db.openHelper.readableDatabase.query("SELECT EXISTS(SELECT 1 FROM programs)").use { it.moveToFirst() && it.getInt(0) == 1 }
            if ((now.guideWithPlaylists && !quickReload) || !hasGuide) {
                // Adding or editing one playlist: only the guides it uses, only for its channels.
                val plan = guidePlan(now).let { all ->
                    if (!partial) all
                    else all.mapNotNull { spec ->
                        if (spec.playlists == null || only in spec.playlists) spec.copy(playlists = setOf(only!!)) else null
                    }
                }
                if (plan.isNotEmpty()) {
                    programmes = importEpg(plan, entities, lineup.tvgNames)
                }
                settings.setLastGuideRefresh(System.currentTimeMillis())
            }
            settings.setLastRefresh(System.currentTimeMillis())
            compact() // only does work when a much smaller list replaced a big one
            _state.value = if (failures.isEmpty()) RefreshState.Done(entities.size, programmes)
            else RefreshState.Failed(
                "Couldn't load " + failures.joinToString("; ") +
                    if (kept.isNotEmpty()) " – showing its channels from last time" else ""
            )
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            _state.value = RefreshState.Failed(
                if (e is OutOfMemoryError) "Ran out of memory – try fewer days of TV guide" else e.message ?: e.javaClass.simpleName
            )
            false
        }
    }

    /**
     * Merges the playlists' live channels in order, converting each as it arrives so a big list is
     * held only once. A channel keeps its own number when it's free; otherwise it gets the next free
     * one, so a second playlist continues after the first. The same link is only listed once.
     */
    /**
     * Most provider M3U playlists are Xtream links underneath, and the M3U doesn't say which
     * channels the provider keeps an archive of. Ask the server's API and turn on
     * catch-up (and rewinding live TV) for those channels. Anything going wrong just leaves it off.
     */
    private suspend fun addXtreamArchive(p: Playlist, lineup: Lineup, start: Int) {
        val added = lineup.since(start)
        if (added.all { it.catchupDays > 0 && !it.catchupType.isNullOrBlank() }) return
        // The login: from the channel links themselves, and from the playlist link (get.php).
        val logins = listOfNotNull(
            added.asSequence().mapNotNull { XtreamClient.Login.fromLiveUrl(it.streamUrl)?.first }.firstOrNull(),
            XtreamClient.Login.fromM3uUrl(p.m3uUrl),
        ).distinctBy { it.base + "|" + it.user }
        if (logins.isEmpty()) return
        _state.value = RefreshState.Running("Checking catch-up for ${p.displayName}…")
        var found: XtreamClient.Archive? = null
        for (login in logins) {
            try {
                found = XtreamClient(http).archive(login)?.takeIf { it.days.isNotEmpty() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Try the other login, or leave catch-up off.
            }
            if (found != null) break
        }
        val archive = found ?: return
        lineup.update(start) { ch ->
            if (ch.catchupDays > 0 && !ch.catchupType.isNullOrBlank()) return@update ch
            val (_, id) = XtreamClient.Login.fromLiveUrl(ch.streamUrl) ?: return@update ch
            val days = archive.days[id] ?: return@update ch
            ch.copy(catchupDays = days, catchupType = "default", catchupSource = archive.source(id))
        }
    }

    private class Lineup {
        private val channels = ArrayList<ChannelEntity>()
        private val used = HashSet<Int>()
        private val seen = HashSet<String>()
        private var next = 1
        /** tvg-name where it differs from the shown name (helps guide matching). */
        val tvgNames = HashMap<String, String>()
        val size get() = channels.size

        private fun number(wanted: Int?): Int = wanted?.takeIf { used.add(it) } ?: run {
            while (next in used) next++
            used.add(next)
            next
        }

        fun add(playlistId: String, p: ParsedChannel) {
            val key = p.id ?: p.url
            if (!seen.add(key)) return
            channels += ChannelEntity(
                id = key,
                number = number(p.number),
                name = p.name,
                groupTitle = p.group,
                logoUrl = p.logo,
                streamUrl = p.url,
                epgId = p.epgId?.lowercase(),
                catchupDays = p.catchupDays,
                headers = StreamSpecs.encodeHeaders(p.headers),
                drmType = p.drmType,
                drmKey = p.drmKey,
                mimeHint = p.manifestType,
                catchupType = p.catchupType,
                catchupSource = p.catchupSource,
                playlistId = playlistId,
            )
            p.tvgName?.takeIf { it != p.name }?.let { tvgNames[key] = it }
        }

        /** Channels added since [from] (one playlist's). */
        fun since(from: Int): List<ChannelEntity> = channels.subList(from, channels.size)

        /** Changes the channels added since [from]. */
        fun update(from: Int, change: (ChannelEntity) -> ChannelEntity) {
            for (i in from until channels.size) channels[i] = change(channels[i])
        }

        /** Drops what a playlist added before it failed. */
        fun rollback(toSize: Int) {
            while (channels.size > toSize) {
                val c = channels.removeAt(channels.size - 1)
                seen.remove(c.id)
                used.remove(c.number)
                tvgNames.remove(c.id)
            }
            next = 1
        }

        /** A channel kept from last time (a playlist that isn't being reloaded), keeping its number if free. */
        fun addExisting(ch: ChannelEntity) {
            if (seen.add(ch.id)) channels += ch.copy(number = number(ch.number))
        }

        /** Adds the last good channels of playlists that failed this time. */
        fun finish(kept: List<ChannelEntity>): List<ChannelEntity> {
            kept.forEach { k -> if (seen.add(k.id)) channels += k.copy(number = number(k.number)) }
            return channels
        }
    }

    /** Loads every guide source; a source that fails is skipped. Returns the number of programmes stored. */
    /** Highest programme row from before the current guide load; older rows are the old guide. */
    private var oldProgramsUpTo = 0L
    /** This reload is a quick one (channel list only). */
    @Volatile private var quickReload = false
    /** "Store program descriptions". */
    @Volatile private var keepDescriptions = true
    /** Guide ids whose old programmes were already swapped for new ones in this load. */
    private val replaced = HashSet<String>()

    /** One guide link to load: [playlists] = whose channels it may fill (null = everyone's). */
    data class GuideSpec(val url: String, val shiftMs: Long = 0L, val playlists: Set<String>? = null)

    /**
     * The guides to load, in priority order: your TV guide sources (Settings → TV guide) in list
     * order, then the guides the playlists came with (unless turned off for a playlist); the
     * portals' and Xtream servers' own per-channel guides last. A link listed twice is loaded once.
     */
    fun guidePlan(s: AppSettings): List<GuideSpec> {
        val enabled = s.playlists.filter { it.enabled }
        val ids = enabled.map { it.id }.toSet()
        val out = LinkedHashMap<String, GuideSpec>()
        fun add(spec: GuideSpec) {
            val old = out[spec.url]
            out[spec.url] = if (old == null) spec
            else old.copy(playlists = if (old.playlists == null || spec.playlists == null) null else old.playlists + spec.playlists)
        }
        s.epgSources.filter { it.enabled && it.url.isNotBlank() }.forEach { src ->
            val scope = if (src.isDefault) null else src.playlists.toSet().intersect(ids)
            if (scope != null && scope.isEmpty()) return@forEach
            add(GuideSpec(src.url.trim(), src.shiftMinutes * 60_000L, scope))
        }
        // Stalker portals' own guide (their main guide) fills what the sources missed.
        enabled.filter { it.useProviderGuide }.forEach { p ->
            s.playlistGuides[p.id].orEmpty().filter { StalkerLoader.isGuideUrl(it) }
                .forEach { url -> add(GuideSpec(url, 0L, setOf(p.id))) }
        }
        return out.values.sortedBy { StalkerLoader.isGuideUrl(it.url) || XtreamGuide.isUrl(it.url) }
    }

    /** Loads just the TV guide again ("Update TV guide now", or its own update interval). */
    suspend fun refreshGuide(): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            try {
                settings.migrateGuides()
                // Guides the playlists came with at their last reload are sources too.
                settings.current().let { settings.syncProviderSources(it.playlistGuides, it.playlists) }
                val s = settings.current()
                val channels = db.channels().getAll()
                if (channels.isEmpty()) return@withLock false
                _state.value = RefreshState.Running("Loading TV guide…", background = true)
                val plan = guidePlan(s)
                val n = if (plan.isEmpty()) 0 else importEpg(plan, channels, emptyMap())
                settings.setLastGuideRefresh(System.currentTimeMillis())
                _state.value = RefreshState.Done(channels.size, n)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                _state.value = RefreshState.Failed(e.message ?: e.javaClass.simpleName)
                false
            }
        }
    }

    /** "Clear TV guide": every programme goes; the next update loads them again. */
    suspend fun clearGuide() = withContext(Dispatchers.IO) {
        mutex.withLock {
            db.programs().clear()
            settings.setEpgStatus(emptyMap())
            settings.setLastGuideRefresh(0L)
        }
    }

    private suspend fun importEpg(
        urls: List<GuideSpec>,
        channels: List<ChannelEntity>,
        tvgNames: Map<String, String>,
    ): Int {
        val matcher = EpgMatcher(
            channels.map { ch -> EpgMatcher.Candidate(ch.id, ch.epgId, listOfNotNull(tvgNames[ch.id], ch.name)) }
        )
        val now = System.currentTimeMillis()
        val keepFrom = now - settings.current().guidePastHours.coerceIn(1, 24 * 14) * HOUR
        keepDescriptions = settings.current().storeDescriptions
        val keepTo = now + settings.current().guideDays.coerceIn(1, 14) * 24 * HOUR
        val filled = HashSet<String>() // guide ids that already have programmes from an earlier source

        // The old guide stays on screen while the new one loads: each channel's old programmes are
        // swapped out when its new ones arrive, and leftovers are removed at the end.
        oldProgramsUpTo = db.openHelper.readableDatabase.query("SELECT IFNULL(MAX(rowId), 0) FROM programs")
            .use { if (it.moveToFirst()) it.getLong(0) else 0L }
        replaced.clear()
        var count = 0
        // The portals' own guides go last: an XMLTV guide you added for a channel takes precedence.
        val ordered = urls.sortedBy { StalkerLoader.isGuideUrl(it.url) || XtreamGuide.isUrl(it.url) }
        val status = HashMap<String, EpgStatus>()
        ordered.forEachIndexed { index, spec ->
            val url = spec.url
            _state.value = RefreshState.Running(background = true, message = 
                if (urls.size > 1) "Loading TV guide ${index + 1} of ${urls.size}…" else "Loading TV guide…"
            )
            // A source attached to some playlists only links and fills their channels.
            matcher.scope = spec.playlists?.let { allowed ->
                channels.filter { (it.playlistId ?: SettingsStore.LEGACY_ID) in allowed }.map { it.id }.toSet()
            }
            val before = filled.size
            var got = 0
            var error: String? = null
            try {
                got = when {
                    StalkerLoader.isGuideUrl(url) -> importStalkerGuide(StalkerLoader.guidePlaylist(url), channels, matcher, filled, keepFrom, keepTo)
                    else -> importOne(url, matcher, filled, keepFrom, keepTo, spec.shiftMs)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                // One broken guide shouldn't stop the others.
                error = if (e is OutOfMemoryError) "too big for this device's memory" else e.message ?: e.javaClass.simpleName
            }
            count += got
            status[url] = EpgStatus(System.currentTimeMillis(), got, filled.size - before, error)
        }
        matcher.scope = null
        // Shown beside each source in Settings → TV guide.
        runCatching { settings.setEpgStatus(settings.current().epgStatus + status) }

        // Channels that got new listings had their old ones swapped out above. Channels the new
        // guide didn't cover (or a download that broke part-way) keep their old listings; only the
        // old programmes that have already finished are removed.
        db.openHelper.writableDatabase.execSQL(
            "DELETE FROM programs WHERE rowId <= ? AND stop < ?",
            arrayOf(oldProgramsUpTo, keepFrom),
        )
        val changed = channels.filter { ch -> matcher.assigned[ch.id]?.let { it != ch.epgId } == true }
        if (changed.isNotEmpty()) {
            db.withTransaction { changed.forEach { db.channels().setEpgId(it.id, matcher.assigned.getValue(it.id)) } }
        }
        return count
    }

    /** A Stalker portal's own guide, for its channels that no XMLTV guide covered. */
    private suspend fun importStalkerGuide(
        playlistId: String,
        channels: List<ChannelEntity>,
        matcher: EpgMatcher,
        filled: MutableSet<String>,
        keepFrom: Long,
        keepTo: Long,
    ): Int {
        val p = settings.current().playlists.firstOrNull { it.id == playlistId && it.type == SourceType.STALKER } ?: return 0
        // Guide ids as they are after XMLTV matching; channels an XMLTV guide already filled are left alone.
        val own = channels.filter { StalkerLoader.portalId(it.id, playlistId) != null }
            .map { ch -> ch.copy(epgId = matcher.assigned[ch.id] ?: ch.epgId) }
            .filter { it.epgId != null && it.epgId !in filled }
        if (own.isEmpty()) return 0
        val hours = (settings.current().guideDays.coerceIn(1, 7) * 24)
        var count = 0
        val batch = ArrayList<ProgramEntity>(BATCH)
        val got = HashSet<String>()
        fun flush() {
            if (batch.isEmpty()) return
            db.runInTransaction {
                val sql = db.openHelper.writableDatabase
                batch.asSequence().map { it.epgId }.distinct().filter { replaced.add(it) }.forEach { id ->
                    sql.execSQL("DELETE FROM programs WHERE epgId = ? AND rowId <= ?", arrayOf(id, oldProgramsUpTo))
                }
                db.programs().insertBlocking(batch)
            }
            count += batch.size
            batch.clear()
        }
        withContext(Dispatchers.IO) {
            StalkerLoader.guide(stalker.client(p), playlistId, own, hours) { key, programme ->
                if (programme.stop > keepFrom && programme.start < keepTo) {
                    got += key
                    synchronized(batch) {
                        batch += if (keepDescriptions) programme else programme.copy(description = null)
                        if (batch.size >= BATCH) flush()
                    }
                }
            }
            synchronized(batch) { flush() }
        }
        filled += got
        return count
    }

    private suspend fun importOne(
        url: String,
        matcher: EpgMatcher,
        filled: MutableSet<String>,
        keepFrom: Long,
        keepTo: Long,
        shiftMs: Long = 0L,
    ): Int {
        var count = 0
        val fromThisSource = HashSet<String>()
        val batch = ArrayList<ProgramEntity>(BATCH)

        fun flush() {
            if (batch.isEmpty()) return
            db.runInTransaction {
                val sql = db.openHelper.writableDatabase
                batch.asSequence().map { it.epgId }.distinct().filter { replaced.add(it) }.forEach { id ->
                    sql.execSQL("DELETE FROM programs WHERE epgId = ? AND rowId <= ?", arrayOf(id, oldProgramsUpTo))
                }
                db.programs().insertBlocking(batch)
            }
            count += batch.size
            batch.clear()
        }

        val fetchStart = System.currentTimeMillis()
        http.download(url) { input ->
            val parser = Xml.newPullParser()
            // Forgiving about small mistakes in hand-made or merged guide files.
            runCatching { parser.setFeature("http://xmlpull.org/v1/doc/features.html#relaxed", true) }
            parser.setInput(maybeGunzip(input), null)
            XmlTvParser(parser).parse(
                onChannel = { id, names -> matcher.onChannel(id, names) },
                onProgramme = { channelId, rawStart, rawStop, title, desc ->
                    val start = rawStart + shiftMs
                    val stop = rawStop + shiftMs
                    val key = channelId.trim().lowercase()
                    if (stop > keepFrom && start < keepTo && key !in filled && matcher.wants(key)) {
                        fromThisSource += key
                        batch += ProgramEntity(epgId = key, start = start, stop = stop, title = title, description = desc?.takeIf { keepDescriptions })
                        if (batch.size >= BATCH) flush()
                    }
                },
            )
            flush()
        }
        android.util.Log.i("TvRepository", "guide fetch ${url.substringAfterLast('/')} took ${System.currentTimeMillis() - fetchStart} ms, $count programmes")
        matcher.finish()
        filled += fromThisSource
        matcher.releaseEmpty(filled)
        return count
    }

    companion object {
        const val HOUR = 3_600_000L
        // 10k rows per flush: a full guide is ~7.5k programmes, so one flush =
        // one transaction and one Room invalidation instead of four of each.
        private const val BATCH = 10_000
        /** Free space inside the database worth rewriting the file for. */
        private const val COMPACT_MIN_BYTES = 64L * 1024 * 1024
        fun normalizeName(name: String): String = EpgMatcher.normalizeName(name)
    }
}

/** How often background reloads fetch movies & shows again. */
private const val VOD_REFRESH_MS = 24 * 60 * 60 * 1000L

/**
 * Pseudo guide link an earlier version used for an Xtream server's per-channel guide (removed: it
 * sent too many requests). Kept so links saved by that version are recognised and skipped.
 */
internal object XtreamGuide {
    private const val SCHEME = "xtreamguide://"
    fun url(playlistId: String) = SCHEME + playlistId
    fun isUrl(url: String) = url.startsWith(SCHEME)
    fun playlist(url: String) = url.removePrefix(SCHEME)
}
