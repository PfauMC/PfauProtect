package io.pfaumc.pfauprotect.storage

import io.pfaumc.pfauprotect.model.Cause
import org.rocksdb.ColumnFamilyHandle
import org.rocksdb.RocksDB
import org.rocksdb.WriteOptions
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read

// The causes `by_broken` files: a player's own break, here or in CoreProtect.
private val BROKEN_CAUSES = setOf(Cause.BLK_PLAYER_BREAK, Cause.BLK_CP_BREAK)

// How many entries one read of rows steps over, the other players' among them when it names some.
private const val BROKEN_STEPS = 1_000_000

/** Whether a lookup asking for these causes reads nothing `by_broken` leaves out. */
fun brokenOnly(causes: Set<Cause>): Boolean = causes.isNotEmpty() && causes.all { it in BROKEN_CAUSES }

/**
 * `by_broken` of one world's base: every block a player broke, again, under the state it was. Laid out as `by_actor`
 * with the state's number where the player's is, and the player's number as the value, so "who mined diamond ore"
 * is not a walk of every player's history. Read under the base's lock; a closed base answers nothing.
 */
class BrokenBlocks internal constructor(
    private val db: RocksDB,
    private val cf: ColumnFamilyHandle,
    // The base's block rows, which the entries lead to.
    private val rows: ColumnFamilyHandle,
    private val registries: Registries,
    private val lock: ReentrantReadWriteLock,
    private val open: () -> Boolean,
) {
    /** Every state of the blocks [names], with their namespace, that has a number yet. */
    fun statesOf(names: Collection<String>): List<Int> {
        val wanted = names.toSet()
        return registries.idsWhere(RegistryNamespace.BLOCK_STATE) { it.substringBefore('[') in wanted }
    }

    /** Files [row] under [key] through [put] when a player broke it; any other row files nothing. */
    internal fun file(row: BlockRow, key: ByteArray, put: (ColumnFamilyHandle, ByteArray, ByteArray) -> Unit) {
        val actor = row.actor ?: return
        if (row.cause !in BROKEN_CAUSES) return
        val player = ByteWriter(ACTOR_NO_SIZE).intBE(registries.id(RegistryNamespace.PLAYER, actor)).toByteArray()
        put(cf, actorKey(row.stateBefore, key), player)
    }

    /**
     * Files every break of a base written before `by_broken`, once, on its first open and before the schema says it
     * has the index: a crash halfway leaves the old stamp, and the next open writes the same keys over themselves.
     */
    internal fun rebuild(dir: Path, options: WriteOptions) {
        LOGGER.info("building the index of broken blocks of ${dir.fileName}; this runs once")
        ChunkedBatch(db, options).use { batch ->
            db.forEachRow(rows) { key, value ->
                if (key.size == BlockCodec.KEY_SIZE) rowOf(key, value)?.let { file(it, key, batch::put) }
            }
            batch.flush()
        }
    }

    private fun rowOf(key: ByteArray, value: ByteArray): BlockRow? = BlockCodec.decodeOrNull(key, value, registries)

    /** Deletes through [batch] the entries older than [cutoff] whose row a purge has taken. */
    internal fun prune(batch: ChunkedBatch, cutoff: Long, gone: (ByteArray) -> Boolean) = db.forEachRow(cf) { key, _ ->
        if (key.size == ACTOR_KEY_SIZE && timeAt(key, ACTOR_NO_SIZE) < cutoff && gone(rowKeyOf(key))) batch.delete(cf, key)
    }

    /**
     * The breaks of [states] in [window], newest first, each row read by the key its entry holds. Only [actors]' when
     * any are named, told by the entry's value before the row is read. Each state is walked on its own until `wanted`
     * rows were kept; merged, the answer ends at the newest row where one of them stopped, as below it that state's
     * older rows were not read. The lock is taken a state at a time, as [each] takes it.
     */
    fun rows(states: List<Int>, actors: Set<UUID>, window: LongRange, wanted: Int, keep: (BlockRow) -> Boolean): ActorRows {
        val numbers = actors.mapNotNullTo(HashSet()) { registries.lookupUuid(RegistryNamespace.PLAYER, it) }
        // A player the base never numbered broke nothing in it.
        if (actors.isNotEmpty() && numbers.isEmpty()) return ActorRows(emptyList(), emptyList(), true)
        val read = Read(wanted, numbers, keep)
        // Not `all`: a base that closed stops the walk of every state after it.
        var whole = true
        for (state in states) whole = whole && readState(state, window, read)
        val merged = read.found.filter { it.timestamp >= read.horizon }
            .sortedWith(compareByDescending<BlockRow> { it.timestamp }.thenByDescending { it.eventId }.thenByDescending { it.ordinal })
        val cut = read.horizon != Long.MIN_VALUE || merged.size > wanted
        return ActorRows(merged.take(wanted), emptyList(), whole && !read.steps.ranOut, cut = cut)
    }

    // What one read of rows gathers across its states: the rows kept, and the newest row where a state stopped short.
    private class Read(val wanted: Int, val numbers: Set<Int>, val keep: (BlockRow) -> Boolean) {
        val steps = Steps(BROKEN_STEPS)
        val found = ArrayList<BlockRow>()
        var horizon = Long.MIN_VALUE

        // The entry's value names the player, so another player's break is passed over unread.
        fun theirs(value: ByteArray) = numbers.isEmpty() || ByteReader(value).intBE() in numbers
    }

    // One state's walk under the lock, newest first, until [read] has its rows of it. False when the base is closed.
    private fun readState(state: Int, window: LongRange, read: Read): Boolean = lock.read {
        if (!open()) return false
        var kept = 0
        walk(state, window, reverse = true) { key, value ->
            when {
                kept >= read.wanted -> {
                    read.horizon = maxOf(read.horizon, read.found.last().timestamp)
                    false
                }
                !read.steps.take() -> false
                !read.theirs(value) -> true
                else -> {
                    val row = rowKeyOf(key)
                    db.get(rows, row)?.let { rowOf(row, it) }?.takeIf(read.keep)?.let {
                        read.found += it
                        kept++
                    }
                    true
                }
            }
        }
        true
    }

    /**
     * Who broke [states] where in [window], from the entries alone, no row read: `each` is given the state, the player
     * and the position. False when `steps` ran out first.
     */
    // The lock is taken a state at a time, so a long walk does not hold a closing base up from one state to the next.
    fun each(states: Collection<Int>, window: LongRange, steps: Steps, each: (Int, UUID?, Int, Int, Int) -> Unit): Boolean {
        for (state in states) {
            val read = lock.read {
                open().also { open ->
                    if (open) {
                        walk(state, window, reverse = false) { key, value ->
                            if (!steps.take()) return@walk false
                            val (x, y, z) = Zcode.decode(key, ACTOR_KEY_SIZE - Zcode.SIZE)
                            each(state, registries.uuid(RegistryNamespace.PLAYER, ByteReader(value).intBE()), x, y, z)
                            true
                        }
                    }
                }
            }
            if (!read || steps.ranOut) return false
        }
        return true
    }

    // One state's entries in the window, from the end [reverse] names, until [action] says stop.
    private inline fun walk(state: Int, window: LongRange, reverse: Boolean, crossinline action: (ByteArray, ByteArray) -> Boolean) {
        val prefix = actorPrefix(state)
        val edge = ByteWriter(prefix.size + Long.SIZE_BYTES).bytes(prefix).longBE(if (reverse) window.last else window.first).toByteArray()
        db.forEachUnder(cf, prefix, reverse, from = if (reverse) lastUnder(edge) else edge) { key, value ->
            key.size == ACTOR_KEY_SIZE && timeAt(key, prefix.size) in window && action(key, value)
        }
    }
}
