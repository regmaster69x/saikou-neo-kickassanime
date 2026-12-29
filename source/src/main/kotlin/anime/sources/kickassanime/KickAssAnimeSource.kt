package anime.sources.kickassanime

import ani.saikou.neo.extension.api.AudioTrack
import ani.saikou.neo.extension.api.Edition
import ani.saikou.neo.extension.api.Episode
import ani.saikou.neo.extension.api.HostMethod
import ani.saikou.neo.extension.api.HostRequest
import ani.saikou.neo.extension.api.HostResponse
import ani.saikou.neo.extension.api.HostServices
import ani.saikou.neo.extension.api.Quality
import ani.saikou.neo.extension.api.Server
import ani.saikou.neo.extension.api.SourceException
import ani.saikou.neo.extension.api.SourceExtension
import ani.saikou.neo.extension.api.Stream
import ani.saikou.neo.extension.api.StreamFormat
import ani.saikou.neo.extension.api.SubtitleFormat
import ani.saikou.neo.extension.api.SubtitleTrack
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.jsoup.Jsoup
import java.net.URI
import java.net.URLEncoder
import kotlin.time.Duration.Companion.milliseconds

/**
 * KickAssAnime (kaa.al) for Saikou Neo.
 *
 * Search goes through the site's JSON API. A show has episodes per audio language; Japanese audio
 * with subtitles is preferred, English audio is a dub. Each episode lists several player servers;
 * a server's page holds an Astro island whose props carry the HLS or DASH manifest and the subtitle
 * tracks. The stream hosts need the player's Origin and Referer on every request.
 */
class KickAssAnimeSource : SourceExtension {
    override val siteUrl: String = "$BASE/"

    private lateinit var host: HostServices
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    override fun attach(host: HostServices) {
        this.host = host
    }

    override suspend fun servers(episode: Episode): List<Server> {
        val result = mutableListOf<Server>()
        for (candidate in findCandidates(episode)) {
            for (lang in languages(candidate.slug)) {
                val found = findEpisode(candidate.slug, lang, episode.number) ?: continue
                val list = fetchServers(candidate.slug, found)
                if (list.isEmpty()) continue
                val edition = if (lang.equals("en-US", ignoreCase = true)) Edition.Dub else Edition.Sub
                val runtime = found.durationMs?.takeIf { it > 0 }?.milliseconds
                for (s in list) {
                    val name = if (candidate.variant.isNullOrBlank()) s.name else "${s.name} (${candidate.variant})"
                    result.add(
                        Server(
                            id = listOf(s.name, s.src).joinToString(SEP),
                            name = name,
                            edition = edition,
                            runtime = runtime,
                            qualities = emptyList(),
                        ),
                    )
                }
            }
        }
        return result.distinctBy { it.name to it.edition }
    }

    override suspend fun stream(server: Server): Stream {
        val parts = server.id.split(SEP, limit = 2)
        if (parts.size != 2) throw SourceException.NotFound("Invalid server")
        val src = parts[1]
        val page = get(src, mapOf("Referer" to "$BASE/", "Accept" to "text/html,application/xhtml+xml,*/*;q=0.8"))
        if (page.status == 404) throw SourceException.NotFound()
        failOnError(page)
        val propsText = Jsoup.parse(page.body, src).selectFirst("astro-island[props*=manifest]")?.attr("props")
            ?: throw SourceException.NotFound("Player data not found")
        val props = parseJson(propsText) as? JsonObject ?: throw SourceException.SourceDown("Unreadable player data")
        val manifestRaw = astroString(props["manifest"]) ?: throw SourceException.NotFound("No video manifest")
        val manifestUrl = resolveLink(src, manifestRaw)
        val origin = originOf(src)
        val videoHeaders = mapOf("Origin" to origin, "Referer" to "$origin/")
        val subtitles = parseSubtitles(props["subtitles"], src)
        val path = runCatching { URI(manifestUrl).path }.getOrNull().orEmpty()
        if (path.endsWith(".mpd", ignoreCase = true)) {
            val mpd = get(manifestUrl, videoHeaders)
            failOnError(mpd)
            val height = maxHeightFromMpd(mpd.body) ?: DEFAULT_HEIGHT
            return Stream(
                qualities = listOf(Quality(height = height, url = manifestUrl, format = StreamFormat.Dash)),
                subtitles = subtitles,
                headers = videoHeaders,
            )
        }
        val master = get(manifestUrl, videoHeaders)
        failOnError(master)
        val qualities = parseHlsMaster(master.body, manifestUrl)
        val list = qualities.ifEmpty {
            listOf(Quality(height = DEFAULT_HEIGHT, url = manifestUrl, format = StreamFormat.Hls))
        }
        val audioTracks = parseAudioTracks(master.body, manifestUrl)
        return Stream(qualities = list, audioTracks = audioTracks, subtitles = subtitles, headers = videoHeaders)
    }

