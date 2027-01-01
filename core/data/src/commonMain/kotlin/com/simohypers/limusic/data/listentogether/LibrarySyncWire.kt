package com.simohypers.limusic.data.listentogether

import com.simohypers.limusic.common.isLocalSong
import com.simohypers.limusic.domain.data.entities.AlbumEntity
import com.simohypers.limusic.domain.data.entities.ArtistEntity
import com.simohypers.limusic.domain.data.entities.PlaylistEntity
import com.simohypers.limusic.domain.data.entities.SongEntity
import com.simohypers.limusic.domain.extension.epochMillisToLocalDateTime
import com.simohypers.limusic.domain.utils.MusicVideoType
import com.simohypers.limusic.domain.utils.isRadioPlaylistId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.random.Random

// Wire contract and ledger types for optional per-pair library synchronisation
// (`sync_library_items`, `sync_library_playlist` with song-by-song tombstones).
// Desktop (`devicelink/library.rs`) speaks the exact same JSON shapes and FNV-1a hashes.

internal const val MAX_LIB_ITEMS = 100
internal const val PLAYLIST_CHUNK = 150
internal const val MAX_LIB_CHUNKS = 50
internal const val MAX_LIB_CHUNK_BUFFERS = 32
internal const val MAX_LIB_TOMBSTONES = 1000
internal const val MAX_PLAYLIST_TRACK_TOMBSTONES = 1000

/** Base-62 alphabet in strictly ascending ASCII order for lexicographical fractional indexing. */
internal const val FRAC_DIGITS = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
internal const val MAX_FRAC_KEY_LEN = 128

private fun fracDigitVal(ch: Char): Int =
    when (ch) {
        in '0'..'9' -> ch - '0'
        in 'A'..'Z' -> ch - 'A' + 10
        in 'a'..'z' -> ch - 'a' + 36
        else -> -1
    }

internal fun isValidFracKey(s: String): Boolean =
    s.isNotEmpty() &&
        s.length <= MAX_FRAC_KEY_LEN &&
        s.all { it in '0'..'9' || it in 'A'..'Z' || it in 'a'..'z' } &&
        !s.endsWith('0')

/**
 * Generate a base-62 fractional indexing key strictly between [before] and [after].
 * Matches desktop `frac_between` in `devicelink/library.rs`.
 * If `before >= after`, treats [after] as null (append after [before]).
 */
internal fun fracBetween(
    before: String?,
    after: String?,
): String {
    val effAfter = if (before != null && after != null && before >= after) null else after
    var afterOpen = effAfter == null
    val out = StringBuilder()
    var i = 0
    while (out.length < MAX_FRAC_KEY_LEN) {
        val lo = before?.getOrNull(i)?.let(::fracDigitVal)?.takeIf { it >= 0 } ?: 0
        val hi = if (afterOpen) 62 else effAfter?.getOrNull(i)?.let(::fracDigitVal)?.takeIf { it >= 0 } ?: 0
        if (hi > lo + 1) {
            out.append(FRAC_DIGITS[(lo + hi) / 2])
            return out.toString()
        }
        out.append(FRAC_DIGITS[lo])
        if (hi == lo + 1) {
            afterOpen = true
        }
        i++
    }
    return out.toString()
}

/**
 * Generate [n] evenly spaced fractional indexing keys strictly between [before] and [after].
 * Matches desktop `frac_keys_n` in `devicelink/library.rs`.
 */
internal fun fracKeysN(
    before: String?,
    after: String?,
    n: Int,
): List<String> {
    if (n <= 0) return emptyList()
    val out = ArrayList<String>(n)

    fun fill(
        lo: String?,
        hi: String?,
        count: Int,
    ) {
        if (count <= 0) return
        val mid = count / 2
        val key = fracBetween(lo, hi)
        fill(lo, key, mid)
        out += key
        fill(key, hi, count - mid - 1)
    }
    fill(before, after, n)
    return out
}

