package io.github.axon07.channelbox.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.axon07.channelbox.container
import io.github.axon07.channelbox.data.AppSettings
import io.github.axon07.channelbox.data.BackAction
import io.github.axon07.channelbox.data.REFRESH_CHOICES
import io.github.axon07.channelbox.data.QUICK_RELOAD_MINUTES
import io.github.axon07.channelbox.system.KeyInjector
import io.github.axon07.channelbox.system.RefreshWorker
import io.github.axon07.channelbox.data.ChannelEntity
import io.github.axon07.channelbox.data.ProgramEntity
import io.github.axon07.channelbox.data.RecStatus
import io.github.axon07.channelbox.data.RecordingEntity
import io.github.axon07.channelbox.data.ReleaseInfo
import io.github.axon07.channelbox.data.StreamSpecs
import io.github.axon07.channelbox.data.RefreshState
import io.github.axon07.channelbox.data.Playlist
import io.github.axon07.channelbox.data.OverrideEntity
import io.github.axon07.channelbox.player.Timeshift
import io.github.axon07.channelbox.data.VodCategory
import io.github.axon07.channelbox.data.VodEntity
import io.github.axon07.channelbox.data.VodKind
import io.github.axon07.channelbox.data.VodProgressEntity
import kotlinx.coroutines.flow.Flow
import io.github.axon07.channelbox.data.TvRepository.Companion.HOUR
import io.github.axon07.channelbox.player.PlayerOptions
import io.github.axon07.channelbox.player.TvPlayer
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import io.github.axon07.channelbox.data.NetworkSettings
import io.github.axon07.channelbox.data.StorageSettings
import io.github.axon07.channelbox.data.UserAgent
import io.github.axon07.channelbox.data.download
import io.github.axon07.channelbox.system.VpnManager
import io.github.axon07.channelbox.data.Catchup
import io.github.axon07.channelbox.data.StreamSpec
import io.github.axon07.channelbox.data.ExternalChannel
import io.github.axon07.channelbox.data.InlineProvider
import io.github.axon07.channelbox.data.InlineTarget
import io.github.axon07.channelbox.data.Provider
import io.github.axon07.channelbox.data.SpectrumMode
import io.github.axon07.channelbox.data.TuneMethod
import io.github.axon07.channelbox.system.ExternalTuner
import io.github.axon07.channelbox.system.RemoteAccessibilityService

/** A row of the groups menu. */
sealed interface MenuRow {
    /** A playlist's heading; selecting it opens or closes the section. */
    data class Header(val key: String, val label: String, val open: Boolean, val collapsible: Boolean) : MenuRow
    data class Item(val filter: ChannelFilter, val section: String, val indented: Boolean) : MenuRow
}

sealed interface ChannelFilter {
    val label: String

    data object All : ChannelFilter {
        override val label = "All channels"
    }

    data object Favorites : ChannelFilter {
        override val label = "Favorites"
    }

    /** Every channel from one playlist (shown when more than one is in use). */
    data class Source(val id: String, val name: String) : ChannelFilter {
        override val label: String get() = name
    }

    /** A group; with several playlists, [playlistId] keeps each playlist's groups apart. */
    data class Group(val name: String, val playlistId: String? = null) : ChannelFilter {
        override val label: String get() = if (name == UNGROUPED) "Other channels" else name
    }

    companion object {
        /** Group name the playlist parsers give channels without a group. */
        const val UNGROUPED = "Uncategorized"
    }
}

/** Most titles listed at once in a category (search finds the rest). */
const val VOD_PAGE = 3_000
/** Titles read first when a list opens (a few screens' worth). */
const val VOD_FIRST = 120
/** Posters fetched ahead in the background after start-up, per kind. */
const val WARM_POSTERS = 40
/** Results per kind (channels, movies, shows) in the global search. */
const val SEARCH_EACH = 30
/** Categories (per kind) and posters per category saved ahead in the background. */
const val WARM_CATEGORIES = 60
const val WARM_PER_CATEGORY = 12
const val VOD_SEARCH_LIMIT = 300

/** Pseudo-category: movies / shows you've started. */
const val VOD_CONTINUE = "\u0000continue"

/** How much of the timeline the guide shows at once. */
const val GUIDE_SPAN = 2 * HOUR
const val GUIDE_STEP = HOUR / 2

@OptIn(ExperimentalCoroutinesApi::class)
class TvViewModel(app: Application) : AndroidViewModel(app) {

    private val c = app.container
    private val repo = c.repository
    // The audio decoder choice is read once at start (changing it takes effect after a restart).
    /** Engine options are read once: changing them takes effect the next time Channelbox starts. */
    private val playerOptions = runBlocking {
        c.settings.current().let {
            PlayerOptions(
                softwareAudio = it.preferSoftwareAudio,
                softwareVideo = it.softwareVideo,
                dolbyVision = it.dolbyVision,
                buffer = it.bufferSize,
                passthrough = it.audioPassthrough,
            )
        }
    }
    val player = TvPlayer(app, c.http, playerOptions)

    /** Cablebox: opens the apps that tune paid channels. */
    private val externalTuner = ExternalTuner(app)

    /** Extra players for multi-view (released when multi-view closes). */
    fun newTilePlayer(): TvPlayer = TvPlayer(getApplication(), c.http, playerOptions, handleAudioFocus = false).also {
        it.storageSettings = { settings.value?.storage ?: StorageSettings() }
        it.captionsByDefault = { settings.value?.captionsByDefault ?: false }
    }

    /** True while the app is shrunk to a picture-in-picture window. */
    val inPip = MutableStateFlow(false)

    val settings: StateFlow<AppSettings?> = c.settings.flow
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val refreshState: StateFlow<RefreshState> = repo.state

    /**
     * Whether any channels are saved: null until checked at start-up (a quick query, long before a big
     * channel list has been read), checked again after each reload. Loading or "no channels" messages
     * only cover the player when this is false, so a reload running behind the scenes never flashes up.
     */
    private val _savedChannels = MutableStateFlow<Boolean?>(null)
    val savedChannels: StateFlow<Boolean?> = _savedChannels

    /**
     * The saved channels, read from the database once and shared: every list below is built from this
     * one query (each collector of the Room flow would otherwise read the whole table again).
     */
    private val savedRows = repo.channels.shareIn(viewModelScope, SharingStarted.Eagerly, replay = 1)

    /**
     * Ids of the playlists that are on. Only changes when playlists do – settings are saved on every
     * channel change (last channel), and that must not rebuild every channel list.
     */
    private val enabledPlaylistIds = c.settings.flow
        .map { s -> s.playlists.filter { it.enabled }.mapTo(HashSet()) { it.id } }
        .distinctUntilChanged()

    /** Cablebox: the service tuning paid channels; numbers it can't tune are hidden and skipped. */
    private val activeProvider = c.settings.flow.map { it.provider }.distinctUntilChanged()
    private val activeSpectrumMode = c.settings.flow.map { it.spectrumMode }.distinctUntilChanged()

    private fun provider(): Provider = settings.value?.provider ?: Provider.DEFAULT

    /** The playlists (names and order) for the groups menu, also only when they change. */
    private val playlistList = c.settings.flow.map { it.playlists }.distinctUntilChanged()

    /** False until the saved channels have been read at start-up (so "no channels" isn't flashed). */
    val channelsLoaded: StateFlow<Boolean> = savedRows.map { true }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    // ---- Your changes: names, numbers, order, hidden, locked ----------------------------------

