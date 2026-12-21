package com.simple.livetv

import java.net.URI
import java.util.Locale

object PlaylistParser {

    private val cctvNames = mapOf(
        "1" to "CCTV-1 综合",
        "2" to "CCTV-2 财经",
        "3" to "CCTV-3 综艺",
        "4" to "CCTV-4 中文国际",
        "5" to "CCTV-5 体育",
        "5+" to "CCTV-5+ 体育赛事",
        "6" to "CCTV-6 电影",
        "7" to "CCTV-7 国防军事",
        "8" to "CCTV-8 电视剧",
        "9" to "CCTV-9 纪录",
        "10" to "CCTV-10 科教",
        "11" to "CCTV-11 戏曲",
        "12" to "CCTV-12 社会与法",
        "13" to "CCTV-13 新闻",
        "14" to "CCTV-14 少儿",
        "15" to "CCTV-15 音乐",
        "16" to "CCTV-16 奥林匹克",
        "17" to "CCTV-17 农业农村"
    )

    private val cctvOrder = listOf(
        "CCTV-1 综合", "CCTV-2 财经", "CCTV-3 综艺", "CCTV-4 中文国际",
        "CCTV-5 体育", "CCTV-5+ 体育赛事", "CCTV-6 电影", "CCTV-7 国防军事",
        "CCTV-8 电视剧", "CCTV-9 纪录", "CCTV-10 科教", "CCTV-11 戏曲",
        "CCTV-12 社会与法", "CCTV-13 新闻", "CCTV-14 少儿", "CCTV-15 音乐",
        "CCTV-16 奥林匹克", "CCTV-17 农业农村"
    )

    // Curated mainstream & drama-heavy Satellite TV channels for elderly viewers
    // (excludes foreign channels, minority-language/niche regional channels, and cluttered county channels)
    private val allowedSatellites = listOf(
        "湖南卫视", "浙江卫视", "江苏卫视", "东方卫视", "北京卫视",
        "安徽卫视", "山东卫视", "河南卫视", "广东卫视", "深圳卫视",
        "湖北卫视", "四川卫视", "黑龙江卫视", "辽宁卫视", "天津卫视",
        "重庆卫视", "河北卫视", "江西卫视", "东南卫视", "山西卫视",
        "陕西卫视", "吉林卫视", "云南卫视", "贵州卫视", "广西卫视",
        "海南卫视"
    )

    // Curated domestic cartoon & animation channels verified live on domestic telecom broadband
    private val allowedCartoons = listOf(
        "金鹰卡通",
        "卡酷少儿",
        "嘉佳卡通",
        "哈哈炫动",
        "动漫秀场",
        "浙江少儿",
        "山东少儿",
        "福建少儿"
    )

    private val excludedChannelKeywords = listOf(
        "cgtn", "内蒙古", "新疆", "西藏", "青海", "宁夏", "甘肃",
        "兵团", "三沙", "康巴", "安多", "延边", "农林", "厦门",
        "大湾区", "海峡", "凤凰", "tvb", "翡翠", "明珠", "香港",
        "澳门", "台湾", "购物", "导视", "测试", "广播", "radio"
    )