/** Indices into [items] forming a Longest Increasing Subsequence (strictly ascending). */
internal fun lisKeepIndices(items: List<Pair<String, String>>): List<Int> {
    val n = items.size
    if (n == 0) return emptyList()
    val tails = mutableListOf<Int>()
    val prev = IntArray(n) { -1 }

    fun lessThan(
        a: Pair<String, String>,
        b: Pair<String, String>,
    ): Boolean {
        val cmp = a.first.compareTo(b.first)
        return if (cmp != 0) cmp < 0 else a.second < b.second
    }

    for (i in 0 until n) {
        var lo = 0
        var hi = tails.size
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (lessThan(items[tails[mid]], items[i])) {
                lo = mid + 1
            } else {
                hi = mid
            }
        }
        if (lo > 0) prev[i] = tails[lo - 1]
        if (lo == tails.size) {
            tails += i
        } else {
            tails[lo] = i
        }
    }
    val res = mutableListOf<Int>()
    var cur = tails.lastOrNull() ?: -1
    while (cur != -1) {
        res += cur
        cur = prev[cur]
    }
    res.reverse()
    return res
}

@Serializable
internal data class LibraryLedger(
    val items: Map<String, Long> = emptyMap(),
    val removed: Map<String, Long> = emptyMap(),
    val playlists: Map<String, LibraryPlaylistMeta> = emptyMap(),
)

@Serializable
internal data class LibraryTrackMeta(
    @SerialName("added_at_ms") val addedAtMs: Long = 0L,
    val pos: String = "",
    @SerialName("pos_updated_at_ms") val posUpdatedAtMs: Long = 0L,
)

@Serializable
internal data class LibraryPlaylistMeta(
    @SerialName("local_id") val localId: Long? = null,
    @SerialName("meta_updated_at_ms") val metaUpdatedAtMs: Long = 0L,
    @SerialName("meta_hash") val metaHash: String = "",
    /** Preserved across Android edits because Room `LocalPlaylistEntity` has no description column. */
    val description: String = "",
    val tracks: Map<String, LibraryTrackMeta> = emptyMap(),
    @SerialName("removed_tracks") val removedTracks: Map<String, Long> = emptyMap(),
    @SerialName("deleted_at_ms") val deletedAtMs: Long = 0L,
)

internal data class PlaylistChunkBuffer(
    var title: String,
    var description: String,
    var metaUpdatedAtMs: Long,
    var deletedAtMs: Long,
    var removedTracks: List<WirePlaylistRemovedTrack>,
    var chunks: Int,
    val parts: MutableMap<Int, List<JsonElement>> = mutableMapOf(),
)

internal data class AssembledPlaylist(
    val title: String,
    val description: String,
    val metaUpdatedAtMs: Long,
    val deletedAtMs: Long,
    val removedTracks: List<WirePlaylistRemovedTrack>,
    val tracks: List<JsonElement>,
)

internal data class WirePlaylistTrack(
    val videoId: String,
    val atMs: Long,
    val pos: String,
    val posAtMs: Long,
    val song: SongEntity,
)

internal data class WirePlaylistRemovedTrack(
    val videoId: String,
    val atMs: Long,
)

internal data class IncomingPlaylistState(
    val metaUpdatedAtMs: Long,
    val metaHash: String,
    val description: String,
    val tracks: List<IncomingTrackEntry>,
    val removedTracks: List<WirePlaylistRemovedTrack>,
    val deletedAtMs: Long,
)

internal data class IncomingTrackEntry(
    val videoId: String,
    val addedAtMs: Long,
    val pos: String,
    val posUpdatedAtMs: Long,
)

internal data class PlaylistMergeResult(
    val meta: LibraryPlaylistMeta,
    val applyMeta: Boolean,
    val changed: Boolean,
)

internal data class WireLibraryItem(
    val kind: String,
    val id: String,
    val title: String,
    val subtitle: String?,
    val thumbnail: String?,
    val atMs: Long,
)

internal data class WireLibraryRemoved(
    val kind: String,
    val id: String,
    val atMs: Long,
)

internal fun isSavableKind(kind: String): Boolean = kind == "album" || kind == "artist" || kind == "playlist"

/** Excludes YouTube auto-playlists (`LM` Liked Music and radio mixes) from device-local sync. */
internal fun isSyncablePlaylistId(rawId: String): Boolean = canonicalLibraryId("playlist", rawId) != "LM" && !rawId.isRadioPlaylistId()

/** Only device-local items (unsynced or already tracked by the ledger) leave this phone. */
internal fun shouldIncludeInDeviceLibrary(
    key: String,
    unsyncedKeys: Set<String>,
    ledgerItems: Map<String, Long>,
): Boolean = key in unsyncedKeys || key in ledgerItems