    val overrides: StateFlow<Map<String, OverrideEntity>> = repo.overrides
        .map { list -> list.associateBy { it.id } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /** Renamed group → the playlist's name for it (overrides are kept under the original). */
    @Volatile private var groupOriginals: Map<String, String> = emptyMap()

    fun originalGroup(shown: String): String = groupOriginals[shown] ?: shown

    /** The playlist's channels with your names, numbers and hidden items applied. */
    val allChannels: StateFlow<List<ChannelEntity>> = combine(
        savedRows, overrides, enabledPlaylistIds, activeProvider, activeSpectrumMode
    ) { saved, ov, live, provider, spectrumMode ->
        // Only channels of playlists that exist and are on: a removed playlist disappears at once,
        // without waiting for the reload that deletes its rows.
        val onAir = if (saved.all { playlistOf(it) in live }) saved else saved.filter { playlistOf(it) in live }
        // Cablebox: hide paid channels the active provider doesn't carry (guide, numbers and surf).
        val inlineEnabled = provider == Provider.SPECTRUM && spectrumMode == SpectrumMode.INLINE
        val list = if (onAir.none { ExternalChannel.isExternal(it.streamUrl) }) onAir
            else onAir.filter { ExternalChannel.availableOn(it.streamUrl, provider, inlineEnabled) }
        if (ov.isEmpty()) {
            groupOriginals = emptyMap()
            return@combine list
        }
        val originals = HashMap<String, String>()
        var renumbered = false
        val out = list.mapNotNull { ch ->
            val g = ov[groupKey(ch.groupTitle)]
            val o = ov[channelKey(ch.id)]
            if (g?.hidden == true || o?.hidden == true) return@mapNotNull null
            var c = ch
            o?.name?.let { c = c.copy(name = it) }
            o?.position?.let {
                c = c.copy(number = it)
                renumbered = true
            }
            g?.name?.let {
                originals[it] = ch.groupTitle
                c = c.copy(groupTitle = it)
            }
            c
        }
        groupOriginals = originals
        if (renumbered) out.sortedBy { it.number } else out
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private class InlineSurfList(
        val numbers: IntArray,
        val providers: Array<String>,
        val refs: Array<String>,
        val tmsids: LongArray,
        val names: Array<String>,
    ) {
        fun indexOf(target: InlineTarget): Int {
            for (i in providers.indices) {
                if (providers[i] == target.provider.key && refs[i] == target.ref) return i
            }
            return -1
        }
    }

    /** CB-18 / A2277: precomputed provider-aware inline surf list (built off the main thread). */
    private val inlineSurfList: StateFlow<InlineSurfList> = combine(allChannels, activeProvider) { list, provider ->
        val entries = list.mapNotNull { ch ->
            val p = ExternalChannel.parse(ch.streamUrl) ?: return@mapNotNull null
            val target = p.resolveInlineTarget(provider) ?: return@mapNotNull null
            Triple(p.number, target, ch.name)
        }
        InlineSurfList(
            numbers = IntArray(entries.size) { entries[it].first },
            providers = Array(entries.size) { entries[it].second.provider.key },
            refs = Array(entries.size) { entries[it].second.ref },
            tmsids = LongArray(entries.size) { entries[it].second.tmsid },
            names = Array(entries.size) { entries[it].third },
        )
    }
        .flowOn(Dispatchers.Default)
        .stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            InlineSurfList(IntArray(0), emptyArray(), emptyArray(), LongArray(0), emptyArray()),
        )

    /** Channels and groups you've hidden, to show again from Settings. */
    data class HiddenItem(val id: String, val label: String, val isGroup: Boolean)

    val hiddenItems: StateFlow<List<HiddenItem>> = combine(savedRows, overrides) { list, ov ->
        val groups = ov.values.filter { it.hidden && it.id.startsWith("grp:") }
            .map { HiddenItem(it.id, groupLabel(it.id.removePrefix("grp:")), true) }
        val channels = list.filter { ov[channelKey(it.id)]?.hidden == true }
            .map { HiddenItem(channelKey(it.id), ov[channelKey(it.id)]?.name ?: it.name, false) }
        groups.sortedBy { it.label.lowercase() } + channels.sortedBy { it.label.lowercase() }
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** Locked channels, groups and categories, to unlock from Settings. */
    val lockedItems: StateFlow<List<HiddenItem>> = combine(savedRows, overrides) { list, ov ->
        val names = list.associate { channelKey(it.id) to it.name }
        ov.values.filter { it.locked }.map { o ->
            when {
                o.id.startsWith("grp:") -> HiddenItem(o.id, "Group: " + groupLabel(o.id.removePrefix("grp:")), true)
                o.id.startsWith("vod:") -> HiddenItem(o.id, (if (o.id.startsWith("vod:movie:")) "Movies: " else "TV Shows: ") + o.id.substringAfter(':').substringAfter(':'), true)
                else -> HiddenItem(o.id, o.name ?: names[o.id] ?: "Channel", false)
            }
        }.sortedBy { it.label.lowercase() }
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private fun groupLabel(name: String) = if (name == ChannelFilter.UNGROUPED) "Other channels" else name

    private fun edit(id: String, change: (OverrideEntity) -> OverrideEntity) = viewModelScope.launch {
        repo.putOverrides(listOf(change(overrides.value[id] ?: OverrideEntity(id))))
    }

    fun renameChannel(ch: ChannelEntity, name: String?) =
        edit(channelKey(ch.id)) { it.copy(name = name?.trim()?.takeIf { n -> n.isNotEmpty() }) }

    fun setChannelNumber(ch: ChannelEntity, number: Int?) = edit(channelKey(ch.id)) { it.copy(position = number) }

    fun setChannelHidden(ch: ChannelEntity, hidden: Boolean) {
        edit(channelKey(ch.id)) { it.copy(hidden = hidden) }
        if (hidden) showToast("${ch.name} hidden – show it again in Settings → Parental controls & hidden")
    }

    fun renameGroup(shown: String, name: String?) =
        edit(groupKey(originalGroup(shown))) { it.copy(name = name?.trim()?.takeIf { n -> n.isNotEmpty() }) }

    fun setGroupHidden(shown: String, hidden: Boolean) {
        edit(groupKey(originalGroup(shown))) { it.copy(hidden = hidden) }
        if (hidden) showToast("${groupLabel(shown)} hidden – show it again in Settings → Parental controls & hidden")
    }

    /** Moves a group up (-1) or down (+1) in the groups menu. */
    fun moveGroup(shown: String, delta: Int) = viewModelScope.launch {
        val order = menuSections.value.flatMap { it.filters }.filterIsInstance<ChannelFilter.Group>()
            .map { originalGroup(it.name) }.distinct()
        val i = order.indexOf(originalGroup(shown))
        val j = i + delta
        if (i < 0 || j !in order.indices) return@launch
        val moved = order.toMutableList().apply { add(j, removeAt(i)) }
        repo.putOverrides(moved.mapIndexed { index, g ->
            (overrides.value[groupKey(g)] ?: OverrideEntity(groupKey(g))).copy(position = index)
        })
    }

    fun showAgain(item: HiddenItem) = edit(item.id) { it.copy(hidden = false) }

    // ---- Organise: many channels / groups at once ---------------------------------------

    /** A group as the organiser shows it (hidden ones too). [original] is the playlist's name. */
    data class OrgGroup(val original: String, val shown: String, val count: Int, val hidden: Boolean)

    /** A channel as the organiser shows it (hidden ones too). */
    data class OrgChannel(val channel: ChannelEntity, val hidden: Boolean, val favorite: Boolean)

    /** Channels of the playlists that are on, with your names – hidden ones included. */
    private val everyChannel: StateFlow<List<ChannelEntity>> = combine(savedRows, overrides, enabledPlaylistIds) { saved, ov, live ->
        saved.filter { playlistOf(it) in live }.map { ch ->
            val o = ov[channelKey(ch.id)]
            ch.copy(name = o?.name ?: ch.name, number = o?.position ?: ch.number)
        }
    }.stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    /** Every group in menu order, hidden ones included. */
    val organiseGroups: StateFlow<List<OrgGroup>> = combine(everyChannel, overrides) { list, ov ->
        val counts = list.groupingBy { it.groupTitle }.eachCount()
        val names = list.map { it.groupTitle }.distinct()
        val ordered = names.filter { it != ChannelFilter.UNGROUPED } + names.filter { it == ChannelFilter.UNGROUPED }
        ordered.sortedBy { ov[groupKey(it)]?.position ?: Int.MAX_VALUE }.map { g ->
            val o = ov[groupKey(g)]
            OrgGroup(g, groupLabel(o?.name ?: g), counts[g] ?: 0, o?.hidden == true)
        }
    }.stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    /** Channels of one group ([group] = the playlist's name), or Favourites in your order when null. */
    fun organiseChannels(group: String?): kotlinx.coroutines.flow.Flow<List<OrgChannel>> =
        combine(everyChannel, overrides, favoriteOrder) { list, ov, favs ->
            val favSet = favs.toHashSet()
            val chosen = if (group == null) {
                val byId = list.associateBy { it.id }
                favs.mapNotNull { byId[it] }
            } else {
                list.filter { it.groupTitle == group }.sortedBy { it.number }
            }
            chosen.map { ch ->
                OrgChannel(
                    ch,
                    hidden = ov[channelKey(ch.id)]?.hidden == true || ov[groupKey(ch.groupTitle)]?.hidden == true,
                    favorite = ch.id in favSet,
                )
            }
        }

    fun setGroupsHidden(originals: Collection<String>, hidden: Boolean) = viewModelScope.launch {
        if (originals.isEmpty()) return@launch
        repo.putOverrides(originals.map { g ->
            (overrides.value[groupKey(g)] ?: OverrideEntity(groupKey(g))).copy(hidden = hidden)
        })
        showToast(if (hidden) "${originals.size} hidden" else "${originals.size} shown again")
    }

    /** Saves the order of every group (playlist names, top first). */
    fun setGroupOrder(originals: List<String>) = viewModelScope.launch {
        repo.putOverrides(originals.mapIndexed { i, g ->
            (overrides.value[groupKey(g)] ?: OverrideEntity(groupKey(g))).copy(position = i)
        })
    }

    fun setChannelsHidden(ids: Collection<String>, hidden: Boolean) = viewModelScope.launch {
        if (ids.isEmpty()) return@launch
        repo.putOverrides(ids.map { id ->
            (overrides.value[channelKey(id)] ?: OverrideEntity(channelKey(id))).copy(hidden = hidden)
        })
        showToast(if (hidden) "${ids.size} hidden" else "${ids.size} shown again")
    }

    fun addFavorites(ids: List<String>) = viewModelScope.launch {
        val new = ids.filter { it !in favorites.value }
        repo.addFavorites(new)
        showToast(if (new.isEmpty()) "Already in Favorites" else "${new.size} added to Favorites")
    }

    fun removeFavorites(ids: List<String>) = viewModelScope.launch {
        repo.removeFavorites(ids)
        showToast("${ids.size} removed from Favorites")
    }

    fun setFavoriteOrder(ids: List<String>) = viewModelScope.launch { repo.setFavoriteOrder(ids) }

    fun resetEdits() = viewModelScope.launch {
        repo.resetEdits()
        showToast("Channel and group changes undone")
    }

    // ---- Parental PIN ---------------------------------------------------------------------

    /** Something waiting for the PIN. [setup]: choosing a new PIN (asked twice). */
    data class PinRequest(
        val title: String,
        val setup: Boolean = false,
        /** Asked because a locked channel was chosen (Cancel then opens the menu). */
        val forChannel: Boolean = false,
        val onSuccess: () -> Unit,
    )

    private val _pinRequest = MutableStateFlow<PinRequest?>(null)
    val pinRequest: StateFlow<PinRequest?> = _pinRequest.asStateFlow()

    /** After the right PIN, locked things stay open for a while (or until "Lock now"). */
    private var unlockedUntil = 0L

    val hasPin: Boolean get() = settings.value?.pinHash != null
    val unlocked: Boolean get() = !hasPin || System.currentTimeMillis() < unlockedUntil

    /** Runs [action] straight away, or after the PIN when one is set and things are locked. */
    fun requirePin(title: String, forChannel: Boolean = false, action: () -> Unit) {
        if (unlocked) action() else _pinRequest.value = PinRequest(title, forChannel = forChannel, onSuccess = action)
    }

    /** True if [pin] is right; runs what was waiting. */
    fun submitPin(pin: String): Boolean {
        val req = _pinRequest.value ?: return false
        if (req.setup) {
            viewModelScope.launch {
                c.settings.setPinHash(hashPin(pin))
                showToast("PIN saved")
            }
            unlockedUntil = System.currentTimeMillis() + UNLOCK_MS
            _pinRequest.value = null
            req.onSuccess()
            return true
        }
        if (hashPin(pin) != settings.value?.pinHash) return false
        unlockedUntil = System.currentTimeMillis() + UNLOCK_MS
        _pinRequest.value = null
        req.onSuccess()
        return true
    }

    fun cancelPin() {
        _pinRequest.value = null
    }

    /** Choose a new PIN (asks for the old one first). */
    fun changePin() = requirePin("Enter your current PIN") {
        _pinRequest.value = PinRequest("Choose a 4-digit PIN", setup = true) {}
    }

    fun removePin() = requirePin("Enter your PIN to remove it") {
        viewModelScope.launch {
            c.settings.setPinHash(null)
            showToast("PIN removed – nothing is locked any more")
        }
    }

    fun setPinForSettings(on: Boolean) = requirePin("Enter your PIN") {
        viewModelScope.launch { c.settings.setPinForSettings(on) }
    }

    fun lockNow() {
        unlockedUntil = 0
        showToast("Locked")
    }

    val lockedChannelIds: StateFlow<Set<String>> = combine(allChannels, overrides) { list, ov ->
        if (ov.values.none { it.locked }) emptySet()
        else list.filter { isLocked(it) }.map { it.id }.toSet()
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    fun isLocked(ch: ChannelEntity): Boolean {
        val ov = overrides.value
        return ov[channelKey(ch.id)]?.locked == true || ov[groupKey(originalGroup(ch.groupTitle))]?.locked == true
    }

    fun isGroupLocked(shown: String) = overrides.value[groupKey(originalGroup(shown))]?.locked == true

    fun isVodCategoryLocked(kind: String, category: String) = overrides.value[vodKey(kind, category)]?.locked == true

    private fun setLocked(id: String, locked: Boolean, label: String) {
        if (!hasPin) {
            showToast("Set a PIN first: Settings → Parental controls & hidden")
            return
        }
        requirePin("Enter your PIN") {
            edit(id) { it.copy(locked = locked) }
            showToast(if (locked) "$label locked" else "$label unlocked")
        }
    }

    fun setChannelLocked(ch: ChannelEntity, locked: Boolean) = setLocked(channelKey(ch.id), locked, ch.name)
    fun setGroupLocked(shown: String, locked: Boolean) = setLocked(groupKey(originalGroup(shown)), locked, groupLabel(shown))
    fun setVodCategoryLocked(kind: String, category: String, locked: Boolean) = setLocked(vodKey(kind, category), locked, category)
    fun unlockItem(item: HiddenItem) = setLocked(item.id, false, item.label)

    /** Favourite channel ids in your order. */
    val favoriteOrder: StateFlow<List<String>> = repo.favoriteOrder
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val favorites: StateFlow<Set<String>> = favoriteOrder.map { it.toSet() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    private val _filter = MutableStateFlow<ChannelFilter>(ChannelFilter.All)
    val filter: StateFlow<ChannelFilter> = _filter.asStateFlow()

    /** One section of the groups menu: every playlist, or one playlist with its groups. */
    data class MenuSection(val key: String, val label: String, val filters: List<ChannelFilter>)

    /** With one playlist: a single untitled section. With several: "All playlists", then one per playlist. */
    val menuSections: StateFlow<List<MenuSection>> = combine(allChannels, playlistList, overrides) { list, allPlaylists, _ ->
        // Playlist order, with channels that have no group collected at the very end.
        fun groupsOf(channels: List<ChannelEntity>): List<String> {
            val names = channels.map { it.groupTitle }.distinct()
            val ordered = names.filter { it != ChannelFilter.UNGROUPED } + names.filter { it == ChannelFilter.UNGROUPED }
            // Groups you've moved keep your order; the rest follow the playlist.
            val ov = overrides.value
            return ordered.sortedBy { ov[groupKey(originalGroup(it))]?.position ?: Int.MAX_VALUE }
        }
        val byPlaylist = list.groupBy(::playlistOf)
        val playlists = allPlaylists.filter { it.id in byPlaylist }
        if (playlists.size <= 1) {
            listOf(MenuSection(SECTION_ALL, "", listOf(ChannelFilter.All, ChannelFilter.Favorites) + groupsOf(list).map { ChannelFilter.Group(it) }))
        } else {
            listOf(MenuSection(SECTION_ALL, "All playlists", listOf(ChannelFilter.Favorites, ChannelFilter.All))) +
                playlists.map { p ->
                    MenuSection(
                        p.id, p.displayName,
                        listOf(ChannelFilter.Source(p.id, p.displayName)) +
                            groupsOf(byPlaylist.getValue(p.id)).map { ChannelFilter.Group(it, p.id) },
                    )
                }
        }
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Every filter in menu order (Left/Right in the channel list steps through these). */
    val filters: StateFlow<List<ChannelFilter>> = menuSections
        .map { sections -> sections.flatMap { it.filters }.ifEmpty { listOf(ChannelFilter.All, ChannelFilter.Favorites) } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, listOf(ChannelFilter.All, ChannelFilter.Favorites))

    /**
     * Playlist sections opened or closed by hand in the groups menu ("All playlists" is always open):
     * the ones that differ from the default (Settings → collapse playlists).
     */
    private val _expanded = MutableStateFlow<Set<String>>(emptySet())
    val expanded: StateFlow<Set<String>> = _expanded.asStateFlow()

    private val collapsedByDefault: Boolean get() = settings.value?.collapsePlaylists == true

    private fun isSectionOpen(key: String, toggled: Set<String> = _expanded.value): Boolean =
        key == SECTION_ALL || (key in toggled) != !collapsedByDefault

    fun toggleSection(key: String) {
        _expanded.value = if (key in _expanded.value) _expanded.value - key else _expanded.value + key
    }

    fun setSectionOpen(key: String, open: Boolean) {
        if (isSectionOpen(key) != open) toggleSection(key)
    }

    /** Rows of the groups menu as shown right now (closed sections show only their heading). */
    fun menuRows(
        sections: List<MenuSection> = menuSections.value,
        open: Set<String> = _expanded.value,
    ): List<MenuRow> = buildList {
        sections.forEach { s ->
            if (s.label.isEmpty()) {
                s.filters.forEach { add(MenuRow.Item(it, s.key, indented = false)) }
            } else {
                val isOpen = isSectionOpen(s.key, open)
                add(MenuRow.Header(s.key, s.label, isOpen, collapsible = s.key != SECTION_ALL))
                if (isOpen) s.filters.forEach { add(MenuRow.Item(it, s.key, indented = true)) }
            }
        }
    }

    /** Opens the section holding [filter] so it can be shown selected; returns the rows then. */
    fun revealInMenu(filter: ChannelFilter): List<MenuRow> {
        menuSections.value.firstOrNull { filter in it.filters }?.let { if (it.key != SECTION_ALL) setSectionOpen(it.key, true) }
        return menuRows()
    }

    /** Name of [f] for headings; a group says which playlist it's from when there are several. */
    fun filterTitle(f: ChannelFilter, sections: List<MenuSection> = menuSections.value): String {
        val playlist = (f as? ChannelFilter.Group)?.playlistId ?: return f.label
        val name = sections.firstOrNull { it.key == playlist }?.label.orEmpty()
        return if (name.isEmpty()) f.label else "$name · ${f.label}"
    }

    /** Number of channels in each group, for the groups menu. */
    val filterCounts: StateFlow<Map<ChannelFilter, Int>> = combine(filters, allChannels, favorites) { fs, list, favs ->
        val map = HashMap<ChannelFilter, Int>()
        map[ChannelFilter.All] = list.size
        map[ChannelFilter.Favorites] = list.count { it.id in favs }
        list.groupingBy { it.groupTitle }.eachCount().forEach { (g, n) -> map[ChannelFilter.Group(g)] = n }
        list.groupingBy { playlistOf(it) to it.groupTitle }.eachCount()
            .forEach { (k, n) -> map[ChannelFilter.Group(k.second, k.first)] = n }
        val perSource = list.groupingBy(::playlistOf).eachCount()
        fs.filterIsInstance<ChannelFilter.Source>().forEach { map[it] = perSource[it.id] ?: 0 }
        map
    }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /** Channels per playlist id, for Settings. */
    val playlistCounts: StateFlow<Map<String?, Int>> = allChannels
        .map { list -> list.groupingBy { it.playlistId }.eachCount() }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyMap())

    /** Where recordings are saved, and free space there. */
    val recordingsFolder: java.io.File get() = c.recorder.directory()

    val visibleChannels: StateFlow<List<ChannelEntity>> =
        combine(allChannels, favoriteOrder, _filter) { list, favs, f ->
            when (f) {
                ChannelFilter.All -> list
                // In your order.
                ChannelFilter.Favorites -> list.associateBy { it.id }.let { byId -> favs.mapNotNull { byId[it] } }
                is ChannelFilter.Group -> list.filter {
                    it.groupTitle == f.name && (f.playlistId == null || playlistOf(it) == f.playlistId)
                }
                is ChannelFilter.Source -> list.filter { playlistOf(it) == f.id }
            }
        }.flowOn(Dispatchers.Default).stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Wall clock, ticking every 60 s – drives progress bars and the "now" line.
     *  (Was 15 s; each tick recomposed the top level. A minute's step is invisible
     *  on a 2-hour guide ruler and in programme progress bars.) */
    val now: StateFlow<Long> = flow {
        while (true) {
            emit(System.currentTimeMillis())
            delay(60_000)
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, System.currentTimeMillis())

    /** Programmes from now until +6 h, keyed by epg id. Used by the banner and channel list. */
    val upcoming: StateFlow<Map<String, List<ProgramEntity>>> = now
        .map { it / (5 * 60_000L) }
        .distinctUntilChanged()
        .flatMapLatest {
            val t = System.currentTimeMillis()
            repo.programs(t, t + 6 * HOUR)
        }
        .map { list -> list.groupBy { it.epgId } }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    private val _guideStart = MutableStateFlow(roundDown(System.currentTimeMillis()))
    val guideStart: StateFlow<Long> = _guideStart.asStateFlow()

    val guidePrograms: StateFlow<Map<String, List<ProgramEntity>>> = _guideStart
        .flatMapLatest { start -> repo.programs(start, start + GUIDE_SPAN) }
        .map { list -> list.groupBy { it.epgId } }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    private val _current = MutableStateFlow<ChannelEntity?>(null)
    val current: StateFlow<ChannelEntity?> = _current.asStateFlow()
    private var previous: ChannelEntity? = null

    /** Bumped on every channel change so the UI can flash the info banner. */
    private val _bannerToken = MutableStateFlow(0)
    val bannerToken: StateFlow<Int> = _bannerToken.asStateFlow()

    /** Short on-screen message ("Recording started…"). */
    data class Toast(val id: Int, val text: String)
    private val _toast = MutableStateFlow<Toast?>(null)
    val toast: StateFlow<Toast?> = _toast.asStateFlow()
    private var toastId = 0

    fun showToast(text: String) {
        _toast.value = Toast(++toastId, tr(text))
    }

    fun clearToast(id: Int) {
        if (_toast.value?.id == id) _toast.value = null
    }

    // ---- Updates --------------------------------------------------------------------------

    sealed interface UpdateState {
        data object Idle : UpdateState
        data object Checking : UpdateState
        data object UpToDate : UpdateState
        data class Available(val release: ReleaseInfo) : UpdateState
        data class Downloading(val release: ReleaseInfo, val percent: Int) : UpdateState
        data class Failed(val message: String) : UpdateState
    }

    private val updater = c.updater
    val appVersion: String get() = updater.currentVersion
    private val _update = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val update: StateFlow<UpdateState> = _update.asStateFlow()

    /** True when the update dialog should be on screen. */
    private val _updatePrompt = MutableStateFlow(false)
    val updatePrompt: StateFlow<Boolean> = _updatePrompt.asStateFlow()

    /**
     * [manual] = the user pressed "Check for updates": always report the result.
     * Automatic checks stay silent unless there's a new version they haven't skipped.
     */
    fun checkForUpdates(manual: Boolean) {
        // Cablebox builds never offer upstream Channelbox releases (they would replace the fork).
        if (!io.github.axon07.channelbox.BuildConfig.UPDATES_ENABLED) {
            if (manual) showToast("Updates for this box are installed by hand")
            return
        }
        if (_update.value is UpdateState.Checking || _update.value is UpdateState.Downloading) return
        viewModelScope.launch {
            _update.value = UpdateState.Checking
            val result = runCatching { updater.latest() }
            val release = result.getOrNull()
            _update.value = when {
                result.isFailure -> UpdateState.Failed(result.exceptionOrNull()?.message ?: "Couldn't reach GitHub")
                release != null && updater.isNewer(release) -> UpdateState.Available(release)
                else -> UpdateState.UpToDate
            }
            val state = _update.value
            if (state is UpdateState.Available) {
                val skipped = c.settings.current().skippedVersion
                if (manual) _updatePrompt.value = false
                _updatePrompt.value = manual || state.release.version != skipped
            } else if (!manual) {
                _update.value = UpdateState.Idle
            }
        }
    }

    fun startUpdate() {
        val release = when (val s = _update.value) {
            is UpdateState.Available -> s.release
            else -> return
        }
        if (!updater.canInstall()) {
            // Android 8+: the user has to allow Channelbox to install apps (once).
            // When they come back from that screen, resumePendingUpdate() carries on by itself.
            if (updater.openInstallPermission()) {
                pendingInstall = true
                showToast("Turn on \"Allow\" for Channelbox, then press Back")
            } else {
                showToast("Allow \"Install unknown apps\" for Channelbox in Android settings")
            }
            return
        }
        viewModelScope.launch {
            _update.value = UpdateState.Downloading(release, 0)
            try {
                val apk = updater.download(release) { percent ->
                    _update.value = UpdateState.Downloading(release, percent)
                }
                _update.value = UpdateState.Available(release)
                _updatePrompt.value = false
                updater.install(apk)
            } catch (e: Exception) {
                _update.value = UpdateState.Failed(e.message ?: "Download failed")
            }
        }
    }

    /** Set while the user is on Android's "install unknown apps" screen. */
    private var pendingInstall = false

    /** Called when the app comes back to the front: finish an update that was waiting on permission. */
    fun resumePendingUpdate() {
        if (!pendingInstall) return
        pendingInstall = false
        if (updater.canInstall()) startUpdate()
        else showToast("Channelbox still isn't allowed to install apps")
    }

    fun dismissUpdate(skipThisVersion: Boolean) {
        _updatePrompt.value = false
        val s = _update.value
        if (skipThisVersion && s is UpdateState.Available) {
            viewModelScope.launch { c.settings.setSkippedVersion(s.release.version) }
        }
    }

    fun setAutoUpdateCheck(on: Boolean) = viewModelScope.launch { c.settings.setAutoUpdateCheck(on) }

    // ---- Recordings -----------------------------------------------------------------------

    private val recorder = c.recorder

    val recordings: StateFlow<List<RecordingEntity>> = recorder.recordings
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** "channelId@programStart" for every scheduled/running recording – marks programmes in the guide. */
    val recordingKeys: StateFlow<Set<String>> = recordings
        .map { list ->
            list.filter { it.status in RecStatus.ACTIVE }
                .mapNotNull { r -> r.programStart?.let { recordingKey(r.channelId, it) } }
                .toSet()
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    /** Channels being recorded right now. */
    val recordingChannels: StateFlow<Set<String>> = recordings
        .map { list -> list.filter { it.status == RecStatus.RECORDING }.map { it.channelId }.toSet() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    /** Record (or stop recording) what's on the current channel now. */
    /** Smooth Streaming and udp:// / rtp:// channels can't be recorded yet: say so instead of adding a recording that fails. */
    private fun canRecord(ch: ChannelEntity): Boolean {
        if (ExternalChannel.isExternal(ch.streamUrl)) {
            showToast("${ch.name} plays in another app, which Channelbox can't record")
            return false
        }
        val spec = StreamSpecs.from(ch)
        if (recorder.canRecord(spec)) return true
        if (StreamSpecs.isUdp(spec.url)) showToast("${ch.name} is a multicast (udp/rtp) channel, which can't be recorded yet")
        else showToast("${ch.name} uses Smooth Streaming, which can't be recorded yet")
        return false
    }

    fun toggleRecordCurrent() {
        val ch = _current.value ?: return
        val running = recordings.value.firstOrNull { it.channelId == ch.id && it.status == RecStatus.RECORDING }
        if (running != null) {
            stopRecording(running)
            return
        }
        if (!canRecord(ch)) return
        val now = System.currentTimeMillis()
        val program = nowAndNext(ch.epgId?.let { upcoming.value[it] }, now).first
        viewModelScope.launch {
            val title = program?.title ?: ch.name
            recorder.schedule(ch, title, now, program?.stop?.plus(2 * 60_000L) ?: (now + 2 * HOUR), program?.start)
            showToast("● Recording: $title")
        }
    }

    /** Record a programme from the guide, or cancel it if it's already scheduled. */
    fun toggleRecordProgram(channel: ChannelEntity, program: ProgramEntity) {
        val existing = recordings.value.firstOrNull {
            it.channelId == channel.id && it.programStart == program.start && it.status in RecStatus.ACTIVE
        }
        if (existing != null) {
            stopRecording(existing)
            return
        }
        if (!canRecord(channel)) return
        val now = System.currentTimeMillis()
        if (program.stop <= now) {
            showToast("That programme has already finished")
            return
        }
        viewModelScope.launch {
            recorder.schedule(
                channel, program.title,
                start = maxOf(now, program.start - 60_000L),
                stop = program.stop + 2 * 60_000L,
                programStart = program.start,
            )
            showToast(if (program.start > now) "Recording scheduled: ${program.title}" else "● Recording: ${program.title}")
        }
    }

    // ---- Series recording ("Record series") ------------------------------------

    /** The series rule this programme falls under, if any. */
    fun seriesRule(channelId: String, title: String): io.github.axon07.channelbox.data.SeriesRule? =
        settings.value?.seriesRules?.firstOrNull { it.matches(channelId, title) }

    /** Records every upcoming showing of [program]'s title on [channel], now and as the guide adds more. */
    fun recordSeries(channel: ChannelEntity, program: ProgramEntity) {
        if (!canRecord(channel)) return
        val rule = io.github.axon07.channelbox.data.SeriesRule(channel.id, channel.name, program.title.trim())
        viewModelScope.launch {
            c.settings.addSeriesRule(rule)
            val n = scheduleSeries(listOf(rule))
            showToast(
                if (n > 0) "Series recording on: ${rule.title} – $n showings scheduled"
                else "Series recording on: ${rule.title} – new showings are added as the guide updates"
            )
        }
    }

    /** Stops a series: no new showings, and the scheduled ones that haven't started are cancelled. */
    fun cancelSeries(rule: io.github.axon07.channelbox.data.SeriesRule) {
        viewModelScope.launch {
            c.settings.removeSeriesRule(rule)
            recordings.value.filter { it.status == RecStatus.SCHEDULED && rule.matches(it.channelId, it.title) }
                .forEach { recorder.stop(it) }
            showToast("Series recording cancelled: ${rule.title}")
        }
    }

    /**
     * Schedules the showings in the guide that the series rules cover and that aren't scheduled or
     * recorded yet. Runs when a rule is added, at start-up and after every guide reload.
     */
    private val seriesLock = kotlinx.coroutines.sync.Mutex()
    /** Showings scheduled by series rules this session (the recordings list can lag a moment). */
    private val seriesScheduled = HashSet<String>()

    private suspend fun scheduleSeries(rules: List<io.github.axon07.channelbox.data.SeriesRule>): Int = seriesLock.withLock {
        if (rules.isEmpty()) return@withLock 0
        val now = System.currentTimeMillis()
        val have = recordings.value.mapTo(HashSet()) { recordingKey(it.channelId, it.programStart ?: it.start) }
        have += seriesScheduled
        var count = 0
        for (rule in rules) {
            val channel = allChannels.value.firstOrNull { it.id == rule.channelId } ?: continue
            val epgId = channel.epgId ?: continue
            var lastStop = 0L
            for (p in repo.showings(epgId, rule.title, now)) {
                // Duplicate guide rows for the same slot: record once.
                if (p.start < lastStop || !have.add(recordingKey(channel.id, p.start))) continue
                lastStop = p.stop
                seriesScheduled += recordingKey(channel.id, p.start)
                recorder.schedule(
                    channel, p.title,
                    start = maxOf(now, p.start - 60_000L),
                    stop = p.stop + 2 * 60_000L,
                    programStart = p.start,
                )
                count++
            }
        }
        count
    }

    fun stopRecording(recording: RecordingEntity) {
        viewModelScope.launch {
            recorder.stop(recording)
            showToast(if (recording.status == RecStatus.SCHEDULED) "Recording cancelled" else "Recording stopped")
        }
    }

    fun deleteRecording(recording: RecordingEntity) {
        viewModelScope.launch {
            recorder.delete(recording)
            showToast("Recording deleted")
        }
    }

    fun playRecording(recording: RecordingEntity) {
        endShift()
        val path = recording.filePath ?: return
        val st = settings.value?.storage ?: StorageSettings()
        when {
            // DASH recording (maybe protected): same DRM / licence step as the live channel.
            path.endsWith(io.github.axon07.channelbox.data.HlsFolderRecorder.INDEX) -> {
                val live = StreamSpecs.from(recording)
                player.playOnDemand(
                    StreamSpec(android.net.Uri.fromFile(java.io.File(path)).toString(), live.headers, live.drm, StreamSpecs.MIME_HLS)
                )
            }
            path.endsWith(io.github.axon07.channelbox.data.DashRecorder.MANIFEST) -> {
                val live = StreamSpecs.from(recording)
                player.playOnDemand(
                    StreamSpec(android.net.Uri.fromFile(java.io.File(path)).toString(), live.headers, live.drm, StreamSpecs.MIME_DASH)
                )
            }
            path.startsWith("/") -> StreamSpecs.from(recording).drm?.let { drm ->
                // Protected HLS saved still encrypted: needs the channel's licence / key again.
                player.playOnDemand(StreamSpec(android.net.Uri.fromFile(java.io.File(path)).toString(), emptyMap(), drm, null))
            } ?: player.playFile(path)
            path.startsWith("http") -> player.playOnDemand(
                StreamSpec(path, mapOf("Authorization" to okhttp3.Credentials.basic(st.davUser, st.davPass)), null, null)
            )
            else -> player.playOnDemand(StreamSpec(path, emptyMap(), null, null)) // smb://
        }
    }

    /** True if [program] on [channel] can be watched from the archive (or from its start, if it's on now). */
    fun canCatchUp(channel: ChannelEntity, program: ProgramEntity, now: Long = System.currentTimeMillis()): Boolean =
        Catchup.isAvailable(channel.catchupType, channel.catchupSource, channel.catchupDays) &&
            program.start < now && program.start >= now - channel.catchupDays * 24 * HOUR

    /** Plays a past (or current, from the start) programme from the provider's archive. */
    fun playCatchUp(channel: ChannelEntity, program: ProgramEntity): Boolean {
        endShift()
        val live = StreamSpecs.from(channel)
        val url = Catchup.buildUrl(channel.streamUrl, channel.catchupType, channel.catchupSource, program.start, program.stop)
            ?: return false
        val archive = StreamSpecs.parse(url, live.headers, channel.drmType, channel.drmKey, null)
        player.playOnDemand(StreamSpec(archive.url, archive.headers, archive.drm, archive.mime))
        return true
    }

    fun setPreferSoftwareAudio(on: Boolean) = viewModelScope.launch {
        c.settings.setPreferSoftwareAudio(on)
        showToast("Takes effect the next time Channelbox starts")
    }
    fun setSoftwareVideo(on: Boolean) = viewModelScope.launch {
        c.settings.setSoftwareVideo(on)
        showToast("Takes effect the next time Channelbox starts")
    }
    fun setDolbyVision(mode: String) = viewModelScope.launch {
        c.settings.setDolbyVision(mode)
        showToast("Takes effect the next time Channelbox starts")
    }
    fun setBufferSize(size: String) = viewModelScope.launch {
        c.settings.setBufferSize(size)
        showToast("Takes effect the next time Channelbox starts")
    }
    fun setAudioPassthrough(on: Boolean) = viewModelScope.launch {
        c.settings.setAudioPassthrough(on)
        showToast("Takes effect the next time Channelbox starts")
    }
    fun setAutoFrameRate(on: Boolean) = viewModelScope.launch { c.settings.setAutoFrameRate(on) }

    fun setVideoScale(scale: Int) = viewModelScope.launch { c.settings.setVideoScale(scale) }
    fun setMaxQuality(height: Int) = viewModelScope.launch { c.settings.setMaxQuality(height) }
    fun setPipOnLeave(on: Boolean) = viewModelScope.launch { c.settings.setPipOnLeave(on) }
    fun setIdleClose(seconds: Int) = viewModelScope.launch { c.settings.setIdleClose(seconds) }
    fun setGuideDays(days: Int) = viewModelScope.launch { c.settings.setGuideDays(days) }

    // ---- Settings → TV guide (EPG sources, like TiviMate) --------------------------------------

    private var guideJob: kotlinx.coroutines.Job? = null

    /** Loads just the TV guide again (a running guide update is replaced). */
    fun updateGuideNow() {
        guideJob?.cancel()
        guideJob = viewModelScope.launch { repo.refreshGuide() }
    }

    /** Saves a source and loads the guide again with it. */
    fun saveEpgSource(src: io.github.axon07.channelbox.data.EpgSource) = viewModelScope.launch {
        c.settings.saveEpgSource(src)
        updateGuideNow()
    }

    fun removeEpgSource(id: String) = viewModelScope.launch {
        c.settings.removeEpgSource(id)
        updateGuideNow()
    }

    fun moveEpgSource(id: String, delta: Int) = viewModelScope.launch {
        c.settings.moveEpgSource(id, delta)
        updateGuideNow()
    }

    /** Use (or not) the guide that came with a playlist. */
    fun setUseProviderGuide(playlistId: String, on: Boolean) = viewModelScope.launch {
        val p = c.settings.current().playlists.firstOrNull { it.id == playlistId } ?: return@launch
        c.settings.updatePlaylist(p.copy(useProviderGuide = on))
        updateGuideNow()
    }

    fun setGuideRefreshHours(hours: Int) = viewModelScope.launch {
        c.settings.setGuideRefreshHours(hours)
        RefreshWorker.schedule(getApplication<Application>(), c.settings.current().reloadEveryMinutes, hours)
    }

    fun setGuideOnStart(on: Boolean) = viewModelScope.launch { c.settings.setGuideOnStart(on) }

    fun setRemoteAction(button: io.github.axon07.channelbox.data.RemoteButton, action: io.github.axon07.channelbox.data.RemoteAction) =
        viewModelScope.launch { c.settings.setRemoteAction(button, action) }

    fun resetRemote() = viewModelScope.launch { c.settings.resetRemote() }

    fun setGuideWithPlaylists(on: Boolean) = viewModelScope.launch { c.settings.setGuideWithPlaylists(on) }

    fun setStoreDescriptions(on: Boolean) = viewModelScope.launch { c.settings.setStoreDescriptions(on) }

    /** Playlist → TV guide sources: tick or untick a source for this playlist. */
    fun assignEpgSource(sourceId: String, playlistId: String, on: Boolean) = viewModelScope.launch {
        c.settings.assignEpgSource(sourceId, playlistId, on)
        updateGuideNow()
    }

    fun setGuidePastHours(hours: Int) = viewModelScope.launch { c.settings.setGuidePastHours(hours) }

    fun clearGuide() = viewModelScope.launch {
        guideJob?.cancel()
        repo.clearGuide()
        showToast("TV guide cleared")
    }

    // ---- Network: VPN, proxy, DNS, user agent ----------------------------------------------

    val vpnState = VpnManager.state

    /** Proxy and DNS are built into the HTTP client at start-up, so changing them needs a restart. */
    fun networkNeedsRestart(now: NetworkSettings): Boolean {
        val start = c.startupNetwork
        return now.dns != start.dns || now.dnsCustomUrl != start.dnsCustomUrl ||
            now.dnsControlDId != start.dnsControlDId || now.dnsBackup != start.dnsBackup || now.dnsBackupUrl != start.dnsBackupUrl ||
            now.proxyType != start.proxyType || now.proxyHost != start.proxyHost || now.proxyPort != start.proxyPort ||
            now.proxyUser != start.proxyUser || now.proxyPass != start.proxyPass
    }

    fun saveNetwork(n: NetworkSettings) = viewModelScope.launch { c.settings.saveNetwork(n) }

    /** Call after Android's VPN permission has been granted (or if it already was). */
    fun setVpnEnabled(on: Boolean) = viewModelScope.launch {
        val n = c.settings.current().network
        if (on && n.vpnConfig.isBlank()) {
            showToast("Add a WireGuard config first")
            return@launch
        }
        c.settings.saveNetwork(n.copy(vpnEnabled = on))
        if (on) {
            if (VpnManager.connect(getApplication(), n.vpnConfig, n.vpnAllApps)) {
                showToast("VPN connected")
                playCurrent() // reconnect through the tunnel
            }
        } else {
            VpnManager.disconnect()
            showToast("VPN off")
        }
    }

    /** Saves a WireGuard config (and reconnects if the VPN is on). Returns an error message, or null. */
    fun saveVpnConfig(config: String, allApps: Boolean): String? {
        VpnManager.validate(config)?.let { return it }
        viewModelScope.launch {
            val n = c.settings.current().network.copy(vpnConfig = config.trim(), vpnAllApps = allApps)
            c.settings.saveNetwork(n)
            if (n.vpnEnabled) {
                VpnManager.disconnect()
                VpnManager.connect(getApplication(), n.vpnConfig, n.vpnAllApps)
            }
        }
        return null
    }

    /** Downloads a WireGuard config from a link (e.g. one you uploaded or your provider's). */
    suspend fun fetchText(url: String): String = c.http.download(url) { it.bufferedReader().readText() }

    // ---- Recording storage ------------------------------------------------------------------

    fun saveStorage(st: StorageSettings) = viewModelScope.launch { c.settings.saveStorage(st) }

    suspend fun testStorage(st: StorageSettings): String? = c.storage.test(st)

    suspend fun describeStorage(st: StorageSettings): String = c.storage.describe(st)

    fun removableDrives(): Int = c.storage.removableDirectories().size

    // ---- Device info for Settings → About --------------------------------------------------

    fun widevineLevel(): String = runCatching {
        val drm = android.media.MediaDrm(androidx.media3.common.C.WIDEVINE_UUID)
        try {
            drm.getPropertyString("securityLevel")
        } finally {
            if (android.os.Build.VERSION.SDK_INT >= 28) drm.close() else @Suppress("DEPRECATION") drm.release()
        }
    }.getOrDefault("not available")

    /** Back to live TV after watching a recording. */
    // ---- Movies & TV shows -----------------------------------------------------------------

    /** Re-reads [read] whenever the library changes (after a reload, or when a watch position is saved). */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> library(read: suspend () -> T): Flow<T> = repo.vodVersion.mapLatest { read() }

    val movieCount: StateFlow<Int> = library { repo.vod.count(VodKind.MOVIE) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0)
    val showCount: StateFlow<Int> = library { repo.vod.count(VodKind.SERIES) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, 0)

    /** Like [library], also re-read when a watch position changes ("Continue watching"). */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun <T> libraryWithProgress(read: suspend () -> T): Flow<T> =
        combine(repo.vodVersion, repo.progressVersion) { a, b -> a to b }.mapLatest { read() }

    // Movies & TV Shows open from memory: each list is read once, kept here and updated only when the
    // library changes, so going back in is instant (and warmed up in the background after start-up).
    private class CacheEntry(val flow: StateFlow<*>, val job: Job)
    private val vodCache = LinkedHashMap<String, CacheEntry>(32, 0.75f, true)

    @Suppress("UNCHECKED_CAST")
    private fun <T> cached(key: String, flow: () -> Flow<T>): StateFlow<T?> = synchronized(vodCache) {
        vodCache.getOrPut(key) {
            val job = kotlinx.coroutines.SupervisorJob(viewModelScope.coroutineContext[Job])
            val scope = kotlinx.coroutines.CoroutineScope(viewModelScope.coroutineContext + job)
            CacheEntry(flow().flowOn(Dispatchers.IO).stateIn(scope, SharingStarted.Lazily, null), job)
        }.flow as StateFlow<T?>
    }

    private fun rawCategories(kind: String): StateFlow<List<VodCategory>?> =
        cached("cat|$kind") { library { repo.vod.categories(kind) } }

    /** Categories shown in Movies / TV Shows (hidden ones left out). */
    fun vodCategories(kind: String): StateFlow<List<VodCategory>?> = cached("shown|$kind") {
        combine(rawCategories(kind), overrides) { list, ov ->
            list?.filter { ov[vodKey(kind, it.name)]?.hidden != true }
        }
    }

    /** Every category, for choosing which ones show (Settings). */
    fun allVodCategories(kind: String): StateFlow<List<VodCategory>?> = rawCategories(kind)

    /**
     * Movies & shows in the background a few seconds after start-up: the lists, and the posters at
     * the top of each, so the first visit opens instantly with pictures already there.
     */
    private var warmedUp = false

    fun warmUpLibrary(context: android.content.Context) {
        if (warmedUp) return
        warmedUp = true
        warmUpLibraryNow(context.applicationContext)
    }

    private fun warmUpLibraryNow(context: android.content.Context) = viewModelScope.launch {
        delay(6_000)
        val loader = coil.Coil.imageLoader(context)
        // Lists: read into memory every start (quick, local).
        for (kind in listOf(VodKind.MOVIE, VodKind.SERIES)) {
            if ((if (kind == VodKind.MOVIE) movieCount else showCount).value == 0) continue
            vodCategories(kind).first { it != null }
            vodContinueCount(kind).first { it != null }
            val items = vodItems(kind, null, "").first { it != null }.orEmpty()
            // The first posters of "All" straight into memory, ready to show.
            items.asSequence().mapNotNull { it.poster?.takeIf { p -> p.isNotBlank() } }.take(WARM_POSTERS).forEach { url ->
                loader.enqueue(coil.request.ImageRequest.Builder(context).data(url).size(300, 450).build())
            }
        }
        // Posters: the first row or two of every category saved on the device, once per library
        // download (they stay in the image cache across restarts, so later starts skip this).
        val prefs = context.getSharedPreferences("library", android.content.Context.MODE_PRIVATE)
        val version = c.settings.current().lastVodRefresh
        if (version == 0L || prefs.getLong("posters_saved_for", -1L) == version) return@launch
        for (kind in listOf(VodKind.MOVIE, VodKind.SERIES)) {
            val categories = rawCategories(kind).first { it != null }.orEmpty()
            for (cat in categories.take(WARM_CATEGORIES)) {
                val first = kotlinx.coroutines.withContext(Dispatchers.IO) { repo.vod.categoryItems(kind, cat.name, WARM_PER_CATEGORY) }
                first.forEach { item ->
                    val url = item.poster?.takeIf { it.isNotBlank() } ?: return@forEach
                    loader.enqueue(
                        coil.request.ImageRequest.Builder(context).data(url).size(300, 450)
                            // Saved to disk only: doesn't fill memory with pictures nobody is looking at.
                            .memoryCachePolicy(coil.request.CachePolicy.DISABLED)
                            .build()
                    )
                }
                delay(150) // a little at a time, so it never competes with what's on screen
            }
        }
        prefs.edit().putLong("posters_saved_for", version).apply()
    }

    fun isVodCategoryHidden(kind: String, category: String) = overrides.value[vodKey(kind, category)]?.hidden == true

    fun setVodCategoriesHidden(kind: String, categories: Collection<String>, hidden: Boolean) = viewModelScope.launch {
        if (categories.isEmpty()) return@launch
        repo.putOverrides(categories.map { c ->
            (overrides.value[vodKey(kind, c)] ?: OverrideEntity(vodKey(kind, c))).copy(hidden = hidden)
        })
    }
    fun vodContinueCount(kind: String): StateFlow<Int?> =
        cached("cont|$kind") { libraryWithProgress { repo.vod.continueCount(kind) } }

    /**
     * [category]: null = all, [VOD_CONTINUE] = started but not finished. Lists (not searches) are
     * cached; the newest titles come first, the rest of a big category follows right after.
     */
    fun vodItems(kind: String, category: String?, query: String): Flow<List<VodEntity>?> {
        val raw: Flow<List<VodEntity>?> = if (query.isNotBlank()) {
            libraryRaw(kind, category, query).flowOn(Dispatchers.IO)
        } else {
            synchronized(vodCache) {
                // Only the last few categories stay in memory.
                val keys = vodCache.keys.filter { it.startsWith("items|") }
                if (keys.size > 16) keys.take(keys.size - 16).forEach { k -> vodCache.remove(k)?.job?.cancel() }
            }
            cached("items|$kind|$category") { libraryRaw(kind, category, query) }
        }
        // Hidden / locked categories are applied on top, so changing them shows at once.
        return combine(raw, overrides) { list, _ -> list?.let { filterVod(kind, category, query, it) } }
            .flowOn(Dispatchers.Default)
    }

    private fun filterVod(kind: String, category: String?, query: String, list: List<VodEntity>): List<VodEntity> = list
        .let { list ->
            // Titles from locked categories stay out of "All" and search until the PIN is entered.
            val browsingOneCategory = query.isBlank() && category != null && category != VOD_CONTINUE
            // Titles from hidden categories stay out of "All", search and "Continue watching".
            val shown = if (browsingOneCategory) list else list.filter { overrides.value[vodKey(kind, it.category)]?.hidden != true }
            if (unlocked || browsingOneCategory) shown
            else shown.filter { overrides.value[vodKey(kind, it.category)]?.locked != true }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun libraryRaw(kind: String, category: String?, query: String): Flow<List<VodEntity>> {
        val q = query.trim()
        return when {
            q.isNotEmpty() -> library { repo.vod.search(kind, q, VOD_SEARCH_LIMIT) }
            category == VOD_CONTINUE -> libraryWithProgress { repo.vod.continueWatching(kind) }
            // A screenful first (shows in a blink), then the rest.
            else -> repo.vodVersion.transformLatest {
                val first = if (category == null) repo.vod.allItems(kind, VOD_FIRST) else repo.vod.categoryItems(kind, category, VOD_FIRST)
                emit(first)
                if (first.size == VOD_FIRST) {
                    emit(if (category == null) repo.vod.allItems(kind, VOD_PAGE) else repo.vod.categoryItems(kind, category, VOD_PAGE))
                }
            }
        }
    }

    val vodProgress: StateFlow<Map<String, VodProgressEntity>> = repo.vod.observeProgress()
        .map { list -> list.associateBy { it.id } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /** Episodes of a show; empty list with a message if the provider couldn't be reached. */
    suspend fun episodes(show: VodEntity): List<VodEntity> =
        try {
            repo.episodes(show)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            showToast("Couldn't load the episodes: ${e.message ?: e.javaClass.simpleName}")
            emptyList()
        }

    /** Where to resume [item], or null to start from the beginning. */
    suspend fun vodResumeAt(item: VodEntity): Long? {
        val p = repo.vod.progress(item.id) ?: return null
        return p.position.takeIf { it > 60_000 && (p.duration <= 0 || it < p.duration * 0.95) }
    }

    private var playingVod: Pair<VodEntity, String?>? = null

    /** Plays a movie or episode; [showId] links an episode to its show for "Continue watching". */
    fun playVod(item: VodEntity, startAt: Long, showId: String? = null) {
        endShift()
        val url = item.url ?: return
        playingVod = item to showId
        player.playOnDemand(StreamSpec(url, StreamSpecs.decodeHeaders(item.headers), null, null), startAt)
    }

    /** Remembers how far into the current movie/episode you got (cleared once it's nearly finished). */
    fun saveVodProgress() {
        val (item, showId) = playingVod ?: return
        val exo = player.exo
        val pos = exo.currentPosition
        val dur = exo.duration.takeIf { it != androidx.media3.common.C.TIME_UNSET && it > 0 } ?: 0L
        viewModelScope.launch {
            when {
                dur > 0 && pos >= dur * 0.95 -> repo.clearProgress(item.id)
                pos > 30_000 -> repo.saveProgress(VodProgressEntity(item.id, pos, dur, System.currentTimeMillis(), showId))
            }
        }
    }

    fun stopVod() {
        saveVodProgress()
        playingVod = null
    }

    fun resumeLive() {
        endShift()
        libraryOpen = false
        playCurrent()
    }

    /** Plays the current channel again, unless another app is tuning it (cablebox). */
    private fun playCurrent() {
        _current.value?.takeUnless { ExternalChannel.isExternal(it.streamUrl) }?.let { player.play(StreamSpecs.from(it)) }
    }

    /**
     * Movies & TV Shows browser open: live TV stops, so nothing streams until you press play on
     * something (most accounts allow only one or two streams at a time).
     */
    private var libraryOpen = false

    fun enterLibrary() {
        endShift()
        libraryOpen = true
        if (player.isLive) player.stop()
    }

    fun leaveLibrary() {
        if (libraryOpen) resumeLive()
    }

    init {
        // The group being watched was hidden, renamed or removed: go back to All channels instead of
        // leaving the guide on an empty group ("No channels in this group").
        viewModelScope.launch {
            filters.collect { fs ->
                pendingFilter?.let { want -> if (want in fs) { _filter.value = want; pendingFilter = null } }
                val f = _filter.value
                if (f != ChannelFilter.All && f !in fs && allChannels.value.isNotEmpty()) _filter.value = ChannelFilter.All
            }
        }
        // Are channels saved? Checked at start-up and after every reload (or failed reload).
        viewModelScope.launch {
            repo.state.collect { st ->
                if (st !is RefreshState.Running || _savedChannels.value == null) {
                    _savedChannels.value = runCatching { repo.hasChannels() }.getOrDefault(true)
                }
            }
        }
        // Series recordings: pick up new showings at start-up and whenever the guide is reloaded.
        viewModelScope.launch {
            repo.state.collect { st ->
                if (st is RefreshState.Done || st is RefreshState.Idle) {
                    val rules = c.settings.current().seriesRules
                    if (rules.isNotEmpty()) {
                        channelsLoaded.first { it }
                        scheduleSeries(rules)
                    }
                }
            }
        }
        // A reload that fails while last time's channels are there: a short note, not a full-screen error.
        viewModelScope.launch {
            var wasRunning = false
            repo.state.collect { st ->
                if (st is RefreshState.Running) wasRunning = true
                if (st is RefreshState.Failed && wasRunning && allChannels.value.isNotEmpty()) {
                    showToast("Couldn't reload the playlist – showing the channels from last time (details in Settings → Playlist & guide)")
                }
                if (st !is RefreshState.Running) wasRunning = false
            }
        }
        // After a reload, the channel playing picks up its new details (catch-up, name, logo…)
        // without having to change channel.
        viewModelScope.launch {
            allChannels.collect { list ->
                val cur = _current.value ?: return@collect
                val fresh = list.firstOrNull { it.id == cur.id } ?: return@collect
                if (fresh != cur) _current.value = fresh
                // Links with a token that expires: the next reconnect uses the new one.
                if (fresh.streamUrl != cur.streamUrl && !ExternalChannel.isExternal(fresh.streamUrl)) {
                    player.updateLiveSource(StreamSpecs.from(fresh)) // ignored while rewound
                }
            }
        }
        player.storageSettings = { settings.value?.storage ?: StorageSettings() }
        player.captionsByDefault = { settings.value?.captionsByDefault ?: false }
        // Settings that apply immediately.
        viewModelScope.launch {
            c.settings.flow.collect { s ->
                UserAgent.apply(s.network.userAgent)
                player.setMaxQuality(s.maxQuality)
            }
        }
        // Startup update check, a few seconds in so it doesn't slow down tuning the first channel.
        viewModelScope.launch {
            delay(8_000)
            if (c.settings.current().autoUpdateCheck) checkForUpdates(manual = false)
        }
        viewModelScope.launch {
            val s = c.settings.current()
            // Bring the VPN up first so the playlist and streams go through it.
            if (s.network.vpnEnabled && s.network.vpnConfig.isNotBlank()) {
                if (VpnManager.permissionIntent(app) == null) {
                    if (!VpnManager.connect(app, s.network.vpnConfig, s.network.vpnAllApps)) {
                        showToast("VPN didn't connect – check Settings → Network")
                    }
                } else {
                    showToast("Allow the VPN in Settings → Network")
                }
            }
            if (!s.hasSource) {
                runCatching { repo.dropRemovedPlaylists() }
                return@launch
            }
            // "Turn on last channel on app start" off: open on the guide without playing.
            val autoPlay = s.playLastOnStart
            // Play the channel from last time straight away, from what was saved
            // when it was tuned – before reading the channel list or reloading the playlist.
            if (autoPlay) {
                restoreFilter()
                startLastChannel(s)
            }
            val hasChannels = repo.hasChannels()
            if (hasChannels && autoPlay) ensurePlaying()
            // Clean up after playlists removed in an older version (or while a reload was running) –
            // after the channel is on, so it never delays the picture.
            runCatching { repo.dropRemovedPlaylists() }
            startQuickReloads()
            val stale = s.reloadEveryMinutes > 0 && System.currentTimeMillis() - s.lastRefresh > s.reloadEveryMinutes * 60_000L
            // Give the channel a few seconds to start before the reload downloads the playlist:
            // on one-connection accounts the two would fight over the connection.
            if (stale && hasChannels && _current.value != null) delay(10_000)
            if (!hasChannels || stale) {
                val ready: suspend () -> Unit = {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { if (autoPlay) ensurePlaying() }
                }
                val quick = hasChannels && s.refreshMinutes in 1 until QUICK_RELOAD_MINUTES
                if (repo.refresh(ready, quick = quick) && autoPlay) ensurePlaying()
            } else {
                // "Update when the app starts", or the guide's own interval has passed.
                val guideStale = s.guideRefreshHours > 0 && System.currentTimeMillis() - s.lastGuideRefresh > s.guideRefreshHours * HOUR
                if (s.guideOnStart || guideStale) {
                    if (_current.value != null) delay(10_000)
                    repo.refreshGuide()
                }
            }
        }
    }

    // ---- Guide search ----------------------------------------------------------------------

    data class GuideHit(val channel: ChannelEntity, val program: ProgramEntity)

    /** Everything that matches a search: channels, movies, TV shows and guide programmes. */
    data class SearchResults(
        val channels: List<ChannelEntity>,
        val movies: List<VodEntity>,
        val shows: List<VodEntity>,
        val programmes: List<GuideHit>,
    ) {
        val isEmpty get() = channels.isEmpty() && movies.isEmpty() && shows.isEmpty() && programmes.isEmpty()
        val size get() = channels.size + movies.size + shows.size + programmes.size
    }

    /** Search across live channels, Movies, TV Shows and the TV guide at once. */
    suspend fun searchEverything(query: String): SearchResults = kotlinx.coroutines.coroutineScope {
        val q = query.trim()
        val channels = async(Dispatchers.Default) {
            // Names starting with the words first ("CBC" before "Hockey Night on CBC").
            allChannels.value.filter { it.name.contains(q, ignoreCase = true) }
                .sortedBy { if (it.name.startsWith(q, ignoreCase = true)) 0 else 1 }
                .take(SEARCH_EACH)
        }
        fun vod(kind: String) = async(Dispatchers.IO) {
            filterVod(kind, null, q, repo.vod.search(kind, q, SEARCH_EACH * 2)).take(SEARCH_EACH)
        }
        val movies = vod(VodKind.MOVIE)
        val shows = vod(VodKind.SERIES)
        val programmes = async { searchGuide(q).take(SEARCH_EACH * 2) }
        SearchResults(channels.await(), movies.await(), shows.await(), programmes.await())
    }

    /** Programmes whose title contains [query], on your channels (hidden ones left out). */
    suspend fun searchGuide(query: String): List<GuideHit> {
        val q = query.trim()
        if (q.length < 2) return emptyList()
        val byGuide = allChannels.value.filter { it.epgId != null }.groupBy { it.epgId!! }
        return repo.searchPrograms(q, System.currentTimeMillis() - 6 * HOUR)
            .flatMap { p -> byGuide[p.epgId].orEmpty().map { GuideHit(it, p) } }
            .take(200)
    }

    // ---- Pause live TV ---------------------------------------------------------------------

    /** Live TV paused or watched behind live. null = watching live. */
    data class LiveShift(
        /** Paused right now. */
        val paused: Boolean,
        /** The channel is being buffered (false for DRM/DASH: resuming rejoins live). */
        val buffered: Boolean,
        /** When the pause started. */
        val startedAt: Long,
        /** Playing from the buffer (after the first resume). */
        val onBuffer: Boolean,
        /**
         * Rewound through the provider's archive (catch-up): the wall-clock time the archive
         * stream playing starts at, and where it ends. Null = the pause buffer on this box.
         */
        val archiveFrom: Long? = null,
        val archiveTo: Long = 0,
    )

    private val timeshift = Timeshift(java.io.File(app.cacheDir, "timeshift"), c.recorder)
    private val _shift = MutableStateFlow<LiveShift?>(null)
    val shift: StateFlow<LiveShift?> = _shift.asStateFlow()

    /** Pause / resume live TV (Play/Pause on the remote). */
    fun playPauseLive() {
        val ch = _current.value ?: return
        // Cablebox: another app is playing this channel – our player is empty, so there is
        // nothing to pause (and pausing here would leave a phantom pause state behind it).
        if (ExternalChannel.isExternal(ch.streamUrl)) return
        val st = _shift.value
        when {
            st != null && st.archiveFrom != null -> {
                if (st.paused) player.exo.play() else player.exo.pause()
                _shift.value = st.copy(paused = !st.paused)
            }
            st == null -> {
                player.hold()
                val spec = StreamSpecs.from(ch)
                val buffered = timeshift.canBuffer(spec)
                if (buffered) timeshift.start(spec, viewModelScope)
                _shift.value = LiveShift(paused = true, buffered = buffered, startedAt = System.currentTimeMillis(), onBuffer = false)
                watchShift()
            }
            !st.paused -> {
                player.exo.pause()
                _shift.value = st.copy(paused = true)
            }
            !st.buffered && canRewind(ch) -> openArchive(ch, st.startedAt, paused = false) // via catch-up
            !st.buffered -> {
                showToast("This channel can't be paused – back to live")
                goLive()
            }
            !st.onBuffer -> {
                _shift.value = st.copy(paused = false)
                viewModelScope.launch {
                    // The buffer may only just have started: give it a few seconds.
                    var waited = 0
                    while (!timeshift.hasEnough() && timeshift.writing && waited < 8_000) {
                        delay(250)
                        waited += 250
                    }
                    if (_shift.value?.startedAt != st.startedAt) return@launch // went live meanwhile
                    val f = timeshift.file
                    if (f == null || !f.exists() || f.length() == 0L) {
                        val why = timeshift.lastError
                        showToast(if (why != null) "Couldn't buffer this channel ($why) – back to live" else "Nothing was buffered – back to live")
                        goLive()
                    } else {
                        if (timeshift.isPlaylist) player.playTimeshiftPlaylist(f)
                        else player.playTimeshift(f) { timeshift.writing }
                        _shift.value = st.copy(paused = false, onBuffer = true)
                    }
                }
            }
            else -> {
                player.exo.play()
                _shift.value = st.copy(paused = false)
            }
        }
        showBanner()
    }

    /** Drop the buffer and jump to what's on now. */
    fun goLive() {
        endShift()
        playCurrent()
        showBanner()
    }

    /** How far behind live the picture is. */
    fun behindLiveMs(): Long {
        val now = System.currentTimeMillis()
        val st = _shift.value
        val raw = when {
            st == null -> 0L
            st.archiveFrom != null -> now - (st.archiveFrom + player.exo.currentPosition)
            st.onBuffer -> (now - st.startedAt - player.exo.currentPosition)
            else -> now - st.startedAt
        }.coerceAtLeast(0)
        // While ◀◀ / ▶▶ presses are adding up, show where they'll land.
        return (raw + rewindPending).coerceAtLeast(0)
    }

    private fun endShift() {
        rewindJob?.cancel()
        rewindPending = 0
        _rewinding.value = false
        if (_shift.value == null && !timeshift.active) return
        timeshift.stop()
        _shift.value = null
    }

    private var shiftWatcher: Job? = null

    /**
     * Reaching the end of a buffer that's no longer growing (2-hour limit, stream lost) rejoins live.
     * In the provider's archive, the next part is opened until it has caught up with live.
     */
    private fun watchShift() {
        shiftWatcher?.cancel()
        shiftWatcher = viewModelScope.launch {
            while (_shift.value != null) {
                delay(1_000)
                val st = _shift.value ?: break
                if (!st.onBuffer || st.paused) continue
                val exo = player.exo
                val ended = exo.playbackState == androidx.media3.common.Player.STATE_ENDED
                // A dropped connection mid-archive stops the player with an error (it doesn't retry
                // on-demand streams by itself).
                val failed = exo.playbackState == androidx.media3.common.Player.STATE_IDLE && exo.playerError != null
                if (!ended && !failed) continue
                val ch = _current.value
                val from = st.archiveFrom
                if (from == null || ch == null) {
                    goLive()
                    continue
                }
                // Many providers (most Xtream servers) only send the archive up to the moment it was
                // asked for, so a part rewound a little ends after a few seconds. Ask for the next
                // part from where this one stopped and keep playing behind live – only rejoin live
                // when it has really caught up, or the archive keeps giving nothing.
                val reached = from + exo.currentPosition
                val behind = System.currentTimeMillis() - reached
                val played = reached - st.startedAt
                emptyParts = if (played < 4_000) emptyParts + 1 else 0
                when {
                    behind < ARCHIVE_CAUGHT_UP -> goLive()
                    emptyParts >= 3 -> {
                        showToast("The provider's archive stops here – back to live")
                        goLive()
                    }
                    else -> {
                        // A part that gave almost nothing: give the provider a moment to record more.
                        if (emptyParts > 0) delay(2_000L * emptyParts)
                        if (_shift.value?.startedAt == st.startedAt) openArchive(ch, reached, paused = false, quiet = true)
                    }
                }
            }
        }
    }

    /** Archive parts in a row that played next to nothing (the provider has nothing more yet). */
    private var emptyParts = 0

    // ---- Rewinding live TV through the provider's archive (catch-up) ------------------------

    /** True when [channel] (default: the one playing) can be rewound – the provider keeps an archive. */
    fun canRewind(channel: ChannelEntity? = _current.value): Boolean =
        channel != null && Catchup.isAvailable(channel.catchupType, channel.catchupSource, channel.catchupDays)

    private var rewindPending = 0L
    private var rewindJob: Job? = null
    private val _rewinding = MutableStateFlow(false)

    /** True while ◀◀ / ▶▶ presses are adding up (before the archive opens). */
    val rewinding: StateFlow<Boolean> = _rewinding.asStateFlow()

    /**
     * ◀◀ / ▶▶ on live TV: moves [deltaMs] through the provider's archive (negative = back).
     * Quick presses (or holding the key) add up, and the archive opens once they stop.
     */
    fun skipLive(deltaMs: Long) {
        val ch = _current.value ?: return
        if (!canRewind(ch)) {
            if (deltaMs < 0) showToast("This channel can't be rewound – it has no catch-up")
            return
        }
        if (deltaMs > 0 && _shift.value == null) return // already live
        rewindPending -= deltaMs
        _rewinding.value = true
        rewindJob?.cancel()
        rewindJob = viewModelScope.launch {
            delay(700)
            val behind = behindLiveMs().coerceAtMost(ch.catchupDays * 24 * HOUR - 5 * 60_000L)
            rewindPending = 0
            _rewinding.value = false
            playBehindLive(ch, behind)
        }
        showBanner()
    }

    private fun playBehindLive(ch: ChannelEntity, behind: Long) {
        if (behind < 20_000) {
            goLive()
            return
        }
        emptyParts = 0
        val st = _shift.value
        val from = System.currentTimeMillis() - behind
        val start = st?.archiveFrom
        if (st != null && start != null && from >= start && from < st.archiveTo - 5_000) {
            player.exo.seekTo(from - start) // inside the part already open: just seek
            return
        }
        openArchive(ch, from, paused = st?.paused == true)
    }

    /** Closer than this to live when an archive part ends: rejoin live instead of asking for more. */
    private val ARCHIVE_CAUGHT_UP = 8_000L

    /** How far past "now" a rewound archive part is asked for. */
    private val ARCHIVE_AHEAD = 3 * 60 * 60_000L

    /** Plays the channel from the provider's archive, starting at wall-clock time [from]. */
    private fun openArchive(ch: ChannelEntity, from: Long, paused: Boolean, quiet: Boolean = false) {
        // Archive links are per minute on most providers (Xtream): open at the minute, then seek.
        val start = from - from % 60_000
        // Ask for well past "now": the provider keeps recording, so the rewound picture keeps
        // playing behind live. (Asking only up to "now" gave a part a minute or two long when
        // rewound a little – it ended after a few seconds and jumped back to live.)
        val end = System.currentTimeMillis() + ARCHIVE_AHEAD
        val live = StreamSpecs.from(ch)
        val url = Catchup.buildUrl(ch.streamUrl, ch.catchupType, ch.catchupSource, start, end, openEnded = true)
        if (url == null) {
            showToast("Catch-up isn't available for this channel")
            goLive()
            return
        }
        if (timeshift.active) timeshift.stop()
        val archive = StreamSpecs.parse(url, live.headers, ch.drmType, ch.drmKey, null)
        player.playOnDemand(StreamSpec(archive.url, archive.headers, archive.drm, archive.mime), startAt = from - start)
        if (paused) player.exo.pause()
        _shift.value = LiveShift(
            paused = paused, buffered = true, startedAt = from, onBuffer = true,
            archiveFrom = start, archiveTo = end,
        )
        watchShift()
        // Carrying on into the next archive part happens without the info banner popping up.
        if (!quiet) showBanner()
    }

    // ---- Playback -------------------------------------------------------------------------

    /**
     * Runs [action] straight away, or after the PIN if [channel] is locked – for everything that
     * shows a channel other than tuning it (multi-view tiles, catch-up, recordings).
     */
    fun withChannelAccess(channel: ChannelEntity?, action: () -> Unit) {
        if (channel != null && isLocked(channel) && !unlocked) {
            requirePin("Enter your PIN to watch ${channel.name}", forChannel = true, action = action)
        } else {
            action()
        }
    }

    /** The channel a recording came from, if it's still in the lineup. */
    suspend fun channelOf(recording: RecordingEntity): ChannelEntity? =
        repo.allChannels().firstOrNull { it.id == recording.channelId }

    fun tune(channel: ChannelEntity) {
        if (isLocked(channel) && !unlocked) {
            requirePin("Enter your PIN to watch ${channel.name}", forChannel = true) { tune(channel) }
            return
        }
        if (ExternalChannel.isExternal(channel.streamUrl)) {
            tuneExternal(channel)
            return
        }
        if (_shift.value != null) {
            endShift()
            if (_current.value?.id == channel.id) {
                player.play(StreamSpecs.from(channel)) // same channel: straight back to live
                showBanner()
                return
            }
        }
        if (_current.value?.id != channel.id) {
            makeCurrent(channel)
            player.play(StreamSpecs.from(channel))
        } else if (!player.isLive) {
            player.play(StreamSpecs.from(channel))
        }
        showBanner()
    }

    // ---- Cablebox: remote keys from other apps (RemoteAccessibilityService) ---------------------

    private val _guideToken = MutableStateFlow(0)
    /** Goes up when the guide should open (GUIDE pressed in another app). */
    val guideToken: StateFlow<Int> = _guideToken.asStateFlow()

    /** A key pressed in YouTube TV, Spectrum… brought us forward: act once the lineup is loaded. */
    /** True once a remote key from another app has started or reached us (see [resume]). */
    private var remoteStart = false

    fun remote(command: String, value: Int): Job {
        remoteStart = true
        return remoteCommand(command, value)
    }

    private fun remoteCommand(command: String, value: Int) = viewModelScope.launch {
        if (command != RemoteAccessibilityService.CMD_GUIDE) allChannels.first { it.isNotEmpty() }
        when (command) {
            RemoteAccessibilityService.CMD_ZAP -> zap(value)
            RemoteAccessibilityService.CMD_NUMBER -> if (!tuneNumber(value)) showToast("No channel $value")
            RemoteAccessibilityService.CMD_LAST -> previousChannel()
            RemoteAccessibilityService.CMD_GUIDE -> _guideToken.value++
        }
    }

    /**
     * Spectrum tuned a typed number itself (pass-through). If it's one of its channels, just follow
     * along; anything else in our lineup (FAST, another app) we tune ourselves.
     */
    private fun followSpectrum(number: Int) {
        val ch = allChannels.value.firstOrNull { it.number == number } ?: return
        if (ExternalChannel.parse(ch.streamUrl)?.methodFor(provider()) is TuneMethod.SpectrumChannel) {
            if (_current.value?.id != ch.id) makeCurrent(ch)
        } else {
            getApplication<Application>().startActivity(
                android.content.Intent(getApplication(), io.github.axon07.channelbox.MainActivity::class.java)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            tune(ch)
        }
    }

    init {
        viewModelScope.launch { RemoteAccessibilityService.observedNumbers.collect { followSpectrum(it) } }
    }

    /** Makes [channel] the one on (LAST goes back to the old one) and saves it for next start. */
    private fun makeCurrent(channel: ChannelEntity) {
        previous = _current.value
        _current.value = channel
        val list = _filter.value
        viewModelScope.launch {
            c.settings.setLastChannel(channel)
            // Next start opens it in the same list (e.g. Favourites), so ▲/▼ go through that list.
            c.settings.setLastFilter(encodeFilter(list))
        }
    }

    /**
     * Cablebox: a paid channel another app tunes (YouTube TV deep link, Spectrum, MLB app). Our player
     * stops; current channel, LAST, the saved channel and the banner work as for any channel.
     */
    private fun tuneExternal(channel: ChannelEntity) {
        if (_shift.value != null) endShift()
        val provider = provider()
        val parsed = ExternalChannel.parse(channel.streamUrl)
        val rawMethod = parsed?.methodFor(provider)
        val method = rawMethod ?: if (provider == Provider.YOUTUBE_TV && parsed?.yttId != null) {
            TuneMethod.YouTubeTv(parsed.yttId)
        } else {
            null
        }
        val inlineActive = provider == Provider.SPECTRUM && settings.value?.spectrumMode == SpectrumMode.INLINE
        val inlineTarget = if (inlineActive) parsed?.resolveInlineTarget(provider) else null

        if (inlineActive) {
            if (inlineTarget == null && method !is TuneMethod.App) {
                showToast("${channel.name} isn't available inline yet - staying in the guide")
                _guideToken.value++
                return
            }
        } else if (method == null) {
            showToast("${channel.name} isn't available on ${provider.label}")
            _guideToken.value++
            return
        }

        if (_current.value?.id != channel.id) makeCurrent(channel)
        player.stop()
        showBanner()

        // CB-18 / A2277: Inline player route — plays Spectrum (webTmsId) or verified
        // YouTube TV (yttId) inside the shared GeckoView player, provider-transparent
        // to the viewer. Falls through to native app only when inline player isn't
        // installed and a native method exists.
        if (inlineTarget != null) {
            val surf = inlineSurfList.value
            val idx = surf.indexOf(inlineTarget).coerceAtLeast(0)
            val intent = android.content.Intent("io.github.trbutler.cablebox.INLINE_TUNE").apply {
                component = android.content.ComponentName(
                    "io.github.trbutler.cablebox.inline",
                    "io.github.trbutler.cablebox.inline.InlinePlayerActivity"
                )
                putExtra("provider", inlineTarget.provider.key)
                putExtra("provider_ref", inlineTarget.ref)
                if (inlineTarget.provider == InlineProvider.SPECTRUM) {
                    putExtra("tmsid", inlineTarget.tmsid)
                } else if (inlineTarget.provider == InlineProvider.YTT) {
                    putExtra("ytt_id", inlineTarget.ref)
                }
                putExtra("numbers", surf.numbers)
                putExtra("providers", surf.providers)
                putExtra("provider_refs", surf.refs)
                putExtra("tmsids", surf.tmsids)
                putExtra("names", surf.names)
                putExtra("index", idx)
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            try {
                getApplication<android.app.Application>().startActivity(intent)
                showToast("${channel.number} ${channel.name}")
                return
            } catch (e: Exception) {
                if (method == null) {
                    showToast("Inline player isn't installed")
                    _guideToken.value++
                    return
                }
                showToast("Inline player not installed - using ${ExternalChannel.appName(method)}")
            }
        }
        if (method == null) {
            showToast("${channel.name} isn't available on ${provider.label}")
            _guideToken.value++
            return
        }
        when (val result = externalTuner.launch(method)) {
            ExternalTuner.Result.Launched ->
                // CB-13: Spectrum opens on its own last channel; the key injector types the
                // number for it (digits only tune in fullscreen live, sent back to back).
                if (method is TuneMethod.SpectrumChannel) {
                    viewModelScope.launch {
                        // Digits only tune once Spectrum is in fullscreen live; give it time
                        // to get past its splash/home (the web remote learned the same lesson).
                        kotlinx.coroutines.delay(3000)
                        if (KeyInjector.get(getApplication()).tune(method.channel)) {
                            showToast("Spectrum: channel ${method.channel}")
                        } else {
                            showToast("Spectrum opened on its last channel - tuning needs setup (Settings)")
                        }
                    }
                }
            is ExternalTuner.Result.NotInstalled -> {
                showToast("${channel.name} needs ${ExternalChannel.appName(method)}, which isn't installed")
                _guideToken.value++
            }
            is ExternalTuner.Result.Failed -> {
                showToast("Couldn't open ${channel.name}: ${result.message}")
                _guideToken.value++
            }
        }
    }

    // ---- CB-13: ADB-loopback key injector (Spectrum tuning) --------------------------------

    fun injectorConnected(): Boolean = KeyInjector.get(getApplication()).isConnected()

    /** Connects the injector; the first time, adbd shows an Allow dialog on the TV to accept. */
    fun setupKeyInjector() = viewModelScope.launch {
        val injector = KeyInjector.get(getApplication())
        if (injector.connect()) {
            showToast("Spectrum tuning is set up")
        } else {
            showToast("Accept the Allow USB debugging prompt on the TV, then tap this again")
        }
    }

    /** Opens an installed app from the in-app apps list (cablebox). */
    fun launchAppPackage(packageName: String) {
        when (val result = externalTuner.launch(TuneMethod.App(packageName))) {
            ExternalTuner.Result.Launched -> Unit
            is ExternalTuner.Result.NotInstalled -> showToast("Couldn't open that app – it may have been removed")
            is ExternalTuner.Result.Failed -> showToast("Couldn't open that app: ${result.message}")
        }
    }

    fun showBanner() {
        _bannerToken.value++
    }

    /** Channel up/down within the current group, wrapping around. */
    fun zap(delta: Int) {
        val visible = visibleChannels.value
        val list = if (visible.any { it.id == _current.value?.id }) visible else allChannels.value
        if (list.isEmpty()) return
        val index = list.indexOfFirst { it.id == _current.value?.id }
        var next = if (index < 0) 0 else (index + delta).mod(list.size)
        // Skip locked channels while zapping.
        if (!unlocked) {
            var tries = 0
            while (isLocked(list[next]) && tries++ < list.size) next = (next + delta).mod(list.size)
        }
        tune(list[next])
    }

    fun tuneNumber(number: Int): Boolean {
        val ch = allChannels.value.firstOrNull { it.number == number } ?: return false
        tune(ch)
        return true
    }

    fun previousChannel() {
        val p = previous?.let { prev -> allChannels.value.firstOrNull { it.id == prev.id } }
        if (p == null) {
            showToast("No previous channel yet")
            return
        }
        tune(p)
    }

    /** A group from last time, applied once the groups are known (they come with the channel list). */
    private var pendingFilter: ChannelFilter? = null

    private fun encodeFilter(f: ChannelFilter): String = when (f) {
        ChannelFilter.All -> "all"
        ChannelFilter.Favorites -> "fav"
        is ChannelFilter.Source -> "src\u0001${f.id}\u0001${f.name}"
        is ChannelFilter.Group -> "grp\u0001${f.playlistId.orEmpty()}\u0001${f.name}"
    }

    private fun decodeFilter(code: String?): ChannelFilter? {
        code ?: return null
        val p = code.split('\u0001')
        return when (p[0]) {
            "all" -> ChannelFilter.All
            "fav" -> ChannelFilter.Favorites
            "src" -> if (p.size == 3) ChannelFilter.Source(p[1], p[2]) else null
            "grp" -> if (p.size == 3) ChannelFilter.Group(p[2], p[1].ifEmpty { null }) else null
            else -> null
        }
    }

    /** Opens the channel list the last channel was played from (Favourites, a group…). */
    private suspend fun restoreFilter() {
        val f = decodeFilter(c.settings.lastFilter()) ?: return
        when (f) {
            ChannelFilter.All, ChannelFilter.Favorites -> _filter.value = f
            else -> if (f in filters.value) _filter.value = f else pendingFilter = f
        }
    }

    /** Plays the channel saved last time, without waiting for anything else. */
    private suspend fun startLastChannel(s: AppSettings) {
        if (_current.value != null) return
        val saved = c.settings.lastChannel() ?: return
        // Its playlist must still be there and on.
        if (saved.playlistId != null && s.playlists.none { it.id == saved.playlistId && it.enabled }) return
        // With a PIN set, never start on a locked channel (no PIN prompt for whoever turns the TV on).
        if (s.pinHash != null) {
            val ov = repo.overrides.first().associateBy { it.id }
            val locked = ov[channelKey(saved.id)]?.locked == true || ov[groupKey(originalGroup(saved.groupTitle))]?.locked == true
            if (locked) return
        }
        // CB-18 beta: tune the fresh lineup entity, not the saved snapshot - the
        // snapshot's stream URL predates web tuning ids, which forced the native app.
        val fresh = repo.findChannel(saved.id, saved.name, saved.playlistId) ?: saved
        resume(fresh)
    }

    suspend fun ensurePlaying() {
        if (_current.value != null) return
        val s = c.settings.current()
        // The last channel, looked up directly – by id, or by name when the provider's links changed.
        val saved = c.settings.lastChannel()
        val lastId = s.lastChannelId
        if (lastId != null) {
            val ch = repo.findChannel(lastId, saved?.name, saved?.playlistId)
            if (ch != null && (unlocked || !isLocked(ch))) {
                resume(ch)
                return
            }
        }
        val list = repo.allChannels()
        if (list.isEmpty()) return
        val last = lastId
        // Starting up: never open on a locked channel (no PIN prompt for whoever turns the TV on).
        val usable = if (unlocked) list else list.filter { !isLocked(it) }.ifEmpty { list }
        resume(usable.firstOrNull { it.id == last } ?: usable.first())
    }

    /**
     * Start-up tuning of the last channel. Cablebox: when a remote key from another app started us
     * (GUIDE, a number…), don't reopen the paid channel's app over it – just remember it as current.
     */
    private fun resume(channel: ChannelEntity) {
        if (remoteStart && ExternalChannel.isExternal(channel.streamUrl)) {
            if (_current.value == null) _current.value = channel
        } else {
            tune(channel)
        }
    }

    /**
     * Bumped when the guide should open instead of full-screen TV: coming back with an
     * external channel on (our player is empty, so there is no picture), or an external
     * tune failed (staying on the player would show the same empty screen).
     */
    fun onForeground() {
        // Cablebox: another app is tuning the current channel, so there's nothing of ours to resume.
        // The player is empty, so the guide opens instead of the black full-screen PlayerView.
        if (ExternalChannel.isExternal(_current.value?.streamUrl)) {
            _guideToken.value++
            return
        }
        // Live TV paused (not yet playing the buffer): stay paused – restarting the live stream here
        // would play live behind the pause and use a second connection.
        val st = _shift.value
        if (st != null && !st.onBuffer) return
        if (!(libraryOpen && player.isLive)) player.resume()
    }
    fun onBackground() = player.stop()

    override fun onCleared() {
        player.release()
    }

    // ---- Lists, guide, favourites ---------------------------------------------------------

    fun setFilter(filter: ChannelFilter) {
        pendingFilter = null
        _filter.value = filter
    }

    fun cycleFilter(delta: Int) {
        val list = filters.value
        val index = list.indexOf(_filter.value).coerceAtLeast(0)
        pendingFilter = null
        _filter.value = list[(index + delta).mod(list.size)]
    }

    fun toggleFavorite(channel: ChannelEntity) {
        val fav = channel.id !in favorites.value
        viewModelScope.launch { repo.setFavorite(channel.id, fav) }
    }

    fun setGuideStart(time: Long) {
        _guideStart.value = roundDown(time)
    }

    // ---- Settings -------------------------------------------------------------------------

    /** The reload in progress. A newer change cancels it rather than queueing behind it. */
    private var reloadJob: kotlinx.coroutines.Job? = null

    /** Saves the Jellyfin settings and reloads, so the library appears (or goes) straight away. */
    fun saveJellyfin(j: io.github.axon07.channelbox.data.JellyfinSettings) = reload { c.settings.saveJellyfin(j) }

    /** Signs in to check the details; returns an error message or null if it works. */
    suspend fun testJellyfin(j: io.github.axon07.channelbox.data.JellyfinSettings): String? = try {
        io.github.axon07.channelbox.data.JellyfinClient(c.http, j).signIn()
        null
    } catch (e: Exception) {
        e.message ?: e.javaClass.simpleName
    }

    /** [only]: reload just that playlist (added or edited); the others stay as they are. */
    private fun reload(only: String? = null, change: suspend () -> Unit) {
        reloadJob?.cancel()
        reloadJob = viewModelScope.launch {
            change()
            reloadAfterSourceChange(only)
        }
    }

    val playlistErrors: StateFlow<Map<String, String>> get() = repo.playlistErrors

    fun refreshNow() = reload { }

    fun savePlaylist(p: Playlist) = reload(only = p.id) { c.settings.savePlaylist(p) }

    fun removePlaylist(id: String) = reload {
        // Finish the clean-up even if another change (e.g. adding a playlist) starts a new reload.
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
            c.settings.removePlaylist(id)
            repo.forgetPlaylist(id)
        }
    }

    /** Throws away every saved channel, movie & show and guide entry, then loads the playlists fresh. */
    fun clearSavedData() = reload {
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { repo.clearSavedData() }
    }

    fun setPlaylistEnabled(id: String, on: Boolean) = reload(only = if (on) id else null) { c.settings.setPlaylistEnabled(id, on) }

    fun movePlaylist(id: String, delta: Int) = reload { c.settings.movePlaylist(id, delta) }

    private suspend fun reloadAfterSourceChange(only: String? = null) {
        // Runs once the channels are saved – the guide may still be loading.
        val channelsReady: suspend () -> Unit = {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                val ids = repo.allChannels().map { it.id }.toSet()
                // Keep watching the same channel if it's still there (e.g. after adding a second playlist).
                if (_current.value?.id !in ids) {
                    if (_current.value != null) player.stop()
                    _current.value = null
                    previous = null
                }
                if (_filter.value != ChannelFilter.All && _filter.value !in filters.value) _filter.value = ChannelFilter.All
                ensurePlaying()
            }
        }
        if (repo.refresh(channelsReady, forceVod = true, only = only)) ensurePlaying()
    }

    fun setStartOnBoot(on: Boolean) = viewModelScope.launch { c.settings.setStartOnBoot(on) }
    fun setStartOnWake(on: Boolean) = viewModelScope.launch { c.settings.setStartOnWake(on) }
    fun setPlayLastOnStart(on: Boolean) = viewModelScope.launch { c.settings.setPlayLastOnStart(on) }
    fun setShowChannelNumbers(on: Boolean) = viewModelScope.launch { c.settings.setShowChannelNumbers(on) }
    fun setCollapsePlaylists(on: Boolean) = viewModelScope.launch {
        _expanded.value = emptySet() // start again from the new default
        c.settings.setCollapsePlaylists(on)
    }

    // ---- Backup & restore -------------------------------------------------------------------

    fun backupFileName() = c.backup.suggestedName()

    fun backupTo(uri: android.net.Uri) = viewModelScope.launch {
        runCatching { c.backup.writeTo(uri, c.backup.create()) }
            .onSuccess { showToast("Backup saved") }
            .onFailure { showToast("Backup failed: ${it.message}") }
    }

    /** No file picker on this box: save to the Download folder instead. */
    fun backupToDownloads() = viewModelScope.launch {
        runCatching { c.backup.saveToDownloads(c.backup.create()) }
            .onSuccess { showToast("Backup saved to $it") }
            .onFailure { showToast("Backup failed: ${it.message}") }
    }

    fun restoreFrom(uri: android.net.Uri) = viewModelScope.launch {
        runCatching { c.backup.restore(c.backup.readFrom(uri)) }
            .onSuccess { afterRestore() }
            .onFailure { showToast("Couldn't restore: ${it.message}") }
    }

    /** No file picker on this box: restore the newest backup in the Download folder. */
    fun restoreLatest() = viewModelScope.launch {
        val text = runCatching { c.backup.readLatestFromDownloads() }.getOrNull()
        if (text == null) {
            showToast("No backup found in the Download folder")
            return@launch
        }
        runCatching { c.backup.restore(text) }
            .onSuccess { afterRestore() }
            .onFailure { showToast("Couldn't restore: ${it.message}") }
    }

    private fun afterRestore() {
        showToast("Backup restored – reloading channels")
        viewModelScope.launch {
            val code = c.settings.current().language
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { I18n.load(getApplication(), code) }
        }
        reload { }
    }
    fun setInvertChannelKeys(on: Boolean) = viewModelScope.launch { c.settings.setInvertChannelKeys(on) }
    fun setCaptionsByDefault(on: Boolean) = viewModelScope.launch { c.settings.setCaptionsByDefault(on) }
    fun setProvider(provider: Provider) = viewModelScope.launch { c.settings.setProvider(provider) }

    fun setSpectrumMode(mode: SpectrumMode) =
        viewModelScope.launch {
            c.settings.setSpectrumMode(mode)
            if (mode == SpectrumMode.INLINE && provider() == Provider.SPECTRUM) {
                val target = ExternalChannel.parse(_current.value?.streamUrl)?.resolveInlineTarget(Provider.SPECTRUM)
                io.github.axon07.channelbox.MainActivity.prewarmInline(getApplication(), target)
            }
        }
    fun remoteHandlerOn(): Boolean = RemoteAccessibilityService.isEnabled(getApplication())
    fun openRemoteHandlerSettings() = RemoteAccessibilityService.openSettings(getApplication())

    /** Switches the app's language straight away. */
    fun setLanguage(code: String) = viewModelScope.launch {
        c.settings.setLanguage(code)
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { I18n.load(getApplication(), code) }
    }
    fun setBackAction(action: BackAction) = viewModelScope.launch { c.settings.setBackAction(action) }

    fun setRefreshHours(hours: Int) = viewModelScope.launch {
        c.settings.setRefreshMinutes(0)
        c.settings.setRefreshHours(hours)
        RefreshWorker.schedule(getApplication<Application>(), hours * 60, c.settings.current().guideRefreshHours)
    }

    /** "Custom" reload interval in minutes (e.g. a playlist whose links expire every 39 minutes). */
    fun setRefreshMinutes(minutes: Int) = viewModelScope.launch {
        c.settings.setRefreshMinutes(minutes)
        RefreshWorker.schedule(getApplication<Application>(), c.settings.current().reloadEveryMinutes, c.settings.current().guideRefreshHours)
        startQuickReloads()
    }

    private var quickReloads: Job? = null

    /**
     * Custom intervals shorter than Android's 15-minute minimum for background work: the app
     * reloads the channel list itself while it's open.
     */
    private fun startQuickReloads() {
        quickReloads?.cancel()
        quickReloads = viewModelScope.launch {
            while (true) {
                val s = c.settings.current()
                val every = s.reloadEveryMinutes
                if (s.refreshMinutes <= 0 || every <= 0 || every >= 15) break
                val wait = s.lastRefresh + every * 60_000L - System.currentTimeMillis()
                if (wait > 0) delay(wait)
                if (c.settings.current().refreshMinutes != s.refreshMinutes) continue
                if (refreshState.value !is RefreshState.Running) {
                    repo.refresh(quick = true)
                    if (c.settings.current().lastRefresh < System.currentTimeMillis() - 30_000) delay(60_000) // failed: don't hammer
                }
            }
        }
    }

    /** Steps through 6 h → 12 h → 24 h → 48 h → off. */
    fun cycleRefreshHours(currentHours: Int) = viewModelScope.launch {
        val index = REFRESH_CHOICES.indexOf(currentHours)
        val next = REFRESH_CHOICES[(index + 1).mod(REFRESH_CHOICES.size)]
        c.settings.setRefreshHours(next)
        c.settings.setRefreshMinutes(0)
        RefreshWorker.schedule(getApplication<Application>(), next * 60, c.settings.current().guideRefreshHours)
    }

    companion object {
        const val SECTION_ALL = "\u0000all"
        fun channelKey(id: String) = "ch:$id"
        fun groupKey(name: String) = "grp:$name"
        fun vodKey(kind: String, category: String) = "vod:$kind:$category"
        private fun hashPin(pin: String): String =
            java.security.MessageDigest.getInstance("SHA-256").digest("channelbox-pin:$pin".toByteArray())
                .joinToString("") { "%02x".format(it) }
        /** How long locked things stay open after the right PIN. */
        const val UNLOCK_MS = 2 * HOUR

        private fun playlistOf(ch: ChannelEntity): String =
            ch.playlistId ?: io.github.axon07.channelbox.data.SettingsStore.LEGACY_ID
        fun roundDown(time: Long) = time - time.mod(GUIDE_STEP)
        fun recordingKey(channelId: String, programStart: Long) = "$channelId@$programStart"
    }
}
