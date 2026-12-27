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
}