/** Never modify pure Google-account Room rows when a peer removes a device-local item. */
internal fun shouldModifyRoomOnRemoteRemove(
    key: String,
    loggedIn: Boolean,
    unsyncedKeys: Set<String>,
): Boolean = !loggedIn || key in unsyncedKeys

internal fun canonicalLibraryId(
    kind: String,
    id: String,
): String {
    val trimmed = id.trim()
    return if (kind == "playlist") trimmed.removePrefix("VL") else trimmed
}

internal fun libraryItemKey(
    kind: String,
    id: String,
): String = "$kind:${canonicalLibraryId(kind, id)}"

internal fun isValidLibraryId(id: String): Boolean =
    id.isNotEmpty() &&
        id.length <= 128 &&
        !id.startsWith("LOCAL:") &&
        id.all { it.isLetterOrDigit() || it == '-' || it == '_' }

internal fun isGoogleImageUrl(url: String): Boolean {
    val rest = url.removePrefix("https://")
    if (rest === url) return false
    val slash = rest.indexOf('/')
    if (slash <= 0) return false
    val host = rest.substring(0, slash)
    if (!host.all { it.isLetterOrDigit() || it == '.' || it == '-' }) return false
    return listOf("googleusercontent.com", "ggpht.com", "ytimg.com").any { domain ->
        host == domain || host.endsWith(".$domain")
    }
}

private fun fnv1aHex(parts: List<String>): String {
    // FNV-1a 64-bit, matching desktop `devicelink/library.rs`.
    var h = -3750763034362895579L // 0xcbf29ce484222325u64
    val prime = 1099511628211L // 0x100000001b3u64
    for (part in parts) {
        for (b in part.encodeToByteArray()) {
            h = h xor (b.toLong() and 0xffL)
            h *= prime
        }
        h = h xor 0xffL
        h *= prime
    }
    return h.toULong().toString(16).padStart(16, '0')
}

internal fun playlistMetaHash(
    title: String,
    description: String,
): String = fnv1aHex(listOf(title, description))

internal fun playlistAliveTs(meta: LibraryPlaylistMeta): Long {
    val maxTrack = meta.tracks.values.maxOfOrNull { maxOf(it.addedAtMs, it.posUpdatedAtMs) } ?: 0L
    return maxOf(meta.metaUpdatedAtMs, maxTrack)
}

internal fun isPlaylistAlive(meta: LibraryPlaylistMeta): Boolean =
    meta.deletedAtMs == 0L || playlistAliveTs(meta) >= meta.deletedAtMs

internal fun playlistWireUpdatedAt(meta: LibraryPlaylistMeta): Long {
    val maxTrack = meta.tracks.values.maxOfOrNull { maxOf(it.addedAtMs, it.posUpdatedAtMs) } ?: 0L
    val maxRem = meta.removedTracks.values.maxOrNull() ?: 0L
    return maxOf(meta.metaUpdatedAtMs, meta.deletedAtMs, maxTrack, maxRem, 1L)
}

/** Deterministic ordered shareable track IDs sorted by `(pos ASC, videoId ASC)`. */
internal fun resolvePlaylistOrder(tracks: Map<String, LibraryTrackMeta>): List<String> =
    tracks.entries
        .sortedWith(compareBy<Map.Entry<String, LibraryTrackMeta>>({ it.value.pos }, { it.key }))
        .map { it.key }

internal fun newSyncUuid(): String {
    val b = Random.nextBytes(16)
    b[6] = ((b[6].toInt() and 0x0f) or 0x40).toByte()
    b[8] = ((b[8].toInt() and 0x3f) or 0x80).toByte()
    val h = b.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    return "${h.substring(0, 8)}-${h.substring(8, 12)}-${h.substring(12, 16)}-${h.substring(16, 20)}-${h.substring(20)}"
}

internal fun trimLibraryTombstones(
    map: Map<String, Long>,
    cap: Int = MAX_LIB_TOMBSTONES,
): Map<String, Long> {
    if (map.size <= cap) return map
    return map.entries
        .sortedByDescending { it.value }
        .take(cap)
        .associate { it.key to it.value }
}

/**
 * Merge an incoming playlist state into [local] using integrity-first, song-by-song tombstone
 * membership + per-track LWW fractional indexing.
 * Matches desktop `merge_playlist_state` in `devicelink/library.rs`.
 */
