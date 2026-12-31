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

        // Signed in: pure Google-account rows (even if previously seen in ledger) are never modified.
        assertFalse(shouldModifyRoomOnRemoteRemove("album:GOOGLE_ONLY", true, unsynced))
        assertTrue(shouldModifyRoomOnRemoteRemove("album:LOCAL_1", true, unsynced))
        assertFalse(shouldModifyRoomOnRemoteRemove("album:PROMOTED_1", true, unsynced))
        // Signed out: all Room rows are device-local.
        assertTrue(shouldModifyRoomOnRemoteRemove("album:GOOGLE_ONLY", false, unsynced))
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

    private data class SimPlaylistState(
        val alive: Boolean,
        val updatedAtMs: Long,
        val deletedAtMs: Long,
        val title: String,
        val description: String,
        val shareableIds: List<String>,
        val localTracks: List<String>,
    ) {
        val hash: String
            get() = if (alive) libraryPlaylistHash(title, description, shareableIds) else ""
    }

    private class SimPeer(
        val id: String,
        var online: Boolean = false,
        val presentKeys: MutableSet<String> = mutableSetOf(),
        var items: Map<String, Long> = emptyMap(),
        var removed: Map<String, Long> = emptyMap(),
        val playlists: MutableMap<String, SimPlaylistState> = mutableMapOf(),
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
            remote: SimPlaylistState,
        ): Boolean {
            val local = playlists[syncId]
            val apply =
                shouldApplyRemotePlaylist(
                    localUpdatedMs = local?.updatedAtMs ?: 0L,
                    localDeletedMs = local?.deletedAtMs ?: 0L,
                    localHash = local?.hash.orEmpty(),
                    remoteUpdatedMs = remote.updatedAtMs,
                    remoteDeletedMs = remote.deletedAtMs,
                    remoteHash = remote.hash,
                )
            if (!apply) return false
            playlists[syncId] =
                if (remote.deletedAtMs > remote.updatedAtMs) {
                    SimPlaylistState(false, remote.updatedAtMs, remote.deletedAtMs, "", "", emptyList(), emptyList())
                } else {
                    val merged = mergePlaylistTracksPreservingLocal(remote.shareableIds, local?.localTracks.orEmpty())
                    val shareable = merged.filterNot { it.startsWith("LOCAL:") }
                    val locals = merged.filter { it.startsWith("LOCAL:") }
                    SimPlaylistState(
                        alive = true,
                        updatedAtMs = remote.updatedAtMs,
                        deletedAtMs = 0L,
                        title = remote.title,
                        description = remote.description,
                        shareableIds = shareable,
                        localTracks = locals,
                    )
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

                // Both start with album:X seeded at base.
                desktop.presentKeys += "album:X"
                desktop.reconcile(base)
                phone.presentKeys += "album:X"
                phone.reconcile(base)

                // Offline mutations.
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

                // Simultaneous start: both send full state.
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
        val plQueue = mutableListOf<Triple<SimPeer, SimPeer, Pair<String, SimPlaylistState>>>()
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
            val state = from.playlists[sid] ?: return
            peers.filter { it.online && it.id != from.id && it.id != excludeId }.forEach { to ->
                plQueue += Triple(from, to, sid to state)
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
                    val nextTs = maxOf(skewedNow, (prev?.let { maxOf(it.updatedAtMs, it.deletedAtMs) } ?: 0L) + 1L)
                    val localTrack = localOwners[actor.id to sid] ?: "LOCAL:/${actor.id}/$sid.mp3"
                    localOwners[actor.id to sid] = localTrack
                    actor.playlists[sid] =
                        SimPlaylistState(
                            alive = true,
                            updatedAtMs = nextTs,
                            deletedAtMs = 0L,
                            title = "Mix $round",
                            description = "Desc ${actor.id} $round",
                            shareableIds = listOf("vid_a_${round % 4}", "vid_b_${round % 3}"),
                            localTracks = listOf(localTrack),
                        )
                    broadcastPlaylist(actor, sid)
                }
                3 -> {
                    val sid = actor.playlists.keys.elementAtOrNull(rng.nextInt(maxOf(1, actor.playlists.size)))
                    if (sid != null) {
                        val prev = actor.playlists[sid]!!
                        if (prev.alive) {
                            val nextTs = maxOf(skewedNow, maxOf(prev.updatedAtMs, prev.deletedAtMs) + 1L)
                            actor.playlists[sid] =
                                prev.copy(
                                    title = "Edited $round",
                                    shareableIds = (prev.shareableIds + "vid_e_$round").distinct(),
                                    updatedAtMs = nextTs,
                                    deletedAtMs = 0L,
                                )
                            broadcastPlaylist(actor, sid)
                        }
                    }
                }
                else -> {
                    val sid = actor.playlists.keys.elementAtOrNull(rng.nextInt(maxOf(1, actor.playlists.size)))
                    if (sid != null) {
                        val prev = actor.playlists[sid]!!
                        if (prev.alive) {
                            val nextTs = maxOf(skewedNow, maxOf(prev.updatedAtMs, prev.deletedAtMs) + 1L)
                            actor.playlists[sid] = SimPlaylistState(false, prev.updatedAtMs, nextTs, "", "", emptyList(), emptyList())
                            deletedPlaylists += sid
                            localOwners.remove(actor.id to sid)
                            broadcastPlaylist(actor, sid)
                        }
                    }
                }
            }
            drainRandom(maxSteps = 4000, dupPct = 25)
        }

        // Heal network and perform full mutual exchange.
        peers.forEach { it.online = true }
        peers.forEach { a ->
            peers.filter { it.id != a.id }.forEach { b ->
                a.buildItemMsgs().forEach { itemQueue += Triple(a, b, it) }
                a.playlists.forEach { (sid, st) -> plQueue += Triple(a, b, sid to st) }
            }
        }
        drainRandom(maxSteps = 10_000, dupPct = 20)

        // All 3 peers must converge identically.
        val ref = byId["phoneA"]!!
        for (p in peers) {
            assertEquals(ref.presentKeys, p.presentKeys, "presentKeys mismatch on ${p.id}")
            assertEquals(ref.items, p.items, "items mismatch on ${p.id}")
            assertEquals(ref.removed, p.removed, "removed mismatch on ${p.id}")
            assertEquals(ref.playlists.keys, p.playlists.keys, "playlist keys mismatch on ${p.id}")
            for ((sid, refPl) in ref.playlists) {
                val pPl = p.playlists[sid]!!
                assertEquals(refPl.alive, pPl.alive, "alive mismatch for $sid on ${p.id}")
                assertEquals(refPl.updatedAtMs, pPl.updatedAtMs, "updated mismatch for $sid on ${p.id}")
                assertEquals(refPl.deletedAtMs, pPl.deletedAtMs, "deleted mismatch for $sid on ${p.id}")
                assertEquals(refPl.title, pPl.title, "title mismatch for $sid on ${p.id}")
                assertEquals(refPl.description, pPl.description, "desc mismatch for $sid on ${p.id}")
                assertEquals(refPl.shareableIds, pPl.shareableIds, "tracks mismatch for $sid on ${p.id}")
                // No foreign LOCAL: track may ever leak across peers.
                pPl.localTracks.forEach { localId ->
                    assertTrue(
                        localId.startsWith("LOCAL:/${p.id}/"),
                        "peer ${p.id} leaked foreign local track $localId in $sid",
                    )
                }
                if (pPl.alive && sid !in deletedPlaylists) {
                    localOwners[p.id to sid]?.let { expected ->
                        assertTrue(expected in pPl.localTracks, "peer ${p.id} lost $expected in $sid")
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

        // 1. Export filter excludes pure Google rows.
        val exported = roomLiked.filter { shouldIncludeInDeviceLibrary(it, unsynced, ledgerItems) }.toSet()
        assertEquals(setOf("album:LOCAL_DEV"), exported)

        // 2. Stale remote add for tombstoned album:GOOGLE_ONLY must NOT resurrect it even though Room has it.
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

        // 3. Remote add then remote remove for album:SHARED_ID (also in Google Room) never touches Google Room.
        val sharedAdd =
            mergeSavedItems(
                incomingItems = listOf(WireLibraryItem("album", "SHARED_ID", "S", null, null, 3000L)),
                incomingRemoved = emptyList(),
                existingPresentKeys = devicePresent,
                prevItems = ledgerItems,
                prevRemoved = ledgerRemoved,
            )
        // Filtered by googleOwnedPresent -> neither Room nor unsynced modified.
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

        // 4. Remote remove of non-Google album:LOCAL_DEV DOES unlike Room and clear unsynced.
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

        // 5. Promoting a device-local item to Google (clearing unsynced) protects it from later remote remove.
        roomLiked += "album:PROMOTED"
        unsynced -= "album:PROMOTED"
        assertFalse(shouldModifyRoomOnRemoteRemove("album:PROMOTED", loggedIn, unsynced))
    }

    @Test
    fun crossPlatformPlaylistHashMatchesDesktopVectors() {
        assertEquals("374d72a1bc0b1153", libraryPlaylistHash("Road trip", "", listOf("vid_1", "vid_2")))
        assertEquals("db83dbf8e97e759a", libraryPlaylistHash("Road trip", "Weekend drive", listOf("vid_1", "vid_2")))
        assertEquals(
            "008a065130ea9b70",
            libraryPlaylistHash("Café Mix 🎵", "Música & chill — 2026", listOf("dQw4w9WgXcQ", "abc-123_XYZ")),
        )
    }
}
