package com.simohypers.limusic.data.listentogether

import com.simohypers.limusic.domain.data.entities.AlbumEntity
import com.simohypers.limusic.domain.data.entities.ArtistEntity
import com.simohypers.limusic.domain.data.entities.PlaylistEntity
import com.simohypers.limusic.domain.data.entities.SongEntity
import com.simohypers.limusic.domain.extension.epochMillisToLocalDateTime
import com.simohypers.limusic.domain.utils.MusicVideoType
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toInstant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.random.Random
import kotlin.time.ExperimentalTime

// Wire contract and ledger types for optional per-pair library synchronisation
// (`sync_library_items`, `sync_library_playlist`). Desktop (`devicelink/library.rs`) speaks the
// exact same JSON shapes.

internal const val MAX_LIB_ITEMS = 100
internal const val PLAYLIST_CHUNK = 150
internal const val MAX_LIB_CHUNKS = 50
internal const val MAX_LIB_TOMBSTONES = 1000

@Serializable
internal data class LibraryLedger(
    val items: Map<String, Long> = emptyMap(),
    val removed: Map<String, Long> = emptyMap(),
    val playlists: Map<String, LibraryPlaylistMeta> = emptyMap(),
)

@Serializable
internal data class LibraryPlaylistMeta(
    @SerialName("local_id") val localId: Long? = null,
    @SerialName("updated_at_ms") val updatedAtMs: Long = 0L,
    @SerialName("deleted_at_ms") val deletedAtMs: Long = 0L,
    val hash: String = "",
)

internal data class PlaylistChunkBuffer(
    var title: String,
    var description: String,
    var deletedAtMs: Long,
    var chunks: Int,
    val parts: MutableMap<Int, List<JsonElement>> = mutableMapOf(),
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

internal fun libraryPlaylistHash(
    title: String,
    description: String,
    videoIds: List<String>,
): String {
    // FNV-1a 64-bit, matching desktop `devicelink/library.rs`.
    var h = -3750763034362895579L // 0xcbf29ce484222325u64
    val prime = 1099511628211L // 0x100000001b3u64
    fun feed(bytes: ByteArray) {
        for (b in bytes) {
            h = h xor (b.toLong() and 0xffL)
            h *= prime
        }
        h = h xor 0xffL
        h *= prime
    }
    feed(title.encodeToByteArray())
    feed(description.encodeToByteArray())
    for (id in videoIds) {
        feed(id.encodeToByteArray())
    }
    return h.toULong().toString(16).padStart(16, '0')
}

internal fun newSyncUuid(): String {
    val b = Random.nextBytes(16)
    b[6] = ((b[6].toInt() and 0x0f) or 0x40).toByte()
    b[8] = ((b[8].toInt() and 0x3f) or 0x80).toByte()
    val h = b.joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }
    return "${h.substring(0, 8)}-${h.substring(8, 12)}-${h.substring(12, 16)}-${h.substring(16, 20)}-${h.substring(20)}"
}

internal fun trimLibraryTombstones(map: Map<String, Long>): Map<String, Long> {
    if (map.size <= MAX_LIB_TOMBSTONES) return map
    return map.entries
        .sortedByDescending { it.value }
        .take(MAX_LIB_TOMBSTONES)
        .associate { it.key to it.value }
}

@OptIn(ExperimentalTime::class)
internal fun LocalDateTime?.toEpochMsOr(fallback: Long): Long =
    this?.let {
        runCatching { it.toInstant(TimeZone.currentSystemDefault()).toEpochMilliseconds() }.getOrNull()
    } ?: fallback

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