    private val cctvRegex = Regex("""(?i)\bCCTV[-_\s]*(1[0-7]|[1-9]\+?)(?!\d)""")
    private val groupTitleRegex = Regex("""group-title="([^"]*)"""")

    data class RawEntry(val group: String, val name: String, val url: String)

    fun parseRaw(content: String): List<RawEntry> {
        val result = ArrayList<RawEntry>(512)
        val lines = content.lineSequence()
        var currentGroup = ""
        var pendingName: String? = null
        var pendingGroup = ""

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            // TXT genre header: "央视频道,#genre#"
            if (line.endsWith(",#genre#", ignoreCase = true)) {
                currentGroup = line.substringBefore(",").trim()
                pendingName = null
                continue
            }

            // M3U EXTINF line
            if (line.startsWith("#EXTINF", ignoreCase = true)) {
                val gm = groupTitleRegex.find(line)
                pendingGroup = gm?.groupValues?.getOrNull(1)?.trim() ?: currentGroup
                pendingName = line.substringAfterLast(",").trim()
                continue
            }

            // Ignore other comments/directives
            if (line.startsWith("#")) continue

            // M3U URL line
            if (line.startsWith("http://", ignoreCase = true) ||
                line.startsWith("https://", ignoreCase = true) ||
                line.startsWith("rtsp://", ignoreCase = true)
            ) {
                val name = pendingName
                if (!name.isNullOrBlank()) {
                    result.add(RawEntry(pendingGroup, name, cleanUrl(line)))
                }
                pendingName = null
                continue
            }

            // TXT channel line: "CCTV-1,http://..." (may contain multiple URLs separated by '#')
            val commaIdx = line.indexOf(',')
            if (commaIdx > 0) {
                val name = line.substring(0, commaIdx).trim()
                val rest = line.substring(commaIdx + 1).trim()
                if (rest.startsWith("http://", ignoreCase = true) ||
                    rest.startsWith("https://", ignoreCase = true) ||
                    rest.startsWith("rtsp://", ignoreCase = true)
                ) {
                    rest.split('#').forEach { part ->
                        val u = cleanUrl(part)
                        if (u.startsWith("http", ignoreCase = true) || u.startsWith("rtsp", ignoreCase = true)) {
                            result.add(RawEntry(currentGroup, name, u))
                        }
                    }
                }
            }
        }
        return result
    }

    private val defaultBlockedHosts = setOf(
        "107.150.60.122",
        "198.204.228.26",
        "198.204.240.250",
        "192.151.150.154",
        "104.152.209.49",
        "173.208.234.146",
        "173.208.212.130",
        "69.30.245.50",
        "38.75.136.137",
        "63.141.230.178",
        "74.91.26.218",
        "204.12.221.218",
        "php.jdshipin.com",
        "txmov2.a.kwimgs.com",
        "bp-resource-dfl.bestv.cn",
        "liveplay-srs.voc.com.cn",
        "p2.bdstatic.com",
        "kkk.888.3116598.xyz",
        "zby.130519.xyz",
        "t.061899.xyz",
        "118.193.115.2",
        "183.11.239.36",
        "121.199.48.54",
        "8.138.7.223",
        "120.76.248.139",
        "outlivecloud-cdn.ysp.cctv.cn",
        "bkoutlivecloud-cdn.ysp.cctv.cn",
        "mobilelive-cnc-cdn.ysp.cctv.cn",
        "bklive-dtocnc-cdn.ysp.cctv.cn",
        "hlsliveali-cdn.ysp.cctv.cn",
        "iptv.catvod.com",
        "www.catvod.com",
        "live.264788.xyz",
        "www.yangshipin.cn",
        "sagrad.org",
        "58.56.162.102",
        "27.129.145.110",
        "118.122.144.115",
        "tvbox6.icu"
    )

    // Verified official CN broadcast CDNs, CERNET IPv6 & sustained high-speed carrier servers
    private val trustedCnHosts = listOf(
        "iptv.huuc.edu.cn", "ottrrs.hl.chinamobile.com", "cmsrict.com",
        "hndt.com", "hebtv.com", "cztv.com", "jstv.com", "miguvideo.com",
        "cctvnews.cctv.com", "cctv.com", "iqilu.com", "jxtvcn.com.cn", "jilintv.cn", "cmvideo.cn",
        "58.54.146.106", "222.223.41.27", "183.129.255.66", "49.87.154.246",
        "124.112.188.208", "60.4.28.14",
        // Verified fast domestic servers carrying live cartoon/kids channels
        "124.90.45.52", "112.27.5.218", "120.198.86.186", "58.57.40.22",
        "218.77.84.102", "221.7.175.154", "112.92.129.96", "39.165.39.49",
        "180.165.58.191", "144.123.165.186", "183.250.156.180", "114.241.110.52"
    )

    // China mainland carrier IPv4 ranges (fast direct domestic backbone)
    private val cnDomesticIpRegex = Regex("""^(58|59|60|61|106|110|111|112|113|114|115|116|117|118|119|120|121|122|123|124|125|175|180|182|183|218|219|220|221|222|223|36|39|42|47|49|8)\.""")

    // Overseas pirate ad-injection IPv4 ranges commonly appearing in public IPTV pools
    private val overseasAdIpPrefixRegex = Regex("""^(104\.|107\.|173\.|192\.151\.|198\.204\.|204\.|63\.|69\.|74\.|38\.|23\.|45\.|154\.)""")

