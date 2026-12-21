package com.simple.livetv

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.Inet6Address
import java.net.NetworkInterface
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

class PlaylistRepository(private val context: Context) {

    companion object {
        private const val TAG = "SimpleTV.Repo"
        private const val CACHE_FILE = "channels_cache_v11.json"
        private const val PREF_NAME = "simple_tv_prefs"
        private const val KEY_PRESET_ID = "source_preset_id"
        private const val KEY_CUSTOM_URL = "custom_source_url"
        private const val KEY_HOST_SCORES = "host_health_scores_v11"
        private const val KEY_CACHED_REMOTE_SOURCES = "cached_remote_sources_v11"
        private const val KEY_LAST_PROBE_MS = "last_probe_ms_v11"
        private const val PROBE_COOLDOWN_MS = 12L * 3600L * 1000L
        private const val EXTERNAL_OVERRIDE_PATH = "/sdcard/livetv_url.txt"
        private const val MAX_STORED_HOSTS = 120
        const val PLAYER_USER_AGENT = "okHttp/Mod-1.4.0.0"

        // Trusted official Chinese broadcast, CERNET IPv6 & carrier CDN suffixes
        private val OFFICIAL_CN_CDN_SUFFIXES = listOf(
            "iptv.huuc.edu.cn", "chinamobile.com", "cmsrict.com", "hndt.com",
            "hebtv.com", "cztv.com", "jstv.com", "miguvideo.com",
            "iqilu.com", "jxtvcn.com.cn", "jilintv.cn", "cmvideo.cn",
            "cctv.com", "mgtv.com", "brtn.cn"
        )

        // User's personal remote master control list (fastly/cdn jsDelivr first for instant purge, gh-proxy fallback)
        private val REMOTE_MASTER_CONFIG_URLS = listOf(
            "https://fastly.jsdelivr.net/gh/ZeroXenith/grandpa-tv-sources@main/sources.txt",
            "https://cdn.jsdelivr.net/gh/ZeroXenith/grandpa-tv-sources@main/sources.txt",
            "https://gcore.jsdelivr.net/gh/ZeroXenith/grandpa-tv-sources@main/sources.txt",
            "https://gh-proxy.org/https://raw.githubusercontent.com/ZeroXenith/grandpa-tv-sources/main/sources.txt",
            "https://raw.githubusercontent.com/ZeroXenith/grandpa-tv-sources/main/sources.txt"
        )

        val PRESETS = listOf(
            SourcePreset(
                id = "auto_merged",
                title = "远程总控 + 国内电信高速直连多源（推荐，秒开不卡）",
                urls = listOf(
                    "https://cdn.jsdelivr.net/gh/Guovin/iptv-api@gd/output/ipv6/result.m3u",
                    "https://cdn.jsdelivr.net/gh/Supprise0901/TVBox_live@main/live.txt",
                    "https://cdn.jsdelivr.net/gh/lorisffs/hebei-telecom-iptv@main/hebei-telecom.m3u",
                    "https://cdn.jsdelivr.net/gh/CCSH/IPTV@main/live.m3u",
                    "https://cdn.jsdelivr.net/gh/suxuang/myIPTV@main/ipv4.m3u"
                )
            ),
            SourcePreset(
                id = "ccsh_lite",
                title = "CCSH 每日测速精选源（IPv4+IPv6）",
                urls = listOf(
                    "https://fastly.jsdelivr.net/gh/CCSH/IPTV@main/live_lite.m3u",
                    "https://cdn.jsdelivr.net/gh/CCSH/IPTV@main/live_lite.m3u"
                )
            ),
            SourcePreset(
                id = "fanmingming",
                title = "范明明 高清直连源（IPv6 + ITV）",
                urls = listOf(
                    "https://cdn.jsdelivr.net/gh/fanmingming/live@main/tv/m3u/ipv6.m3u",
                    "https://cdn.jsdelivr.net/gh/fanmingming/live@main/tv/m3u/itv.m3u"
                )
            ),
            SourcePreset(
                id = "guovin",
                title = "Guovin 自动更新聚合源",
                urls = listOf(
                    "https://cdn.jsdelivr.net/gh/Guovin/iptv-api@gd/output/result.m3u",
                    "https://cdn.jsdelivr.net/gh/suxuang/myIPTV@main/ipv4.m3u"
                )
            ),
            SourcePreset(
                id = "iptv_org_cn",
                title = "iptv-org 中国大陆开源源",
                urls = listOf(
                    "https://cdn.jsdelivr.net/gh/iptv-org/iptv@master/streams/cn.m3u"
                )
            )
        )
    }