internal fun mergePlaylistState(
    local: LibraryPlaylistMeta,
    incoming: IncomingPlaylistState,
): PlaylistMergeResult {
    var metaUpdated = local.metaUpdatedAtMs
    var metaHash = local.metaHash
    var description = local.description
    var applyMeta = false

    if (
        incoming.metaUpdatedAtMs > 0L &&
        (
            incoming.metaUpdatedAtMs > local.metaUpdatedAtMs ||
                (incoming.metaUpdatedAtMs == local.metaUpdatedAtMs && incoming.metaHash > local.metaHash)
        )
    ) {
        metaUpdated = incoming.metaUpdatedAtMs
        metaHash = incoming.metaHash
        description = incoming.description
        applyMeta = true
    }

    val tracks = local.tracks.toMutableMap()
    val removedTracks = local.removedTracks.toMutableMap()

    for (entry in incoming.tracks) {
        val vid = entry.videoId
        if (
            entry.addedAtMs <= 0L ||
            entry.posUpdatedAtMs <= 0L ||
            !isValidLibraryId(vid) ||
            vid.length > 64 ||
            !isValidFracKey(entry.pos)
        ) {
            continue
        }
        val localRem = removedTracks[vid] ?: 0L
        val localAdd = tracks[vid]?.addedAtMs ?: 0L
        val accept = (localAdd == 0L && localRem == 0L) || localAdd > 0L || entry.addedAtMs >= localRem
        if (accept) {
            removedTracks.remove(vid)
            val existing = tracks[vid]
            if (existing != null) {
                val nextAdd = maxOf(existing.addedAtMs, entry.addedAtMs)
                val takePos =
                    entry.posUpdatedAtMs > existing.posUpdatedAtMs ||
                        (entry.posUpdatedAtMs == existing.posUpdatedAtMs && entry.pos > existing.pos)
                tracks[vid] =
                    if (takePos) {
                        LibraryTrackMeta(addedAtMs = nextAdd, pos = entry.pos, posUpdatedAtMs = entry.posUpdatedAtMs)
                    } else {
                        existing.copy(addedAtMs = nextAdd)
                    }
            } else {
                tracks[vid] =
                    LibraryTrackMeta(
                        addedAtMs = entry.addedAtMs,
                        pos = entry.pos,
                        posUpdatedAtMs = entry.posUpdatedAtMs,
                    )
            }
        }
    }

    for (rem in incoming.removedTracks) {
        if (rem.atMs <= 0L || !isValidLibraryId(rem.videoId) || rem.videoId.length > 64) continue
        val localAdd = tracks[rem.videoId]?.addedAtMs ?: 0L
        val localRem = removedTracks[rem.videoId] ?: 0L
        val applyRemove = if (localAdd > 0L) rem.atMs > localAdd else true
        if (applyRemove) {
            tracks.remove(rem.videoId)
            removedTracks[rem.videoId] = maxOf(localRem, rem.atMs)
        }
    }

    val trimmedRemoved = trimLibraryTombstones(removedTracks, MAX_PLAYLIST_TRACK_TOMBSTONES)
    val deletedAt = maxOf(local.deletedAtMs, incoming.deletedAtMs)
    var merged =
        LibraryPlaylistMeta(
            localId = local.localId,
            metaUpdatedAtMs = metaUpdated,
            metaHash = metaHash,
            description = description,
            tracks = tracks,
            removedTracks = trimmedRemoved,
            deletedAtMs = deletedAt,
        )

    if (!isPlaylistAlive(merged)) {
        merged =
            merged.copy(
                localId = null,
                tracks = emptyMap(),
            )
    }

    val changed =
        merged.metaUpdatedAtMs != local.metaUpdatedAtMs ||
            merged.metaHash != local.metaHash ||
            merged.description != local.description ||
            merged.tracks != local.tracks ||
            merged.removedTracks != local.removedTracks ||
            merged.deletedAtMs != local.deletedAtMs

    return PlaylistMergeResult(meta = merged, applyMeta = applyMeta, changed = changed)
}

/**
 * Combine incoming shareable playlist video IDs with any local-file tracks already in the
 * playlist, dropping any `LOCAL:` id from remote and appending local tracks at the end.
 */
internal fun mergePlaylistTracksPreservingLocal(
    remoteVideoIds: List<String>,
    existingSongIds: List<String>,
): List<String> = remoteVideoIds.filterNot { it.isLocalSong() } + existingSongIds.filter { it.isLocalSong() }

