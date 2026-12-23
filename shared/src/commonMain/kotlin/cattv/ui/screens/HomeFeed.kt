package cattv.ui.screens

import cattv.model.Platform
import cattv.model.Streamer

internal class HomeFeed(
  rooms: List<Streamer>,
  pins: List<String>,
  recent: List<Streamer>,
  val filter: String,
  key: (Streamer) -> String,
) {
  val total = mutableMapOf<Platform, Int>()
  val liveCounts = mutableMapOf<Platform, Int>()
  val live = ArrayList<Streamer>()
  private val offline = ArrayList<Streamer>()
  val showingRecent = filter == "recent"
  val pinned: List<Streamer>
  val visibleLive = ArrayList<Streamer>()
  val visibleOffline = ArrayList<Streamer>()
  val gridByKey = HashMap<String, Streamer>()
  val playlist by lazy { pinned.filter { it.isLive } + visibleLive }
  val sorted by lazy { live + offline }

  init {
    val pinnedKeys = pins.toHashSet()
    val pinnedRooms = HashMap<String, Streamer>()
    for (room in rooms) {
      val platform = room.platform
      total[platform] = (total[platform] ?: 0) + 1
      if (room.isLive) {
        live += room
        liveCounts[platform] = (liveCounts[platform] ?: 0) + 1
      } else offline += room
      if (filter != "all" && filter != platform.name && !(filter == "live" && room.isLive)) continue
      val id = key(room)
      if (id in pinnedKeys) pinnedRooms[id] = room else {
        gridByKey[id] = room
        if (room.isLive) visibleLive += room else visibleOffline += room
      }
    }
    pinned = pins.mapNotNull { pinnedRooms[it] }.sortedByDescending { it.isLive }
    if (showingRecent) {
      val followed = rooms.associateBy(key)
      for (room in recent) visibleLive += followed[key(room)] ?: room.copy(isLive = false, viewerText = "")
    }
  }
}
