package cattv.sync

import cattv.model.Platform
import cattv.model.Streamer
import cattv.repo.BilibiliCate1
import cattv.repo.DouyinCate1
import cattv.repo.DouyuCategories
import cattv.repo.HuyaCate1
import cattv.state.AppState
import cattv.state.SubscribedPartition
import cattv.util.normalizeHttpUrl
import cattv.util.sanitizeRoomIdSegment
import cattv.util.suspendRunCatching
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

@Serializable
private data class DesktopFollowedStreamer(
  val id: String,
  val platform: String,
  val nickname: String? = null,
  val avatarUrl: String? = null,
  val roomTitle: String? = null,
  val currentRoomId: String,
  val liveStatus: String? = null,
)

@Serializable
private data class DesktopCustomCategoryEntry(
  val key: String,
  val platform: String,
  val cate2Name: String,
  val cate1Name: String? = null,
  val cate1Href: String? = null,
  val cate2Href: String? = null,
  val douyuId: String? = null,
)

@Serializable
private data class DesktopFollowFolder(
  val id: String? = null,
  val name: String? = null,
  val streamerIds: List<String> = emptyList(),
)

data class LanSyncImportResult(
  val addedFollowedStreamers: Int,
  val addedSubscribedPartitions: Int,
  val addedDanmuBlockKeywords: Int,
  val skippedPartitions: Int,
)

private val lanSyncJson = Json {
  ignoreUnknownKeys = true
  isLenient = true
}

private val DOUYU_C2_ID_REGEX = Regex("^douyu:c2:(.+)$")
private val HUYA_GID_REGEX = Regex("^huya:(.+)$")
private val BILIBILI_AREA_REGEX = Regex("^bilibili:(\\d+):(\\d+)$")
private val DOUYIN_PART_REGEX = Regex("^douyin:([^:]+):(.+)$")
private val EXPLICIT_PORT_IPV6_REGEX = Regex("^\\w+://\\[[^\\]]+\\]:(\\d+)(/|\\?|$)")
private val EXPLICIT_PORT_HOST_REGEX = Regex("^\\w+://[^/:?#]+:(\\d+)(/|\\?|$)")
private val BRACKETED_IPV6_NO_PORT_REGEX = Regex("^\\[[^\\]]+\\]$")
private val BRACKETED_IPV6_WITH_PORT_REGEX = Regex("^\\[[^\\]]+\\]:\\d+$")

private fun platformFromDesktop(value: String): Platform? {
  return when (value.trim().uppercase()) {
    "DOUYU" -> Platform.Douyu
    "DOUYIN" -> Platform.Douyin
    "HUYA" -> Platform.Huya
    "BILIBILI" -> Platform.Bilibili
    else -> null
  }
}

private fun desktopPlatformFromMobile(value: Platform): String {
  return when (value) {
    Platform.Douyu -> "DOUYU"
    Platform.Douyin -> "DOUYIN"
    Platform.Huya -> "HUYA"
    Platform.Bilibili -> "BILIBILI"
    else -> value.name.uppercase()
  }
}

private fun safeDecodeStringList(raw: String?): List<String> {
  if (raw.isNullOrBlank()) return emptyList()
  return runCatching { lanSyncJson.decodeFromString(ListSerializer(String.serializer()), raw) }.getOrElse { emptyList() }
}

private fun <T> safeDecodeList(raw: String?, serializer: kotlinx.serialization.KSerializer<List<T>>): List<T> {
  if (raw.isNullOrBlank()) return emptyList()
  return runCatching { lanSyncJson.decodeFromString(serializer, raw) }.getOrElse { emptyList() }
}

private fun normalizeStreamerKey(raw: String): Pair<String, String>? {
  val parts = raw.split(":")
  if (parts.size < 2) return null
  val platform = parts[0].trim().uppercase()
  val id = parts[1].trim()
  if (platform.isEmpty() || id.isEmpty()) return null
  return platform to id
}

private fun normalizeCustomCategoryPlatform(raw: String): String? {
  val p = raw.trim().lowercase()
  return if (p == "douyu" || p == "douyin" || p == "huya" || p == "bilibili") p else null
}

private fun extractIdFromKey(platform: String, key: String): String? {
  val prefix = "$platform:"
  if (!key.startsWith(prefix)) return null
  return key.removePrefix(prefix).trim().takeIf { it.isNotEmpty() }
}