internal data class SavedReconcileResult(
    val items: Map<String, Long>,
    val removed: Map<String, Long>,
    val changedItems: Set<String>,
    val changedRemoved: Set<String>,
) {
    val changed: Boolean get() = changedItems.isNotEmpty() || changedRemoved.isNotEmpty()
}

/**
 * Reconcile local saved item keys against the ledger.
 * Newly discovered items are always seeded with the current epoch (`now`), never `1`.
 */
internal fun reconcileSavedLedger(
    presentKeys: Set<String>,
    prevItems: Map<String, Long>,
    prevRemoved: Map<String, Long>,
    now: Long,
): SavedReconcileResult {
    val items = prevItems.toMutableMap()
    val removed = prevRemoved.toMutableMap()
    val changedItems = mutableSetOf<String>()
    val changedRemoved = mutableSetOf<String>()
    val epoch = now.coerceAtLeast(1L)

    for (key in presentKeys) {
        val oldRem = removed.remove(key)
        if (oldRem != null) {
            items[key] = maxOf(epoch, oldRem + 1L, 1L)
            changedItems += key
            changedRemoved += key
        } else if (key !in items) {
            items[key] = epoch
            changedItems += key
        }
    }
    val goneKeys = items.keys.filter { it !in presentKeys }
    for (key in goneKeys) {
        val oldSaved = items.remove(key) ?: continue
        removed[key] = maxOf(epoch, oldSaved + 1L, 1L)
        changedItems += key
        changedRemoved += key
    }
    return SavedReconcileResult(
        items = items,
        removed = trimLibraryTombstones(removed),
        changedItems = changedItems,
        changedRemoved = changedRemoved,
    )
}

internal data class SavedMergeOutcome(
    val itemsToAdd: List<WireLibraryItem>,
    val keysToRemove: List<Pair<String, String>>,
    val items: Map<String, Long>,
    val removed: Map<String, Long>,
    val changedItems: Set<String>,
    val changedRemoved: Set<String>,
) {
    val changed: Boolean get() = changedItems.isNotEmpty() || changedRemoved.isNotEmpty()
}

/**
 * Integrity-first, then epoch merge rule for saved albums, artists, and playlists.
 * Matches desktop `receive_library_items` in `devicelink/library.rs`.
 */
internal fun mergeSavedItems(
    incomingItems: List<WireLibraryItem>,
    incomingRemoved: List<WireLibraryRemoved>,
    existingPresentKeys: Set<String>,
    prevItems: Map<String, Long>,
    prevRemoved: Map<String, Long>,
): SavedMergeOutcome {
    val items = prevItems.toMutableMap()
    val removed = prevRemoved.toMutableMap()
    val present = existingPresentKeys.toMutableSet()
    val addedByKey = mutableMapOf<String, WireLibraryItem>()
    val keysToRemove = linkedMapOf<String, Pair<String, String>>()
    val changedItems = mutableSetOf<String>()
    val changedRemoved = mutableSetOf<String>()

    for (item in incomingItems) {
        val key = libraryItemKey(item.kind, item.id)
        val localRem = removed[key] ?: 0L
        val localSaved = items[key] ?: 0L
        val exists = key in present
        val accept = (!exists && localRem == 0L) || exists || item.atMs >= localRem
        if (accept) {
            if (!exists) {
                present += key
                addedByKey[key] = item
                keysToRemove.remove(key)
            }
            val nextTs = maxOf(localSaved, item.atMs)
            if (items[key] != nextTs) {
                items[key] = nextTs
                changedItems += key
            }
            if (removed.remove(key) != null) {
                changedRemoved += key
            }
        }
    }

    for (rem in incomingRemoved) {
        val key = libraryItemKey(rem.kind, rem.id)
        val localSaved = items[key] ?: 0L
        val localRem = removed[key] ?: 0L
        val exists = key in present
        val applyRemove = if (exists || localSaved > 0L) rem.atMs > localSaved else true
        if (applyRemove) {
            if (exists) {
                present -= key
                if (addedByKey.remove(key) == null) {
                    keysToRemove[key] = rem.kind to rem.id
                }
            }
            if (items.remove(key) != null) {
                changedItems += key
            }
            val nextTs = maxOf(localRem, rem.atMs)
            if (removed[key] != nextTs) {
                removed[key] = nextTs
                changedRemoved += key
            }
        }
    }

    return SavedMergeOutcome(
        itemsToAdd = addedByKey.values.toList(),
        keysToRemove = keysToRemove.values.toList(),
        items = items,
        removed = trimLibraryTombstones(removed),
        changedItems = changedItems,
        changedRemoved = changedRemoved,
    )
}

