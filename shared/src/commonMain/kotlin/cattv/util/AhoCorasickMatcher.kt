package cattv.util

/**
 * Single-pass, zero-allocation Aho-Corasick multi-keyword automaton for filtering live danmaku streams.
 * Replaces O(K * N) substring scans + per-message String.lowercase() allocations with a single O(N) pass.
 */
class AhoCorasickMatcher private constructor(
  private val nodes: Array<Node>,
  private val rootAscii: IntArray,
  val isEmpty: Boolean,
) {
  private class Node {
    var keys: CharArray = EMPTY_CHARS
    var children: IntArray = EMPTY_INTS
    var size: Int = 0
    var fail: Int = 0
    var isMatch: Boolean = false

    fun findChild(ch: Char): Int {
      val s = size
      if (s == 0) return -1
      val k = keys
      if (s == 1) return if (k[0] == ch) children[0] else -1
      // Sorted binary search over compact primitive CharArray (tiny cache footprint for CJK + ASCII).
      var low = 0
      var high = s - 1
      while (low <= high) {
        val mid = (low + high) ushr 1
        val midVal = k[mid]
        when {
          midVal < ch -> low = mid + 1
          midVal > ch -> high = mid - 1
          else -> return children[mid]
        }
      }
      return -1
    }

    fun trim() {
      if (size == 0) {
        keys = EMPTY_CHARS
        children = EMPTY_INTS
      } else if (keys.size != size) {
        keys = keys.copyOf(size)
        children = children.copyOf(size)
      }
    }

    fun insertChild(ch: Char, childIndex: Int) {
      var pos = 0
      while (pos < size && keys[pos] < ch) pos += 1
      if (size == keys.size) {
        val nextCap = if (size == 0) 4 else size * 2
        keys = keys.copyOf(nextCap)
        children = children.copyOf(nextCap)
      }
      if (pos < size) {
        keys.copyInto(keys, destinationOffset = pos + 1, startIndex = pos, endIndex = size)
        children.copyInto(children, destinationOffset = pos + 1, startIndex = pos, endIndex = size)
      }
      keys[pos] = ch
      children[pos] = childIndex
      size += 1
    }
  }

  /**
   * Scans [text] case-insensitively in one O(length) pass with zero heap allocations.
   */
  fun containsAnyIgnoreCase(text: CharSequence): Boolean {
    if (isEmpty) return false
    var state = 0
    val tree = nodes
    val ascii = rootAscii
    for (i in 0 until text.length) {
      val ch = text[i].lowercaseChar()
      var next = if (state == 0 && ch.code < 128) ascii[ch.code] else tree[state].findChild(ch)
      while (next < 0 && state != 0) {
        state = tree[state].fail
        next = if (state == 0 && ch.code < 128) ascii[ch.code] else tree[state].findChild(ch)
      }
      if (next >= 0) {
        state = next
        if (tree[state].isMatch) return true
      }
    }
    return false
  }

  companion object {
    private val EMPTY_CHARS = CharArray(0)
    private val EMPTY_INTS = IntArray(0)
    val EMPTY = AhoCorasickMatcher(emptyArray(), EMPTY_INTS, isEmpty = true)

    fun compile(keywords: Collection<String>): AhoCorasickMatcher {
      val cleaned = keywords.asSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .toList()
      if (cleaned.isEmpty()) return EMPTY

      val nodeList = ArrayList<Node>(cleaned.size * 4 + 1)
      nodeList.add(Node()) // root = 0

      for (raw in cleaned) {
        var cur = 0
        for (i in 0 until raw.length) {
          val ch = raw[i].lowercaseChar()
          var child = nodeList[cur].findChild(ch)
          if (child < 0) {
            child = nodeList.size
            nodeList.add(Node())
            nodeList[cur].insertChild(ch, child)
          }
          cur = child
        }
        nodeList[cur].isMatch = true
      }

      // BFS failure links construction
      val queue = IntArray(nodeList.size)
      var head = 0
      var tail = 0
      val root = nodeList[0]
      for (i in 0 until root.size) {
        val child = root.children[i]
        nodeList[child].fail = 0
        queue[tail++] = child
      }

      while (head < tail) {
        val u = queue[head++]
        val uNode = nodeList[u]
        for (i in 0 until uNode.size) {
          val ch = uNode.keys[i]
          val v = uNode.children[i]
          var f = uNode.fail
          var failNext = nodeList[f].findChild(ch)
          while (failNext < 0 && f != 0) {
            f = nodeList[f].fail
            failNext = nodeList[f].findChild(ch)
          }
          val resolvedFail = if (failNext >= 0) failNext else 0
          nodeList[v].fail = resolvedFail
          if (nodeList[resolvedFail].isMatch) {
            nodeList[v].isMatch = true
          }
          queue[tail++] = v
        }
      }

      val asciiRoot = IntArray(128) { -1 }
      for (i in 0 until root.size) {
        val c = root.keys[i].code
        if (c < 128) asciiRoot[c] = root.children[i]
      }
      for (i in 0 until nodeList.size) {
        nodeList[i].trim()
      }

      return AhoCorasickMatcher(
        nodes = nodeList.toTypedArray(),
        rootAscii = asciiRoot,
        isEmpty = false,
      )
    }
  }
}
