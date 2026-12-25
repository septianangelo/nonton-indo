package com.indo

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.AppUtils.tryParseJson
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.nicehttp.JsonAsString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.URLDecoder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class MovieBox : MainAPI() {
    override var mainUrl = "https://officialmoviebox.com"
    private val apiBase = "https://h5-api.aoneroom.com"

    override var name = "MovieBox"
    override val hasMainPage = true
    override var lang = "id"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)

    private var bearerToken: String? = null

    private class PlaySession(
        val kid: String,
        val site: String,
        val aesKey: ByteArray,
        val signKey: ByteArray,
        val expiresAt: Long,
        val serverOffsetSec: Long
    )

    private var cachedPlaySession: PlaySession? = null
    private var lastPlayError: String? = null

    override val mainPage = mainPageOf(
        "home" to "MovieBox"
    )

    private data class HomeSection(
        val opId: String,
        val type: String,
        val title: String,
        val itemDataId: String,
        val subjects: List<JSONObject>
    )

    private val baseHeaders = mapOf(
        "Accept" to "application/json",
        "User-Agent" to USER_AGENT,
        "X-Client-Info" to "{\"timezone\":\"Asia/Jakarta\"}"
    )

    private fun clientTimeToken(): String {
        val ts = (System.currentTimeMillis() / 1000).toInt()
        val rev = ts.toString().reversed()
        val md5 = MessageDigest.getInstance("MD5").digest(rev.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return "$ts,$md5"
    }

    private suspend fun apiGet(path: String): String {
        return app.get("$apiBase$path", headers = baseHeaders).text
    }

    private suspend fun apiPost(path: String, data: String): String {
        val headers = baseHeaders + mapOf(
            "Content-Type" to "application/json",
            "Authorization" to "",
            "X-Request-Lang" to "en",
            "X-Client-Token" to clientTimeToken()
        )
        return app.post("$apiBase$path", json = JsonAsString(data), headers = headers, referer = "$mainUrl/").text ?: ""
    }

    private suspend fun getBearerToken(): String {
        bearerToken?.let { return it }
        val headers = baseHeaders + mapOf(
            "Authorization" to "",
            "X-Request-Lang" to "en",
            "X-Client-Token" to clientTimeToken()
        )
        val resp = app.get("$apiBase/wefeed-h5api-bff/home?host=themoviebox.org", headers = headers, referer = "$mainUrl/")
        val xUser = resp.headers["x-user"] ?: ""
        val token = tryParseJson<Map<String, Any?>>(xUser)?.get("token")?.toString()
        if (!token.isNullOrBlank()) {
            bearerToken = token
        }
        return bearerToken ?: ""
    }

    private suspend fun apiGetWithToken(path: String): String {
        val headers = baseHeaders + mapOf(
            "Authorization" to "",
            "X-Request-Lang" to "en",
            "X-Client-Token" to clientTimeToken()
        )
        return app.get("$apiBase$path", headers = headers, referer = "$mainUrl/").text
    }

    private suspend fun tokenGet(path: String): String {
        return app.get("$mainUrl$path", headers = baseHeaders).text
    }

    private fun detailPathFromUrl(url: String): String {
        return url.substringBefore("?").substringAfterLast("/")
    }

    private fun toTvType(subjectType: Int?): TvType = when (subjectType) {
        2 -> TvType.TvSeries
        3 -> TvType.Anime
        7 -> TvType.TvSeries
        else -> TvType.Movie
    }

    private fun toInt(v: Any?): Int? = when (v) {
        is Int -> v
        is Long -> v.toInt()
        is Double -> v.toInt()
        is Float -> v.toInt()
        is String -> v.toIntOrNull()
        else -> null
    }

    private fun toSubjectList(raw: String): List<Map<String, Any?>> {
        val root = tryParseJson<Map<String, Any?>>(raw) ?: return emptyList()
        val data = root["data"] as? Map<*, *> ?: return emptyList()
        val list = data["subjectList"] as? List<*> ?: return emptyList()
        return list.mapNotNull { it as? Map<String, Any?> }
    }

    private fun toSearchResponseFromSubject(s: Map<String, Any?>): SearchResponse? {
        val path = s["detailPath"]?.toString()?.ifBlank { null } ?: return null
        val title = s["title"]?.toString()?.ifBlank { null } ?: return null
        val subjectType = toInt(s["subjectType"])
        val tvType = toTvType(subjectType)
        val cover = (s["cover"] as? Map<*, *>)?.get("url")?.toString()
        val imdbRating = s["imdbRatingValue"]?.toString()?.toDoubleOrNull()

        return when (tvType) {
            TvType.TvSeries -> newTvSeriesSearchResponse(title, "$mainUrl/movies/$path", TvType.TvSeries) {
                this.posterUrl = cover
                this.score = Score.from10(imdbRating)
            }
            TvType.Anime -> newAnimeSearchResponse(title, "$mainUrl/movies/$path", TvType.Anime) {
                this.posterUrl = cover
                this.score = Score.from10(imdbRating)
            }
            else -> newMovieSearchResponse(title, "$mainUrl/movies/$path", TvType.Movie) {
                this.posterUrl = cover
                this.score = Score.from10(imdbRating)
            }
        }
    }

    private fun bannerItemToSubject(item: JSONObject): JSONObject {
        val result = JSONObject()
        result.put("subjectId", item.optString("subjectId"))
        result.put("subjectType", item.optInt("subjectType", 1))
        result.put("title", item.optString("title"))
        result.put("detailPath", item.optString("detailPath"))
        val cover = JSONObject()
        cover.put("url", item.optJSONObject("image")?.optString("url").orEmpty())
        result.put("cover", cover)
        return result
    }

    private fun toSearchResponseFromJson(subject: JSONObject): SearchResponse? {
        val path = subject.optString("detailPath").ifBlank { return null }
        val title = subject.optString("title").ifBlank { return null }
        val subjectType = subject.optInt("subjectType", 1)
        val tvType = toTvType(subjectType)
        val cover = subject.optJSONObject("cover")?.optString("url")?.ifBlank { null }
            ?: subject.optJSONObject("image")?.optString("url")?.ifBlank { null }
        val imdbRating = subject.opt("imdbRatingValue")?.toString()?.toDoubleOrNull()
        val url = "$mainUrl/movies/$path"

        return when (tvType) {
            TvType.TvSeries -> newTvSeriesSearchResponse(title, url, TvType.TvSeries) {
                this.posterUrl = cover
                this.score = Score.from10(imdbRating)
            }
            TvType.Anime -> newAnimeSearchResponse(title, url, TvType.Anime) {
                this.posterUrl = cover
                this.score = Score.from10(imdbRating)
            }
            else -> newMovieSearchResponse(title, url, TvType.Movie) {
                this.posterUrl = cover
                this.score = Score.from10(imdbRating)
            }
        }
    }

    private suspend fun fetchHomeSections(): List<HomeSection> {
        val host = mainUrl.substringAfter("://").substringBefore("/")
        val headers = baseHeaders + mapOf(
            "Accept" to "application/json",
            "X-Request-Lang" to "en",
            "Referer" to "$mainUrl/"
        )
        val resp = app.get("$apiBase/wefeed-h5api-bff/home?host=$host", headers = headers)

        try {
            val xUser = resp.headers["x-user"]
            if (!xUser.isNullOrBlank()) {
                val token = JSONObject(xUser).optString("token")
                if (token.isNotBlank()) bearerToken = token
            }
        } catch (_: Exception) {
        }

        val ops = JSONObject(resp.text).optJSONObject("data")?.optJSONArray("operatingList")
            ?: return emptyList()
        val sections = mutableListOf<HomeSection>()
        val seen = mutableSetOf<String>()

        for (i in 0 until ops.length()) {
            val op = ops.optJSONObject(i) ?: continue
            val opId = op.optString("opId")
            if (opId == "5675838686378840096") continue

            val type = op.optString("type")
            var title = op.optString("title").trim()
            val subjects = mutableListOf<JSONObject>()

            when (type) {
                "BANNER" -> {
                    val items = op.optJSONObject("banner")?.optJSONArray("items")
                    if (items != null) {
                        for (j in 0 until items.length()) {
                            val item = items.optJSONObject(j) ?: continue
                            val subject = item.optJSONObject("subject")
                            if (subject != null && subject.optString("detailPath").isNotBlank()) {
                                subjects.add(subject)
                            } else if (item.optString("detailPath").isNotBlank()) {
                                subjects.add(bannerItemToSubject(item))
                            }
                        }
                    }
                    if (subjects.isNotEmpty()) title = "Featured"
                }
                "SPORT_LIVE", "CUSTOM", "FILTER" -> continue
                else -> {
                    val items = op.optJSONArray("subjects") ?: continue
                    for (j in 0 until items.length()) {
                        val subject = items.optJSONObject(j) ?: continue
                        if (subject.optString("detailPath").isNotBlank()) subjects.add(subject)
                    }
                }
            }

            if (subjects.isEmpty()) continue
            if (title.isBlank()) title = "MovieBox"

            val key = listOf(
                type,
                title,
                op.optString("itemDataId"),
                subjects.joinToString(",") { it.optString("subjectId") }
            ).joinToString("|")
            if (!seen.add(key)) continue

            sections.add(
                HomeSection(
                    opId = opId,
                    type = type,
                    title = title,
                    itemDataId = op.optString("itemDataId"),
                    subjects = subjects
                )
            )
        }
        return sections
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) {
            return newHomePageResponse(request.name, emptyList(), hasNext = false)
        }

        val sections = fetchHomeSections()
        val lists = mutableListOf<HomePageList>()
        for (section in sections) {
            val items = section.subjects
                .mapNotNull { toSearchResponseFromJson(it) }
                .distinctBy { it.url }
            if (items.isNotEmpty()) {
                lists.add(HomePageList(section.title, items))
            }
        }
        return newHomePageResponse(lists, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val token = getBearerToken()
        if (token.isNotBlank()) {
            val headers = baseHeaders + mapOf(
                "Content-Type" to "application/json",
                "Authorization" to "Bearer $token",
                "X-Request-Lang" to "en"
            )
            val allItems = mutableListOf<Map<String, Any?>>()
            var page = 1
            val maxPages = 10
            var hasMore = true

            while (page <= maxPages && hasMore) {
                val body = """{"keyword":"$query","page":$page,"perPage":28,"subjectType":0}"""
                val raw = app.post("$apiBase/wefeed-h5api-bff/subject/search", json = JsonAsString(body), headers = headers, referer = "$mainUrl/").text ?: ""
                val root = tryParseJson<Map<String, Any?>>(raw)
                val data = root?.get("data") as? Map<*, *> ?: break
                val pager = data["pager"] as? Map<*, *>
                hasMore = pager?.get("hasMore") as? Boolean ?: false
                val items = data["items"] as? List<*> ?: emptyList<Any>()
                if (items.isEmpty()) break
                allItems.addAll(items.mapNotNull { it as? Map<String, Any?> })
                page++
            }

            if (allItems.isNotEmpty()) {
                return allItems
                    .distinctBy { it["detailPath"]?.toString() }
                    .filter { it["detailPath"]?.toString()?.isNotBlank() == true }
                    .mapNotNull { toSearchResponseFromSubject(it) }
            }
        }

        val pools = mainPage.flatMap { (_, id) ->
            val r = apiGetWithToken("/wefeed-h5api-bff/ranking-list/content?id=$id&page=1&perPage=20")
            toSubjectList(r)
        }

        return pools
            .distinctBy { it["detailPath"]?.toString() }
            .filter { (it["title"]?.toString() ?: "").contains(query, ignoreCase = true) }
            .mapNotNull { toSearchResponseFromSubject(it) }
    }

    override suspend fun load(url: String): LoadResponse {
        val detailPath = detailPathFromUrl(url)
        val raw = apiGetWithToken("/wefeed-h5api-bff/detail?detailPath=$detailPath")

        val root = tryParseJson<Map<String, Any?>>(raw) ?: throw ErrorLoadingException("Invalid detail response")
        val data = root["data"] as? Map<*, *> ?: throw ErrorLoadingException("Missing data")
        val subject = data["subject"] as? Map<*, *> ?: throw ErrorLoadingException("Missing subject")
        val resource = data["resource"] as? Map<*, *>

        val title = subject["title"]?.toString() ?: throw ErrorLoadingException("Title not found")
        val subjectId = subject["subjectId"]?.toString().orEmpty()
        val tvType = toTvType(toInt(subject["subjectType"]))
        val imdbRating = subject["imdbRatingValue"]?.toString()?.toDoubleOrNull()
        val plot = subject["description"]?.toString()
        val poster = (subject["cover"] as? Map<*, *>)?.get("url")?.toString()
        val tags = subject["genre"]?.toString()?.split(",")?.map { it.trim() }?.filter { it.isNotBlank() }.orEmpty()
        val year = subject["releaseDate"]?.toString()?.take(4)?.toIntOrNull()
        val dubs = (subject["dubs"] as? List<*>)?.mapNotNull { it as? Map<*, *> }.orEmpty()

        val seasons = (resource?.get("seasons") as? List<*>)
            ?.mapNotNull { it as? Map<*, *> }
            .orEmpty()

        val isSeriesLike = seasons.isNotEmpty() && (toInt(seasons.first()["maxEp"]) ?: 0) > 1

        if (isSeriesLike) {
            val episodes = mutableListOf<Episode>()

            val primaryDubs = dubs.filter { it["type"] as? Int == 5 || it["type"] as? Int == 0 }
            val primaryDub = primaryDubs.firstOrNull()
            val dubSubjectId = primaryDub?.get("subjectId")?.toString() ?: subjectId

            seasons.forEach { s ->
                val seasonNo = toInt(s["se"]) ?: return@forEach
                val allEp = s["allEp"]?.toString()
                val eps = if (!allEp.isNullOrBlank()) {
                    allEp.split(',').mapNotNull { it.trim().toIntOrNull() }
                } else {
                    val max = toInt(s["maxEp"]) ?: 0
                    (1..max).toList()
                }

                eps.forEach { ep ->
                    episodes.add(newEpisode("$mainUrl/movies/$detailPath?sid=$dubSubjectId&se=$seasonNo&ep=$ep") {
                        this.season = seasonNo
                        this.episode = ep
                        this.name = "Episode $ep"
                    })
                }
            }

            return newTvSeriesLoadResponse(title, url, tvType, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.tags = tags
                this.year = year
                this.score = Score.from10(imdbRating)
            }
        }

        val firstSeason = seasons.firstOrNull()
        val defaultSe = toInt(firstSeason?.get("se")) ?: 0
        val defaultEp = if ((toInt(firstSeason?.get("maxEp")) ?: 0) >= 1) 1 else 0

        return newMovieLoadResponse(title, url, tvType, "$mainUrl/movies/$detailPath?id=$subjectId&type=/movie/detail&detailSe=$defaultSe&detailEp=$defaultEp&lang=en") {
            this.posterUrl = poster
            this.plot = plot
            this.tags = tags
            this.year = year
            this.score = Score.from10(imdbRating)
        }
    }

    private fun b64Url(bytes: ByteArray): String {
        return android.util.Base64.encodeToString(
            bytes,
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP
        ).trimEnd('=')
    }

    private fun unb64Url(str: String): ByteArray {
        val s = str.trim().replace('-', '+').replace('_', '/')
        return android.util.Base64.decode(
            s + "=".repeat((4 - s.length % 4) % 4),
            android.util.Base64.DEFAULT
        )
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun hkdfSha256(ikm: ByteArray, salt: ByteArray, info: ByteArray): ByteArray {
        val prk = hmacSha256(salt, ikm)
        val out = ByteArray(32)
        var prev = ByteArray(0)
        var offset = 0
        var counter = 1
        while (offset < out.size) {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(prk, "HmacSHA256"))
            mac.update(prev)
            mac.update(info)
            mac.update(counter.toByte())
            prev = mac.doFinal()
            val n = minOf(prev.size, out.size - offset)
            System.arraycopy(prev, 0, out, offset, n)
            offset += n
            counter++
        }
        return out
    }

    private fun fixed32(bytes: ByteArray): ByteArray {
        val src = if (bytes.size > 32) bytes.copyOfRange(bytes.size - 32, bytes.size) else bytes
        return ByteArray(32 - src.size) + src
    }

    private suspend fun ensurePlaySession(): PlaySession? {
        val nowSec = System.currentTimeMillis() / 1000
        cachedPlaySession?.let { if (it.expiresAt > nowSec + 60) return it }
        return try {
            val origin = mainUrl.trimEnd('/')
            val kpg = KeyPairGenerator.getInstance("EC")
            kpg.initialize(ECGenParameterSpec("secp256r1"))
            val kp = kpg.generateKeyPair()
            val w = (kp.public as ECPublicKey).w
            val rawPub = byteArrayOf(4) + fixed32(w.affineX.toByteArray()) + fixed32(w.affineY.toByteArray())

            val headers = mapOf(
                "Accept" to "application/json",
                "Content-Type" to "application/json",
                "User-Agent" to USER_AGENT,
                "X-Client-Info" to """{"timezone":"Asia/Jakarta"}""",
                "X-Request-Lang" to "en",
                "Origin" to origin,
                "Referer" to "$origin/"
            )
            val body = """{"v":1,"client_public_key":"${b64Url(rawPub)}"}"""
            val respText = app.post(
                "$apiBase/wefeed-h5api-bff/play/crypto/session",
                json = JsonAsString(body),
                headers = headers
            ).text
            val crypto = JSONObject(respText).optJSONObject("crypto") ?: return null
            val kid = crypto.optString("kid").ifBlank { return null }
            val site = crypto.optString("site").ifBlank { return null }
            val salt = unb64Url(crypto.optString("salt"))
            val serverRaw = unb64Url(crypto.optString("server_public_key"))
            if (serverRaw.size != 65 || serverRaw[0] != 4.toByte()) return null

            // X.509 SubjectPublicKeyInfo for P-256 with the raw uncompressed server point appended
            val spki = byteArrayOf(
                0x30, 0x59, 0x30, 0x13, 0x06, 0x07, 0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x02, 0x01,
                0x06, 0x08, 0x2A, 0x86.toByte(), 0x48, 0xCE.toByte(), 0x3D, 0x03, 0x01, 0x07,
                0x03, 0x42, 0x00, 0x04
            ) + serverRaw.copyOfRange(1, 65)
            val serverPub = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(spki))

            val agree = KeyAgreement.getInstance("ECDH")
            agree.init(kp.private)
            agree.doPhase(serverPub, true)
            val shared = agree.generateSecret()

            val aesKey = hkdfSha256(shared, salt, """["wefeed-play",1,"$kid","$site"]""".toByteArray())
            val signKey = hkdfSha256(shared, salt, """["wefeed-play-sign",1,"$kid","$site"]""".toByteArray())
            val serverTime = crypto.optLong("server_time", nowSec)
            PlaySession(
                kid = kid,
                site = site,
                aesKey = aesKey,
                signKey = signKey,
                expiresAt = crypto.optLong("expires_at", nowSec + 1800),
                serverOffsetSec = serverTime - nowSec
            ).also { cachedPlaySession = it }
        } catch (e: Exception) {
            lastPlayError = "session: ${e.javaClass.simpleName} ${e.message?.take(120)}"
            null
        }
    }

    private fun playSignature(query: String, session: PlaySession, requestId: String, timestamp: String): String {
        val pairs = query.split("&").filter { it.isNotBlank() }.map { part ->
            val idx = part.indexOf('=')
            val k = URLDecoder.decode(if (idx < 0) part else part.substring(0, idx), "UTF-8")
            val v = URLDecoder.decode(if (idx < 0) "" else part.substring(idx + 1), "UTF-8")
            k to v
        }.sortedBy { it.first }

        val out = ByteArrayOutputStream()
        fun raw(bytes: ByteArray) {
            out.write(bytes)
        }
        fun put(bytes: ByteArray) {
            raw(
                byteArrayOf(
                    (bytes.size ushr 24).toByte(),
                    (bytes.size ushr 16).toByte(),
                    (bytes.size ushr 8).toByte(),
                    bytes.size.toByte()
                )
            )
            raw(bytes)
        }
        raw("wefeed-play-sign-v1".toByteArray())
        raw(
            byteArrayOf(
                (pairs.size ushr 24).toByte(),
                (pairs.size ushr 16).toByte(),
                (pairs.size ushr 8).toByte(),
                pairs.size.toByte()
            )
        )
        for ((k, v) in pairs) {
            put(k.toByteArray())
            put(v.toByteArray())
        }
        for (value in listOf(session.kid, requestId, "1", timestamp)) put(value.toByteArray())
        return b64Url(hmacSha256(session.signKey, out.toByteArray()))
    }

    private suspend fun extractV2(
        detailPath: String,
        dubId: String,
        label: String,
        se: String,
        ep: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val session = ensurePlaySession() ?: return false
        return try {
            val origin = mainUrl.trimEnd('/')
            val query = "subjectId=$dubId&se=$se&ep=$ep&detailPath=$detailPath&streamSignType=1"
            val url = "$apiBase/wefeed-h5api-bff/subject/play/v2?$query"
            val requestId = b64Url(ByteArray(16).also { SecureRandom().nextBytes(it) })
            val timestamp = (System.currentTimeMillis() / 1000 + session.serverOffsetSec).toString()
            val signature = playSignature(query, session, requestId, timestamp)
            val fingerprint = b64Url("""{"v":1,"d":{},"e":{}}""".toByteArray())

            val headers = mapOf(
                "Accept" to "application/json",
                "Content-Type" to "application/json",
                "User-Agent" to USER_AGENT,
                "X-Client-Info" to """{"timezone":"Asia/Jakarta"}""",
                "X-Request-Lang" to "en",
                "Origin" to origin,
                "Referer" to "$origin/movies/$detailPath",
                "X-Play-Key-Id" to session.kid,
                "X-Play-Request-Id" to requestId,
                "X-Play-Sign-Version" to "1",
                "X-Play-Timestamp" to timestamp,
                "X-Play-Signature" to signature,
                "X-Play-Fingerprint" to fingerprint,
                "x-fetc-url" to "h5sec ",
                "x-fetch-thief" to "everyday "
            )
            val playResp = app.get(url, headers = headers)
            val playText = playResp.text
            lastPlayError = "v2 status=${playResp.code} body=${playText.take(140)}"
            val data = JSONObject(playText).optJSONObject("data") ?: return false
            val iv = data.optString("iv").ifBlank { return false }
            val ciphertext = data.optString("ciphertext").ifBlank { return false }
            val aad = """[1,"${session.kid}","${session.site}","$requestId"]""".toByteArray()
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(session.aesKey, "AES"),
                GCMParameterSpec(128, unb64Url(iv))
            )
            cipher.updateAAD(aad)
            val decrypted = JSONObject(String(cipher.doFinal(unb64Url(ciphertext)), Charsets.UTF_8))

            val streams = mutableListOf<Map<String, Any?>>()
            for (key in listOf("streams", "hls", "dash")) {
                decrypted.optJSONArray(key)?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val obj = arr.optJSONObject(i) ?: continue
                        val map = mutableMapOf<String, Any?>()
                        val keys = obj.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            map[k] = obj.opt(k)
                        }
                        streams.add(map)
                    }
                }
            }
            if (streams.isEmpty()) {
                lastPlayError = "v2 decrypted but streams empty: ${decrypted.toString().take(160)}"
                return false
            }

            for (item in streams) {
                val u = item["url"]?.toString()?.takeIf { it.startsWith("http") } ?: continue
                val res = item["resolutions"]?.toString()
                val q = when {
                    (res ?: "").contains("1080") -> Qualities.P1080.value
                    (res ?: "").contains("720") -> Qualities.P720.value
                    (res ?: "").contains("480") -> Qualities.P480.value
                    (res ?: "").contains("360") -> Qualities.P360.value
                    else -> Qualities.Unknown.value
                }
                callback(newExtractorLink(name, "$label ${res ?: "Auto"}", u) {
                    this.quality = q
                    this.referer = "$origin/"
                    this.headers = mapOf("Referer" to "$origin/")
                })

                val streamId = item["id"]?.toString()
                if (!streamId.isNullOrBlank()) {
                    try {
                        val capRaw = app.get(
                            "$apiBase/wefeed-h5api-bff/subject/caption?format=MP4&id=$streamId&subjectId=$dubId&detailPath=$detailPath",
                            headers = headers
                        ).text
                        val caps = JSONObject(capRaw).optJSONObject("data")?.optJSONArray("captions")
                        if (caps != null) {
                            for (i in 0 until caps.length()) {
                                val cap = caps.optJSONObject(i) ?: continue
                                val capUrl = cap.optString("url").ifBlank { null } ?: continue
                                val capLang = cap.optString("lanName").ifBlank { cap.optString("lan", "Unknown") }
                                subtitleCallback(SubtitleFile(capLang, capUrl))
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
            }
            true
        } catch (e: Exception) {
            lastPlayError = "v2 error: ${e.javaClass.simpleName} ${e.message?.take(140)}"
            false
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val detailPath = detailPathFromUrl(data)
        val sid = Regex("[?&](sid|id)=([^&]+)").find(data)?.groupValues?.getOrNull(2)
        var se = Regex("[?&](?:se|detailSe)=(\\d+)").find(data)?.groupValues?.getOrNull(1) ?: "0"
        var ep = Regex("[?&](?:ep|detailEp)=(\\d+)").find(data)?.groupValues?.getOrNull(1) ?: "0"

        val detRaw = apiGetWithToken("/wefeed-h5api-bff/detail?detailPath=$detailPath")
        val detRoot = tryParseJson<Map<String, Any?>>(detRaw)
        val detData = detRoot?.get("data") as? Map<*, *>
        val detSubject = detData?.get("subject") as? Map<*, *>
        val detResource = detData?.get("resource") as? Map<*, *>

        val subjectId = if (!sid.isNullOrBlank()) sid else detSubject?.get("subjectId")?.toString().orEmpty()
        if (subjectId.isBlank()) return false

        if (se == "0" && ep == "0") {
            val rSeasons = (detResource?.get("seasons") as? List<*>)?.mapNotNull { it as? Map<*, *> }.orEmpty()
            val firstS = rSeasons.firstOrNull()
            if (firstS != null && (toInt(firstS["se"]) ?: 0) >= 1) {
                se = (toInt(firstS["se"]) ?: 1).toString()
                ep = if ((toInt(firstS["maxEp"]) ?: 0) >= 1) "1" else "0"
            }
        }

        val dubs = (detSubject?.get("dubs") as? List<*>)
            ?.mapNotNull { it as? Map<*, *> }
            .orEmpty()

        val allDubs = dubs.ifEmpty {
            listOf(mapOf<String, Any?>("subjectId" to subjectId, "lanName" to "Original"))
        }

        var found = false

        for (dub in allDubs) {
            val dubId = dub["subjectId"]?.toString() ?: continue
            val dubName = dub["lanName"]?.toString() ?: "Unknown"

            val tryConfigs = mutableListOf(Pair(se, ep))
            if (se == "0" && ep == "0") {
                tryConfigs.add(Pair("1", "1"))
            } else {
                tryConfigs.add(Pair("0", "0"))
            }

            for ((curSe, curEp) in tryConfigs) {
                if (extractV2(detailPath, dubId, dubName, curSe, curEp, subtitleCallback, callback)) {
                    found = true
                    break
                }

                val spaReferer = "https://123movienow.cc/spa/videoPlayPage/movies/$detailPath?id=$dubId&type=/movie/detail&detailSe=$curSe&detailEp=$curEp&lang=en"
                val headers = mapOf(
                    "Accept" to "application/json",
                    "User-Agent" to USER_AGENT,
                    "X-Client-Info" to "{\"timezone\":\"Asia/Jakarta\"}",
                    "X-Vip-Restrict" to "0",
                    "Referer" to spaReferer
                )

                val playRaw = app.get(
                    "$apiBase/wefeed-h5api-bff/subject/play?subjectId=$dubId&se=$curSe&ep=$curEp&detailPath=$detailPath&streamSignType=0",
                    headers = headers
                ).text

                val playRoot = tryParseJson<Map<String, Any?>>(playRaw) ?: continue
                val playData = playRoot["data"] as? Map<*, *> ?: continue
                val hasResource = playData["hasResource"] as? Boolean ?: false
                if (!hasResource) continue

                val streams = (playData["streams"] as? List<*>)?.mapNotNull { it as? Map<*, *> }.orEmpty()
                val hls = (playData["hls"] as? List<*>)?.mapNotNull { it as? Map<*, *> }.orEmpty()
                val dash = (playData["dash"] as? List<*>)?.mapNotNull { it as? Map<*, *> }.orEmpty()
                val all = streams + hls + dash
                if (all.isEmpty()) continue

                all.forEach { item ->
                    val u = item["url"]?.toString()?.takeIf { it.startsWith("http") } ?: return@forEach
                    val durationSec = toInt(item["duration"]) ?: 0
                    val sizeBytes = item["size"]?.toString()?.toLongOrNull() ?: 0L
                    if (durationSec in 1..30 && sizeBytes < 3_000_000 && u.contains("macdn.aoneroom.com/other/")) {
                        throw ErrorLoadingException(
                            "MovieBox sekarang cuma mengirim video promo \"Update now\" ke client web/extension. " +
                                "Stream film asli hanya tersedia lewat aplikasi Android resminya."
                        )
                    }
                    val res = item["resolutions"]?.toString()
                    val streamId = item["id"]?.toString()?.takeIf { it.isNotBlank() }

                    val label = if (dubs.isNotEmpty()) "$dubName ${res ?: "Auto"}" else "${res ?: "Auto"}"

                    val q = when {
                        (res ?: "").contains("1080") || u.contains("1080", true) -> Qualities.P1080.value
                        (res ?: "").contains("720") || u.contains("720", true) -> Qualities.P720.value
                        (res ?: "").contains("480") || u.contains("480", true) -> Qualities.P480.value
                        (res ?: "").contains("360") || u.contains("360", true) -> Qualities.P360.value
                        else -> Qualities.Unknown.value
                    }

                    callback(newExtractorLink(name, label, u) {
                        this.quality = q
                        this.referer = "https://123movienow.cc/"
                    })
                    found = true

                    if (streamId != null) {
                        val capRaw = app.get(
                            "$apiBase/wefeed-h5api-bff/subject/caption?format=MP4&id=$streamId&subjectId=$dubId&detailPath=$detailPath",
                            headers = headers
                        ).text
                        val capRoot = tryParseJson<Map<String, Any?>>(capRaw)
                        val capData = capRoot?.get("data") as? Map<*, *>
                        val captions = capData?.get("captions") as? List<*>
                        captions?.forEach { cap ->
                            val capMap = cap as? Map<*, *> ?: return@forEach
                            val capUrl = capMap["url"]?.toString()?.takeIf { it.isNotBlank() } ?: return@forEach
                            val capLang = capMap["lanName"]?.toString() ?: capMap["lan"]?.toString() ?: "Unknown"
                            subtitleCallback(SubtitleFile(capLang, capUrl))
                        }
                    }
                }

                if (found) break
            }
        }

        if (!found) {
            throw ErrorLoadingException("MovieBox gagal ambil stream: ${lastPlayError ?: "tidak ada link"} / ${detailPath.take(60)}")
        }
        return true
    }
}