internal fun SongEntity.toSyncSongWire(): JsonObject? {
    if (!isValidLibraryId(videoId) || videoId.length > 64) return null
    return buildJsonObject {
        put("id", videoId)
        put("title", title)
        put(
            "artists",
            buildJsonArray {
                artistName.orEmpty().forEachIndexed { i, name ->
                    val trimmed = name.trim()
                    if (trimmed.isNotEmpty()) {
                        add(
                            buildJsonObject {
                                put("name", trimmed)
                                artistId?.getOrNull(i)?.takeIf { it.isNotBlank() }?.let { put("id", it) }
                            },
                        )
                    }
                }
            },
        )
        albumName?.takeIf { it.isNotBlank() }?.let { name ->
            put(
                "album",
                buildJsonObject {
                    put("name", name)
                    albumId?.takeIf { it.isNotBlank() }?.let { put("id", it) }
                },
            )
        }
        put("duration_s", durationSeconds)
        thumbnails?.takeIf { isGoogleImageUrl(it) }?.let { put("thumbnail", it) }
        put("video", MusicVideoType.isVideoSong(videoType))
    }
}

internal fun JsonElement.toSyncSongEntity(atMs: Long): SongEntity? {
    val song = this as? JsonObject ?: return null
    val id = song.str("id")?.trim()?.takeIf { isValidLibraryId(it) && it.length <= 64 } ?: return null
    val artists = (song["artists"] as? JsonArray).orEmpty().mapNotNull { it as? JsonObject }
    val album = song["album"] as? JsonObject
    val secs = song.long("duration_s").toInt().coerceAtLeast(0)
    val thumb = song.str("thumbnail")?.trim()?.takeIf { isGoogleImageUrl(it) }
    return SongEntity(
        videoId = id,
        albumId = album?.str("id"),
        albumName = album?.str("name"),
        artistId = artists.map { it.str("id").orEmpty() },
        artistName = artists.map { it.str("name").orEmpty() },
        duration = "${secs / 60}:${(secs % 60).toString().padStart(2, '0')}",
        durationSeconds = secs,
        isAvailable = true,
        isExplicit = false,
        likeStatus = "",
        thumbnails = thumb,
        title = song.str("title").orEmpty(),
        videoType = if (song.bool("video")) "MUSIC_VIDEO_TYPE_OMV" else "MUSIC_VIDEO_TYPE_ATV",
        category = null,
        resultType = null,
        inLibrary = epochMillisToLocalDateTime(atMs.coerceAtLeast(1L)),
    )
}

internal fun parsePlaylistRemovedTracks(obj: JsonObject): List<WirePlaylistRemovedTrack> =
    (obj["removed_tracks"] as? JsonArray).orEmpty().mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        val id = o.str("id")?.trim()?.takeIf { isValidLibraryId(it) && it.length <= 64 } ?: return@mapNotNull null
        val atMs = o.long("at_ms").takeIf { it > 0L } ?: return@mapNotNull null
        WirePlaylistRemovedTrack(videoId = id, atMs = atMs)
    }

internal fun parsePlaylistTrackEntries(raw: List<JsonElement>): List<WirePlaylistTrack> =
    raw.mapNotNull { el ->
        val o = el as? JsonObject ?: return@mapNotNull null
        val atMs = o.long("at_ms").takeIf { it > 0L } ?: return@mapNotNull null
        val pos = o.str("pos")?.trim()?.takeIf(::isValidFracKey) ?: return@mapNotNull null
        val posAtMs = o.long("pos_at_ms").takeIf { it > 0L } ?: atMs
        val songEl = o["song"] ?: return@mapNotNull null
        val entity = songEl.toSyncSongEntity(atMs) ?: return@mapNotNull null
        WirePlaylistTrack(videoId = entity.videoId, atMs = atMs, pos = pos, posAtMs = posAtMs, song = entity)
    }

