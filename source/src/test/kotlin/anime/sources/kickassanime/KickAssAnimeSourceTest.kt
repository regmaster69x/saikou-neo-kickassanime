package anime.sources.kickassanime

import ani.saikou.neo.extension.api.Anime
import ani.saikou.neo.extension.api.AnimeIds
import ani.saikou.neo.extension.api.AnimeTitles
import ani.saikou.neo.extension.api.Edition
import ani.saikou.neo.extension.api.Episode
import ani.saikou.neo.extension.api.ExtractionRequest
import ani.saikou.neo.extension.api.ExtractionResult
import ani.saikou.neo.extension.api.HostRequest
import ani.saikou.neo.extension.api.HostResponse
import ani.saikou.neo.extension.api.HostServices
import ani.saikou.neo.extension.api.StreamFormat
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class KickAssAnimeSourceTest {
    private class FakeHost(private val handler: (HostRequest) -> HostResponse) : HostServices {
        val requests = mutableListOf<HostRequest>()

        override suspend fun http(request: HostRequest): HostResponse {
            requests.add(request)
            return handler(request)
        }

        override suspend fun extract(request: ExtractionRequest): ExtractionResult = error("Not used")
    }

    private val episode =
        Episode(
            anime =
                Anime(
                    ids = AnimeIds(anilist = 1, mal = null, anidb = null, kitsu = null),
                    titles = AnimeTitles(romaji = "Test Show", english = "Test Show", native = null, synonyms = emptyList()),
                    season = null,
                    year = 2020,
                ),
            number = 1,
        )

    private val playerPage =
        """
        <html><body>
        <astro-island props="{&quot;manifest&quot;:[0,&quot;https://hls.test/master.m3u8&quot;],&quot;subtitles&quot;:[1,[[0,{&quot;language&quot;:[0,&quot;en&quot;],&quot;name&quot;:[0,&quot;English&quot;],&quot;src&quot;:[0,&quot;https://sub.test/en.vtt&quot;]}]]]}"></astro-island>
        </body></html>
        """.trimIndent()

    private val masterPlaylist =
        """
        #EXTM3U
        #EXT-X-STREAM-INF:BANDWIDTH=13678814,RESOLUTION=1920x1080
        1080/playlist.m3u8
        #EXT-X-STREAM-INF:BANDWIDTH=5292617,RESOLUTION=1280x720
        720/playlist.m3u8
        """.trimIndent()

    private fun host(): FakeHost =
        FakeHost { request ->
            val url = request.url
            when {
                url.endsWith("/api/fsearch") ->
                    HostResponse(
                        200,
                        body = """{"result":[{"title":"Test Show","title_en":"Test Show","slug":"test-show-abc"}],"maxPage":1}""",
                    )
                url.endsWith("/api/show/test-show-abc/language") -> HostResponse(200, body = """{"result":["ja-JP"]}""")
                url.contains("/api/show/test-show-abc/episodes") ->
                    HostResponse(
                        200,
                        body =
                            """{"pages":[{"number":1}],"result":[{"slug":"e1","title":"Ep 1","episode_string":"1","episode_number":1,"duration_ms":1440000}]}""",
                    )
                url.endsWith("/api/show/test-show-abc/episode/ep-1-e1") ->
                    HostResponse(
                        200,
                        body =
                            """{"servers":[{"name":"BirdStream","src":"https://player.test/bird"},{"name":"VidStreaming","src":"https://player.test/vid"}]}""",
                    )
                url == "https://player.test/vid" -> HostResponse(200, body = playerPage)
                url == "https://hls.test/master.m3u8" -> HostResponse(200, body = masterPlaylist)
                else -> HostResponse(404)
            }
        }

    @Test
    fun titleMatchingScores() {
        assertEquals(100, TitleMatcher.score("Sousou no Frieren", "sousou no frieren"))
        assertEquals(95, TitleMatcher.score("Frieren Season 2", "Frieren 2nd Season"))
        assertTrue(TitleMatcher.score("Frieren: Beyond Journey's End", "Sousou no Frieren") < 50)
        assertEquals(100, TitleMatcher.score("Frieren: Beyond Journey's End Season 2", "Frieren: Beyond Journey's End Season 2"))
    }

    @Test
    fun findsServersAndStreams() =
        runTest {
            val fake = host()
            val source = KickAssAnimeSource()
            source.attach(fake)
            val servers = source.servers(episode)
            assertEquals(2, servers.size)
            assertEquals("VidStreaming", servers.first().name)
            assertEquals(Edition.Sub, servers.first().edition)
            assertEquals(1440000L, servers.first().runtime?.inWholeMilliseconds)

            val stream = source.stream(servers.first())
            assertEquals(listOf(1080, 720), stream.qualities.map { it.height })
            assertTrue(stream.qualities.all { it.format == StreamFormat.Hls })
            assertEquals("https://hls.test/1080/playlist.m3u8", stream.qualities.first().url)
            assertEquals(1, stream.subtitles.size)
            assertEquals("https://sub.test/en.vtt", stream.subtitles.first().url)
            assertEquals("https://player.test", stream.headers["Origin"])
            assertEquals("https://player.test/", stream.headers["Referer"])
        }

    @Test
    fun unknownShowHasNoServers() =
        runTest {
            val fake = FakeHost { HostResponse(200, body = """{"result":[],"maxPage":1}""") }
            val source = KickAssAnimeSource()
            source.attach(fake)
            assertEquals(emptyList(), source.servers(episode))
        }
}