    fun buildMergedChannels(
        rawEntries: List<RawEntry>,
        preferIpv6: Boolean,
        extraBlockedHosts: Set<String> = emptySet()
    ): List<Channel> {
        val blockedHosts = defaultBlockedHosts + extraBlockedHosts
        val grouped = LinkedHashMap<String, MutablePair>()

        for (entry in rawEntries) {
            if (!isPlayableUrl(entry.url, blockedHosts)) continue
            val (canonName, canonGroup) = normalizeChannel(entry.name, entry.group) ?: continue

            val bucket = grouped.getOrPut(canonName) {
                MutablePair(canonGroup, LinkedHashSet())
            }
            // Promote group to 央视 or 卫视 if a later entry gives a clearer group
            if (bucket.group == "其他" && canonGroup != "其他") {
                bucket.group = canonGroup
            }
            bucket.urls.add(entry.url)
        }

        val channels = grouped.mapNotNull { (name, pair) ->
            val orderedUrls = orderUrls(pair.urls.toList(), preferIpv6).take(16)
            if (orderedUrls.isEmpty()) null else Channel(name = name, group = pair.group, urls = orderedUrls)
        }

        val cctvList = channels.filter { it.group == "央视" }.sortedWith(
            compareBy<Channel> {
                val idx = cctvOrder.indexOf(it.name)
                if (idx >= 0) idx else 100
            }.thenBy { it.name }
        )

        val satList = channels.filter { it.group == "卫视" }.sortedWith(
            compareBy<Channel> {
                val idx = allowedSatellites.indexOf(it.name)
                if (idx >= 0) idx else 100
            }.thenBy { it.name }
        )

        val cartoonList = channels.filter { it.group == "动画" }.sortedWith(
            compareBy<Channel> {
                val idx = allowedCartoons.indexOf(it.name)
                if (idx >= 0) idx else 100
            }.thenBy { it.name }
        )

        // Curated pure TV lineup: CCTV-1..17 + mainstream Satellite TV + curated Cartoon/Anime channels
        return cctvList + satList + cartoonList
    }

    private fun normalizeChannel(rawName: String, rawGroup: String): Pair<String, String>? {
        val cleaned = rawName
            .replace(Regex("""\[[^\]]*]"""), "")
            .replace(Regex("""\([^)]*\)"""), "")
            .replace(Regex("""（[^）]*）"""), "")
            .replace(Regex("""(?i)\b(1080p|720p|4k|8k|hd|fhd|uhd|hevc|50\s*fps|25\s*fps|ipv6|ipv4|高清|标清|超清|蓝光|流畅|测试|备用)\b"""), "")
            .replace(Regex("""(高清|标清|超清|蓝光|流畅|原画|测试|备用|50FPS|25FPS|HEVC|HD|FHD|UHD)""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""\s+"""), " ")
            .trim()

        if (cleaned.isBlank() || cleaned.length > 28) return null
        val lower = cleaned.lowercase(Locale.ROOT)
        // Strictly drop metadata, foreign channels, minority-language/niche regional feeds, shopping & radio
        if (lower.contains("更新") || lower.contains("公告") || lower.contains("说明") ||
            lower.contains("测速") || lower.contains("about") ||
            excludedChannelKeywords.any { lower.contains(it) }
        ) return null

        // 1. Official CCTV-1..17 & CCTV-5+ only (no CGTN / foreign feeds / CCTV+ promos)
        val cm = cctvRegex.find(cleaned)
        if (cm != null && !cleaned.contains("CCTV+", ignoreCase = true)) {
            val num = cm.groupValues[1].uppercase(Locale.ROOT)
            val key = if (num == "5" && (cleaned.contains("+") || cleaned.contains("赛事"))) "5+" else num
            val canonical = cctvNames[key] ?: return null
            return canonical to "央视"
        }

        // 2. Curated mainstream & drama-heavy Satellite TV (卫视) whitelist
        for (sat in allowedSatellites) {
            val shortKey = sat.removeSuffix("卫视")
            if (cleaned.contains(sat) ||
                (cleaned.contains("卫视") && cleaned.contains(shortKey))
            ) {
                return sat to "卫视"
            }
        }

        // 3. Curated cartoon & anime channels verified live on telecom broadband (isolated in 动画 tab)
        val cartoonCanonical = when {
            cleaned.contains("金鹰卡通") -> "金鹰卡通"
            cleaned.contains("卡酷") -> "卡酷少儿"
            cleaned.contains("嘉佳卡通") -> "嘉佳卡通"
            cleaned.contains("哈哈炫动") || cleaned.contains("炫动卡通") -> "哈哈炫动"
            cleaned.contains("动漫秀场") -> "动漫秀场"
            cleaned.contains("浙江少儿") -> "浙江少儿"
            cleaned.contains("山东少儿") -> "山东少儿"
            cleaned.contains("福建少儿") -> "福建少儿"
            else -> null
        }
        if (cartoonCanonical != null) {
            return cartoonCanonical to "动画"
        }

        // Drop all other foreign, county, niche, or cluttered channels
        return null
    }