    // ============================== Search ==============================

    private data class Candidate(val slug: String, val variant: String?)

    private suspend fun findCandidates(episode: Episode): List<Candidate> {
        val titles = episode.anime.titles
        val targets = TitleMatcher.targets(titles.romaji, titles.english, titles.native, titles.synonyms)
        if (targets.isEmpty()) return emptyList()
        val queries = TitleMatcher.queries(titles.romaji, titles.english, titles.synonyms)
        val candidates = LinkedHashMap<String, List<String>>()
        for (query in queries) {
            for (item in search(query)) {
                val slug = item.string("slug") ?: continue
                val names =
                    listOfNotNull(item.string("title"), item.string("title_en"))
                        .filter { it.isNotBlank() }
                candidates.putIfAbsent(slug, names)
            }
            if (candidates.values.any { TitleMatcher.best(it, targets) >= 100 }) break
        }
        if (candidates.isEmpty()) return emptyList()
        return candidates.entries
            .map { Triple(it.key, TitleMatcher.best(it.value, targets), it.value) }
            .filter { it.second >= MIN_SCORE }
            .sortedWith(compareBy<Triple<String, Int, List<String>>> { variantRank(variantOf(it.third)) }.thenByDescending { it.second })
            .map { Candidate(it.first, variantOf(it.third)) }
            .take(MAX_CANDIDATES)
    }

    /** The trailing "(Uncensored)" style suffix of a search result's title, when it has one. */
    private fun variantOf(names: List<String>): String? {
        for (name in names) {
            VARIANT.find(name)?.let { return it.groupValues[1].trim() }
        }
        return null
    }

    private fun variantRank(variant: String?): Int =
        when {
            variant == null -> 1
            variant.contains("uncensored", ignoreCase = true) -> 0
            variant.contains("censored", ignoreCase = true) -> 2
            else -> 1
        }