private const val MAX_IMPORT_STREAMERS = 500
private const val MAX_IMPORT_PARTITIONS = 200
private const val MAX_IMPORT_KEYWORDS = 40
private const val MAX_FIELD_NAME_LEN = 80
private const val MAX_FIELD_TITLE_LEN = 160
private const val MAX_PARTITION_ID_LEN = 120

private fun sanitizeTextField(raw: String?, maxLen: Int): String =
  raw.orEmpty().replace(Regex("[\\r\\n\\u0000-\\u001F\\u007F]"), " ").trim().take(maxLen)

suspend fun applyIncrementalLanSyncImport(appState: AppState, payload: LanSyncPayload): LanSyncImportResult {
  require(payload.kind == LAN_SYNC_KIND && payload.version == LAN_SYNC_VERSION) {
    "同步数据协议版本不匹配（kind=${payload.kind}, version=${payload.version}）。"
  }
  val entries = payload.entries

  val followedFromKey = safeDecodeList(entries["followedStreamers"], ListSerializer(DesktopFollowedStreamer.serializer()))
  val followFolders = safeDecodeList(entries["followFolders"], ListSerializer(DesktopFollowFolder.serializer()))
  val followListOrderRaw = entries["followListOrder"]

  val incomingFollowed = ArrayList<Streamer>()

  if (followedFromKey.isNotEmpty()) {
    for (s in followedFromKey) {
      if (incomingFollowed.size >= MAX_IMPORT_STREAMERS) break
      val p = platformFromDesktop(s.platform) ?: continue
      val roomId = sanitizeRoomIdSegment(s.currentRoomId.ifBlank { s.id }).take(64)
      if (roomId.isBlank()) continue
      incomingFollowed.add(
        Streamer(
          platform = p,
          roomId = roomId,
          name = sanitizeTextField(s.nickname, MAX_FIELD_NAME_LEN).ifBlank { roomId },
          title = sanitizeTextField(s.roomTitle, MAX_FIELD_TITLE_LEN),
          viewerText = "",
          avatarUrl = normalizeHttpUrl(s.avatarUrl),
          isLive = s.liveStatus?.uppercase() == "LIVE",
        ),
      )
    }
  } else {
    val keysFromFolders = followFolders.asSequence()
      .flatMap { it.streamerIds.asSequence() }
      .mapNotNull { normalizeStreamerKey(it) }
      .toSet()

    val keysFromOrder: Set<Pair<String, String>> = if (!followListOrderRaw.isNullOrBlank()) {
      // Follow list order is complex union type; parse as JsonElement and extract "platform:id" from strings if present.
      runCatching {
        val root = lanSyncJson.parseToJsonElement(followListOrderRaw)
        val out = HashSet<Pair<String, String>>()
        val arr = root as? kotlinx.serialization.json.JsonArray ?: return@runCatching out
        for (item in arr) {
          val obj = item as? kotlinx.serialization.json.JsonObject ?: continue
          val type = obj["type"] as? kotlinx.serialization.json.JsonPrimitive
          if (type?.content != "streamer") continue
          val data = obj["data"] as? kotlinx.serialization.json.JsonObject ?: continue
          val platform = (data["platform"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: continue
          val id = (data["id"] as? kotlinx.serialization.json.JsonPrimitive)?.content ?: continue
          val key = normalizeStreamerKey("${platform.uppercase()}:$id") ?: continue
          out.add(key)
        }
        out
      }.getOrElse { emptySet() }
    } else {
      emptySet()
    }

    for ((platformRaw, rawId) in (keysFromFolders + keysFromOrder)) {
      if (incomingFollowed.size >= MAX_IMPORT_STREAMERS) break
      val p = platformFromDesktop(platformRaw) ?: continue
      val id = sanitizeRoomIdSegment(rawId).take(64)
      if (id.isBlank()) continue
      incomingFollowed.add(
        Streamer(
          platform = p,
          roomId = id,
          name = id,
          title = "",
          viewerText = "",
          avatarUrl = null,
          isLive = true,
        ),
      )
    }
  }

  val addedFollowed = appState.mergeFollowedStreamers(incomingFollowed)

  val incomingKeywords = safeDecodeStringList(entries["danmu_block_keywords"]).take(MAX_IMPORT_KEYWORDS)
  val addedKeywords = appState.mergeDanmuBlockKeywords(incomingKeywords)

  val incomingPartitions = ArrayList<SubscribedPartition>()
  var skippedPartitions = 0

  // Prefer mobile-native payload if present.
  val mobilePartitions = safeDecodeList(
    entries["cattv_subscribed_partitions_v1"],
    ListSerializer(SubscribedPartition.serializer()),
  )
  if (mobilePartitions.isNotEmpty()) {
    for (p in mobilePartitions) {
      if (incomingPartitions.size >= MAX_IMPORT_PARTITIONS) break
      val id = sanitizeTextField(p.id, MAX_PARTITION_ID_LEN)
      val name = sanitizeTextField(p.name, MAX_FIELD_NAME_LEN)
      if (id.isEmpty() || name.isEmpty()) continue
      incomingPartitions.add(p.copy(id = id, name = name))
    }
  } else {
    val remoteCustomCategories = safeDecodeList(
      entries["cattv_custom_categories_v1"],
      ListSerializer(DesktopCustomCategoryEntry.serializer()),
    ).take(MAX_IMPORT_PARTITIONS)
    if (remoteCustomCategories.isNotEmpty()) {
      val mapped = mapDesktopCustomCategoriesToMobile(appState, remoteCustomCategories)
      incomingPartitions.addAll(mapped.mapped.take(MAX_IMPORT_PARTITIONS))
      skippedPartitions += mapped.skipped
    }
  }

  val addedPartitions = appState.mergeSubscribedPartitions(incomingPartitions)

  return LanSyncImportResult(
    addedFollowedStreamers = addedFollowed,
    addedSubscribedPartitions = addedPartitions,
    addedDanmuBlockKeywords = addedKeywords,
    skippedPartitions = skippedPartitions,
  )
}

private data class PartitionMappingResult(
  val mapped: List<SubscribedPartition>,
  val skipped: Int,
)

private suspend fun mapDesktopCustomCategoriesToMobile(
  appState: AppState,
  remote: List<DesktopCustomCategoryEntry>,
): PartitionMappingResult {
  var douyuCategories: DouyuCategories? = null
  var huyaCategories: List<HuyaCate1>? = null
  var bilibiliCategories: List<BilibiliCate1>? = null
  var douyinCategories: List<DouyinCate1>? = null

  val out = ArrayList<SubscribedPartition>()
  var skipped = 0

  for (entry in remote) {
    val p = normalizeCustomCategoryPlatform(entry.platform)
    if (p == null) {
      skipped += 1
      continue
    }
    when (p) {
      "douyu" -> {
        val shortName = (entry.douyuId ?: extractIdFromKey("douyu", entry.key)).orEmpty().trim()
        if (shortName.isEmpty()) {
          skipped += 1
          continue
        }
        if (douyuCategories == null) douyuCategories = suspendRunCatching { appState.repo.fetchDouyuCategories() }.getOrNull()
        val categories = douyuCategories
        if (categories == null) {
          skipped += 1
          continue
        }
        val match = categories.cate1List.asSequence()
          .flatMap { it.cate2List.asSequence() }
          .firstOrNull { it.shortName == shortName }
        if (match == null) {
          skipped += 1
          continue
        }
        out.add(SubscribedPartition(id = "douyu:c2:${match.id}", name = match.name, platform = Platform.Douyu))
      }
      "huya" -> {
        val href = (entry.cate2Href ?: extractIdFromKey("huya", entry.key)).orEmpty().trim()
        if (href.isEmpty()) {
          skipped += 1
          continue
        }
        if (huyaCategories == null) huyaCategories = suspendRunCatching { appState.repo.fetchHuyaCategories() }.getOrNull()
        val categories = huyaCategories
        if (categories == null) {
          skipped += 1
          continue
        }
        val match = categories.asSequence().flatMap { it.cate2List.asSequence() }.firstOrNull { it.href == href }
          ?: categories.asSequence().flatMap { it.cate2List.asSequence() }.firstOrNull { it.gid == href.removePrefix("/g/") }
        if (match == null) {
          skipped += 1
          continue
        }
        out.add(SubscribedPartition(id = "huya:${match.gid}", name = match.name, platform = Platform.Huya))
      }
      "bilibili" -> {
        val href = (entry.cate2Href ?: extractIdFromKey("bilibili", entry.key)).orEmpty().trim()
        if (href.isEmpty()) {
          skipped += 1
          continue
        }
        if (bilibiliCategories == null) bilibiliCategories = suspendRunCatching { appState.repo.fetchBilibiliCategories() }.getOrNull()
        val categories = bilibiliCategories
        if (categories == null) {
          skipped += 1
          continue
        }
        val match = categories.asSequence().flatMap { it.cate2List.asSequence() }.firstOrNull { it.href == href }
        if (match == null) {
          skipped += 1
          continue
        }
        out.add(SubscribedPartition(id = "bilibili:${match.parentAreaId}:${match.areaId}", name = match.name, platform = Platform.Bilibili))
      }
      "douyin" -> {
        val href = (entry.cate2Href ?: extractIdFromKey("douyin", entry.key)).orEmpty().trim()
        if (href.isEmpty()) {
          skipped += 1
          continue
        }
        if (douyinCategories == null) douyinCategories = suspendRunCatching { appState.repo.fetchDouyinCategories() }.getOrNull()
        val categories = douyinCategories
        if (categories == null) {
          skipped += 1
          continue
        }
        val match = categories.asSequence().flatMap { it.cate2List.asSequence() }.firstOrNull { it.href == href }
        if (match == null) {
          skipped += 1
          continue
        }
        out.add(SubscribedPartition(id = "douyin:${match.partitionType}:${match.partition}", name = match.name, platform = Platform.Douyin))
      }
    }
  }

  return PartitionMappingResult(mapped = out, skipped = skipped)
}

@Serializable
private data class ExportedCustomCategoryEntry(
  val key: String,
  val platform: String,
  val cate2Name: String,
  val cate1Name: String? = null,
  val cate1Href: String? = null,
  val cate2Href: String? = null,
  val douyuId: String? = null,
)

@Serializable
private data class ExportedDesktopFollowedStreamer(
  val id: String,
  val platform: String,
  val nickname: String,
  val avatarUrl: String,
  val roomTitle: String? = null,
  val currentRoomId: String,
  val liveStatus: String,
)

suspend fun buildMobileLanSyncPayload(appState: AppState, appVersion: String? = null): LanSyncPayload {
  val followed = appState.followedStreamers.toList().map { s ->
    ExportedDesktopFollowedStreamer(
      id = s.roomId,
      platform = desktopPlatformFromMobile(s.platform),
      nickname = s.name,
      avatarUrl = s.avatarUrl ?: "",
      roomTitle = s.title.ifBlank { null },
      currentRoomId = s.roomId,
      liveStatus = if (s.isLive) "LIVE" else "OFFLINE",
    )
  }

  val keywords = appState.danmuBlockKeywords.toList()

  val entries = linkedMapOf<String, String>()
  entries["followedStreamers"] = lanSyncJson.encodeToString(ListSerializer(ExportedDesktopFollowedStreamer.serializer()), followed)
  entries["danmu_block_keywords"] = lanSyncJson.encodeToString(ListSerializer(String.serializer()), keywords)
  entries["cattv_subscribed_partitions_v1"] = lanSyncJson.encodeToString(
    ListSerializer(SubscribedPartition.serializer()),
    appState.subscribedPartitions.toList(),
  )

  val customCategories = exportMobilePartitionsAsDesktopCustomCategories(appState)
  if (customCategories.isNotEmpty()) {
    entries["cattv_custom_categories_v1"] = lanSyncJson.encodeToString(
      ListSerializer(ExportedCustomCategoryEntry.serializer()),
      customCategories,
    )
  }

  return LanSyncPayload(
    kind = LAN_SYNC_KIND,
    version = LAN_SYNC_VERSION,
    exportedAt = currentIsoTimestamp(),
    source = LanSyncSource(client = "mobile", appVersion = appVersion),
    entries = entries,
  )
}

private suspend fun exportMobilePartitionsAsDesktopCustomCategories(appState: AppState): List<ExportedCustomCategoryEntry> {
  val partitions = appState.subscribedPartitions.toList()
  if (partitions.isEmpty()) return emptyList()

  var douyuCategories: DouyuCategories? = null
  var huyaCategories: List<HuyaCate1>? = null
  var bilibiliCategories: List<BilibiliCate1>? = null
  var douyinCategories: List<DouyinCate1>? = null

  val out = ArrayList<ExportedCustomCategoryEntry>()

  for (p in partitions) {
    when (p.platform) {
      Platform.Douyu -> {
        val cate2Id = DOUYU_C2_ID_REGEX.matchEntire(p.id)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        if (cate2Id.isEmpty()) continue
        if (douyuCategories == null) douyuCategories = suspendRunCatching { appState.repo.fetchDouyuCategories() }.getOrNull()
        val categories = douyuCategories ?: continue
        val match = categories.cate1List.asSequence()
          .flatMap { it.cate2List.asSequence() }
          .firstOrNull { it.id == cate2Id }
          ?: continue
        val shortName = match.shortName
        if (shortName.isBlank()) continue
        out.add(
          ExportedCustomCategoryEntry(
            key = "douyu:$shortName",
            platform = "douyu",
            cate2Name = match.name,
            douyuId = shortName,
          ),
        )
      }
      Platform.Huya -> {
        val gid = HUYA_GID_REGEX.matchEntire(p.id)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        if (gid.isEmpty()) continue
        if (huyaCategories == null) huyaCategories = suspendRunCatching { appState.repo.fetchHuyaCategories() }.getOrNull()
        val categories = huyaCategories ?: continue
        val match = categories.asSequence().flatMap { it.cate2List.asSequence() }.firstOrNull { it.gid == gid } ?: continue
        val href = match.href ?: continue
        val cate1 = categories.firstOrNull { c1 -> c1.cate2List.any { it.gid == gid } }
        out.add(
          ExportedCustomCategoryEntry(
            key = "huya:$href",
            platform = "huya",
            cate2Name = match.name,
            cate1Name = cate1?.name,
            cate1Href = cate1?.href,
            cate2Href = href,
          ),
        )
      }
      Platform.Bilibili -> {
        val m = BILIBILI_AREA_REGEX.matchEntire(p.id) ?: continue
        val parentAreaId = m.groupValues[1].toIntOrNull() ?: continue
        val areaId = m.groupValues[2].toIntOrNull() ?: continue
        if (bilibiliCategories == null) bilibiliCategories = suspendRunCatching { appState.repo.fetchBilibiliCategories() }.getOrNull()
        val categories = bilibiliCategories ?: continue
        val match = categories.asSequence()
          .flatMap { it.cate2List.asSequence() }
          .firstOrNull { it.parentAreaId == parentAreaId && it.areaId == areaId }
          ?: continue
        val href = match.href ?: continue
        val cate1 = categories.firstOrNull { it.parentAreaId == parentAreaId }
        out.add(
          ExportedCustomCategoryEntry(
            key = "bilibili:$href",
            platform = "bilibili",
            cate2Name = match.name,
            cate1Name = cate1?.name,
            cate1Href = cate1?.href,
            cate2Href = href,
          ),
        )
      }
      Platform.Douyin -> {
        val m = DOUYIN_PART_REGEX.matchEntire(p.id) ?: continue
        val partitionType = m.groupValues[1]
        val partition = m.groupValues[2]
        if (douyinCategories == null) douyinCategories = suspendRunCatching { appState.repo.fetchDouyinCategories() }.getOrNull()
        val categories = douyinCategories ?: continue
        val match = categories.asSequence()
          .flatMap { it.cate2List.asSequence() }
          .firstOrNull { it.partitionType == partitionType && it.partition == partition }
          ?: continue
        val href = match.href ?: continue
        val cate1 = categories.firstOrNull { c1 -> c1.cate2List.any { it.partitionType == partitionType && it.partition == partition } }
        out.add(
          ExportedCustomCategoryEntry(
            key = "douyin:$href",
            platform = "douyin",
            cate2Name = match.name,
            cate1Name = cate1?.name,
            cate1Href = cate1?.href,
            cate2Href = href,
          ),
        )
      }
      else -> Unit
    }
  }

  // Dedupe by key and preserve order.
  val seen = HashSet<String>()
  val deduped = ArrayList<ExportedCustomCategoryEntry>()
  for (e in out) {
    if (!seen.add(e.key)) continue
    deduped.add(e)
  }
  return deduped
}

internal fun isLanPrivateIpLiteral(rawHost: String, allowLinkLocalIpv4: Boolean = false): Boolean {
  var cleaned = rawHost.trim().removePrefix("/")
  if (cleaned.startsWith("[")) {
    val close = cleaned.indexOf(']')
    if (close > 1) cleaned = cleaned.substring(1, close)
  }
  cleaned = cleaned.substringBefore('%').lowercase()
  if (cleaned.isEmpty()) return false

  if (':' !in cleaned) {
    val v4 = parseLanIpv4Bytes(cleaned) ?: return false
    return isLanPrivateIpv4Bytes(v4, allowLinkLocalIpv4 = allowLinkLocalIpv4)
  }

  val v6 = parseLanIpv6Bytes(cleaned) ?: return false
  // Explicitly reject loopback ::1 and unspecified ::
  var allZeroPrefix15 = true
  for (i in 0 until 15) {
    if (v6[i].toInt() != 0) {
      allZeroPrefix15 = false
      break
    }
  }
  if (allZeroPrefix15 && (v6[15].toInt() == 0 || v6[15].toInt() == 1)) return false

  // IPv4-mapped ::ffff:a.b.c.d
  var isV4Mapped = true
  for (i in 0 until 10) {
    if (v6[i].toInt() != 0) {
      isV4Mapped = false
      break
    }
  }
  if (isV4Mapped && (v6[10].toInt() and 0xFF) == 0xFF && (v6[11].toInt() and 0xFF) == 0xFF) {
    val mapped = byteArrayOf(v6[12], v6[13], v6[14], v6[15])
    return isLanPrivateIpv4Bytes(mapped, allowLinkLocalIpv4 = allowLinkLocalIpv4)
  }

  val b0 = v6[0].toInt() and 0xFF
  val b1 = v6[1].toInt() and 0xFF
  val isLinkLocal = b0 == 0xFE && (b1 and 0xC0) == 0x80 // fe80::/10
  val isSiteLocal = b0 == 0xFE && (b1 and 0xC0) == 0xC0 // fec0::/10
  val isUla = (b0 and 0xFE) == 0xFC // fc00::/7
  return isLinkLocal || isSiteLocal || isUla
}

private fun parseLanIpv4Bytes(literal: String): ByteArray? {
  val parts = literal.split('.')
  if (parts.size != 4) return null
  val out = ByteArray(4)
  for (i in 0 until 4) {
    val p = parts[i]
    if (p.isEmpty() || p.length > 3 || !p.all { it.isDigit() }) return null
    val v = p.toIntOrNull() ?: return null
    if (v !in 0..255) return null
    out[i] = v.toByte()
  }
  return out
}

private fun isLanPrivateIpv4Bytes(bytes: ByteArray, allowLinkLocalIpv4: Boolean): Boolean {
  val b0 = bytes[0].toInt() and 0xFF
  val b1 = bytes[1].toInt() and 0xFF
  // Reject 127.0.0.0/8 loopback and 0.0.0.0/8
  if (b0 == 127 || b0 == 0) return false
  if (b0 == 10) return true // 10.0.0.0/8
  if (b0 == 172 && b1 in 16..31) return true // 172.16.0.0/12
  if (b0 == 192 && b1 == 168) return true // 192.168.0.0/16
  if (allowLinkLocalIpv4 && b0 == 169 && b1 == 254) return true
  return false
}

private fun parseLanIpv6Bytes(literal: String): ByteArray? {
  var working = literal
  var embeddedV4: ByteArray? = null
  if ('.' in working) {
    val lastColon = working.lastIndexOf(':')
    if (lastColon < 0) return null
    embeddedV4 = parseLanIpv4Bytes(working.substring(lastColon + 1)) ?: return null
    working = working.substring(0, lastColon) + ":0:0"
  }

  val doubleColonIdx = working.indexOf("::")
  if (doubleColonIdx != -1 && working.indexOf("::", doubleColonIdx + 2) != -1) return null

  val leftGroups = if (doubleColonIdx == -1) {
    working.split(':')
  } else {
    val leftPart = working.substring(0, doubleColonIdx)
    if (leftPart.isEmpty()) emptyList() else leftPart.split(':')
  }
  val rightGroups = if (doubleColonIdx == -1) {
    emptyList()
  } else {
    val rightPart = working.substring(doubleColonIdx + 2)
    if (rightPart.isEmpty()) emptyList() else rightPart.split(':')
  }

  val missing = 8 - (leftGroups.size + rightGroups.size)
  if (doubleColonIdx == -1 && missing != 0) return null
  if (doubleColonIdx != -1 && missing < 1) return null

  val groups = IntArray(8)
  var idx = 0
  for (g in leftGroups) {
    if (g.isEmpty() || g.length > 4) return null
    val v = g.toIntOrNull(16) ?: return null
    if (v !in 0..0xFFFF) return null
    groups[idx++] = v
  }
  idx += missing
  for (g in rightGroups) {
    if (g.isEmpty() || g.length > 4) return null
    val v = g.toIntOrNull(16) ?: return null
    if (v !in 0..0xFFFF) return null
    groups[idx++] = v
  }

  val out = ByteArray(16)
  for (i in 0 until 8) {
    out[i * 2] = ((groups[i] ushr 8) and 0xFF).toByte()
    out[i * 2 + 1] = (groups[i] and 0xFF).toByte()
  }
  if (embeddedV4 != null) {
    embeddedV4.copyInto(out, destinationOffset = 12)
  }
  return out
}

fun normalizeImportTarget(input: String, fallbackToken: String = LAN_SYNC_DEFAULT_TOKEN): Pair<String, String> {
  val raw = input.trim()
  require(raw.isNotEmpty()) { "请输入共享端局域网 IP 或二维码地址。" }

  fun hasExplicitPort(value: String): Boolean {
    return EXPLICIT_PORT_IPV6_REGEX.containsMatchIn(value) ||
      EXPLICIT_PORT_HOST_REGEX.containsMatchIn(value)
  }

  val normalizedUrlText = when {
    raw.contains("://") -> raw
    raw.contains("/") || raw.contains("?") -> {
      val splitIdx = raw.indexOfFirst { it == '/' || it == '?' }
      val hostPart = raw.substring(0, splitIdx)
      val rest = raw.substring(splitIdx)
      val normalizedHost = if (hostPart.count { it == ':' } > 1 && !hostPart.startsWith("[")) {
        "[$hostPart]"
      } else {
        hostPart
      }
      "http://$normalizedHost$rest"
    }
    BRACKETED_IPV6_WITH_PORT_REGEX.matches(raw) -> "http://$raw"
    BRACKETED_IPV6_NO_PORT_REGEX.matches(raw) -> "http://$raw:$LAN_SYNC_FIXED_PORT"
    raw.count { it == ':' } > 1 && !raw.startsWith("[") -> "http://[$raw]:$LAN_SYNC_FIXED_PORT"
    raw.contains(":") -> "http://$raw"
    else -> "http://$raw:$LAN_SYNC_FIXED_PORT"
  }

  val url = runCatching { io.ktor.http.Url(normalizedUrlText) }
    .getOrElse { throw IllegalArgumentException("同步地址格式无效。") }

  val scheme = url.protocol.name.lowercase()
  require(scheme == "http" || scheme == "https") {
    "仅支持局域网 HTTP/HTTPS 同步地址。"
  }

  val rawHost = url.host.trim()
  // Reject public IPs, DNS hostnames, loopback (127.0.0.0/8, ::1), and 169.254.x.x metadata ranges to prevent SSRF.
  require(isLanPrivateIpLiteral(rawHost, allowLinkLocalIpv4 = false)) {
    "出于安全限制，仅允许连接同一局域网内的私网 IP 地址（如 192.168.x.x / 10.x.x.x）。"
  }

  val explicitPort = hasExplicitPort(normalizedUrlText)
  val port = if (explicitPort) url.port else LAN_SYNC_FIXED_PORT
  require(port in 1..65535) { "端口号无效（需在 1-65535 之间）。" }

  val token = url.parameters["token"]?.trim()?.takeIf { it.isNotEmpty() } ?: fallbackToken
  val formattedHost = if (rawHost.contains(":") && !rawHost.startsWith("[")) "[$rawHost]" else rawHost
  val baseUrl = "$scheme://$formattedHost:$port"
  return baseUrl to token
}
