package com.indo

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.JsonAsString
import org.json.JSONObject
import org.jsoup.nodes.Element
import java.net.URLEncoder
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class Rebahin : MainAPI() {
    override var mainUrl = "http://134.209.177.101"
    override var name = "Rebahin"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)

    private val ua = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"
    )

    override val mainPage = mainPageOf(
        "$mainUrl/page/" to "Film Terbaru",
        "$mainUrl/tv/page/" to "TV Series"
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val doc = app.get("${request.data}$page/", headers = ua).document
        val items = doc.select("#gmr-main-load article").mapNotNull { toSearchResponse(it) }
        return newHomePageResponse(request.name, items)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val doc = app.get("$mainUrl/?s=$encoded", headers = ua).document
        return doc.select("#gmr-main-load article").mapNotNull { toSearchResponse(it) }
    }

    private fun toSearchResponse(article: Element): SearchResponse? {
        val a = article.selectFirst("h2.entry-title a[href]")
            ?: article.selectFirst("div.content-thumbnail a[href]")
            ?: return null
        val href = fixUrl(a.attr("href").trim())
        if (href.isBlank()) return null

        val title = a.text().trim()
            .ifBlank { a.attr("title").removePrefix("Permalink ke:").trim() }
            .ifBlank { return null }

        val poster = article.selectFirst("div.content-thumbnail img")
            ?.let { img -> img.attr("data-src").ifBlank { img.attr("src") } }
            ?.trim()
            ?.ifBlank { null }
            ?.replace(Regex("-\\d+x\\d+(?=\\.\\w+$)"), "")

        val rating = article.selectFirst("div.gmr-rating-item")?.text()?.trim()?.toDoubleOrNull()
        val isSeries = href.contains("/tv/") || article.attr("itemtype").contains("TVSeries", ignoreCase = true)

        return if (isSeries) {
            newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
                this.posterUrl = poster
                this.score = Score.from10(rating)
            }
        } else {
            newMovieSearchResponse(title, href, TvType.Movie) {
                this.posterUrl = poster
                this.score = Score.from10(rating)
            }
        }
    }

    override suspend fun load(url: String): LoadResponse {
        val doc = app.get(url, headers = ua).document

        val title = doc.selectFirst("h1.entry-title[itemprop=name], h1.entry-title, h1")?.text()?.trim()
            ?: doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim()
            ?: throw ErrorLoadingException("Title not found")

        val poster = doc.selectFirst("div.gmr-movie-data figure img")
            ?.let { img -> img.attr("data-src").ifBlank { img.attr("src") } }
            ?.trim()
            ?.ifBlank { null }
            ?.replace(Regex("-\\d+x\\d+(?=\\.\\w+$)"), "")
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content")?.ifBlank { null }

        val description = doc.selectFirst("div.entry-content-single p")?.text()?.trim()?.ifBlank { null }
            ?: doc.selectFirst("meta[property=og:description]")?.attr("content")?.ifBlank { null }

        val rating = doc.selectFirst("span[itemprop=ratingValue]")?.text()?.trim()?.toDoubleOrNull()
            ?: doc.selectFirst("meta[itemprop=ratingValue]")?.attr("content")?.trim()?.toDoubleOrNull()
        val score = Score.from10(rating)

        val tags = doc.select("div.gmr-moviedata a[rel*=tag], div.gmr-moviedata a[href*=/genre/]")
            .mapNotNull { it.text().trim().ifBlank { null } }
            .distinct()

        val year = Regex("""\((\d{4})\)""").find(title)?.groupValues?.getOrNull(1)?.toIntOrNull()

        val episodeElements = doc.select("div.gmr-listseries a[href]")
            .filter { a ->
                val href = a.attr("href")
                href.isNotBlank() && !href.contains("/tv/")
            }

        return if (url.contains("/tv/") || episodeElements.isNotEmpty()) {
            val episodes = episodeElements.mapIndexed { idx, a ->
                val epUrl = fixUrl(a.attr("href").trim())
                val epText = a.text().trim()
                val matchText = Regex("""[Ss](\d+)\s*[Ee]ps?\s*(\d+)""").find(epText)
                val matchUrl = Regex("""season-(\d+)-episode-(\d+)""").find(epUrl)
                val seasonNum = (matchText ?: matchUrl)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 1
                val epNum = (matchText ?: matchUrl)?.groupValues?.getOrNull(2)?.toIntOrNull()
                    ?: Regex("""episode-(\d+)""").find(epUrl)?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: (idx + 1)

                newEpisode(epUrl) {
                    this.name = epText.ifBlank { "Episode $epNum" }
                    this.season = seasonNum
                    this.episode = epNum
                }
            }
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = description
                this.tags = tags
                this.year = year
                this.score = score
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, url) {
                this.posterUrl = poster
                this.plot = description
                this.tags = tags
                this.year = year
                this.score = score
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val doc = app.get(data, headers = ua).document
        val iframeUrls = linkedSetOf<String>()

        collectMediaUrls(doc, iframeUrls)

        for (tab in doc.select("ul.muvipro-player-tabs li a[href]")) {
            val href = tab.attr("href").trim()
            if (href.isBlank() || href == "#") continue
            val tabUrl = when {
                href.startsWith("http") -> href
                href.startsWith("?") -> "${data.substringBefore("?")}$href"
                else -> fixUrl(href)
            }
            if (tabUrl.trimEnd('/') == data.trimEnd('/')) continue
            try {
                val tabDoc = app.get(tabUrl, headers = ua + ("Referer" to data)).document
                collectMediaUrls(tabDoc, iframeUrls)
            } catch (_: Exception) { }
        }

        for (src in iframeUrls) {
            if (src.contains(".m3u8", ignoreCase = true) || src.contains(".mp4", ignoreCase = true)) {
                callback(
                    newExtractorLink(name, name, src) {
                        this.referer = "$mainUrl/"
                    }
                )
                continue
            }

            val handled = if (src.contains("vidhide.org", ignoreCase = true)) {
                extractVidhidePlayerX(src, subtitleCallback, callback, checkAltServers = true)
            } else {
                false
            }

            if (!handled) {
                loadExtractor(src, data, subtitleCallback, callback)
            }
        }

        return true
    }

    private fun collectMediaUrls(d: org.jsoup.nodes.Document, out: MutableSet<String>) {
        for (iframe in d.select("div.gmr-embed-responsive iframe[src], iframe[src]")) {
            val src = iframe.attr("src").trim()
            if (src.startsWith("http")) out.add(src)
        }
        for (source in d.select("video source[src]")) {
            val src = source.attr("src").trim()
            if (src.startsWith("http")) out.add(src)
        }
    }

    private suspend fun extractVidhidePlayerX(
        embedUrl: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        checkAltServers: Boolean = false
    ): Boolean {
        return try {
            val host = Regex("""https?://([^/]+)""").find(embedUrl)?.groupValues?.getOrNull(1) ?: return false
            val origin = "https://$host"

            val html = try {
                app.post(
                    embedUrl,
                    headers = ua + mapOf(
                        "Referer" to embedUrl,
                        "Origin" to origin
                    ),
                    data = mapOf("referer" to "$mainUrl/")
                ).text
            } catch (_: Exception) {
                app.get(embedUrl, headers = ua + ("Referer" to "$mainUrl/")).text
            }

            val aaPayload = extractBetween(html, "(ﾟДﾟ)[ﾟoﾟ]+", "+(ﾟДﾟ)[ﾟoﾟ])") ?: return false
            val packedJs = decodeAaEncode(aaPayload)
            val unpacked = unpackDeanEdwards(packedJs) ?: packedJs

            val apxB64 = Regex("""window\.apx\s*=\s*["']([^"']+)["']""").find(unpacked)?.groupValues?.getOrNull(1) ?: return false
            val kaken = Regex("""window\.kaken\s*=\s*["']([^"']+)["']""").find(unpacked)?.groupValues?.getOrNull(1) ?: return false
            val ts = Regex("""window\.__ts\s*=\s*["']([^"']+)["']""").find(unpacked)?.groupValues?.getOrNull(1) ?: ""
            val nc = Regex("""window\.__nc\s*=\s*["']([^"']+)["']""").find(unpacked)?.groupValues?.getOrNull(1) ?: ""
            val sg = Regex("""window\.__sg\s*=\s*["']([^"']+)["']""").find(unpacked)?.groupValues?.getOrNull(1) ?: ""

            val apiUrl = String(base64Decode(apxB64), Charsets.UTF_8).replace("-config", "")
            val encResp = app.post(
                apiUrl,
                headers = ua + mapOf(
                    "Referer" to "$origin/",
                    "Origin" to origin,
                    "X-Ts" to ts,
                    "X-Nc" to nc,
                    "X-Sg" to sg
                ),
                json = JsonAsString(kaken)
            ).text.trim()

            val jsonText = if (encResp.startsWith("{")) {
                encResp
            } else {
                decryptPlayerXResponse(encResp, ts, nc)
            }

            val json = JSONObject(jsonText)
            val sources = json.optJSONArray("sources")
            var emitted = false

            if (sources != null) {
                for (i in 0 until sources.length()) {
                    val obj = sources.optJSONObject(i) ?: continue
                    val fileUrl = obj.optString("file").ifBlank { continue }
                    val label = obj.optString("label", "Original").ifBlank { "Original" }
                    val typeStr = obj.optString("type", "")
                    val isHls = typeStr.equals("hls", ignoreCase = true) || fileUrl.contains(".m3u8", ignoreCase = true)

                    val links = if (isHls) {
                        try {
                            M3u8Helper.generateM3u8(
                                "VidHide",
                                fileUrl,
                                "$origin/",
                                headers = mapOf("Referer" to "$origin/", "Origin" to origin)
                            )
                        } catch (_: Exception) {
                            emptyList()
                        }
                    } else {
                        emptyList()
                    }

                    if (links.isNotEmpty()) {
                        links.forEach(callback)
                        emitted = true
                    } else {
                        callback(
                            newExtractorLink(
                                "VidHide",
                                "VidHide - $label",
                                fileUrl,
                                type = if (isHls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                            ) {
                                this.quality = parseQuality(label)
                                this.referer = "$origin/"
                                this.headers = mapOf("Referer" to "$origin/", "Origin" to origin)
                            }
                        )
                        emitted = true
                    }
                }
            }

            val tracks = json.optJSONArray("tracks")
            if (tracks != null) {
                for (i in 0 until tracks.length()) {
                    val track = tracks.optJSONObject(i) ?: continue
                    val kind = track.optString("kind", "")
                    if (kind.equals("thumbnails", ignoreCase = true)) continue
                    val subUrl = track.optString("file").ifBlank { continue }
                    val subLabel = track.optString("label", "Subtitle").ifBlank { "Subtitle" }
                    subtitleCallback(newSubtitleFile(subLabel, subUrl))
                }
            }

            if (checkAltServers) {
                val altRegex = Regex("""<button[^>]+data-url=["']([^"']+)["'][^>]*>""", RegexOption.IGNORE_CASE)
                for (m in altRegex.findAll(html)) {
                    val tag = m.value
                    val altUrl = m.groupValues[1].trim()
                    if (altUrl.isNotBlank() && !tag.contains("active") && altUrl != embedUrl) {
                        if (extractVidhidePlayerX(altUrl, subtitleCallback, callback, checkAltServers = false)) {
                            emitted = true
                        }
                    }
                }
            }

            emitted
        } catch (_: Exception) {
            false
        }
    }

    private fun extractBetween(text: String, start: String, end: String): String? {
        val sIdx = text.indexOf(start)
        if (sIdx < 0) return null
        val afterStart = sIdx + start.length
        val eIdx = text.lastIndexOf(end)
        if (eIdx <= afterStart) return null
        return text.substring(afterStart, eIdx)
    }

    private fun decodeAaEncode(payload: String): String {
        val tokens = payload.split("+(ﾟДﾟ)[ﾟεﾟ]+")
        val sb = StringBuilder(tokens.size)
        for (rawTok in tokens) {
            var tok = rawTok.trim()
            if (tok.startsWith("(ﾟДﾟ)[ﾟεﾟ]+")) {
                tok = tok.removePrefix("(ﾟДﾟ)[ﾟεﾟ]+")
            }
            val isHex = tok.contains("(ﾟДﾟ)[ﾟΘﾟ]+")
            val exprPart = if (isHex) tok.substringAfter("(ﾟДﾟ)[ﾟΘﾟ]+") else tok
            val normalized = exprPart
                .replace("(ﾟｰﾟ)", "4")
                .replace("(o^_^o)", "3")
                .replace("(ﾟΘﾟ)", "1")
                .replace("(c^_^o)", "0")

            val parts = splitTopLevelPlus(normalized)
            if (isHex) {
                val hexDigits = parts.joinToString("") { Integer.toHexString(evalSimpleMath(it)) }
                sb.append(hexDigits.toInt(16).toChar())
            } else {
                val octDigits = parts.joinToString("") { evalSimpleMath(it).toString() }
                sb.append(octDigits.toInt(8).toChar())
            }
        }
        return sb.toString()
    }

    private fun splitTopLevelPlus(expr: String): List<String> {
        val parts = mutableListOf<String>()
        var depth = 0
        val current = StringBuilder()
        for (ch in expr) {
            when (ch) {
                '(' -> {
                    depth++
                    current.append(ch)
                }
                ')' -> {
                    depth--
                    current.append(ch)
                }
                '+' -> {
                    if (depth == 0) {
                        parts.add(current.toString())
                        current.setLength(0)
                    } else {
                        current.append(ch)
                    }
                }
                else -> current.append(ch)
            }
        }
        parts.add(current.toString())
        return parts
    }

    private fun evalSimpleMath(expr: String): Int {
        val s = expr.replace(" ", "")
        val pos = intArrayOf(0)
        return parseMathExpr(s, pos)
    }

    private fun parseMathExpr(s: String, pos: IntArray): Int {
        var value = parseMathAtom(s, pos)
        while (pos[0] < s.length && (s[pos[0]] == '+' || s[pos[0]] == '-')) {
            val op = s[pos[0]++]
            val rhs = parseMathAtom(s, pos)
            value = if (op == '+') value + rhs else value - rhs
        }
        return value
    }

    private fun parseMathAtom(s: String, pos: IntArray): Int {
        if (pos[0] < s.length && s[pos[0]] == '(') {
            pos[0]++
            val v = parseMathExpr(s, pos)
            if (pos[0] < s.length && s[pos[0]] == ')') pos[0]++
            return v
        }
        val start = pos[0]
        while (pos[0] < s.length && s[pos[0]].isDigit()) pos[0]++
        return s.substring(start, pos[0]).toInt()
    }

    private fun unpackDeanEdwards(packed: String): String? {
        val m = Regex(
            """\}\('(.*?)',(\d+),(\d+),'(.*?)'\.split\('\|'\)""",
            RegexOption.DOT_MATCHES_ALL
        ).find(packed) ?: return null

        var p = m.groupValues[1]
        val radix = m.groupValues[2].toIntOrNull() ?: return null
        val count = m.groupValues[3].toIntOrNull() ?: return null
        val dict = m.groupValues[4].split("|")

        for (i in (count - 1) downTo 0) {
            val replacement = dict.getOrNull(i)
            if (!replacement.isNullOrEmpty()) {
                val word = encodeBaseRadix(i, radix)
                p = Regex("\\b${Regex.escape(word)}\\b").replace(p) { replacement }
            }
        }
        return p
    }

    private fun encodeBaseRadix(num: Int, radix: Int): String {
        if (num == 0) return "0"
        var n = num
        val sb = StringBuilder()
        while (n > 0) {
            val rem = n % radix
            sb.append(if (rem > 35) (rem + 29).toChar() else rem.toString(36)[0])
            n /= radix
        }
        return sb.reverse().toString()
    }

    private fun decryptPlayerXResponse(encB64: String, ts: String, nc: String): String {
        val raw = base64Decode(encB64)
        val salt = raw.copyOfRange(0, 16)
        val ciphertext = raw.copyOfRange(16, raw.size)
        val password = ("V8xK2mP9qR4wT6yA3bN7cJ5dF1gH0eL" + ts + nc).toByteArray(Charsets.UTF_8)
        val derived = pbkdf2HmacSha256(password, salt, 10000, 48)
        val key = derived.copyOfRange(0, 32)
        val iv = derived.copyOfRange(32, 48)

        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
    }

    private fun pbkdf2HmacSha256(password: ByteArray, salt: ByteArray, iterations: Int, keyLenBytes: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(password, "HmacSHA256"))
        val hashLen = 32
        val blocks = (keyLenBytes + hashLen - 1) / hashLen
        val result = ByteArray(blocks * hashLen)
        val blockInput = ByteArray(salt.size + 4)
        System.arraycopy(salt, 0, blockInput, 0, salt.size)

        for (blockIdx in 1..blocks) {
            blockInput[salt.size] = ((blockIdx ushr 24) and 0xff).toByte()
            blockInput[salt.size + 1] = ((blockIdx ushr 16) and 0xff).toByte()
            blockInput[salt.size + 2] = ((blockIdx ushr 8) and 0xff).toByte()
            blockInput[salt.size + 3] = (blockIdx and 0xff).toByte()

            var u = mac.doFinal(blockInput)
            val t = u.copyOf()
            for (iter in 2..iterations) {
                u = mac.doFinal(u)
                for (j in t.indices) {
                    t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
                }
            }
            System.arraycopy(t, 0, result, (blockIdx - 1) * hashLen, hashLen)
        }
        return result.copyOfRange(0, keyLenBytes)
    }

    private fun base64Decode(str: String): ByteArray {
        var s = str.trim()
        val pad = s.length % 4
        if (pad > 0) {
            s += "=".repeat(4 - pad)
        }
        return android.util.Base64.decode(s, android.util.Base64.DEFAULT)
    }

    private fun parseQuality(q: String): Int {
        return when {
            q.contains("4K", true) || q.contains("2160", true) -> Qualities.P2160.value
            q.contains("1080", true) -> Qualities.P1080.value
            q.contains("720", true) -> Qualities.P720.value
            q.contains("480", true) -> Qualities.P480.value
            q.contains("360", true) -> Qualities.P360.value
            else -> Qualities.Unknown.value
        }
    }

    private fun fixUrl(url: String): String {
        if (url.startsWith("http")) return url
        return if (url.startsWith("/")) "$mainUrl$url" else "$mainUrl/$url"
    }
}
