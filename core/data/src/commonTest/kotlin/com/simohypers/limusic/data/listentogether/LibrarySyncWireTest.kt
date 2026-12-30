package com.simohypers.limusic.data.listentogether

import com.simohypers.limusic.domain.data.entities.SongEntity
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LibrarySyncWireTest {
    @Test
    fun canonicalPlaylistIdStripsVlPrefix() {
        assertEquals("PL123abc", canonicalLibraryId("playlist", "VLPL123abc"))
        assertEquals("PL123abc", canonicalLibraryId("playlist", "PL123abc"))
        assertEquals("MPREb_123", canonicalLibraryId("album", "MPREb_123"))
        assertEquals("playlist:PL123abc", libraryItemKey("playlist", "VLPL123abc"))
    }

    @Test
    fun googleImageUrlFilterMatchesProtocol() {
        assertTrue(isGoogleImageUrl("https://lh3.googleusercontent.com/abc=w544-h544-l90-rj"))
        assertTrue(isGoogleImageUrl("https://yt3.ggpht.com/a"))
        assertTrue(isGoogleImageUrl("https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg"))
        assertFalse(isGoogleImageUrl("https://evil.example/a.jpg"))
        assertFalse(isGoogleImageUrl("http://i.ytimg.com/a.jpg"))
        assertFalse(isGoogleImageUrl("https://i.ytimg.com@evil.com/a"))
        assertFalse(isGoogleImageUrl("https://i.ytimg.com:8080/a"))
    }

    @Test
    fun libraryItemParsesAndDropsUnsafeCoverAndLocalIds() {
        val good =
            Json.parseToJsonElement(
                """{"kind":"playlist","id":"VLPLxyz","title":"Mix","subtitle":"Me","thumbnail":"https://evil.example/x.jpg","at_ms":12345}""",
            )
        val parsed = parseLibraryItem(good)
        assertNotNull(parsed)
        assertEquals("playlist", parsed.kind)
        assertEquals("PLxyz", parsed.id)
        assertEquals("Mix", parsed.title)
        assertEquals("Me", parsed.subtitle)
        assertNull(parsed.thumbnail)
        assertEquals(12345L, parsed.atMs)

        val local =
            Json.parseToJsonElement(
                """{"kind":"playlist","id":"LOCAL:/tmp/a","title":"No","at_ms":1}""",
            )
        assertNull(parseLibraryItem(local))

        val badKind =
            Json.parseToJsonElement(
                """{"kind":"song","id":"dQw4w9WgXcQ","title":"No","at_ms":1}""",
            )
        assertNull(parseLibraryItem(badKind))
    }

    @Test
    fun libraryItemMessagesChunkUnderLimit() {
        val items =
            (1..230).map { i ->
                WireLibraryItem(
                    kind = "album",
                    id = "MPREb_$i",
                    title = "Album $i",
                    subtitle = "Artist",
                    thumbnail = "https://lh3.googleusercontent.com/a",
                    atMs = i.toLong(),
                )
            }
        val removed = listOf(WireLibraryRemoved("artist", "UCgone", 999L))
        val msgs = buildLibraryItemMessages(items, removed)
        assertEquals(3, msgs.size)
        assertEquals(100, msgs[0]["items"]!!.jsonArray.size)
        assertEquals(100, msgs[1]["items"]!!.jsonArray.size)
        assertEquals(30, msgs[2]["items"]!!.jsonArray.size)
        assertEquals(1, msgs[2]["removed"]!!.jsonArray.size)
    }

    @Test
    fun syncSongRoundtripsAndRejectsLocalFiles() {
        val song =
            SongEntity(
                videoId = "dQw4w9WgXcQ",
                albumId = "MPREb_x",
                albumName = "Album",
                artistId = listOf("UCone", ""),
                artistName = listOf("One", "Two"),
                duration = "3:33",
                durationSeconds = 213,
                isAvailable = true,
                isExplicit = false,
                likeStatus = "",
                thumbnails = "https://lh3.googleusercontent.com/a",
                title = "Song",
                videoType = "MUSIC_VIDEO_TYPE_ATV",
                category = null,
                resultType = null,
            )
        val wire = song.toSyncSongWire()
        assertNotNull(wire)
        val back = wire.toSyncSongEntity(1_765_100_000_000L)
        assertNotNull(back)
        assertEquals("dQw4w9WgXcQ", back.videoId)
        assertEquals("Song", back.title)
        assertEquals(listOf("One", "Two"), back.artistName)
        assertEquals(listOf("UCone", ""), back.artistId)
        assertEquals("MPREb_x", back.albumId)
        assertEquals("Album", back.albumName)
        assertEquals(213, back.durationSeconds)
        assertEquals("3:33", back.duration)
        assertEquals("https://lh3.googleusercontent.com/a", back.thumbnails)

        val local = song.copy(videoId = "LOCAL:/home/me/a.mp3")
        assertNull(local.toSyncSongWire())
        assertNull(Json.parseToJsonElement("""{"id":"LOCAL:/a.mp3","title":"x"}""").toSyncSongEntity(1000L))
    }

    @Test
    fun playlistHashIsDeterministicAndOrderSensitive() {
        val h1 = libraryPlaylistHash("Mix", "", listOf("vid_1", "vid_2"))
        val h2 = libraryPlaylistHash("Mix", "", listOf("vid_1", "vid_2"))
        val h3 = libraryPlaylistHash("Mix", "", listOf("vid_2", "vid_1"))
        val h4 = libraryPlaylistHash("Other", "", listOf("vid_1", "vid_2"))
        assertEquals(h1, h2)
        assertEquals(16, h1.length)
        assertTrue(h1 != h3)
        assertTrue(h1 != h4)
    }

    @Test
    fun desktopPlaylistChunkWireShapeParses() {
        val desktopMsg =
            Json.parseToJsonElement(
                """{"kind":"sync_library_playlist","sync_id":"pl-1","title":"Road trip","description":"","updated_at_ms":1000,"deleted_at_ms":0,"chunk":0,"chunks":1,"tracks":[{"id":"dQw4w9WgXcQ","title":"Song","artists":[{"name":"One","id":"UCone"}],"album":{"name":"Album","id":"MPREb_x"},"duration_s":213,"thumbnail":"https://lh3.googleusercontent.com/a","video":false}]}""",
            ).jsonObject
        val tracks = desktopMsg["tracks"] as JsonArray
        assertEquals(1, tracks.size)
        val song = tracks[0].toSyncSongEntity(desktopMsg.long("updated_at_ms"))
        assertNotNull(song)
        assertEquals("dQw4w9WgXcQ", song.videoId)
        assertEquals("One", song.artistName?.first())
    }

    @Test
    fun reconcileSeedsNewItemsWithCurrentEpochAndAdvancesRemovals() {
        val now = 1_765_200_000_000L
        val first = reconcileSavedLedger(setOf("album:A"), emptyMap(), emptyMap(), now)
        assertEquals(now, first.items["album:A"])
        assertTrue(first.changed)

        // Removing A creates tombstone strictly newer than save epoch.
        val removed = reconcileSavedLedger(emptySet(), first.items, first.removed, now + 1000L)
        assertNull(removed.items["album:A"])
        assertEquals(now + 1000L, removed.removed["album:A"])

        // Re-adding A clears tombstone and advances past old tombstone even if clock lagged.
        val readded = reconcileSavedLedger(setOf("album:A"), removed.items, removed.removed, now + 500L)
        assertEquals(now + 1001L, readded.items["album:A"])
        assertNull(readded.removed["album:A"])
    }

    @Test
    fun mergeSavedItemsHandlesDifferentAndSameAlbumConflicts() {
        // Different albums: local has X@1000, Y@2000; phone removed X@1500.
        val diff =
            mergeSavedItems(
                incomingItems = emptyList(),
                incomingRemoved = listOf(WireLibraryRemoved("album", "X", 1500L)),
                existingPresentKeys = setOf("album:X", "album:Y"),
                prevItems = mapOf("album:X" to 1000L, "album:Y" to 2000L),
                prevRemoved = emptyMap(),
            )
        assertEquals(listOf("album" to "X"), diff.keysToRemove)
        assertNull(diff.items["album:X"])
        assertEquals(2000L, diff.items["album:Y"])
        assertEquals(1500L, diff.removed["album:X"])

        // Same album: phone removed X@1500, computer added X@2000 -> keep X.
        val newerAdd =
            mergeSavedItems(
                incomingItems = emptyList(),
                incomingRemoved = listOf(WireLibraryRemoved("album", "X", 1500L)),
                existingPresentKeys = setOf("album:X"),
                prevItems = mapOf("album:X" to 2000L),
                prevRemoved = emptyMap(),
            )
        assertTrue(newerAdd.keysToRemove.isEmpty())
        assertEquals(2000L, newerAdd.items["album:X"])

        // Same album exact-epoch tie: keep X added (integrity first).
        val tie =
            mergeSavedItems(
                incomingItems = emptyList(),
                incomingRemoved = listOf(WireLibraryRemoved("album", "X", 2000L)),
                existingPresentKeys = setOf("album:X"),
                prevItems = mapOf("album:X" to 2000L),
                prevRemoved = emptyMap(),
            )
        assertTrue(tie.keysToRemove.isEmpty())
        assertEquals(2000L, tie.items["album:X"])

        // Brand-new add when local has no tombstone is always kept.
        val fresh =
            mergeSavedItems(
                incomingItems = listOf(WireLibraryItem("album", "Z", "Z", null, null, 1000L)),
                incomingRemoved = emptyList(),
                existingPresentKeys = emptySet(),
                prevItems = emptyMap(),
                prevRemoved = emptyMap(),
            )
        assertEquals(listOf("Z"), fresh.itemsToAdd.map { it.id })
        assertEquals(1000L, fresh.items["album:Z"])
    }

    @Test
    fun equalEpochPlaylistTiesConvergeDeterministically() {
        assertTrue(shouldApplyRemotePlaylist(0L, 0L, "", 1000L, 0L, "aaa"))
        assertFalse(shouldApplyRemotePlaylist(2000L, 0L, "bbb", 1000L, 0L, "zzz"))
        // Integrity: edit beats delete at exact same timestamp.
        assertTrue(shouldApplyRemotePlaylist(0L, 1000L, "", 1000L, 0L, "aaa"))
        assertFalse(shouldApplyRemotePlaylist(1000L, 0L, "aaa", 0L, 1000L, ""))
        // Two deletes at same timestamp: no-op.
        assertFalse(shouldApplyRemotePlaylist(0L, 1000L, "", 0L, 1000L, ""))
        // Two edits at same timestamp: higher hash wins; equal hash no-op.
        assertTrue(shouldApplyRemotePlaylist(1000L, 0L, "0001", 1000L, 0L, "0002"))
        assertFalse(shouldApplyRemotePlaylist(1000L, 0L, "0002", 1000L, 0L, "0001"))
        assertFalse(shouldApplyRemotePlaylist(1000L, 0L, "0002", 1000L, 0L, "0002"))
    }

    @Test
    fun mergePlaylistTracksPreservesLocalAndStripsRemoteLocal() {
        val merged =
            mergePlaylistTracksPreservingLocal(
                remoteVideoIds = listOf("vid_a", "LOCAL:/remote/evil.mp3", "vid_b"),
                existingSongIds = listOf("vid_old", "LOCAL:/phone/a.mp3", "LOCAL:/phone/b.mp3"),
            )
        assertEquals(listOf("vid_a", "vid_b", "LOCAL:/phone/a.mp3", "LOCAL:/phone/b.mp3"), merged)
    }

    @Test
    fun playlistMetaPreservesDescriptionAndDefaultsWhenMissing() {
        val parser = Json { ignoreUnknownKeys = true }
        val legacy = parser.decodeFromString(
            LibraryPlaylistMeta.serializer(),
            """{"local_id":7,"updated_at_ms":1000,"deleted_at_ms":0,"hash":"abcd"}""",
        )
        assertEquals("", legacy.description)

        val withDesc =
            LibraryPlaylistMeta(
                localId = 7L,
                updatedAtMs = 2000L,
                deletedAtMs = 0L,
                hash = libraryPlaylistHash("Road trip", "Weekend drive", listOf("vid_1")),
                description = "Weekend drive",
            )
        val encoded = parser.encodeToString(LibraryPlaylistMeta.serializer(), withDesc)
        val decoded = parser.decodeFromString(LibraryPlaylistMeta.serializer(), encoded)
        assertEquals("Weekend drive", decoded.description)
        assertEquals(withDesc.hash, decoded.hash)
        assertTrue(decoded.hash != libraryPlaylistHash("Road trip", "", listOf("vid_1")))
    }

    @Test
    fun deviceSyncIsDisjointFromGoogleAccountItemsAndSpecialPlaylists() {
        assertFalse(isSyncablePlaylistId("LM"))
        assertFalse(isSyncablePlaylistId("VLLM"))
        assertFalse(isSyncablePlaylistId("RDAMVMabc"))
        assertTrue(isSyncablePlaylistId("VLPL123"))
        assertTrue(isSyncablePlaylistId("PL123"))

        val unsynced = setOf("album:LOCAL_1")
        val ledger = mapOf("album:PROMOTED_1" to 1000L)
        assertFalse(shouldIncludeInDeviceLibrary("album:GOOGLE_ONLY", unsynced, ledger))
        assertTrue(shouldIncludeInDeviceLibrary("album:LOCAL_1", unsynced, ledger))
        assertTrue(shouldIncludeInDeviceLibrary("album:PROMOTED_1", unsynced, ledger))

        // Signed in: pure Google-account rows are never modified by remote removal.
        assertFalse(shouldModifyRoomOnRemoteRemove("album:GOOGLE_ONLY", true, unsynced, ledger))
        assertTrue(shouldModifyRoomOnRemoteRemove("album:LOCAL_1", true, unsynced, ledger))
        assertTrue(shouldModifyRoomOnRemoteRemove("album:PROMOTED_1", true, unsynced, ledger))
        // Signed out: all Room rows are device-local.
        assertTrue(shouldModifyRoomOnRemoteRemove("album:GOOGLE_ONLY", false, unsynced, ledger))
    }
}
