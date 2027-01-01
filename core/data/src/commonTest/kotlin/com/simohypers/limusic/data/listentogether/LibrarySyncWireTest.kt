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
        val legacy =
            parser.decodeFromString(
                LibraryPlaylistMeta.serializer(),
                """{"local_id":7,"meta_updated_at_ms":1000,"meta_hash":"abcd"}""",
            )
        assertEquals("", legacy.description)

        val withDesc =
            LibraryPlaylistMeta(
                localId = 7L,
                metaUpdatedAtMs = 2000L,
                metaHash = playlistMetaHash("Road trip", "Weekend drive"),
                description = "Weekend drive",
                tracks = mapOf("vid_1" to LibraryTrackMeta(addedAtMs = 2000L, pos = "V", posUpdatedAtMs = 2000L)),
            )
        val encoded = parser.encodeToString(LibraryPlaylistMeta.serializer(), withDesc)
        val decoded = parser.decodeFromString(LibraryPlaylistMeta.serializer(), encoded)
        assertEquals("Weekend drive", decoded.description)
        assertEquals(withDesc.metaHash, decoded.metaHash)
        assertEquals(withDesc.tracks, decoded.tracks)
        assertTrue(decoded.metaHash != playlistMetaHash("Road trip", ""))
    }

    @Test
    fun desktopSongBySongPlaylistWireShapeParses() {
        val msg =
            Json.parseToJsonElement(
                """{"kind":"sync_library_playlist","sync_id":"pl-1","title":"Road trip","description":"Weekend","meta_updated_at_ms":1000,"updated_at_ms":1500,"deleted_at_ms":0,"chunk":0,"chunks":1,"tracks":[{"at_ms":1000,"pos":"V","pos_at_ms":1200,"song":{"id":"dQw4w9WgXcQ","title":"Song","artists":[{"name":"One","id":"UCone"}],"album":{"name":"Album","id":"MPREb_x"},"duration_s":213,"thumbnail":"https://lh3.googleusercontent.com/a","video":false}}],"removed_tracks":[{"id":"vid_old","at_ms":1500}]}""",
            ).jsonObject
        val tracks = parsePlaylistTrackEntries((msg["tracks"] as JsonArray).toList())
        assertEquals(1, tracks.size)
        assertEquals("dQw4w9WgXcQ", tracks[0].videoId)
        assertEquals(1000L, tracks[0].atMs)
        assertEquals("V", tracks[0].pos)
        assertEquals(1200L, tracks[0].posAtMs)
        assertEquals(listOf(WirePlaylistRemovedTrack("vid_old", 1500L)), parsePlaylistRemovedTracks(msg))
    }

    @Test
    fun reconcileSeedsNewItemsWithCurrentEpochAndAdvancesRemovals() {
        val now = 1_765_200_000_000L
        val first = reconcileSavedLedger(setOf("album:A"), emptyMap(), emptyMap(), now)
        assertEquals(now, first.items["album:A"])
        assertTrue(first.changed)

        val removed = reconcileSavedLedger(emptySet(), first.items, first.removed, now + 1000L)
        assertNull(removed.items["album:A"])
        assertEquals(now + 1000L, removed.removed["album:A"])

        val readded = reconcileSavedLedger(setOf("album:A"), removed.items, removed.removed, now + 500L)
        assertEquals(now + 1001L, readded.items["album:A"])
        assertNull(readded.removed["album:A"])
    }

    @Test
    fun mergeSavedItemsHandlesDifferentAndSameAlbumConflicts() {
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

        assertFalse(shouldModifyRoomOnRemoteRemove("album:GOOGLE_ONLY", true, unsynced))
        assertTrue(shouldModifyRoomOnRemoteRemove("album:LOCAL_1", true, unsynced))
        assertFalse(shouldModifyRoomOnRemoteRemove("album:PROMOTED_1", true, unsynced))
        assertTrue(shouldModifyRoomOnRemoteRemove("album:GOOGLE_ONLY", false, unsynced))
    }

    @Test
    fun playlistConcurrentAddsRenameRemoveReorderAndDeleteResurrect() {
        val base = 1_765_200_000_000L
        val initKeys = fracKeysN(null, null, 2)
        val s12 =
            LibraryPlaylistMeta(
                localId = 1L,
                metaUpdatedAtMs = base,
                metaHash = playlistMetaHash("Shared", ""),
                description = "",
                tracks =
                    mapOf(
                        "S1" to LibraryTrackMeta(base, initKeys[0], base),
                        "S2" to LibraryTrackMeta(base, initKeys[1], base),
                    ),
            )
        fun incomingOf(m: LibraryPlaylistMeta) =
            IncomingPlaylistState(
                metaUpdatedAtMs = m.metaUpdatedAtMs,
                metaHash = m.metaHash,
                description = m.description,
                tracks = m.tracks.entries.map { IncomingTrackEntry(it.key, it.value.addedAtMs, it.value.pos, it.value.posUpdatedAtMs) },
                removedTracks = m.removedTracks.entries.map { WirePlaylistRemovedTrack(it.key, it.value) },
                deletedAtMs = m.deletedAtMs,
            )

        // 1. Concurrent offline adds: Phone +S3@T1, Desktop +S4@T2 -> both kept!
        val kS3 = fracBetween(initKeys[1], null)
        val kS4 = fracBetween(kS3, null)
        val phoneAdd = s12.copy(tracks = s12.tracks + ("S3" to LibraryTrackMeta(base + 1000L, kS3, base + 1000L)))
        val desktopAdd = s12.copy(tracks = s12.tracks + ("S4" to LibraryTrackMeta(base + 2000L, kS4, base + 2000L)))
        val m1 = mergePlaylistState(desktopAdd, incomingOf(phoneAdd)).meta
        val m2 = mergePlaylistState(phoneAdd, incomingOf(desktopAdd)).meta
        assertEquals(m1.tracks, m2.tracks)
        assertEquals(listOf("S1", "S2", "S3", "S4"), resolvePlaylistOrder(m1.tracks))

        // 2. Rename@T4 + add S5@T3 -> new title/desc AND S5 kept!
        val kS5 = fracBetween(kS4, null)
        val phoneRename =
            m1.copy(
                metaUpdatedAtMs = base + 4000L,
                metaHash = playlistMetaHash("Renamed", "New Desc"),
                description = "New Desc",
            )
        val desktopAddS5 = m1.copy(tracks = m1.tracks + ("S5" to LibraryTrackMeta(base + 3000L, kS5, base + 3000L)))
        val r1 = mergePlaylistState(desktopAddS5, incomingOf(phoneRename))
        assertTrue(r1.applyMeta)
        assertEquals("New Desc", r1.meta.description)
        assertTrue("S5" in r1.meta.tracks)

        // 3. Remove S1@T5 + add S6@T6 -> S1 gone, S6 kept!
        val kS6 = fracBetween(kS5, null)
        val phoneRmS1 = r1.meta.copy(tracks = r1.meta.tracks - "S1", removedTracks = mapOf("S1" to base + 5000L))
        val desktopAddS6 = r1.meta.copy(tracks = r1.meta.tracks + ("S6" to LibraryTrackMeta(base + 6000L, kS6, base + 6000L)))
        val r2 = mergePlaylistState(desktopAddS6, incomingOf(phoneRmS1)).meta
        assertFalse("S1" in r2.tracks)
        assertTrue("S6" in r2.tracks)

        // 4. Move S3 before S2@T7 + append S7@T8 -> move preserved AND S7 appended!
        val movedS3Pos = fracBetween(null, initKeys[1])
        val kS7 = fracBetween(kS6, null)
        val phoneReorder =
            r2.copy(
                tracks = r2.tracks + ("S3" to r2.tracks["S3"]!!.copy(pos = movedS3Pos, posUpdatedAtMs = base + 7000L)),
            )
        val desktopAddS7 = r2.copy(tracks = r2.tracks + ("S7" to LibraryTrackMeta(base + 8000L, kS7, base + 8000L)))
        val r3 = mergePlaylistState(desktopAddS7, incomingOf(phoneReorder)).meta
        assertEquals(listOf("S3", "S2", "S4", "S5", "S6", "S7"), resolvePlaylistOrder(r3.tracks))

        // 5. Delete@T9 vs add S8@T10 -> alive with S8; delete@T11 > T10 -> deleted!
        val kS8 = fracBetween(kS7, null)
        val phoneDel = r3.copy(localId = null, tracks = emptyMap(), deletedAtMs = base + 9000L)
        val desktopAddS8 = r3.copy(tracks = r3.tracks + ("S8" to LibraryTrackMeta(base + 10_000L, kS8, base + 10_000L)))
        val alive = mergePlaylistState(phoneDel, incomingOf(desktopAddS8)).meta
        assertTrue(isPlaylistAlive(alive))
        assertTrue("S8" in alive.tracks)

        val phoneDel2 = alive.copy(localId = null, tracks = emptyMap(), deletedAtMs = base + 11_000L)
        val dead = mergePlaylistState(alive, incomingOf(phoneDel2)).meta
        assertFalse(isPlaylistAlive(dead))

        // 6. Same-song add vs remove (T1 < T2, T1 == T2, T1 > T2).
        val basePl =
            LibraryPlaylistMeta(
                localId = 1L,
                metaUpdatedAtMs = 1000L,
                metaHash = playlistMetaHash("T", ""),
                tracks = mapOf("S1" to LibraryTrackMeta(2000L, "V", 2000L)),
            )
        fun rmAt(at: Long) =
            IncomingPlaylistState(0L, "", "", emptyList(), listOf(WirePlaylistRemovedTrack("S1", at)), 0L)
        assertTrue("S1" in mergePlaylistState(basePl, rmAt(1999L)).meta.tracks)
        assertTrue("S1" in mergePlaylistState(basePl, rmAt(2000L)).meta.tracks)
        assertFalse("S1" in mergePlaylistState(basePl, rmAt(2001L)).meta.tracks)
    }

    private class XorShift64(private var state: Long) {
        fun nextLong(): Long {
            var x = state
            x = x xor (x shl 13)
            x = x xor (x ushr 7)
            x = x xor (x shl 17)
            state = x
            return x
        }

        fun nextInt(bound: Int): Int = ((nextLong() ushr 1) % bound.toLong()).toInt()

        fun signed(bound: Long): Long = ((nextLong() ushr 1) % (bound * 2L + 1L)) - bound
    }

    private class SimPeer(
        val id: String,
        var online: Boolean = false,
        val presentKeys: MutableSet<String> = mutableSetOf(),
        var items: Map<String, Long> = emptyMap(),
        var removed: Map<String, Long> = emptyMap(),
        val playlists: MutableMap<String, LibraryPlaylistMeta> = mutableMapOf(),
        val localTracks: MutableMap<String, List<String>> = mutableMapOf(),
    ) {
        fun reconcile(now: Long) {
            val res = reconcileSavedLedger(presentKeys, items, removed, now)
            items = res.items
            removed = res.removed
        }

        fun buildItemMsgs(): List<JsonObject> {
            val wireItems =
                presentKeys.map { key ->
                    val idx = key.indexOf(':')
                    val kind = key.substring(0, idx)
                    val rawId = key.substring(idx + 1)
                    WireLibraryItem(kind, rawId, rawId, null, null, items[key] ?: 1L)
                }
            val wireRemoved =
                removed.entries.map { (key, at) ->
                    val idx = key.indexOf(':')
                    WireLibraryRemoved(key.substring(0, idx), key.substring(idx + 1), at)
                }
            return buildLibraryItemMessages(wireItems, wireRemoved)
        }

        fun receiveItemMsg(msg: JsonObject): Boolean {
            val incomingItems = (msg["items"] as? JsonArray).orEmpty().mapNotNull(::parseLibraryItem)
            val incomingRemoved = (msg["removed"] as? JsonArray).orEmpty().mapNotNull(::parseLibraryRemoved)
            val outcome = mergeSavedItems(incomingItems, incomingRemoved, presentKeys, items, removed)
            outcome.itemsToAdd.forEach { presentKeys += libraryItemKey(it.kind, it.id) }
            outcome.keysToRemove.forEach { (k, rawId) -> presentKeys -= libraryItemKey(k, rawId) }
            items = outcome.items
            removed = outcome.removed
            return outcome.changed
        }

        fun receivePlaylist(
            syncId: String,
            remote: LibraryPlaylistMeta,
        ): Boolean {
            val local = playlists[syncId] ?: LibraryPlaylistMeta()
            val incoming =
                IncomingPlaylistState(
                    metaUpdatedAtMs = remote.metaUpdatedAtMs,
                    metaHash = remote.metaHash,
                    description = remote.description,
                    tracks = remote.tracks.entries.map { IncomingTrackEntry(it.key, it.value.addedAtMs, it.value.pos, it.value.posUpdatedAtMs) },
                    removedTracks = remote.removedTracks.entries.map { WirePlaylistRemovedTrack(it.key, it.value) },
                    deletedAtMs = remote.deletedAtMs,
                )
            val merge = mergePlaylistState(local, incoming)
            if (!merge.changed) return false
            playlists[syncId] = merge.meta
            if (isPlaylistAlive(merge.meta)) {
                val ordered = resolvePlaylistOrder(merge.meta.tracks)
                localTracks[syncId] = mergePlaylistTracksPreservingLocal(ordered, localTracks[syncId].orEmpty())
            } else {
                localTracks.remove(syncId)
            }
            return true
        }
    }

    @Test
    fun simultaneousStartDifferentAndSameAlbumAllOrderings() {
        val base = 1_765_200_000_000L
        data class Case(
            val label: String,
            val tRm: Long,
            val tAdd: Long,
            val diffAlbum: Boolean,
            val seedBoth: Boolean,
            val expectX: Boolean,
            val expectY: Boolean,
        )
        val cases =
            listOf(
                Case("diff_add_after_rm", base + 1000L, base + 2000L, true, false, false, true),
                Case("diff_add_before_rm", base + 2000L, base + 1000L, true, false, false, true),
                Case("same_add_after_rm", base + 1000L, base + 2000L, false, false, true, false),
                Case("same_rm_after_add", base + 2000L, base + 1000L, false, false, false, false),
                Case("same_exact_tie", base + 2000L, base + 2000L, false, false, true, false),
                Case("same_seeded_untouched_comp", base + 1000L, base, false, true, false, false),
            )
        val modes = listOf("phone_first", "desktop_first", "interleaved", "duplicated")

        for (c in cases) {
            for (mode in modes) {
                val desktop = SimPeer("desktop", online = true)
                val phone = SimPeer("phone", online = true)

                desktop.presentKeys += "album:X"
                desktop.reconcile(base)
                phone.presentKeys += "album:X"
                phone.reconcile(base)

                phone.presentKeys -= "album:X"
                phone.reconcile(c.tRm)
                if (c.diffAlbum) {
                    desktop.presentKeys += "album:Y"
                    desktop.reconcile(c.tAdd)
                } else if (!c.seedBoth) {
                    val rmBefore = minOf(base + 1L, c.tAdd - 1L)
                    desktop.presentKeys -= "album:X"
                    desktop.reconcile(rmBefore)
                    desktop.presentKeys += "album:X"
                    desktop.reconcile(c.tAdd)
                }

                val queue = mutableListOf<Triple<SimPeer, SimPeer, JsonObject>>()
                phone.buildItemMsgs().forEach { queue += Triple(phone, desktop, it) }
                desktop.buildItemMsgs().forEach { queue += Triple(desktop, phone, it) }

                when (mode) {
                    "phone_first" -> queue.sortBy { if (it.first.id == "phone") 0 else 1 }
                    "desktop_first" -> queue.sortBy { if (it.first.id == "desktop") 0 else 1 }
                    "interleaved" -> {
                        val rng = XorShift64(0x5eed1234L)
                        for (i in queue.lastIndex downTo 1) {
                            val j = rng.nextInt(i + 1)
                            val tmp = queue[i]
                            queue[i] = queue[j]
                            queue[j] = tmp
                        }
                    }
                    "duplicated" -> {
                        val copy = queue.toList()
                        queue.addAll(copy)
                    }
                }

                var steps = 0
                val rng = XorShift64(0xabc123L)
                while (queue.isNotEmpty()) {
                    assertTrue(steps < 200, "${c.label}/$mode did not terminate")
                    val (from, to, msg) =
                        if (mode == "interleaved" || mode == "duplicated") {
                            queue.removeAt(rng.nextInt(queue.size))
                        } else {
                            queue.removeAt(0)
                        }
                    steps++
                    if (to.receiveItemMsg(msg)) {
                        to.buildItemMsgs().forEach { queue += Triple(to, from, it) }
                    }
                }

                assertEquals(desktop.presentKeys, phone.presentKeys, "${c.label}/$mode present mismatch")
                assertEquals(desktop.items, phone.items, "${c.label}/$mode items mismatch")
                assertEquals(desktop.removed, phone.removed, "${c.label}/$mode removed mismatch")
                assertEquals(c.expectX, "album:X" in desktop.presentKeys, "${c.label}/$mode wrong X")
                assertEquals(c.expectY, "album:Y" in desktop.presentKeys, "${c.label}/$mode wrong Y")
            }
        }
    }

    @Test
    fun threePeerChaosConvergenceWithClockSkewAndReordering() {
        val peers = listOf(SimPeer("phoneA"), SimPeer("desktop"), SimPeer("phoneB"))
        val byId = peers.associateBy { it.id }
        val rng = XorShift64(0x2026_1231_0001L)
        var logicalNow = 1_765_200_000_000L
        val itemQueue = mutableListOf<Triple<SimPeer, SimPeer, JsonObject>>()
        val plQueue = mutableListOf<Triple<SimPeer, SimPeer, Pair<String, LibraryPlaylistMeta>>>()
        val deletedPlaylists = mutableSetOf<String>()
        val localOwners = mutableMapOf<Pair<String, String>, String>()

        fun broadcastItems(from: SimPeer, excludeId: String? = null) {
            if (!from.online) return
            val msgs = from.buildItemMsgs()
            peers.filter { it.online && it.id != from.id && it.id != excludeId }.forEach { to ->
                msgs.forEach { itemQueue += Triple(from, to, it) }
            }
        }

        fun broadcastPlaylist(from: SimPeer, sid: String, excludeId: String? = null) {
            if (!from.online) return
            val st = from.playlists[sid] ?: return
            peers.filter { it.online && it.id != from.id && it.id != excludeId }.forEach { to ->
                plQueue += Triple(from, to, sid to st)
            }
        }

        fun drainRandom(maxSteps: Int, dupPct: Int) {
            var steps = 0
            while (itemQueue.isNotEmpty() || plQueue.isNotEmpty()) {
                assertTrue(steps < maxSteps, "chaos sync did not terminate after $steps steps")
                steps++
                if (itemQueue.isNotEmpty() && (plQueue.isEmpty() || rng.nextInt(2) == 0)) {
                    val (from, to, msg) = itemQueue.removeAt(rng.nextInt(itemQueue.size))
                    if (from.online && to.online) {
                        if (to.receiveItemMsg(msg)) broadcastItems(to, from.id)
                        if (rng.nextInt(100) < dupPct) {
                            if (to.receiveItemMsg(msg)) broadcastItems(to, from.id)
                        }
                    }
                } else {
                    val (from, to, entry) = plQueue.removeAt(rng.nextInt(plQueue.size))
                    if (from.online && to.online) {
                        if (to.receivePlaylist(entry.first, entry.second)) {
                            broadcastPlaylist(to, entry.first, from.id)
                        }
                        if (rng.nextInt(100) < dupPct) {
                            if (to.receivePlaylist(entry.first, entry.second)) {
                                broadcastPlaylist(to, entry.first, from.id)
                            }
                        }
                    }
                }
            }
        }

        for (round in 0 until 150) {
            logicalNow += 1000L
            val toggle = peers[rng.nextInt(peers.size)]
            val nowOnline = rng.nextInt(100) < 70
            if (nowOnline && !toggle.online) {
                toggle.online = true
                peers.filter { it.online && it.id != toggle.id }.forEach { other ->
                    toggle.buildItemMsgs().forEach { itemQueue += Triple(toggle, other, it) }
                    other.buildItemMsgs().forEach { itemQueue += Triple(other, toggle, it) }
                    toggle.playlists.forEach { (sid, st) -> plQueue += Triple(toggle, other, sid to st) }
                    other.playlists.forEach { (sid, st) -> plQueue += Triple(other, toggle, sid to st) }
                }
            } else if (!nowOnline) {
                toggle.online = false
                itemQueue.removeAll { it.first.id == toggle.id || it.second.id == toggle.id }
                plQueue.removeAll { it.first.id == toggle.id || it.second.id == toggle.id }
            }

            val actor = peers[rng.nextInt(peers.size)]
            val skewedNow = logicalNow + rng.signed(60_000L)
            when (rng.nextInt(5)) {
                0, 1 -> {
                    val slot = rng.nextInt(12)
                    val (kind, rawId) =
                        when (slot % 4) {
                            0 -> "album" to "MPREb_C$slot"
                            1 -> "artist" to "UC_C$slot"
                            2 -> "playlist" to "VLPL_C$slot"
                            else -> "playlist" to "PL_C$slot"
                        }
                    val key = libraryItemKey(kind, rawId)
                    if (rng.nextInt(2) == 0) actor.presentKeys += key else actor.presentKeys -= key
                    actor.reconcile(skewedNow)
                    broadcastItems(actor)
                }
                2 -> {
                    val sid = "pl-${rng.nextInt(6)}"
                    val prev = actor.playlists[sid]
                    val nextTs = maxOf(skewedNow, (prev?.let { maxOf(playlistAliveTs(it), it.deletedAtMs) } ?: 0L) + 1L)
                    val localTrack = localOwners[actor.id to sid] ?: "LOCAL:/${actor.id}/$sid.mp3"
                    localOwners[actor.id to sid] = localTrack
                    val initIds = listOf("vid_a_${round % 4}", "vid_b_${round % 3}")
                    val initKeys = fracKeysN(null, null, initIds.size)
                    val meta =
                        LibraryPlaylistMeta(
                            localId = 1L,
                            metaUpdatedAtMs = nextTs,
                            metaHash = playlistMetaHash("Mix $round", "Desc ${actor.id} $round"),
                            description = "Desc ${actor.id} $round",
                            tracks =
                                initIds.zip(initKeys).associate { (id, pos) ->
                                    id to LibraryTrackMeta(addedAtMs = nextTs, pos = pos, posUpdatedAtMs = nextTs)
                                },
                            removedTracks = prev?.removedTracks.orEmpty(),
                            deletedAtMs = prev?.deletedAtMs ?: 0L,
                        )
                    actor.playlists[sid] = meta
                    actor.localTracks[sid] = initIds + localTrack
                    broadcastPlaylist(actor, sid)
                }
                3 -> {
                    val sid = actor.playlists.keys.elementAtOrNull(rng.nextInt(maxOf(1, actor.playlists.size)))
                    if (sid != null) {
                        val prev = actor.playlists[sid]!!
                        if (isPlaylistAlive(prev)) {
                            val nextTs = maxOf(skewedNow, maxOf(playlistAliveTs(prev), prev.deletedAtMs) + 1L)
                            val updated =
                                when (rng.nextInt(4)) {
                                    0 ->
                                        prev.copy(
                                            metaUpdatedAtMs = nextTs,
                                            metaHash = playlistMetaHash("Edited $round", prev.description),
                                        )
                                    1 -> {
                                        val vid = "vid_e_$round"
                                        val tailPos = prev.tracks.values.maxOfOrNull { it.pos }
                                        val newPos = fracBetween(tailPos, null)
                                        prev.copy(
                                            tracks = prev.tracks + (vid to LibraryTrackMeta(nextTs, newPos, nextTs)),
                                            removedTracks = prev.removedTracks - vid,
                                        )
                                    }
                                    2 -> {
                                        val rm = prev.tracks.keys.firstOrNull()
                                        if (rm != null) {
                                            prev.copy(
                                                tracks = prev.tracks - rm,
                                                removedTracks = prev.removedTracks + (rm to nextTs),
                                            )
                                        } else {
                                            prev
                                        }
                                    }
                                    else -> {
                                        val ordered = resolvePlaylistOrder(prev.tracks)
                                        if (ordered.size > 1) {
                                            val moved = ordered.last()
                                            val headPos = prev.tracks[ordered.first()]!!.pos
                                            val newPos = fracBetween(null, headPos)
                                            prev.copy(
                                                tracks = prev.tracks + (moved to prev.tracks[moved]!!.copy(pos = newPos, posUpdatedAtMs = nextTs)),
                                            )
                                        } else {
                                            prev
                                        }
                                    }
                                }
                            actor.playlists[sid] = updated
                            val ordered = resolvePlaylistOrder(updated.tracks)
                            actor.localTracks[sid] = mergePlaylistTracksPreservingLocal(ordered, actor.localTracks[sid].orEmpty())
                            broadcastPlaylist(actor, sid)
                        }
                    }
                }
                else -> {
                    val sid = actor.playlists.keys.elementAtOrNull(rng.nextInt(maxOf(1, actor.playlists.size)))
                    if (sid != null) {
                        val prev = actor.playlists[sid]!!
                        if (isPlaylistAlive(prev)) {
                            val nextTs = maxOf(skewedNow, maxOf(playlistAliveTs(prev), prev.deletedAtMs) + 1L)
                            actor.playlists[sid] =
                                prev.copy(
                                    localId = null,
                                    tracks = emptyMap(),
                                    deletedAtMs = nextTs,
                                )
                            actor.localTracks.remove(sid)
                            deletedPlaylists += sid
                            localOwners.remove(actor.id to sid)
                            broadcastPlaylist(actor, sid)
                        }
                    }
                }
            }
            drainRandom(maxSteps = 4000, dupPct = 25)
        }

        peers.forEach { it.online = true }
        peers.forEach { a ->
            peers.filter { it.id != a.id }.forEach { b ->
                a.buildItemMsgs().forEach { itemQueue += Triple(a, b, it) }
                a.playlists.forEach { (sid, st) -> plQueue += Triple(a, b, sid to st) }
            }
        }
        drainRandom(maxSteps = 10_000, dupPct = 20)

        val ref = byId["phoneA"]!!
        for (p in peers) {
            assertEquals(ref.presentKeys, p.presentKeys, "presentKeys mismatch on ${p.id}")
            assertEquals(ref.items, p.items, "items mismatch on ${p.id}")
            assertEquals(ref.removed, p.removed, "removed mismatch on ${p.id}")
            assertEquals(ref.playlists.keys, p.playlists.keys, "playlist keys mismatch on ${p.id}")
            for ((sid, refPl) in ref.playlists) {
                val pPl = p.playlists[sid]!!
                assertEquals(isPlaylistAlive(refPl), isPlaylistAlive(pPl), "alive mismatch for $sid on ${p.id}")
                assertEquals(refPl.metaUpdatedAtMs, pPl.metaUpdatedAtMs, "metaUpdated mismatch for $sid on ${p.id}")
                assertEquals(refPl.metaHash, pPl.metaHash, "metaHash mismatch for $sid on ${p.id}")
                assertEquals(refPl.description, pPl.description, "desc mismatch for $sid on ${p.id}")
                assertEquals(refPl.deletedAtMs, pPl.deletedAtMs, "deleted mismatch for $sid on ${p.id}")
                assertEquals(refPl.tracks, pPl.tracks, "tracks mismatch for $sid on ${p.id}")
                assertEquals(refPl.removedTracks, pPl.removedTracks, "removedTracks mismatch for $sid on ${p.id}")
                assertEquals(
                    resolvePlaylistOrder(refPl.tracks),
                    resolvePlaylistOrder(pPl.tracks),
                    "order mismatch for $sid on ${p.id}",
                )
                p.localTracks[sid].orEmpty().filter { it.startsWith("LOCAL:") }.forEach { localId ->
                    assertTrue(
                        localId.startsWith("LOCAL:/${p.id}/"),
                        "peer ${p.id} leaked foreign local track $localId in $sid",
                    )
                }
                if (isPlaylistAlive(pPl) && sid !in deletedPlaylists) {
                    localOwners[p.id to sid]?.let { expected ->
                        assertTrue(expected in p.localTracks[sid].orEmpty(), "peer ${p.id} lost $expected in $sid")
                    }
                }
            }
        }
    }

    @Test
    fun signedInGoogleAccountIsolationPreventsResurrectionAndRemoteUnlike() {
        val loggedIn = true
        val roomLiked = mutableSetOf("album:GOOGLE_ONLY", "album:SHARED_ID", "album:LOCAL_DEV")
        val unsynced = mutableSetOf("album:LOCAL_DEV")
        var ledgerItems = mapOf("album:LOCAL_DEV" to 1000L)
        var ledgerRemoved = mapOf("album:GOOGLE_ONLY" to 5000L)

        val exported = roomLiked.filter { shouldIncludeInDeviceLibrary(it, unsynced, ledgerItems) }.toSet()
        assertEquals(setOf("album:LOCAL_DEV"), exported)

        val devicePresent =
            roomLiked.filterTo(mutableSetOf()) { shouldIncludeInDeviceLibrary(it, unsynced, ledgerItems) }
        val googleOwned = roomLiked.filterTo(mutableSetOf()) { loggedIn && it !in unsynced }
        val staleAdd =
            mergeSavedItems(
                incomingItems = listOf(WireLibraryItem("album", "GOOGLE_ONLY", "G", null, null, 2000L)),
                incomingRemoved = emptyList(),
                existingPresentKeys = devicePresent,
                prevItems = ledgerItems,
                prevRemoved = ledgerRemoved,
            )
        assertTrue(staleAdd.itemsToAdd.isEmpty())
        assertNull(staleAdd.items["album:GOOGLE_ONLY"])
        assertEquals(5000L, staleAdd.removed["album:GOOGLE_ONLY"])

        val sharedAdd =
            mergeSavedItems(
                incomingItems = listOf(WireLibraryItem("album", "SHARED_ID", "S", null, null, 3000L)),
                incomingRemoved = emptyList(),
                existingPresentKeys = devicePresent,
                prevItems = ledgerItems,
                prevRemoved = ledgerRemoved,
            )
        sharedAdd.itemsToAdd.forEach { item ->
            val key = libraryItemKey(item.kind, item.id)
            if (key !in googleOwned) unsynced += key
        }
        assertFalse("album:SHARED_ID" in unsynced)
        ledgerItems = sharedAdd.items
        ledgerRemoved = sharedAdd.removed

        val sharedRm =
            mergeSavedItems(
                incomingItems = emptyList(),
                incomingRemoved = listOf(WireLibraryRemoved("album", "SHARED_ID", 4000L)),
                existingPresentKeys = devicePresent + "album:SHARED_ID",
                prevItems = ledgerItems,
                prevRemoved = ledgerRemoved,
            )
        sharedRm.keysToRemove.forEach { (k, id) ->
            val key = libraryItemKey(k, id)
            if (shouldModifyRoomOnRemoteRemove(key, loggedIn, unsynced)) {
                unsynced -= key
                roomLiked -= key
            }
        }
        assertTrue("album:SHARED_ID" in roomLiked, "Google Room row must never be unliked")

        val devRm =
            mergeSavedItems(
                incomingItems = emptyList(),
                incomingRemoved = listOf(WireLibraryRemoved("album", "LOCAL_DEV", 6000L)),
                existingPresentKeys = devicePresent,
                prevItems = sharedRm.items,
                prevRemoved = sharedRm.removed,
            )
        devRm.keysToRemove.forEach { (k, id) ->
            val key = libraryItemKey(k, id)
            if (shouldModifyRoomOnRemoteRemove(key, loggedIn, unsynced)) {
                unsynced -= key
                roomLiked -= key
            }
        }
        assertFalse("album:LOCAL_DEV" in roomLiked)
        assertFalse("album:LOCAL_DEV" in unsynced)

        roomLiked += "album:PROMOTED"
        unsynced -= "album:PROMOTED"
        assertFalse(shouldModifyRoomOnRemoteRemove("album:PROMOTED", loggedIn, unsynced))
    }

    @Test
    fun crossPlatformPlaylistFnvVectorsMatchDesktop() {
        assertEquals("36ee1a38a7afa094", playlistMetaHash("Road trip", ""))
        assertEquals("0babf7c3b3dcb44d", playlistMetaHash("Café Mix 🎵", "Música & chill — 2026"))
    }

    @Test
    fun crossPlatformFractionalIndexingVectorsMatchDesktop() {
        assertEquals("V", fracBetween(null, null))
        assertEquals("F", fracBetween(null, "V"))
        assertEquals("k", fracBetween("V", null))
        assertEquals("0V", fracBetween("0", "1"))
        assertEquals("a0k", fracBetween("a0V", "a1"))
        assertEquals("aF", fracBetween("a", "aV"))
        assertEquals(emptyList(), fracKeysN(null, null, 0))
        assertEquals(listOf("V"), fracKeysN(null, null, 1))
        assertEquals(listOf("F", "V", "k"), fracKeysN(null, null, 3))
        assertEquals(listOf("7", "F", "V", "k"), fracKeysN(null, null, 4))
        assertTrue(isValidFracKey("V"))
        assertTrue(isValidFracKey("0V"))
        assertFalse(isValidFracKey(""))
        assertFalse(isValidFracKey("a0"))
        assertFalse(isValidFracKey("a-b"))
        val fallback = fracBetween("k", "F")
        assertTrue(fallback > "k")
        assertTrue(isValidFracKey(fallback))
    }

    @Test
    fun playlistConcurrentIndependentAndConflictingReorders() {
        val base = 1_765_200_000_000L
        val keys = fracKeysN(null, null, 4)
        fun mkBase() =
            LibraryPlaylistMeta(
                localId = 1L,
                metaUpdatedAtMs = base,
                metaHash = playlistMetaHash("Reorder", ""),
                tracks =
                    mapOf(
                        "S1" to LibraryTrackMeta(base, keys[0], base),
                        "S2" to LibraryTrackMeta(base, keys[1], base),
                        "S3" to LibraryTrackMeta(base, keys[2], base),
                        "S4" to LibraryTrackMeta(base, keys[3], base),
                    ),
            )
        fun incomingOf(m: LibraryPlaylistMeta) =
            IncomingPlaylistState(
                metaUpdatedAtMs = m.metaUpdatedAtMs,
                metaHash = m.metaHash,
                description = m.description,
                tracks = m.tracks.entries.map { IncomingTrackEntry(it.key, it.value.addedAtMs, it.value.pos, it.value.posUpdatedAtMs) },
                removedTracks = m.removedTracks.entries.map { WirePlaylistRemovedTrack(it.key, it.value) },
                deletedAtMs = m.deletedAtMs,
            )

        // 1. Independent moves: A moves S4 before S1; B moves S1 after S4.
        val devA = mkBase().let { it.copy(tracks = it.tracks + ("S4" to it.tracks["S4"]!!.copy(pos = fracBetween(null, keys[0]), posUpdatedAtMs = base + 1000L))) }
        val devB = mkBase().let { it.copy(tracks = it.tracks + ("S1" to it.tracks["S1"]!!.copy(pos = fracBetween(keys[3], null), posUpdatedAtMs = base + 2000L))) }
        val ab = mergePlaylistState(devA, incomingOf(devB)).meta
        val ba = mergePlaylistState(devB, incomingOf(devA)).meta
        assertEquals(ab.tracks, ba.tracks)
        assertEquals(listOf("S4", "S2", "S3", "S1"), resolvePlaylistOrder(ab.tracks))

        // 2. Conflicting move of the same track S2: zero duplicates, newer posAtMs wins.
        val posEarly = fracBetween(null, keys[0])
        val posLate = fracBetween(keys[3], null)
        val c1 = mkBase().let { it.copy(tracks = it.tracks + ("S2" to it.tracks["S2"]!!.copy(pos = posEarly, posUpdatedAtMs = base + 1000L))) }
        val c2 = mkBase().let { it.copy(tracks = it.tracks + ("S2" to it.tracks["S2"]!!.copy(pos = posLate, posUpdatedAtMs = base + 2000L))) }
        val mc1 = mergePlaylistState(c1, incomingOf(c2)).meta
        val mc2 = mergePlaylistState(c2, incomingOf(c1)).meta
        assertEquals(4, mc1.tracks.size)
        assertEquals(mc1.tracks, mc2.tracks)
        assertEquals(posLate, mc1.tracks["S2"]!!.pos)

        // Exact timestamp tie broken deterministically by lexicographical max pos.
        val tie1 = mkBase().let { it.copy(tracks = it.tracks + ("S2" to it.tracks["S2"]!!.copy(pos = posEarly, posUpdatedAtMs = base + 5000L))) }
        val tie2 = mkBase().let { it.copy(tracks = it.tracks + ("S2" to it.tracks["S2"]!!.copy(pos = posLate, posUpdatedAtMs = base + 5000L))) }
        val mt1 = mergePlaylistState(tie1, incomingOf(tie2)).meta
        val mt2 = mergePlaylistState(tie2, incomingOf(tie1)).meta
        assertEquals(mt1.tracks, mt2.tracks)
        assertEquals(posLate, mt1.tracks["S2"]!!.pos)
    }

    @Test
    fun playlistConcurrentArbitraryPositionInserts() {
        val base = 1_765_200_000_000L
        val keys = fracKeysN(null, null, 2)
        fun mkBase() =
            LibraryPlaylistMeta(
                localId = 1L,
                metaUpdatedAtMs = base,
                metaHash = playlistMetaHash("Inserts", ""),
                tracks =
                    mapOf(
                        "A" to LibraryTrackMeta(base, keys[0], base),
                        "B" to LibraryTrackMeta(base, keys[1], base),
                    ),
            )
        fun incomingOf(m: LibraryPlaylistMeta) =
            IncomingPlaylistState(
                metaUpdatedAtMs = m.metaUpdatedAtMs,
                metaHash = m.metaHash,
                description = m.description,
                tracks = m.tracks.entries.map { IncomingTrackEntry(it.key, it.value.addedAtMs, it.value.pos, it.value.posUpdatedAtMs) },
                removedTracks = emptyList(),
                deletedAtMs = 0L,
            )

        val p1 = mkBase().let { it.copy(tracks = it.tracks + ("HEAD" to LibraryTrackMeta(base + 1000L, fracBetween(null, keys[0]), base + 1000L))) }
        val p2 = mkBase().let { it.copy(tracks = it.tracks + ("MID" to LibraryTrackMeta(base + 2000L, fracBetween(keys[0], keys[1]), base + 2000L))) }
        val p3 = mkBase().let { it.copy(tracks = it.tracks + ("TAIL" to LibraryTrackMeta(base + 3000L, fracBetween(keys[1], null), base + 3000L))) }

        val m12 = mergePlaylistState(p1, incomingOf(p2)).meta
        val m123 = mergePlaylistState(m12, incomingOf(p3)).meta
        val m32 = mergePlaylistState(p3, incomingOf(p2)).meta
        val m321 = mergePlaylistState(m32, incomingOf(p1)).meta
        assertEquals(m123.tracks, m321.tracks)
        assertEquals(listOf("HEAD", "A", "MID", "B", "TAIL"), resolvePlaylistOrder(m123.tracks))
    }
}
