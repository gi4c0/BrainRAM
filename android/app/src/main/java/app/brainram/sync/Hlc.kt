package app.brainram.sync

/**
 * Hybrid logical clock in the server's wire format: `{wall_ms:015}-{counter:05}-{node}`.
 * Strings compare in time order, so LWW is a plain string comparison; ties break by node.
 *
 * Local writes are stamped with [LOCAL_NODE]; the pusher swaps in the signed-in
 * device id (the server requires node == device id), so data captured before the
 * first login syncs unchanged.
 */
class HlcClock(
    private val now: () -> Long = System::currentTimeMillis,
    private var lastWall: Long = 0,
    private var counter: Int = 0,
    /** Called with the new high-water mark so stamps never go backwards across restarts. */
    private val persist: (wall: Long, counter: Int) -> Unit = { _, _ -> },
) {
    @Synchronized
    fun tick(): String {
        val wall = now()
        if (wall > lastWall) {
            lastWall = wall
            counter = 0
        } else {
            counter++
        }
        persist(lastWall, counter)
        return format(lastWall, counter, LOCAL_NODE)
    }

    /** Moves the clock past a remote stamp so later local writes win over it. */
    @Synchronized
    fun observe(hlc: String) {
        val wall = wallOf(hlc) ?: return
        val c = counterOf(hlc) ?: return
        if (wall > lastWall || (wall == lastWall && c > counter)) {
            lastWall = wall
            counter = c
            persist(lastWall, counter)
        }
    }

    companion object {
        const val LOCAL_NODE = "00000000-0000-0000-0000-00000000ffff"

        fun format(wall: Long, counter: Int, node: String) =
            String.format(java.util.Locale.ROOT, "%015d-%05d-%s", wall, counter, node)

        fun wallOf(hlc: String): Long? = hlc.substringBefore('-').toLongOrNull()
        fun counterOf(hlc: String): Int? = hlc.split('-').getOrNull(1)?.toIntOrNull()

        /** The same stamp with another node, for pushing under this device's id. */
        fun withNode(hlc: String, node: String): String = hlc.substring(0, 22) + node
    }
}