internal fun buildLibraryItemMessages(
    items: List<WireLibraryItem>,
    removed: List<WireLibraryRemoved>,
): List<JsonObject> {
    if (items.isEmpty() && removed.isEmpty()) return emptyList()
    val out = mutableListOf<JsonObject>()
    var iIdx = 0
    var rIdx = 0
    while (iIdx < items.size || rIdx < removed.size) {
        val iEnd = minOf(iIdx + MAX_LIB_ITEMS, items.size)
        val iSlice = items.subList(iIdx, iEnd)
        iIdx = iEnd
        val remBudget = (MAX_LIB_ITEMS - iSlice.size).coerceAtLeast(1)
        val rSlice =
            if (iSlice.size < MAX_LIB_ITEMS && rIdx < removed.size) {
                val rEnd = minOf(rIdx + remBudget, removed.size)
                removed.subList(rIdx, rEnd).also { rIdx = rEnd }
            } else {
                emptyList()
            }
        out +=
            buildJsonObject {
                put("kind", "sync_library_items")
                put(
                    "items",
                    buildJsonArray {
                        iSlice.forEach { item ->
                            add(
                                buildJsonObject {
                                    put("kind", item.kind)
                                    put("id", item.id)
                                    put("title", item.title)
                                    item.subtitle?.takeIf { it.isNotBlank() }?.let { put("subtitle", it) }
                                    item.thumbnail?.takeIf { isGoogleImageUrl(it) }?.let { put("thumbnail", it) }
                                    put("at_ms", item.atMs)
                                },
                            )
                        }
                    },
                )
                put(
                    "removed",
                    buildJsonArray {
                        rSlice.forEach { rem ->
                            add(
                                buildJsonObject {
                                    put("kind", rem.kind)
                                    put("id", rem.id)
                                    put("at_ms", rem.atMs)
                                },
                            )
                        }
                    },
                )
            }
    }
    return out
}

internal fun parseLibraryItem(el: JsonElement): WireLibraryItem? {
    val o = el as? JsonObject ?: return null
    val kind = o.str("kind")?.takeIf(::isSavableKind) ?: return null
    val rawId = o.str("id") ?: return null
    val canon = canonicalLibraryId(kind, rawId).takeIf(::isValidLibraryId) ?: return null
    val atMs = o.long("at_ms").takeIf { it > 0 } ?: return null
    val title = o.str("title")?.takeIf { it.isNotBlank() } ?: canon
    val subtitle = o.str("subtitle")?.trim()?.takeIf { it.isNotEmpty() }
    val thumb = o.str("thumbnail")?.trim()?.takeIf(::isGoogleImageUrl)
    return WireLibraryItem(kind = kind, id = canon, title = title, subtitle = subtitle, thumbnail = thumb, atMs = atMs)
}

internal fun parseLibraryRemoved(el: JsonElement): WireLibraryRemoved? {
    val o = el as? JsonObject ?: return null
    val kind = o.str("kind")?.takeIf(::isSavableKind) ?: return null
    val rawId = o.str("id") ?: return null
    val canon = canonicalLibraryId(kind, rawId).takeIf(::isValidLibraryId) ?: return null
    val atMs = o.long("at_ms").takeIf { it > 0 } ?: return null
    return WireLibraryRemoved(kind = kind, id = canon, atMs = atMs)
}

internal fun albumFromWire(item: WireLibraryItem): AlbumEntity {
    val time = epochMillisToLocalDateTime(item.atMs)
    return AlbumEntity(
        browseId = item.id,
        artistName = item.subtitle?.let { listOf(it) },
        audioPlaylistId = "",
        description = "",
        duration = null,
        durationSeconds = 0,
        thumbnails = item.thumbnail,
        title = item.title,
        trackCount = 0,
        type = "Album",
        year = null,
        liked = true,
        inLibrary = time,
        favoriteAt = time,
    )
}

internal fun artistFromWire(item: WireLibraryItem): ArtistEntity {
    val time = epochMillisToLocalDateTime(item.atMs)
    return ArtistEntity(
        channelId = item.id,
        name = item.title,
        thumbnails = item.thumbnail,
        followed = true,
        followedAt = time,
        inLibrary = time,
    )
}

internal fun playlistFromWire(item: WireLibraryItem): PlaylistEntity {
    val time = epochMillisToLocalDateTime(item.atMs)
    return PlaylistEntity(
        id = item.id,
        author = item.subtitle,
        thumbnails = item.thumbnail.orEmpty(),
        title = item.title,
        liked = true,
        inLibrary = time,
        favoriteAt = time,
    )
}