    private suspend fun search(query: String): List<JsonObject> {
        val body = buildJsonObject {
            put("page", 1)
            put("query", query)
        }.toString()
        val res =
            host.http(
                HostRequest(
                    url = "$BASE/api/fsearch",
                    method = HostMethod.Post,
                    headers =
                        mapOf(
                            "Content-Type" to "application/json",
                            "Accept" to "application/json",
                            "Origin" to BASE,
                            "Referer" to "$BASE/",
                        ),
                    body = body,
                    contentType = "application/json",
                ),
            )
        failOnError(res)
        val root = parseJson(res.body) as? JsonObject ?: return emptyList()
        return (root["result"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
    }

    // ============================== Episodes ==============================

    /** The audio languages to offer: Japanese (subtitled) first, then English (dub), else whatever the site has. */
    private suspend fun languages(slug: String): List<String> {
        val res = get("$BASE/api/show/$slug/language")
        if (res.status !in 200..299) return listOf(PREFERRED_LANG)
        val root = parseJson(res.body) as? JsonObject ?: return listOf(PREFERRED_LANG)
        val langs = (root["result"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
        val out = mutableListOf<String>()
        if (langs.any { it.equals("ja-JP", ignoreCase = true) }) out.add("ja-JP")
        if (langs.any { it.equals("en-US", ignoreCase = true) }) out.add("en-US")
        if (out.isEmpty()) langs.firstOrNull()?.let { out.add(it) }
        return out
    }

    private suspend fun findEpisode(
        slug: String,
        lang: String,
        number: Int,
    ): KaaEpisode? {
        val eps = fetchEpisodes(slug, lang)
        return eps.firstOrNull { it.number == number.toDouble() }
    }

    private suspend fun fetchEpisodes(
        slug: String,
        lang: String,
    ): List<KaaEpisode> {
        val first = get("$BASE/api/show/$slug/episodes?page=1&lang=${encode(lang)}")
        failOnError(first)
        val root = parseJson(first.body) as? JsonObject ?: return emptyList()
        val pageCount = (root["pages"] as? JsonArray)?.size ?: 1
        val out = mutableListOf<KaaEpisode>()
        addEpisodes(out, root["result"] as? JsonArray)
        for (page in 2..pageCount) {
            val res = get("$BASE/api/show/$slug/episodes?page=$page&lang=${encode(lang)}")
            if (res.status !in 200..299) continue
            addEpisodes(out, (parseJson(res.body) as? JsonObject)?.get("result") as? JsonArray)
        }
        return out
    }

    private fun addEpisodes(
        out: MutableList<KaaEpisode>,
        result: JsonArray?,
    ) {
        result?.forEach { el ->
            val o = el as? JsonObject ?: return@forEach
            val epSlug = o.string("slug") ?: return@forEach
            val epString = o.string("episode_string") ?: return@forEach
            val number =
                o.string("episode_number")?.toDoubleOrNull()
                    ?: epString.toDoubleOrNull()
                    ?: return@forEach
            val duration = o.string("duration_ms")?.toLongOrNull()
            out.add(KaaEpisode(epSlug, epString, number, duration))
        }
    }

    private suspend fun fetchServers(
        slug: String,
        ep: KaaEpisode,
    ): List<KaaServer> {
        val res = get("$BASE/api/show/$slug/episode/ep-${ep.episodeString}-${ep.slug}")
        failOnError(res)
        val arr = (parseJson(res.body) as? JsonObject)?.get("servers") as? JsonArray ?: return emptyList()
        val servers =
            arr.mapNotNull { el ->
                val o = el as? JsonObject ?: return@mapNotNull null
                val name = o.string("name") ?: return@mapNotNull null
                val src = o.string("src") ?: return@mapNotNull null
                KaaServer(name, src)
            }
        return servers.sortedByDescending { it.name.equals(PREFERRED_SERVER, ignoreCase = true) }
    }

    // ============================== Player ==============================

    private fun parseSubtitles(
        element: JsonElement?,
        baseUrl: String,
    ): List<SubtitleTrack> {
        val list = (element as? JsonArray)?.getOrNull(1) as? JsonArray ?: return emptyList()
        return list
            .mapNotNull { entry ->
                val obj = ((entry as? JsonArray)?.getOrNull(1)) as? JsonObject ?: return@mapNotNull null
                val raw = astroString(obj["src"]) ?: return@mapNotNull null
                val url = resolveLink(baseUrl, raw)
                val lang = astroString(obj["language"])
                val name = astroString(obj["name"])
                SubtitleTrack(
                    url = url,
                    language = lang,
                    label = name ?: lang ?: "Subtitle",
                    format = subtitleFormat(url),
                )
            }.distinctBy { it.url }
    }

    private fun subtitleFormat(url: String): SubtitleFormat {
        val path = runCatching { URI(url).path }.getOrNull().orEmpty().lowercase()
        return when {
            path.endsWith(".ass") -> SubtitleFormat.Ass
            path.endsWith(".srt") -> SubtitleFormat.Srt
            else -> SubtitleFormat.Vtt
        }
    }

    private fun parseHlsMaster(
        text: String,
        masterUrl: String,
    ): List<Quality> {
        val lines = text.lines().map { it.trim() }
        val found = mutableListOf<Quality>()
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            if (line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) {
                val height =
                    RESOLUTION.find(line)?.groupValues?.get(1)?.toIntOrNull()
                        ?: NAME_HEIGHT.find(line)?.groupValues?.get(1)?.toIntOrNull()
                val bitrate = BANDWIDTH.find(line)?.groupValues?.get(1)?.toIntOrNull()
                var j = i + 1
                var uri: String? = null
                while (j < lines.size) {
                    val candidate = lines[j]
                    if (candidate.isNotEmpty() && !candidate.startsWith("#")) {
                        uri = candidate
                        break
                    }
                    j++
                }
                if (uri != null && height != null && height > 0) {
                    found.add(
                        Quality(
                            height = height,
                            url = resolveLink(masterUrl, uri),
                            format = StreamFormat.Hls,
                            bitrate = bitrate,
                        ),
                    )
                }
                i = j + 1
            } else {
                i++
            }
        }
        return found
            .groupBy { it.height }
            .mapNotNull { (_, list) -> list.maxByOrNull { it.bitrate ?: 0 } }
            .sortedByDescending { it.height }
    }

    /** The separate audio renditions (EXT-X-MEDIA, TYPE=AUDIO) of a master playlist: the default one first. */
    private fun parseAudioTracks(
        text: String,
        masterUrl: String,
    ): List<AudioTrack> {
        val tracks = LinkedHashMap<String, AudioTrack>()
        val defaults = mutableSetOf<String>()
        for (line in text.lines()) {
            val trimmed = line.trim()
            if (!trimmed.startsWith("#EXT-X-MEDIA:", ignoreCase = true)) continue
            if (!trimmed.contains("TYPE=AUDIO", ignoreCase = true)) continue
            val attrs = ATTR.findAll(trimmed).associate { it.groupValues[1] to it.groupValues[2].trim('"') }
            val uri = attrs["URI"] ?: continue
            val name = attrs["NAME"] ?: continue
            val lang = attrs["LANGUAGE"]
            val isDefault = trimmed.contains("DEFAULT=YES", ignoreCase = true)
            val key = name.lowercase()
            if (key in tracks) {
                if (isDefault) defaults.add(key)
                continue
            }
            tracks[key] =
                AudioTrack(
                    url = resolveLink(masterUrl, uri),
                    language = lang,
                    label = name,
                )
            if (isDefault) defaults.add(key)
        }
        if (tracks.isEmpty()) return emptyList()
        return tracks.values.sortedWith(
            compareBy<AudioTrack>(
                { if ((it.label ?: "").lowercase() in defaults) 0 else 1 },
                { if ((it.language ?: "").equals("jpn", true) || (it.label ?: "").contains("japan", true)) 0 else 1 },
                { if ((it.language ?: "").equals("eng", true) || (it.label ?: "").contains("english", true)) 0 else 1 },
                { (it.label ?: "").lowercase() },
            ),
        )
    }

    private fun maxHeightFromMpd(text: String): Int? =
        MPD_HEIGHT.findAll(text).mapNotNull { it.groupValues[1].toIntOrNull() }.maxOrNull()

    private fun astroString(element: JsonElement?): String? {
        val inner = (element as? JsonArray)?.getOrNull(1) ?: return null
        return (inner as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    }

    private fun resolveLink(
        base: String,
        link: String,
    ): String {
        var l = link.trim()
        SCHEME_SLASHES.find(l)?.let { m -> l = "${m.groupValues[1]}://" + l.substring(m.range.last + 1) }
        if (l.startsWith("//")) l = "https:$l"
        return try {
            val uri = URI(l)
            if (uri.isAbsolute) uri.toString() else URI(base).resolve(l).toString()
        } catch (_: Exception) {
            l
        }
    }

    private fun originOf(url: String): String {
        val uri = URI(url)
        return "${uri.scheme}://${uri.authority}"
    }

    // ============================== Plumbing ==============================

    private suspend fun get(
        url: String,
        headers: Map<String, String> = emptyMap(),
    ): HostResponse = host.http(HostRequest(url = url, headers = headers))

    private fun failOnError(response: HostResponse) {
        when {
            response.status == 404 -> throw SourceException.NotFound()
            response.status == 403 -> throw SourceException.Blocked()
            response.status == 429 -> throw SourceException.RateLimited()
            response.status >= 500 -> throw SourceException.SourceDown("HTTP ${response.status}")
            response.status !in 200..299 -> throw SourceException.SourceDown("HTTP ${response.status}")
        }
    }

    private fun parseJson(text: String): JsonElement? = runCatching { json.parseToJsonElement(text) }.getOrNull()

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

    private fun encode(value: String): String = URLEncoder.encode(value, "UTF-8")

    private data class KaaEpisode(
        val slug: String,
        val episodeString: String,
        val number: Double,
        val durationMs: Long?,
    )

    private data class KaaServer(
        val name: String,
        val src: String,
    )

    private companion object {
        const val BASE = "https://kaa.al"
        const val SEP = "\u0000"
        const val PREFERRED_LANG = "ja-JP"
        const val PREFERRED_SERVER = "VidStreaming"
        const val DEFAULT_HEIGHT = 1080
        const val MIN_SCORE = 50
        const val MAX_CANDIDATES = 5

        val RESOLUTION = Regex("RESOLUTION=\\d+x(\\d+)", RegexOption.IGNORE_CASE)
        val NAME_HEIGHT = Regex("NAME=\"(\\d+)p?\"", RegexOption.IGNORE_CASE)
        val BANDWIDTH = Regex("BANDWIDTH=(\\d+)", RegexOption.IGNORE_CASE)
        val MPD_HEIGHT = Regex("<Representation[^>]*?\\bheight=\"(\\d+)\"")
        val SCHEME_SLASHES = Regex("^(https?):/{2,}")
        val VARIANT = Regex("""\(([^()]+)\)\s*$""")
        val ATTR = Regex("""([A-Z0-9-]+)=("[^"]*"|[^,]*)""")
    }
}