    private val prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
    private val hostScore = ConcurrentHashMap<String, Int>()

    @Volatile
    var lastRemoteConfigLoaded: Boolean = false
        private set

    @Volatile
    private var remoteBlockedHosts: Set<String> = emptySet()

    init {
        loadHostScores()
    }

    private fun loadHostScores() {
        try {
            val raw = prefs.getString(KEY_HOST_SCORES, null) ?: return
            val obj = JSONObject(raw)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optInt(k, 0)
                val decayed = (v * 2) / 3
                if (decayed != 0) hostScore[k] = decayed
            }
        } catch (_: Throwable) {
        }
    }

    private fun saveHostScores() {
        try {
            val topEntries = hostScore.entries
                .filter { it.value != 0 }
                .sortedByDescending { kotlin.math.abs(it.value) }
                .take(MAX_STORED_HOSTS)
            val obj = JSONObject()
            for ((k, v) in topEntries) {
                obj.put(k, v)
            }
            prefs.edit().putString(KEY_HOST_SCORES, obj.toString()).apply()
        } catch (_: Throwable) {
        }
    }

    fun recordHostSuccess(url: String) {
        val host = PlaylistParser.extractHost(url)
        val prev = hostScore[host] ?: 0
        hostScore[host] = (prev + 6).coerceAtMost(50)
        saveHostScores()
        prefs.edit().putLong(KEY_LAST_PROBE_MS, System.currentTimeMillis()).apply()
    }

    fun recordHostFailure(url: String) {
        val host = PlaylistParser.extractHost(url)
        val prev = hostScore[host] ?: 0
        hostScore[host] = (prev - 10).coerceAtLeast(-35)
        saveHostScores()
        prefs.edit().putLong(KEY_LAST_PROBE_MS, System.currentTimeMillis()).apply()
    }

    fun sortUrlsByHealth(urls: List<String>): List<String> {
        if (urls.size <= 1 || hostScore.isEmpty()) return urls
        // Always rank highest-scoring live hosts first, but NEVER discard backup lines:
        // shared IPTV hotel/carrier IPs often serve dead IDs for one channel and healthy live streams for another!
        return urls.sortedByDescending { hostScore[PlaylistParser.extractHost(it)] ?: 0 }
    }

    fun getSelectedPresetId(): String = prefs.getString(KEY_PRESET_ID, "auto_merged") ?: "auto_merged"

    fun setSelectedPresetId(id: String) {
        prefs.edit().putString(KEY_PRESET_ID, id).apply()
    }

    fun getCustomUrl(): String = prefs.getString(KEY_CUSTOM_URL, "") ?: ""

    fun setCustomUrl(url: String) {
        prefs.edit().putString(KEY_CUSTOM_URL, url.trim()).apply()
        if (url.isNotBlank()) {
            setSelectedPresetId("custom")
        }
    }

    private fun fetchRemoteMasterUrls(): List<String> {
        for (cfgUrl in REMOTE_MASTER_CONFIG_URLS) {
            try {
                val conn = (URL(cfgUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 5000
                    readTimeout = 6000
                    instanceFollowRedirects = true
                    useCaches = false
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 10; TV)")
                }
                val code = conn.responseCode
                if (code in 200..299) {
                    val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                    conn.disconnect()
                    val lines = text.lineSequence().map { it.trim() }.toList()
                    val blocked = lines
                        .filter { it.startsWith("#BLOCK_HOST:", ignoreCase = true) }
                        .map { it.substringAfter(":").trim().lowercase() }
                        .filter { it.isNotEmpty() }
                        .toSet()
                    if (blocked.isNotEmpty()) {
                        remoteBlockedHosts = blocked
                    }
                    val parsed = lines
                        .filter { it.isNotEmpty() && !it.startsWith("#") }
                        .filter { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
                        .distinct()
                        .toList()
                    if (parsed.isNotEmpty()) {
                        Log.i(TAG, "Loaded remote master sources.txt (${parsed.size} URLs, ${blocked.size} blocked hosts) from $cfgUrl")
                        lastRemoteConfigLoaded = true
                        saveCachedRemoteSources(parsed)
                        return parsed
                    }
                } else {
                    conn.disconnect()
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Remote master config fetch failed ($cfgUrl): ${e.message}")
            }
        }
        lastRemoteConfigLoaded = false
        return loadCachedRemoteSources()
    }

    private fun saveCachedRemoteSources(urls: List<String>) {
        try {
            val arr = JSONArray()
            urls.forEach { arr.put(it) }
            prefs.edit().putString(KEY_CACHED_REMOTE_SOURCES, arr.toString()).apply()
        } catch (_: Throwable) {
        }
    }

    private fun loadCachedRemoteSources(): List<String> {
        return try {
            val raw = prefs.getString(KEY_CACHED_REMOTE_SOURCES, null) ?: return emptyList()
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i -> arr.optString(i).takeIf { it.startsWith("http") } }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun resolveActiveUrls(): List<String> {
        // 1. Optional ADB-pushed local override file (/sdcard/livetv_url.txt)
        try {
            val overrideFile = File(EXTERNAL_OVERRIDE_PATH)
            if (overrideFile.exists() && overrideFile.canRead()) {
                val lines = overrideFile.readLines()
                    .map { it.trim() }
                    .filter { it.startsWith("http://") || it.startsWith("https://") }
                if (lines.isNotEmpty()) return lines
            }
        } catch (_: Throwable) {
        }

        // 2. Custom URL entered in TV menu
        val presetId = getSelectedPresetId()
        if (presetId == "custom") {
            val custom = getCustomUrl()
            if (custom.isNotBlank()) return listOf(custom)
        }

        // 3. Default preset: query user's personal GitHub master config first, fallback to built-in 5 repos
        if (presetId == "auto_merged") {
            val remote = fetchRemoteMasterUrls()
            if (remote.isNotEmpty()) return remote
        }

        return PRESETS.firstOrNull { it.id == presetId }?.urls ?: PRESETS.first().urls
    }

    fun hasPublicIpv6(): Boolean {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return false
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet6Address && !addr.isLinkLocalAddress && !addr.isLoopbackAddress && !addr.isSiteLocalAddress) {
                        return true
                    }
                }
            }
            false
        } catch (_: Throwable) {
            false
        }
    }

    suspend fun loadCachedChannels(): List<Channel> = withContext(Dispatchers.IO) {
        try {
            val file = File(context.filesDir, CACHE_FILE)
            if (!file.exists()) return@withContext emptyList()
            val arr = JSONArray(file.readText())
            val list = ArrayList<Channel>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val urlsArr = obj.getJSONArray("urls")
                val urls = ArrayList<String>(urlsArr.length())
                for (j in 0 until urlsArr.length()) {
                    urls.add(urlsArr.getString(j))
                }
                if (urls.isNotEmpty()) {
                    list.add(Channel(obj.getString("name"), obj.getString("group"), urls))
                }
            }
            list
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to read cache", e)
            emptyList()
        }
    }

    private fun saveCache(channels: List<Channel>) {
        try {
            val arr = JSONArray()
            for (ch in channels) {
                val obj = JSONObject()
                obj.put("name", ch.name)
                obj.put("group", ch.group)
                val urlsArr = JSONArray()
                ch.urls.forEach { urlsArr.put(it) }
                obj.put("urls", urlsArr)
                arr.put(obj)
            }
            // Atomic temp-file write prevents cache corruption if power is cut mid-write
            val tmp = File(context.filesDir, "$CACHE_FILE.tmp")
            val dst = File(context.filesDir, CACHE_FILE)
            tmp.writeText(arr.toString())
            if (!tmp.renameTo(dst)) {
                dst.writeText(arr.toString())
                tmp.delete()
            }
        } catch (e: Throwable) {
            Log.w(TAG, "Failed to write cache", e)
        }
    }

    suspend fun fetchOnlineChannels(): List<Channel> = withContext(Dispatchers.IO) {
        val urls = resolveActiveUrls()
        val preferIpv6 = hasPublicIpv6()
        Log.i(TAG, "Fetching playlists (${urls.size} sources), preferIpv6=$preferIpv6")

        val allRaw = coroutineScope {
            urls.map { url ->
                async(Dispatchers.IO) {
                    val body = downloadWithMirrors(url, totalBudgetMs = 9500L)
                    if (body.isNullOrBlank()) emptyList() else PlaylistParser.parseRaw(body)
                }
            }.awaitAll().flatten()
        }

        if (allRaw.isEmpty()) return@withContext emptyList()
        val merged = PlaylistParser.buildMergedChannels(allRaw, preferIpv6, remoteBlockedHosts)
        if (merged.isNotEmpty()) {
            saveCache(merged)
        }
        Log.i(TAG, "Loaded ${merged.size} deduplicated channels from ${allRaw.size} raw entries (blocked ${remoteBlockedHosts.size} spam hosts)")
        merged
    }

    fun shouldRunSpeedProbe(force: Boolean): Boolean {
        if (force || hostScore.size < 6) return true
        val last = prefs.getLong(KEY_LAST_PROBE_MS, 0L)
        return (System.currentTimeMillis() - last) >= PROBE_COOLDOWN_MS
    }

    /**
     * Probes distinct stream hosts on the local broadband (no VPN) with bounded concurrency
     * (max 4 when idle, max 1 when video is playing so background probing never causes stutters!).
     * Uses round-robin selection across ALL 44 channels so every CCTV and Satellite TV channel
     * has its fastest hosts accurately ranked by REAL video download throughput (KB/s).
     */
    suspend fun probeTopHosts(channels: List<Channel>, maxConcurrency: Int = 4) = withContext(Dispatchers.IO) {
        if (channels.isEmpty()) return@withContext
        val sampleByHost = LinkedHashMap<String, String>()
        // Round-robin across all channels so Satellite TV hosts get probed equally with CCTV-1..5
        val maxDepth = 8
        val maxHosts = 64
        for (urlIdx in 0 until maxDepth) {
            for (ch in channels) {
                val u = ch.urls.getOrNull(urlIdx) ?: continue
                val host = PlaylistParser.extractHost(u)
                if (host.isNotBlank() && !sampleByHost.containsKey(host)) {
                    sampleByHost[host] = u
                    if (sampleByHost.size >= maxHosts) break
                }
            }
            if (sampleByHost.size >= maxHosts) break
        }
        if (sampleByHost.isEmpty()) return@withContext

        val permits = maxConcurrency.coerceIn(1, 3)
        Log.i(TAG, "Probing ${sampleByHost.size} unique stream hosts (sustained speed, max $permits concurrent)...")
        val limiter = Semaphore(permits)
        coroutineScope {
            sampleByHost.entries.map { (host, testUrl) ->
                async {
                    limiter.withPermit {
                        val result = probeSingleStream(testUrl)
                        if (result != null) {
                            val (kbps, isRawTs, isOfficialCdn) = result
                            // Rank strictly by SUSTAINED video throughput (warmup burst discarded!).
                            // - Raw MPEG-TS (/rtp/) streams deliver steady real-time bitrate (~600-1200 KB/s) with ZERO HLS stalls.
                            // - HLS TS chunks must sustain >= 1000 KB/s AFTER initial 384KB nginx burst to play 8Mbps 1080P smoothly!
                            var bonus = if (isRawTs) {
                                when {
                                    kbps >= 550 -> 46
                                    kbps >= 300 -> 26
                                    else -> -18
                                }
                            } else {
                                when {
                                    kbps >= 1800 -> 48
                                    kbps >= 1100 -> 42
                                    kbps >= 800 -> 24
                                    else -> -18
                                }
                            }
                            if (isOfficialCdn && bonus > 0) bonus += 4
                            hostScore[host] = bonus.coerceIn(-30, 52)
                            val kind = if (isRawTs) "RAW_TS" else "HLS"
                            Log.i(TAG, "PROBE ALIVE [$kind] host=$host sustained=${kbps}KB/s official=$isOfficialCdn score=$bonus")
                        } else {
                            // Gentle demotion only: a single channel ID failing on a shared carrier IP
                            // must never blacklist healthy channels hosted on that same IP!
                            val prev = hostScore[host] ?: 0
                            hostScore[host] = (prev - 8).coerceAtLeast(-16)
                        }
                    }
                }
            }.awaitAll()
        }
        saveHostScores()
        prefs.edit().putLong(KEY_LAST_PROBE_MS, System.currentTimeMillis()).apply()
    }

    private data class ProbeResult(val kbps: Long, val isRawTs: Boolean, val isOfficialCdn: Boolean)

    private fun probeSingleStream(url: String): ProbeResult? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 2200
                readTimeout = 2600
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", PLAYER_USER_AGENT)
            }
            val code = conn.responseCode
            if (code !in 200..299) return null
            val finalUrl = conn.url?.toString() ?: url
            val lowerFinal = finalUrl.lowercase()
            if (lowerFinal.contains("baidu.com") || lowerFinal.contains("kwimgs.com") ||
                lowerFinal.contains("/audio/") || lowerFinal.contains("backup.m3u8") ||
                lowerFinal.contains("error_unauthorized") || lowerFinal.contains("catvod.com")
            ) {
                return null
            }

            val inp = conn.inputStream
            val headBuf = ByteArray(4096)
            val n = inp.read(headBuf)
            if (n <= 16) return null
            val ct = (conn.contentType ?: "").lowercase()
            val finalHost = PlaylistParser.extractHost(finalUrl).lowercase()
            val isOfficial = OFFICIAL_CN_CDN_SUFFIXES.any { finalHost == it || finalHost.endsWith(".$it") }

            // Case 1: Live raw MPEG-TS stream (sync byte 0x47, e.g., /rtp/ or /udp/ fiber multicast)
            if (headBuf[0] == 0x47.toByte()) {
                val t0 = System.currentTimeMillis()
                var total = n
                val tmp = ByteArray(16384)
                val maxBytes = 2560 * 1024
                while (total < maxBytes && (System.currentTimeMillis() - t0) < 2000L) {
                    val r = inp.read(tmp)
                    if (r < 0) break
                    total += r
                }
                val dt = (System.currentTimeMillis() - t0).coerceAtLeast(150L)
                if (total < 131072) return null
                val kbps = (total.toLong() * 1000L) / (dt * 1024L)
                return ProbeResult(kbps, isRawTs = true, isOfficialCdn = isOfficial)
            }

            // Case 2: HLS playlist (.m3u8)
            val headText = String(headBuf, 0, n, Charsets.ISO_8859_1)
            if (headText.contains("<html", ignoreCase = true) || headText.contains("#EXT-X-ENDLIST", ignoreCase = true)) {
                return null
            }
            val isM3u8 = headText.contains("#EXTM3U")
            if (!isM3u8 && !ct.contains("mpegurl") && !ct.contains("video") && !ct.contains("octet-stream")) {
                return null
            }

            if (isM3u8) {
                var playlistUrl = finalUrl
                var firstSeg = extractLastSegment(headText)
                // Follow 1-level master playlist -> highest-variant sub-playlist
                if (firstSeg != null && firstSeg.contains(".m3u8", ignoreCase = true)) {
                    val subUrl = try { URL(URL(playlistUrl), firstSeg).toString() } catch (_: Throwable) { null }
                    if (subUrl != null) {
                        val subText = fetchSmallText(subUrl) ?: return null
                        if (subText.contains("#EXT-X-ENDLIST", ignoreCase = true)) return null
                        playlistUrl = subUrl
                        firstSeg = extractLastSegment(subText)
                    }
                }
                if (firstSeg != null && !firstSeg.contains(".m3u8", ignoreCase = true)) {
                    val segUrl = try { URL(URL(playlistUrl), firstSeg).toString() } catch (_: Throwable) { null }
                    if (segUrl != null) {
                        val measured = measureChunkSpeedKbps(segUrl)
                        if (measured > 0) return ProbeResult(measured, isRawTs = false, isOfficialCdn = isOfficial)
                        return null
                    }
                }
            }
            ProbeResult(650L, isRawTs = false, isOfficialCdn = isOfficial)
        } catch (_: Throwable) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun extractLastSegment(m3u8Text: String): String? {
        return m3u8Text.lineSequence()
            .map { it.trim() }
            .lastOrNull { it.isNotEmpty() && !it.startsWith("#") }
    }

    private fun fetchSmallText(url: String): String? {
        var c: HttpURLConnection? = null
        return try {
            c = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 2000
                readTimeout = 2000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", PLAYER_USER_AGENT)
            }
            if (c.responseCode !in 200..299) return null
            val buf = ByteArray(4096)
            val n = c.inputStream.use { it.read(buf) }
            if (n <= 16) null else String(buf, 0, n, Charsets.ISO_8859_1)
        } catch (_: Throwable) {
            null
        } finally {
            try { c?.disconnect() } catch (_: Throwable) {}
        }
    }

    /**
     * Measures SUSTAINED download speed (KB/s) over up to 2.5MB / 2.8s,
     * skipping the first 384KB warmup burst so throttled community relays that burst from nginx RAM
     * and then drop to 250KB/s cannot masquerade as fast servers!
     */
    private fun measureChunkSpeedKbps(segUrl: String): Long {
        var c: HttpURLConnection? = null
        return try {
            val tStart = System.currentTimeMillis()
            c = (URL(segUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 2200
                readTimeout = 2600
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", PLAYER_USER_AGENT)
            }
            if (c.responseCode !in 200..299) return -1L
            val warmupBytes = 384 * 1024
            val maxBytes = 2560 * 1024
            val tmp = ByteArray(16384)
            var total = 0
            var afterWarmupStartMs = 0L
            var afterWarmupBytes = 0
            c.inputStream.use { inp ->
                while (total < maxBytes && (System.currentTimeMillis() - tStart) < 2800L) {
                    val r = inp.read(tmp)
                    if (r < 0) break
                    total += r
                    if (afterWarmupStartMs == 0L && total >= warmupBytes) {
                        afterWarmupStartMs = System.currentTimeMillis()
                    } else if (afterWarmupStartMs > 0L) {
                        afterWarmupBytes += r
                    }
                }
            }
            val now = System.currentTimeMillis()
            if (total < 32768) return -1L
            // If we downloaded enough data past the 384KB burst buffer, score by pure post-warmup sustained speed!
            if (afterWarmupStartMs > 0L && afterWarmupBytes >= 128 * 1024 && (now - afterWarmupStartMs) >= 120L) {
                val sustainedDt = (now - afterWarmupStartMs).coerceAtLeast(100L)
                return (afterWarmupBytes.toLong() * 1000L) / (sustainedDt * 1024L)
            }
            val dt = (now - tStart).coerceAtLeast(50L)
            (total.toLong() * 1000L) / (dt * 1024L)
        } catch (_: Throwable) {
            -1L
        } finally {
            try { c?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun downloadWithMirrors(originalUrl: String, totalBudgetMs: Long = 9500L): String? {
        val deadline = System.currentTimeMillis() + totalBudgetMs
        val candidates = ArrayList<String>()
        candidates.add(originalUrl)
        if (originalUrl.contains("fastly.jsdelivr.net")) {
            candidates.add(originalUrl.replace("fastly.jsdelivr.net", "cdn.jsdelivr.net"))
        } else if (originalUrl.contains("cdn.jsdelivr.net")) {
            candidates.add(originalUrl.replace("cdn.jsdelivr.net", "fastly.jsdelivr.net"))
        } else if (originalUrl.contains("raw.githubusercontent.com/")) {
            val tail = originalUrl.substringAfter("raw.githubusercontent.com/")
            val parts = tail.split("/", limit = 4)
            if (parts.size == 4) {
                candidates.add("https://cdn.jsdelivr.net/gh/${parts[0]}/${parts[1]}@${parts[2]}/${parts[3]}")
                candidates.add("https://fastly.jsdelivr.net/gh/${parts[0]}/${parts[1]}@${parts[2]}/${parts[3]}")
            }
            candidates.add("https://gh-proxy.org/$originalUrl")
        }

        for (u in candidates) {
            val remaining = (deadline - System.currentTimeMillis()).toInt()
            if (remaining < 1200) break
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(u).openConnection() as HttpURLConnection).apply {
                    connectTimeout = remaining.coerceAtMost(4000)
                    readTimeout = remaining.coerceAtMost(4500)
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 10; TV)")
                }
                val code = conn.responseCode
                if (code in 200..299) {
                    val out = java.io.ByteArrayOutputStream(65536)
                    val buf = ByteArray(8192)
                    conn.inputStream.use { inp ->
                        while (System.currentTimeMillis() < deadline && out.size() < 2_500_000) {
                            val n = inp.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                        }
                    }
                    val text = out.toString("UTF-8")
                    if (text.length > 40) {
                        Log.i(TAG, "Downloaded ${text.length} chars from $u")
                        return text
                    }
                }
            } catch (e: Throwable) {
                Log.w(TAG, "Download failed for $u: ${e.message}")
            } finally {
                try { conn?.disconnect() } catch (_: Throwable) {}
            }
        }
        return null
    }
}
