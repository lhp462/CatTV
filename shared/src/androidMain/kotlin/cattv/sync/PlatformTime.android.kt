package cattv.sync

import java.time.Instant

actual fun currentIsoTimestamp(): String = Instant.now().toString()

actual fun currentEpochMillis(): Long = System.currentTimeMillis()