    private fun cleanUrl(raw: String): String {
        return raw.substringBefore('$').trim()
    }

    private fun isPlayableUrl(url: String, blockedHosts: Set<String>): Boolean {
        if (url.length < 12) return false
        val lower = url.lowercase(Locale.ROOT)
        if (lower.endsWith(".mp4") && lower.contains("about")) return false
        if (lower.contains("127.0.0.1") || lower.contains("localhost")) return false
        // Filter out audio-only feeds and known static ad/promo video paths
        if (lower.contains("/audio/") || lower.contains("kwimgs.com") || lower.contains("/material/") || lower.contains("baidu.com")) {
            return false
        }
        val host = extractHost(url).lowercase(Locale.ROOT)
        if (host in blockedHosts) return false
        // Block overseas bare-IPv4 pirate/ad-loop servers (e.g. 192.151.x.x/live/cctv1hd.m3u8)
        if (overseasAdIpPrefixRegex.containsMatchIn(host) &&
            (lower.contains("/live/") || lower.contains("/gslb/") || lower.contains("/720p/") || lower.contains("/3m1080p/"))
        ) {
            return false
        }
        return lower.startsWith("http://") || lower.startsWith("https://") || lower.startsWith("rtsp://")
    }

    private fun orderUrls(urls: List<String>, preferIpv6: Boolean): List<String> {
        // Prioritize verified fast domestic CN carrier/broadcast origins first, then domestic IPs, then backups
        val scored = urls.sortedBy { url ->
            val host = extractHost(url).lowercase(Locale.ROOT)
            val isTrustedCn = trustedCnHosts.any { host == it || host.endsWith(".$it") }
            val isDomesticIp = cnDomesticIpRegex.containsMatchIn(host)
            val isIpv6 = url.contains("://[")
            val isHttps = url.startsWith("https://", ignoreCase = true)
            var score = 0
            if (isTrustedCn) {
                score -= 50
            } else if (isDomesticIp) {
                score -= 25
            } else if (preferIpv6) {
                score += if (isIpv6) 0 else 15
            } else {
                score += if (isIpv6) 60 else 10
            }
            if (isHttps) score += 1
            // Prefer 1080P / 4K / HQ URLs over 720P / SD URLs on the same host (e.g. ali-xwl 1080P vs 720P)
            val lowerU = url.lowercase(Locale.ROOT)
            if (lowerU.contains("1080p") || lowerU.contains("4k") || lowerU.contains("-hq") || lowerU.contains("_hq")) {
                score -= 4
            } else if (lowerU.contains("720p") || lowerU.contains("576p") || lowerU.contains("480p") || lowerU.contains("/600/")) {
                score += 4
            }
            score
        }

        val byHost = LinkedHashMap<String, ArrayDeque<String>>()
        for (u in scored) {
            val host = extractHost(u)
            val q = byHost.getOrPut(host) { ArrayDeque() }
            // Keep at most 1 URL per host per channel so failover never stalls retrying the same dead server!
            if (q.isEmpty()) {
                q.addLast(u)
            }
        }
        val diversified = ArrayList<String>(byHost.size)
        for (q in byHost.values) {
            if (q.isNotEmpty()) diversified.add(q.removeFirst())
        }
        return diversified
    }

    fun extractHost(url: String): String {
        return try {
            URI(url).host ?: url.substringAfter("://").substringBefore("/")
        } catch (_: Throwable) {
            url.substringAfter("://").substringBefore("/")
        }
    }

    private class MutablePair(var group: String, val urls: LinkedHashSet<String>)
}
