package com.simohypers.limusic.data.listentogether

import com.simohypers.limusic.data.db.datasource.LocalDataSource
import com.simohypers.limusic.data.repository.LibrarySync
import com.simohypers.limusic.domain.data.entities.LocalPlaylistEntity
import com.simohypers.limusic.domain.data.entities.SearchHistory
import com.simohypers.limusic.domain.extension.epochMillisToLocalDateTime
import com.simohypers.limusic.domain.manager.DataStoreManager
import com.simohypers.limusic.listentogether.DeviceLinkSession
import com.simohypers.limusic.listentogether.LinkConnection
import com.simohypers.limusic.listentogether.LinkEvent
import com.simohypers.limusic.logger.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/**
 * What linked devices share besides playback: listening history both ways, recent searches, and the
 * look for devices that match it. It rides the link's `remote` messages addressed to one device
 * (`sync_*` actions); the server passes them on unread and keeps nothing, so two devices share while
 * both are connected.
 *
 * A device that sees another come online sends it `sync_hello` (with `reply`), and the other answers
 * with its own; each hello says what its sender shares with the recipient and the newest play it
 * already has from it. History and searches move only when both devices said yes to each other,
 * the look only when both have Match switched on. Each device sends only its own plays.
 */
@OptIn(ExperimentalTime::class, FlowPreview::class)
internal class LinkSync(
    private val session: DeviceLinkSession,
    private val dataStore: DataStoreManager,
    private val local: LocalDataSource,
    private val librarySync: LibrarySync,
    private val scope: CoroutineScope,
) {
    @Serializable
    private data class Peer(
        /** Null until the user answered "share with this device?". */
        val share: Boolean? = null,
        /** Null until the user toggled "Sync library" for this device. */
        val library: Boolean? = null,
        /** The newest play (unix secs) received from this device. */
        @SerialName("plays_since") val playsSince: Long = 0,
    )

    /** What an online device said in its last hello. */
    private data class Heard(
        val history: Boolean,
        val searches: Boolean,
        val theme: Boolean,
        val library: Boolean,
    )

    private val peers: StateFlow<Map<String, Peer>> =
        dataStore
            .getString(KEY_PEERS)
            .map(::parsePeers)
            .stateIn(scope, SharingStarted.Eagerly, emptyMap())
    private val peersLock = Mutex()

    /** Answered devices: true shares history and searches with them. */
    val shares: StateFlow<Map<String, Boolean>> =
        peers
            .map { all -> all.mapNotNull { (id, p) -> p.share?.let { id to it } }.toMap() }
            .stateIn(scope, SharingStarted.Eagerly, emptyMap())

    /** Answered devices: true syncs library (albums, artists, playlists, local playlists) with them. */
    val libraryShares: StateFlow<Map<String, Boolean>> =
        peers
            .map { all -> all.mapNotNull { (id, p) -> p.library?.let { id to it } }.toMap() }
            .stateIn(scope, SharingStarted.Eagerly, emptyMap())

    private val _prompt = MutableStateFlow<String?>(null)

    /** A device that speaks sync and hasn't been answered yet, by id. */
    val prompt: StateFlow<String?> = _prompt.asStateFlow()

    val matchTheme: StateFlow<Boolean> =
        dataStore.getString(KEY_MATCH_THEME).map { it == TRUE }.stateIn(scope, SharingStarted.Eagerly, false)

    private val heard = MutableStateFlow<Map<String, Heard>>(emptyMap())

    /** Each device's own answer, from its last hello: true when it shares with this phone. */
    val theirShares: StateFlow<Map<String, Boolean>> =
        heard.map { all -> all.mapValues { it.value.history } }.stateIn(scope, SharingStarted.Eagerly, emptyMap())

    /** Each device's own library-sync answer, from its last hello. */
    val theirLibraryShares: StateFlow<Map<String, Boolean>> =
        heard.map { all -> all.mapValues { it.value.library } }.stateIn(scope, SharingStarted.Eagerly, emptyMap())

    private val libraryLock = Mutex()
    private val playlistChunks = mutableMapOf<Triple<String, String, Long>, PlaylistChunkBuffer>()
    private val pendingPushItems = mutableSetOf<String>()
    private val pendingPushRemoved = mutableSetOf<String>()
    private val pendingPushPlaylists = mutableSetOf<String>()
    private val libraryPushSignal = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    private data class LibraryReconcileDelta(
        val ledger: LibraryLedger,
        val changedItems: Set<String>,
        val changedRemoved: Set<String>,
        val changedPlaylists: Set<String>,
    ) {
        val changed: Boolean get() = changedItems.isNotEmpty() || changedRemoved.isNotEmpty() || changedPlaylists.isNotEmpty()
    }

    /** Per device, the newest own play sent to it; the next push starts there. */
    private val sentUpTo = mutableMapOf<String, Long>()

    /** The look this class wrote last, so its own write isn't taken for a change by the user. */
    private var appliedTheme: String? = null

    fun start() {
        scope.launch {
            session.events.collect { e ->
                when (e) {
                    is LinkEvent.PeerOnline -> hello(e.id, reply = true)
                    is LinkEvent.PeerOffline -> libraryLock.withLock { playlistChunks.keys.removeAll { it.first == e.id } }
                    is LinkEvent.Sync -> runCatching { onSync(e.from, e.action) }.onFailure { Logger.e(TAG, "sync from ${e.from}: ${it.message}") }
                    // Back in the room: the others say hello again and say what they share.
                    LinkEvent.Joined, LinkEvent.Kicked -> {
                        heard.value = emptyMap()
                        sentUpTo.clear()
                        libraryLock.withLock { playlistChunks.clear() }
                    }
                    else -> Unit
                }
            }
        }
        // A new play of ours was counted: the one before it is final now, so both go out.
        scope.launch { local.ownListenCount().distinctUntilChanged().drop(1).collect { pushPlays() } }
        scope.launch {
            combine(local.searchHistoryFlow(), dataStore.getString(KEY_SEARCHES)) { rows, tombs -> rows to tombs }
                .distinctUntilChanged()
                .drop(1)
                .debounce(500)
                .collect { forEachSharing({ it.searches }) { sendSearches(it) } }
        }
        scope.launch {
            dataStore.getString(KEY_APPEARANCE).distinctUntilChanged().drop(1).collect { raw ->
                if (raw == appliedTheme) {
                    // Only that one write: the user picking the same look again later is a change.
                    appliedTheme = null
                    return@collect
                }
                dataStore.putString(KEY_THEME_AT, stampAfter(nowMs(), themeAt()).toString())
                // To every device that follows this one's look, whatever this one's own switch says.
                forEachOnline({ it.theme }) { sendTheme(it) }
            }
        }
        scope.launch {
            // The stored value, not the StateFlow: its placeholder false would read as a switch.
            dataStore.getString(KEY_MATCH_THEME).map { it == TRUE }.distinctUntilChanged().drop(1).collect { on ->
                // Switched on: the other device's look wins, even one never changed there (stamp 0).
                if (on) dataStore.putString(KEY_THEME_AT, "-1")
                online().forEach { hello(it, reply = on) }
            }
        }
        scope.launch {
            // Seed once at startup so pre-existing items carry epoch timestamps before any offline removal.
            libraryLock.withLock { reconcileLibrary(nowMs()) }
        }
        scope.launch {
            // Reconcile immediately on Room changes so offline mutation timestamps are accurate
            // even if the app closes within 500 ms; only the network broadcast is debounced.
            merge(
                local.likedAlbumIdsFlow().distinctUntilChanged().drop(1),
                local.followedArtistIdsFlow().distinctUntilChanged().drop(1),
                local.likedPlaylistIdsFlow().distinctUntilChanged().drop(1),
                local.localPlaylistsSyncFlow().distinctUntilChanged().drop(1),
                local.localPlaylistPairsSyncFlow().distinctUntilChanged().drop(1),
                librarySync.keys().distinctUntilChanged().drop(1),
            ).collect {
                reconcileAndQueueLibrary()
            }
        }
        scope.launch {
            libraryPushSignal.debounce(500).collect {
                flushPendingLibraryPush()
            }
        }
    }

    /** The answer to "share with this device?", from the prompt or its switch on Devices. */
    fun setSharing(
        deviceId: String,
        on: Boolean,
    ) {
        if (_prompt.value == deviceId) _prompt.value = null
        scope.launch {
            update(deviceId) { it.copy(share = on) }
            // Another device may have said hello while this one was being asked about.
            if (_prompt.value == null) {
                val all = peersNow()
                _prompt.value = heard.value.keys.firstOrNull { it in online() && all[it]?.share == null }
            }
            if (deviceId in online()) hello(deviceId, reply = on)
        }
    }

    /** Toggle optional library synchronisation for one linked device pair. */
    fun setLibrarySharing(
        deviceId: String,
        on: Boolean,
    ) {
        scope.launch {
            update(deviceId) { it.copy(library = on) }
            if (deviceId in online()) hello(deviceId, reply = on)
        }
    }

    fun setMatchTheme(on: Boolean) {
        scope.launch { dataStore.putString(KEY_MATCH_THEME, if (on) TRUE else FALSE) }
    }

    private suspend fun hello(
        to: String,
        reply: Boolean,
    ) {
        val p = peersNow()[to]
        session.syncNow(
            to,
            buildJsonObject {
                put("kind", "sync_hello")
                put("v", 1)
                put("reply", reply)
                put("history", p?.share == true)
                put("searches", p?.share == true)
                put("library", p?.library == true)
                put("theme", matchNow())
                put("plays_since", p?.playsSince ?: 0L)
            },
        )
    }

    private suspend fun onSync(
        from: String,
        a: JsonObject,
    ) {
        val known = peersNow()[from]
        val sharing = known?.share == true
        val sharingLibrary = known?.library == true
        when (a.str("kind")) {
            "sync_hello" -> {
                val h = Heard(a.bool("history"), a.bool("searches"), a.bool("theme"), a.bool("library"))
                heard.value += from to h
                if (known?.share == null && _prompt.value == null) _prompt.value = from
                if (a.bool("reply")) hello(from, reply = false)
                if (sharing && h.history) sendPlays(from, a.long("plays_since"))
                if (sharing && h.searches) sendSearches(from)
                if (sharingLibrary && h.library) sendLibrary(from)
                if (h.theme) sendTheme(from)
            }
            "sync_pull" -> if (sharing && heard.value[from]?.history == true) sendPlays(from, a.long("plays_since"))
            "sync_plays" -> if (sharing) receivePlays(from, a)
            "sync_searches" -> if (sharing) receiveSearches(a)
            "sync_library_items" -> if (sharingLibrary) receiveLibraryItems(from, a)
            "sync_library_playlist" -> if (sharingLibrary) receiveLibraryPlaylist(from, a)
            "sync_theme" -> if (matchNow()) receiveTheme(a)
        }
    }

    // ---- Plays ----

    private suspend fun sendPlays(
        to: String,
        since: Long,
    ) {
        val rows = local.getOwnListensSince(since, PAGE)
        sentUpTo[to] = rows.lastOrNull()?.playedAt ?: since
        if (rows.isEmpty()) return
        session.syncNow(
            to,
            buildJsonObject {
                put("kind", "sync_plays")
                put("more", rows.size == PAGE)
                put("plays", JsonArray(rows.map { it.toWire() }))
            },
        )
    }

    private suspend fun pushPlays() {
        forEachSharing({ it.history }) { id -> sentUpTo[id]?.let { sendPlays(id, it) } }
    }

    private suspend fun receivePlays(
        from: String,
        a: JsonObject,
    ) {
        val plays = (a["plays"] as? JsonArray).orEmpty().mapNotNull { it.toPlay() }
        if (plays.isEmpty()) return
        // IGNORE plus the usual repair: a song this phone knows keeps its row.
        local.insertSongs(plays.map { it.second })
        local.saveListens(from, plays.map { it.first })
        val newest = plays.maxOf { it.first.playedAt }
        val before = update(from) { it.copy(playsSince = maxOf(it.playsSince, newest)) }
        // Only a page that moved the cursor asks for the next, so a repeat page (two hellos
        // crossing, a switch flipped twice) ends its chain instead of paging the history again.
        if (a.bool("more") && newest > before.playsSince) {
            session.syncNow(
                from,
                buildJsonObject {
                    put("kind", "sync_pull")
                    put("plays_since", newest)
                },
            )
        }
    }

    // ---- Searches ----

    private suspend fun searchState(): SearchState {
        val tombs = dataStore.getString(KEY_SEARCHES).first().let(::parseTombs)
        val items = local.getSearchHistory().map { SearchMark(it.query, it.at) }.sortedByDescending { it.at }.take(MAX_SEARCHES)
        return tombs.copy(items = items)
    }

    private suspend fun sendSearches(to: String) {
        val s = searchState()
        val body = json.encodeToJsonElement(SearchState.serializer(), s) as JsonObject
        session.syncNow(to, JsonObject(mapOf("kind" to JsonPrimitive("sync_searches")) + body))
    }

    private suspend fun receiveSearches(a: JsonObject) {
        val theirs = runCatching { json.decodeFromJsonElement(SearchState.serializer(), a) }.getOrNull() ?: return
        val mine = searchState()
        val merged = mine.merge(theirs)
        // Written only where something changed, so the echo back to the sender stops there.
        val keep = merged.items.toSet()
        mine.items.filter { it !in keep }.forEach { local.deleteSearchQuery(it.q) }
        (merged.items - mine.items.toSet()).forEach { local.insertSearchHistory(SearchHistory(query = it.q, at = it.at)) }
        val tombs = merged.copy(items = emptyList())
        if (tombs != mine.copy(items = emptyList())) {
            // Merged into what is stored now, not the snapshot above: a removal made meanwhile stays.
            val now = parseTombs(dataStore.getString(KEY_SEARCHES).first()).merge(tombs)
            dataStore.putString(KEY_SEARCHES, json.encodeToString(SearchState.serializer(), now))
        }
    }

    // ---- Library ----

    private suspend fun loadLibraryLedger(): LibraryLedger =
        dataStore
            .getString(KEY_LIBRARY)
            .first()
            ?.let { runCatching { json.decodeFromString(LibraryLedger.serializer(), it) }.getOrNull() }
            ?: LibraryLedger()

    private suspend fun saveLibraryLedger(ledger: LibraryLedger) {
        dataStore.putString(KEY_LIBRARY, json.encodeToString(LibraryLedger.serializer(), ledger))
    }

    private suspend fun reconcileLibrary(now: Long): LibraryReconcileDelta {
        val ledger = loadLibraryLedger()
        val unsyncedKeys = librarySync.currentKeys()
        val playlists = ledger.playlists.toMutableMap()
        val changedPlaylists = mutableSetOf<String>()
        var ledgerOnlyChanged = false

        val presentKeys = mutableSetOf<String>()
        for (alb in local.getAllLikedAlbums()) {
            val canon = canonicalLibraryId("album", alb.browseId)
            if (!isValidLibraryId(canon)) continue
            val key = libraryItemKey("album", alb.browseId)
            if (shouldIncludeInDeviceLibrary(key, unsyncedKeys, ledger.items)) presentKeys += key
        }
        for (art in local.getAllFollowedArtists()) {
            val canon = canonicalLibraryId("artist", art.channelId)
            if (!isValidLibraryId(canon)) continue
            val key = libraryItemKey("artist", art.channelId)
            if (shouldIncludeInDeviceLibrary(key, unsyncedKeys, ledger.items)) presentKeys += key
        }
        for (pl in local.getAllLikedPlaylists()) {
            if (!isSyncablePlaylistId(pl.id)) continue
            val canon = canonicalLibraryId("playlist", pl.id)
            if (!isValidLibraryId(canon)) continue
            val key = libraryItemKey("playlist", pl.id)
            if (shouldIncludeInDeviceLibrary(key, unsyncedKeys, ledger.items)) presentKeys += key
        }
        val savedRes = reconcileSavedLedger(presentKeys, ledger.items, ledger.removed, now)

        val localPlaylists = local.getAllUnsyncedLocalPlaylists()
        val byLocal = playlists.entries.mapNotNull { (sid, meta) -> meta.localId?.let { it to sid } }.toMap()
        val seenSyncIds = mutableSetOf<String>()
        for (lp in localPlaylists) {
            val pairs = local.getAllPlaylistPairSongByPosition(lp.id)
            val ids = pairs.map { it.songId }.filter { isValidLibraryId(it) && it.length <= 64 }
            val existingSid = byLocal[lp.id]
            if (existingSid != null) {
                seenSyncIds += existingSid
                val meta = playlists[existingSid] ?: continue
                val hash = libraryPlaylistHash(lp.title, meta.description, ids)
                if (meta.hash != hash) {
                    val prev = maxOf(meta.updatedAtMs, meta.deletedAtMs)
                    playlists[existingSid] = meta.copy(updatedAtMs = maxOf(now, prev + 1L, 1L), deletedAtMs = 0L, hash = hash)
                    changedPlaylists += existingSid
                }
            } else {
                val sid = newSyncUuid()
                seenSyncIds += sid
                val ts = now.coerceAtLeast(1L)
                val hash = libraryPlaylistHash(lp.title, "", ids)
                playlists[sid] = LibraryPlaylistMeta(localId = lp.id, updatedAtMs = ts, deletedAtMs = 0L, hash = hash)
                changedPlaylists += sid
            }
        }
        for ((sid, meta) in playlists.toMap()) {
            if (meta.localId != null && sid !in seenSyncIds) {
                if (local.getLocalPlaylist(meta.localId) != null) {
                    // Moved to YouTube Music (youtubePlaylistId != null): untrack locally
                    // without emitting a delete tombstone that would wipe Desktop's copy.
                    playlists.remove(sid)
                    ledgerOnlyChanged = true
                } else {
                    val prev = maxOf(meta.updatedAtMs, meta.deletedAtMs)
                    playlists[sid] = meta.copy(localId = null, deletedAtMs = maxOf(now, prev + 1L, 1L), hash = "", description = "")
                    changedPlaylists += sid
                }
            }
        }

        val updated = LibraryLedger(items = savedRes.items, removed = savedRes.removed, playlists = playlists)
        val delta =
            LibraryReconcileDelta(
                ledger = updated,
                changedItems = savedRes.changedItems,
                changedRemoved = savedRes.changedRemoved,
                changedPlaylists = changedPlaylists,
            )
        if (delta.changed || ledgerOnlyChanged) saveLibraryLedger(updated)
        return delta
    }

    private suspend fun buildLibraryItemMsgs(
        ledger: LibraryLedger,
        onlyItems: Set<String>? = null,
        onlyRemoved: Set<String>? = null,
    ): List<JsonObject> {
        val unsyncedKeys = librarySync.currentKeys()
        val wireItems = mutableListOf<WireLibraryItem>()
        for (alb in local.getAllLikedAlbums()) {
            val canon = canonicalLibraryId("album", alb.browseId)
            if (!isValidLibraryId(canon)) continue
            val key = libraryItemKey("album", alb.browseId)
            if (!shouldIncludeInDeviceLibrary(key, unsyncedKeys, ledger.items)) continue
            if (onlyItems != null && key !in onlyItems) continue
            wireItems +=
                WireLibraryItem(
                    kind = "album",
                    id = canon,
                    title = alb.title,
                    subtitle = alb.artistName?.joinToString(", ")?.takeIf { it.isNotBlank() },
                    thumbnail = alb.thumbnails,
                    atMs = ledger.items[key] ?: nowMs().coerceAtLeast(1L),
                )
        }
        for (art in local.getAllFollowedArtists()) {
            val canon = canonicalLibraryId("artist", art.channelId)
            if (!isValidLibraryId(canon)) continue
            val key = libraryItemKey("artist", art.channelId)
            if (!shouldIncludeInDeviceLibrary(key, unsyncedKeys, ledger.items)) continue
            if (onlyItems != null && key !in onlyItems) continue
            wireItems +=
                WireLibraryItem(
                    kind = "artist",
                    id = canon,
                    title = art.name,
                    subtitle = null,
                    thumbnail = art.thumbnails,
                    atMs = ledger.items[key] ?: nowMs().coerceAtLeast(1L),
                )
        }
        for (pl in local.getAllLikedPlaylists()) {
            if (!isSyncablePlaylistId(pl.id)) continue
            val canon = canonicalLibraryId("playlist", pl.id)
            if (!isValidLibraryId(canon)) continue
            val key = libraryItemKey("playlist", pl.id)
            if (!shouldIncludeInDeviceLibrary(key, unsyncedKeys, ledger.items)) continue
            if (onlyItems != null && key !in onlyItems) continue
            wireItems +=
                WireLibraryItem(
                    kind = "playlist",
                    id = canon,
                    title = pl.title,
                    subtitle = pl.author?.takeIf { it.isNotBlank() },
                    thumbnail = pl.thumbnails.takeIf { it.isNotBlank() },
                    atMs = ledger.items[key] ?: nowMs().coerceAtLeast(1L),
                )
        }
        val wireRemoved =
            ledger.removed.entries.mapNotNull { (key, atMs) ->
                if (onlyRemoved != null && key !in onlyRemoved) return@mapNotNull null
                val idx = key.indexOf(':')
                if (idx <= 0) return@mapNotNull null
                val kind = key.substring(0, idx)
                val id = key.substring(idx + 1)
                if (!isSavableKind(kind) || !isValidLibraryId(id)) return@mapNotNull null
                WireLibraryRemoved(kind = kind, id = id, atMs = atMs)
            }
        return buildLibraryItemMessages(wireItems, wireRemoved)
    }

    private suspend fun buildLibraryPlaylistMsgs(
        ledger: LibraryLedger,
        onlySyncIds: Set<String>? = null,
    ): List<JsonObject> {
        val msgs = mutableListOf<JsonObject>()
        val entries = onlySyncIds?.let { ids -> ledger.playlists.filterKeys { it in ids } } ?: ledger.playlists
        for ((syncId, meta) in entries) {
            if (meta.localId != null) {
                val lp = local.getLocalPlaylist(meta.localId) ?: continue
                val pairs = local.getAllPlaylistPairSongByPosition(meta.localId)
                val songsById =
                    if (pairs.isEmpty()) {
                        emptyMap()
                    } else {
                        local.getSongByListVideoIdFull(pairs.map { it.songId }.distinct()).associateBy { it.videoId }
                    }
                val wireTracks = pairs.mapNotNull { songsById[it.songId]?.toSyncSongWire() }
                if (wireTracks.isEmpty()) {
                    msgs +=
                        buildJsonObject {
                            put("kind", "sync_library_playlist")
                            put("sync_id", syncId)
                            put("title", lp.title)
                            put("description", meta.description)
                            put("updated_at_ms", meta.updatedAtMs)
                            put("deleted_at_ms", 0L)
                            put("chunk", 0)
                            put("chunks", 1)
                            put("tracks", JsonArray(emptyList()))
                        }
                } else {
                    val chunks = wireTracks.chunked(PLAYLIST_CHUNK)
                    chunks.forEachIndexed { idx, slice ->
                        msgs +=
                            buildJsonObject {
                                put("kind", "sync_library_playlist")
                                put("sync_id", syncId)
                                put("title", lp.title)
                                put("description", meta.description)
                                put("updated_at_ms", meta.updatedAtMs)
                                put("deleted_at_ms", 0L)
                                put("chunk", idx)
                                put("chunks", chunks.size)
                                put("tracks", JsonArray(slice))
                            }
                    }
                }
            } else if (meta.deletedAtMs > 0L) {
                msgs +=
                    buildJsonObject {
                        put("kind", "sync_library_playlist")
                        put("sync_id", syncId)
                        put("title", "")
                        put("description", "")
                        put("updated_at_ms", meta.updatedAtMs)
                        put("deleted_at_ms", meta.deletedAtMs)
                        put("chunk", 0)
                        put("chunks", 1)
                        put("tracks", JsonArray(emptyList()))
                    }
            }
        }
        return msgs
    }

    private suspend fun buildLibraryMessages(ledger: LibraryLedger): List<JsonObject> =
        buildLibraryItemMsgs(ledger) + buildLibraryPlaylistMsgs(ledger)

    private fun queueLocalDeltaLocked(delta: LibraryReconcileDelta): Boolean {
        if (!delta.changed) return false
        pendingPushItems += delta.changedItems
        pendingPushRemoved += delta.changedRemoved
        pendingPushPlaylists += delta.changedPlaylists
        return true
    }

    private suspend fun sendLibrary(to: String) {
        val (msgs, queuedLocal) =
            libraryLock.withLock {
                val delta = reconcileLibrary(nowMs())
                val queued = if (online().any { it != to }) queueLocalDeltaLocked(delta) else false
                buildLibraryMessages(delta.ledger) to queued
            }
        msgs.forEach { session.syncNow(to, it) }
        if (queuedLocal) libraryPushSignal.tryEmit(Unit)
    }

    private suspend fun reconcileAndQueueLibrary() {
        val changed =
            libraryLock.withLock {
                val delta = reconcileLibrary(nowMs())
                queueLocalDeltaLocked(delta)
            }
        if (changed) libraryPushSignal.tryEmit(Unit)
    }

    private suspend fun flushPendingLibraryPush() {
        val all = peersNow()
        val targets = online().filter { id -> all[id]?.library == true && heard.value[id]?.library == true }
        val msgs =
            libraryLock.withLock {
                val itemKeys = pendingPushItems.toSet().also { pendingPushItems.clear() }
                val removedKeys = pendingPushRemoved.toSet().also { pendingPushRemoved.clear() }
                val playlistIds = pendingPushPlaylists.toSet().also { pendingPushPlaylists.clear() }
                if (targets.isEmpty() || (itemKeys.isEmpty() && removedKeys.isEmpty() && playlistIds.isEmpty())) {
                    return
                }
                val ledger = loadLibraryLedger()
                val itemMsgs =
                    if (itemKeys.isEmpty() && removedKeys.isEmpty()) {
                        emptyList()
                    } else {
                        buildLibraryItemMsgs(ledger, onlyItems = itemKeys, onlyRemoved = removedKeys)
                    }
                val playlistMsgs =
                    if (playlistIds.isEmpty()) {
                        emptyList()
                    } else {
                        buildLibraryPlaylistMsgs(ledger, onlySyncIds = playlistIds)
                    }
                itemMsgs + playlistMsgs
            }
        targets.forEach { to -> msgs.forEach { session.syncNow(to, it) } }
    }

    private suspend fun relayLibrary(
        from: String,
        msgs: List<JsonObject>,
    ) {
        if (msgs.isEmpty()) return
        val all = peersNow()
        val targets = online().filter { id -> id != from && all[id]?.library == true && heard.value[id]?.library == true }
        targets.forEach { to -> msgs.forEach { session.syncNow(to, it) } }
    }

    private suspend fun receiveLibraryItems(
        from: String,
        a: JsonObject,
    ) {
        val (relayMsgs, queuedLocal) =
            libraryLock.withLock {
                val delta = reconcileLibrary(nowMs())
                val queued = queueLocalDeltaLocked(delta)
                val ledger = delta.ledger
                val loggedIn = librarySync.loggedIn()
                val unsyncedKeys = librarySync.currentKeys()
                val likedAlbums = local.getAllLikedAlbums().groupBy { canonicalLibraryId("album", it.browseId) }
                val followedArtists = local.getAllFollowedArtists().groupBy { canonicalLibraryId("artist", it.channelId) }
                val likedPlaylists =
                    local.getAllLikedPlaylists()
                        .filter { isSyncablePlaylistId(it.id) }
                        .groupBy { canonicalLibraryId("playlist", it.id) }
                val allRoomPresent =
                    buildSet {
                        likedAlbums.keys.forEach { add("album:$it") }
                        followedArtists.keys.forEach { add("artist:$it") }
                        likedPlaylists.keys.forEach { add("playlist:$it") }
                    }
                val existingPresent =
                    allRoomPresent.filterTo(mutableSetOf()) { key ->
                        shouldIncludeInDeviceLibrary(key, unsyncedKeys, ledger.items)
                    }
                val googleOwnedPresent =
                    allRoomPresent.filterTo(mutableSetOf()) { key ->
                        loggedIn && key !in unsyncedKeys
                    }
                val incomingItems =
                    (a["items"] as? JsonArray)
                        .orEmpty()
                        .mapNotNull(::parseLibraryItem)
                        .filter { it.kind != "playlist" || isSyncablePlaylistId(it.id) }
                val incomingRemoved =
                    (a["removed"] as? JsonArray)
                        .orEmpty()
                        .mapNotNull(::parseLibraryRemoved)
                        .filter { it.kind != "playlist" || isSyncablePlaylistId(it.id) }
                val outcome = mergeSavedItems(incomingItems, incomingRemoved, existingPresent, ledger.items, ledger.removed)

                outcome.itemsToAdd.forEach { item ->
                    val key = libraryItemKey(item.kind, item.id)
                    if (key in googleOwnedPresent) return@forEach
                    when (item.kind) {
                        "album" -> {
                            val existing = local.getAlbum(item.id)
                            if (existing != null) {
                                local.updateAlbumLiked(1, existing.browseId)
                            } else {
                                local.insertAlbum(albumFromWire(item))
                            }
                        }
                        "artist" -> {
                            val existing = local.getArtist(item.id)
                            if (existing != null) {
                                local.updateFollowed(1, existing.channelId)
                            } else {
                                local.insertArtist(artistFromWire(item))
                            }
                        }
                        "playlist" -> {
                            val existing = local.getPlaylist(item.id) ?: local.getPlaylist("VL${item.id}")
                            if (existing != null) {
                                local.updatePlaylistLiked(1, existing.id)
                            } else {
                                local.insertPlaylist(playlistFromWire(item))
                            }
                        }
                    }
                    // Keep synced items visible in signed-in Library UI and immune to YouTube mirroring.
                    librarySync.mark(key, true)
                }
                outcome.keysToRemove.forEach { (kind, id) ->
                    val key = libraryItemKey(kind, id)
                    if (!shouldModifyRoomOnRemoteRemove(key, loggedIn, unsyncedKeys)) return@forEach
                    librarySync.mark(key, false)
                    when (kind) {
                        "album" -> likedAlbums[id]?.forEach { local.updateAlbumLiked(0, it.browseId) }
                        "artist" -> followedArtists[id]?.forEach { local.updateFollowed(0, it.channelId) }
                        "playlist" -> likedPlaylists[id]?.forEach { local.updatePlaylistLiked(0, it.id) }
                    }
                }
                val relay =
                    if (outcome.changed) {
                        val updated = ledger.copy(items = outcome.items, removed = outcome.removed)
                        saveLibraryLedger(updated)
                        buildLibraryItemMsgs(updated)
                    } else {
                        emptyList()
                    }
                relay to queued
            }
        relayLibrary(from, relayMsgs)
        if (queuedLocal) libraryPushSignal.tryEmit(Unit)
    }

    private suspend fun receiveLibraryPlaylist(
        from: String,
        a: JsonObject,
    ) {
        val syncId = a.str("sync_id")?.trim()?.takeIf(::isValidLibraryId) ?: return
        val updatedAtMs = a.long("updated_at_ms").coerceAtLeast(0L)
        val deletedAtMs = a.long("deleted_at_ms").coerceAtLeast(0L)
        val remoteTs = maxOf(updatedAtMs, deletedAtMs)
        if (remoteTs <= 0L) return
        val chunk = a.long("chunk").toInt()
        val chunks = a.long("chunks").toInt()
        if (chunks <= 0 || chunks > MAX_LIB_CHUNKS || chunk !in 0 until chunks) return
        val rawTracks = (a["tracks"] as? JsonArray).orEmpty().toList()
        val title = a.str("title").orEmpty()
        val description = a.str("description").orEmpty()

        val assembled: AssembledPlaylist? =
            libraryLock.withLock {
                if (chunks == 1) {
                    AssembledPlaylist(title, description, deletedAtMs, rawTracks)
                } else {
                    val key = Triple(from, syncId, updatedAtMs)
                    if (key !in playlistChunks && playlistChunks.size >= MAX_LIB_CHUNK_BUFFERS) {
                        playlistChunks.keys.firstOrNull()?.let { playlistChunks.remove(it) }
                    }
                    val buf =
                        playlistChunks.getOrPut(key) {
                            PlaylistChunkBuffer(title, description, deletedAtMs, chunks)
                        }
                    if (buf.chunks != chunks) {
                        buf.parts.clear()
                        buf.chunks = chunks
                    }
                    buf.title = title
                    buf.description = description
                    buf.deletedAtMs = maxOf(buf.deletedAtMs, deletedAtMs)
                    buf.parts[chunk] = rawTracks
                    if (buf.parts.size == buf.chunks) {
                        playlistChunks.remove(key)
                        val all = (0 until buf.chunks).flatMap { buf.parts[it].orEmpty() }
                        AssembledPlaylist(buf.title, buf.description, buf.deletedAtMs, all)
                    } else {
                        null
                    }
                }
            }

        val done = assembled ?: return
        val finalRawTitle = done.title
        val finalDescription = done.description
        val assembledDeletedAtMs = done.deletedAtMs
        val allTracks = done.tracks

        val (relayMsgs, queuedLocal) =
            libraryLock.withLock {
                val delta = reconcileLibrary(nowMs())
                val queued = queueLocalDeltaLocked(delta)
                val ledger = delta.ledger
                val playlists = ledger.playlists.toMutableMap()
                val localMeta = playlists[syncId] ?: LibraryPlaylistMeta()
                val isDelete = assembledDeletedAtMs > updatedAtMs
                val finalTitle = finalRawTitle.trim().ifEmpty { "Synced playlist" }
                val songs = if (isDelete) emptyList() else allTracks.mapNotNull { it.toSyncSongEntity(updatedAtMs) }
                val videoIds = if (isDelete) emptyList() else songs.map { it.videoId }.distinct()
                val remoteHash = if (isDelete) "" else libraryPlaylistHash(finalTitle, finalDescription, videoIds)
                val relay =
                    if (
                        !shouldApplyRemotePlaylist(
                            localMeta.updatedAtMs,
                            localMeta.deletedAtMs,
                            localMeta.hash,
                            updatedAtMs,
                            assembledDeletedAtMs,
                            remoteHash,
                        )
                    ) {
                        emptyList()
                    } else if (isDelete) {
                        localMeta.localId?.let { local.deleteLocalPlaylist(it) }
                        playlists[syncId] =
                            LibraryPlaylistMeta(
                                localId = null,
                                updatedAtMs = updatedAtMs,
                                deletedAtMs = assembledDeletedAtMs,
                                hash = "",
                            )
                        val updatedLedger = ledger.copy(playlists = playlists).also { saveLibraryLedger(it) }
                        pendingPushPlaylists -= syncId
                        buildLibraryPlaylistMsgs(updatedLedger, setOf(syncId))
                    } else {
                        // Insert song rows first to satisfy pair_song_local_playlist FK constraint.
                        if (songs.isNotEmpty()) local.insertSongs(songs)
                        val thumb = songs.firstOrNull { !it.thumbnails.isNullOrBlank() }?.thumbnails
                        val existingId = localMeta.localId?.takeIf { local.getLocalPlaylist(it) != null }
                        val localId =
                            if (existingId != null) {
                                local.replaceLocalPlaylistTracks(existingId, finalTitle, videoIds, thumb)
                                existingId
                            } else {
                                local.insertLocalPlaylistWithTracks(
                                    LocalPlaylistEntity(
                                        title = finalTitle,
                                        thumbnail = thumb,
                                        inLibrary = epochMillisToLocalDateTime(updatedAtMs.coerceAtLeast(1L)),
                                        tracks = videoIds,
                                    ),
                                    videoIds,
                                )
                            }
                        if (localId == -1L) {
                            emptyList()
                        } else {
                            playlists[syncId] =
                                LibraryPlaylistMeta(
                                    localId = localId,
                                    updatedAtMs = updatedAtMs,
                                    deletedAtMs = 0L,
                                    hash = remoteHash,
                                    description = finalDescription,
                                )
                            val updatedLedger = ledger.copy(playlists = playlists).also { saveLibraryLedger(it) }
                            pendingPushPlaylists -= syncId
                            buildLibraryPlaylistMsgs(updatedLedger, setOf(syncId))
                        }
                    }
                relay to queued
            }
        relayLibrary(from, relayMsgs)
        if (queuedLocal) libraryPushSignal.tryEmit(Unit)
    }

    // ---- Theme ----

    private suspend fun themeAt(): Long = dataStore.getString(KEY_THEME_AT).first()?.toLongOrNull() ?: 0L

    private suspend fun sendTheme(to: String) {
        session.syncNow(to, parseObject(dataStore.getString(KEY_APPEARANCE).first()).toThemeWire(themeAt()))
    }

    private suspend fun receiveTheme(a: JsonObject) {
        val at = a.long("at_ms")
        if (at <= themeAt()) return
        val raw = a.withTheme(parseObject(dataStore.getString(KEY_APPEARANCE).first())).toString()
        appliedTheme = raw
        dataStore.putString(KEY_APPEARANCE, raw)
        dataStore.putString(KEY_THEME_AT, at.toString())
    }

    // ---- Helpers ----

    private fun online(): List<String> {
        val s = session.state.value
        if (s.connection != LinkConnection.CONNECTED) return emptyList()
        return s.users.filter { it.isConnected && it.userId != s.selfId }.map { it.userId }
    }

    /** Online devices that said hello with [wants], and that this phone shares with. */
    private suspend fun forEachSharing(
        wants: (Heard) -> Boolean,
        send: suspend (String) -> Unit,
    ) {
        val all = peersNow()
        forEachOnline({ h -> wants(h) }) { id -> if (all[id]?.share == true) send(id) }
    }

    private suspend fun forEachOnline(
        wants: (Heard) -> Boolean,
        send: suspend (String) -> Unit,
    ) {
        online().forEach { id -> if (heard.value[id]?.let(wants) == true) send(id) }
    }

    /** Changes one device's entry and returns it as it was. */
    private suspend fun update(
        id: String,
        change: (Peer) -> Peer,
    ): Peer =
        peersLock.withLock {
            val all = peersNow().toMutableMap()
            val before = all[id] ?: Peer()
            all[id] = change(before)
            dataStore.putString(KEY_PEERS, json.encodeToString(all))
            before
        }

    // Read from the store each time, never from [peers] or [matchTheme]: those follow it a moment
    // late, and a write built on them could undo the one just before it.
    private suspend fun peersNow(): Map<String, Peer> = parsePeers(dataStore.getString(KEY_PEERS).first())

    private suspend fun matchNow(): Boolean = dataStore.getString(KEY_MATCH_THEME).first() == TRUE

    private fun parsePeers(raw: String?): Map<String, Peer> =
        raw?.let { runCatching { json.decodeFromString<Map<String, Peer>>(it) }.getOrNull() }.orEmpty()

    private fun nowMs() = Clock.System.now().toEpochMilliseconds()

    companion object {
        private const val TAG = "LinkSync"
        private const val PAGE = 200
        private const val TRUE = "TRUE"
        private const val FALSE = "FALSE"
        private const val KEY_PEERS = "link_sync_peers"
        private const val KEY_LIBRARY = "link_sync_library"
        const val KEY_MATCH_THEME = "link_match_theme"
        private const val KEY_THEME_AT = "appearance_at"

        /** Appearance.KEY in the app module. */
        private const val KEY_APPEARANCE = "appearance"

        /** Search removals and the last clear, written by the search repository. */
        internal const val KEY_SEARCHES = "search_sync"

        private val json =
            Json {
                ignoreUnknownKeys = true
                encodeDefaults = true
            }

        internal fun parseTombs(raw: String?): SearchState =
            raw?.let { runCatching { json.decodeFromString(SearchState.serializer(), it) }.getOrNull() } ?: SearchState()

        internal fun encodeTombs(s: SearchState): String = json.encodeToString(SearchState.serializer(), s.copy(items = emptyList()))
    }
}
