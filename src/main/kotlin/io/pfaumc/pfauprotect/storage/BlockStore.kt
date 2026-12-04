package io.pfaumc.pfauprotect.storage
import io.pfaumc.pfauprotect.Settings
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Confidence
import io.pfaumc.pfauprotect.model.EntityKind
import org.rocksdb.BloomFilter
import org.rocksdb.ColumnFamilyDescriptor
import org.rocksdb.ColumnFamilyHandle
import org.rocksdb.ReadOptions
import org.rocksdb.RocksDB
import org.rocksdb.RocksIterator
import org.rocksdb.WriteBatch
import org.rocksdb.WriteOptions
import java.nio.file.Files
import java.nio.file.Path
import java.util.Arrays
import java.util.PriorityQueue
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.locks.ReentrantReadWriteLock
import java.util.logging.Level
import kotlin.concurrent.read
import kotlin.concurrent.write

// What a world's base takes in one submission: changes to blocks, and to the entities standing among them.
sealed interface WorldChange {
    val x: Int
    val y: Int
    val z: Int
    val cause: Cause
    val actor: UUID?
}

/**
 * What became of one entity, filed at the block position it stood in. `before` and `after` are its
 * whole NBT, kept byte for byte in the shared payload table; `drops` the item entities that fell out of it.
 */
data class EntityChange(
    override val x: Int,
    override val y: Int,
    override val z: Int,
    val kind: EntityKind,
    override val cause: Cause,
    val type: String,
    val uuid: UUID,
    val timestamp: Long = System.currentTimeMillis(),
    val confidence: Confidence = Confidence.FACT,
    override val actor: UUID? = null,
    val before: ByteArray? = null,
    val after: ByteArray? = null,
    val drops: List<UUID> = emptyList(),
    // What killed it, by damage type, and the entity that dealt the blow when that was not the actor:
    // a dog, an arrow. Null for a removal that was no death.
    val death: String? = null,
    val via: String? = null,
) : WorldChange

// Both sides are nullable so that a capture which only learned one of them says so and is refused,
// rather than filing air for the side it never saw.
data class BlockChange(
    override val x: Int,
    override val y: Int,
    override val z: Int,
    val before: String?,
    val after: String?,
    override val cause: Cause,
    val timestamp: Long = System.currentTimeMillis(),
    val confidence: Confidence = Confidence.FACT,
    val alongside: Boolean = false,
    override val actor: UUID? = null,
    val payloadBefore: ByteArray? = null,
    val payloadAfter: ByteArray? = null,
) : WorldChange

// What stands at a position, with `row` null where the position has no history at all. `torn` marks
// an answer nothing may be concluded from: the newest row of the position did not decode, so the row
// behind it names a state that has since been replaced, and a closed base answers the same way rather
// than as a position nothing ever happened to.
data class BlockStanding(val row: BlockRow?, val torn: Boolean)

// What a rollback reads: every row of the window, how many rows the walk could not read, and whether
// it ran out of budget first. A rollback that went ahead over less than all of it would put back part
// of a place and report it done.
data class Window<T>(val rows: List<T>, val unreadable: Int, val complete: Boolean, val walked: Int)

data class ActorTouches(val positions: Set<List<Int>>, val complete: Boolean)

// `cut`: the read stopped at the rows it wanted, so older ones may be left behind it.
data class ActorRows(
    val blocks: List<BlockRow>,
    val entities: List<EntityRow>,
    val complete: Boolean,
    val unreadable: Int = 0,
    val cut: Boolean = false,
)

// Raised by a change to the key layout or to the set of column families. The record version in the
// value covers neither: without the bump an older database opens and every key is parsed as something it
// never was. A version 1 base gets its by-actor index built from its rows on first open; a version 2 base
// simply has no entity rows yet. Anything before 4 gets its chunk-time index built the same way, and
// anything before 5 gets its deaths filed under their victims, and anything before 6 its breaks under the block.
private const val BLOCK_SCHEMA_VERSION = 6L
private const val WITHOUT_BROKEN = 5L
private const val WITHOUT_VICTIMS = 4L
private const val INDEXED_FROM = 1L

// The tag of a chunk-time entry: which family its row is in.
private const val BLOCK_PLANE = 0
private const val ENTITY_PLANE = 1

// The registry number in front of an index key: a player's in `by_actor`, a block state's in `by_broken`.
internal const val ACTOR_NO_SIZE = 4
internal const val ACTOR_KEY_SIZE = ACTOR_NO_SIZE + BlockCodec.KEY_SIZE

// The largest box read position by position, radius 2 and below: each position holds a walk open in each plane
// for the whole read, and a quiet box pays a seek for every empty one.
private const val POSITION_READ_MAX = 125L

private val ROWS_CF = "rows".toByteArray()
private val BLOCK_META_CF = "meta".toByteArray()
private val BY_ACTOR_CF = "by_actor".toByteArray()
private val ENTITIES_CF = "entities".toByteArray()
private val BY_CHUNK_CF = "by_chunk".toByteArray()
private val BY_BROKEN_CF = "by_broken".toByteArray()

private val META_SCHEMA_KEY = "schema".toByteArray()
private val META_EVENT_ID = "event_id".toByteArray()
private val META_LAST_TS = "last_ts".toByteArray()

// One world's block history. The world number is not in the key because the database is the world,
// which is what makes deleting a world a matter of deleting a directory: registry numbers are never
// reused, so rows of a world that is gone could otherwise only be got rid of by a range delete.
//
// The state numbers, the player numbers and the interned payloads all live in `shared`, and each is
// made durable there before the row that names it, for the reason given at `RocksItemLog.syncWriteOptions`.
class BlockLog(
    dir: Path,
    private val shared: RocksItemLog,
    // Shown every list of block changes the log accepts, on the thread that submitted it.
    private val watch: (List<BlockChange>) -> Unit,
    // Asked of every change before it is accepted: false drops it, as another plugin may ask.
    private val keeps: (WorldChange) -> Boolean,
) : AutoCloseable {
    // Before the options that take them, and given back once those are freed.
    init {
        shared.borrowShared()
    }

    // The ledger's cache and memtable budget, so a world loaded is not another bound of its own.
    private val dbOptions = openingOptions(shared.writeBuffers)
    private val bloom = BloomFilter(BLOOM_BITS_PER_KEY)
    private val filteredTable = tableIn(shared.blockCache, bloom)

    private val rowsOptions = compressed()
        .setTableFormatConfig(filteredTable)
        // A chunk is the first CHUNK_PREFIX_SIZE bytes of every row key, so this is what lets a walk
        // of one chunk skip the files that hold none of it, and a walk of one position is a longer
        // prefix under the same extractor. No memtable prefix bloom: see MEMTABLE_BYTES.
        .useFixedLengthPrefixExtractor(Zcode.CHUNK_PREFIX_SIZE)

    // Two counters and a schema stamp, read by key and never walked.
    private val metaOptions = compressed()
        .setTableFormatConfig(filteredTable)
        .setWriteBufferSize(COLD_WRITE_BUFFER_BYTES)

    // Walked by actor and time, never asked for one key.
    private val byActorOptions = compressed().setTableFormatConfig(tableIn(shared.blockCache))

    private val writeOptions = WriteOptions()
    private val cfHandles = ArrayList<ColumnFamilyHandle>()
    private val db: RocksDB
    private val rowsCf: ColumnFamilyHandle
    private val metaCf: ColumnFamilyHandle

    // Every row that names an actor, again, under the actor: the player number, the time, the event, the
    // ordinal and the position as the key, nothing as the value. The ordinal is counted per position, so
    // the position has to be in the key or two positions of one event would share it. A block row has no
    // ends to file it under, so without this "everything this player did" is a walk of the whole world.
    private val byActorCf: ColumnFamilyHandle

    // Every row of either plane again, by chunk and time: see [ChunkTime].
    private val byChunkCf: ColumnFamilyHandle

    // What became of the entities of this world, keyed as the block rows are.
    private val entitiesCf: ColumnFamilyHandle

    // Every block a player broke, again, under the state it was.
    val broken: BrokenBlocks

    private val queue = LinkedBlockingQueue<List<WorldChange>>()
    private val progress = WriterProgress("block", "changes", queue, BLOCK_BACKLOG_LIMIT) { it.size }

    val backlog: Long get() = progress.backlog
    val failing: Boolean get() = progress.failure != null

    /** How many rows each family holds, as RocksDB estimates it without reading them. */
    fun estimatedRows(): Map<String, Long> = dbLock.read {
        if (closed) return emptyMap()
        mapOf("rows" to rowsCf, "entities" to entitiesCf, "by_actor" to byActorCf)
            .mapValues { (_, cf) -> db.getLongProperty(cf, ESTIMATED_KEYS) }
    }

    fun compactionDebt(): Long = dbLock.read { if (closed) 0 else db.compactionDebt(cfHandles) }

    @Volatile
    private var running = true

    @Volatile
    private var closed = false

    private val dbLock = ReentrantReadWriteLock()

    private var nextEventId = 0L
    private var lastTs = 0L

    init {
        RocksDB.loadLibrary()
        Files.createDirectories(dir)
        val path = dir.toAbsolutePath().toString()
        // Read before the open, as the ledger's is, so a base refused for its schema is left as it was found.
        val stored = cleaningUpOnFailure({ closeOptions() }) {
            storedSchema(path, BLOCK_META_CF, META_SCHEMA_KEY)?.also {
                require(it in INDEXED_FROM..BLOCK_SCHEMA_VERSION) {
                    "block database schema $it cannot be read by this build (schema $BLOCK_SCHEMA_VERSION)"
                }
            }
        }
        val descriptors = listOf(
            RocksDB.DEFAULT_COLUMN_FAMILY to metaOptions,
            ROWS_CF to rowsOptions,
            BLOCK_META_CF to metaOptions,
            BY_ACTOR_CF to byActorOptions,
            ENTITIES_CF to rowsOptions,
            BY_CHUNK_CF to byActorOptions,
            BY_BROKEN_CF to byActorOptions,
        ).map { (name, options) -> ColumnFamilyDescriptor(name, options) }
        // Each world load that retries a failed open would otherwise strand another set of natives.
        db = cleaningUpOnFailure({ closeOptions() }) { RocksDB.open(dbOptions, path, descriptors, cfHandles) }
        rowsCf = cfHandles[1]
        metaCf = cfHandles[2]
        byActorCf = cfHandles[3]
        entitiesCf = cfHandles[4]
        byChunkCf = cfHandles[5]
        // The last family of the list.
        broken = BrokenBlocks(db, cfHandles.last(), rowsCf, shared.registries, dbLock) { !closed }

        cleaningUpOnFailure({ closeNatives() }) {
            if (stored == INDEXED_FROM) indexActors()
            if (stored != null && stored <= WITHOUT_VICTIMS) indexVictims()
            if (stored != null && stored < WITHOUT_VICTIMS) indexChunks(dir)
            if (stored != null && stored <= WITHOUT_BROKEN) broken.rebuild(dir, writeOptions)
            if (stored != BLOCK_SCHEMA_VERSION) db.put(metaCf, META_SCHEMA_KEY, longBytes(BLOCK_SCHEMA_VERSION))
            nextEventId = db.readCounter(metaCf, META_EVENT_ID)
            lastTs = db.readCounter(metaCf, META_LAST_TS)
        }
    }

    // Once, on the first open of a base written before the index existed, and before the schema says it
    // has one: a crash halfway through leaves the old stamp, and the next open starts again, writing the
    // same keys over themselves.
    private fun indexActors() = rebuilding { batch ->
        db.forEachRow(rowsCf) { key, value ->
            val actor = BlockCodec.actorNumberOf(value)
            if (actor != null && key.size == BlockCodec.KEY_SIZE) batch.put(byActorCf, actorKey(actor, key), NOTHING)
        }
    }

    // As indexActors, for the victims of deaths and popped totems written before they were indexed.
    private fun indexVictims() = rebuilding { batch ->
        db.forEachRow(entitiesCf) { key, value ->
            if (key.size != BlockCodec.KEY_SIZE) return@forEachRow
            val row = entityRow(key, value) ?: return@forEachRow
            if (diedOrPopped(row.kind) && row.uuid != row.actor) {
                batch.put(byActorCf, actorKey(shared.registries.id(RegistryNamespace.PLAYER, row.uuid), key), NOTHING)
            }
        }
    }

    // As indexActors, for the chunk-time index; a base with no entity rows yet walks an empty family.
    private fun indexChunks(dir: Path) = rebuilding { batch ->
        LOGGER.info("building the chunk-time index of ${dir.fileName}; this runs once")
        for ((cf, plane) in listOf(rowsCf to BLOCK_PLANE, entitiesCf to ENTITY_PLANE)) {
            db.forEachRow(cf) { key, _ -> if (key.size == BlockCodec.KEY_SIZE) batch.put(byChunkCf, chunkKey(key, plane), NOTHING) }
        }
    }

    // One index built over the whole base, in batches of a bounded size.
    private inline fun rebuilding(fill: (ChunkedBatch) -> Unit) = ChunkedBatch(db, writeOptions).use { batch ->
        fill(batch)
        batch.flush()
    }

    /**
     * Rows older than the cutoff, deleted unless `dryRun`: every one but the newest of a position no later
     * row stands over, which is what the attribution asks a position. The index entries of those rows and
     * the entity rows older than the cutoff go too. Answers how many of each went.
     */
    fun purgeBefore(cutoff: Long, dryRun: Boolean): Pair<Int, Int> = dbLock.read {
        if (closed) return 0 to 0
        var rows = 0
        var entities = 0
        ChunkedBatch(db, writeOptions).use { batch ->
            fun delete(cf: ColumnFamilyHandle, key: ByteArray) {
                if (!dryRun) batch.delete(cf, key)
            }
            var position: ByteArray? = null
            var held: ByteArray? = null
            db.forEachRow(rowsCf) { key, _ ->
                val here = key.copyOfRange(0, Zcode.SIZE)
                if (!here.contentEquals(position)) {
                    position = here
                    held = null
                }
                // Any later row of the position, old or not, means the one held is no longer its newest old row.
                held?.let {
                    delete(rowsCf, it)
                    delete(byChunkCf, chunkKey(it, BLOCK_PLANE))
                    rows++
                }
                held = key.takeIf { timeAt(it, Zcode.SIZE) < cutoff }
            }
            db.forEachRow(entitiesCf) { key, _ ->
                if (timeAt(key, Zcode.SIZE) < cutoff) {
                    delete(entitiesCf, key)
                    delete(byChunkCf, chunkKey(key, ENTITY_PLANE))
                    entities++
                }
            }
            batch.flush()
        }
        if (!dryRun) {
            ChunkedBatch(db, writeOptions).use { batch ->
                // After the rows are gone: an entry is kept exactly when its row was, whichever plane it names.
                db.forEachRow(byActorCf) { key, _ ->
                    if (key.size != ACTOR_KEY_SIZE || timeAt(key, 4) >= cutoff) return@forEachRow
                    val row = rowKeyOf(key)
                    if (db.get(rowsCf, row) == null && db.get(entitiesCf, row) == null) batch.delete(byActorCf, key)
                }
                broken.prune(batch, cutoff) { db.get(rowsCf, it) == null }
                batch.flush()
            }
        }
        rows to entities
    }

    /**
     * Where an actor's rows in the window stand: the positions, from the index, without reading a row.
     * `budget` bounds the index rows walked, and a walk that reaches it says so.
     */
    fun touchedBy(actor: UUID, fromTs: Long, toTs: Long, budget: Int): ActorTouches = dbLock.read {
        val number = shared.registries.lookupUuid(RegistryNamespace.PLAYER, actor)
        if (closed) return ActorTouches(emptySet(), false)
        if (number == null) return ActorTouches(emptySet(), true)
        val prefix = actorPrefix(number)
        val start = ByteWriter(12).bytes(prefix).longBE(fromTs).toByteArray()
        val positions = HashSet<List<Int>>()
        var walked = 0
        db.forEachUnder(byActorCf, prefix, reverse = false, from = start) { key, _ ->
            val ts = timeAt(key, prefix.size)
            if (ts > toTs) return@forEachUnder false
            if (walked++ >= budget) return ActorTouches(positions, false)
            positions += Zcode.decode(key, ACTOR_KEY_SIZE - Zcode.SIZE).toList()
            true
        }
        ActorTouches(positions, true)
    }

    /**
     * An actor's own rows in the window, newest first, each read by the key its index entry holds rather
     * than with the rest of its position's history. Stops once `wanted` rows were kept, or `budget` index
     * entries were walked, which leaves the answer incomplete. An entry standing outside [box] is stepped
     * over by its key alone, the position being in it, without its row read.
     */
    fun byActor(
        actor: UUID,
        fromTs: Long,
        toTs: Long,
        wanted: Int,
        budget: Int,
        keepBlock: (BlockRow) -> Boolean,
        box: Box? = null,
        keepEntity: (EntityRow) -> Boolean,
    ): ActorRows = dbLock.read {
        val number = shared.registries.lookupUuid(RegistryNamespace.PLAYER, actor)
        if (closed) return ActorRows(emptyList(), emptyList(), false)
        if (number == null) return ActorRows(emptyList(), emptyList(), true)
        val prefix = actorPrefix(number)
        val blocks = ArrayList<BlockRow>()
        val entities = ArrayList<EntityRow>()
        var walked = 0
        var complete = true
        val from = lastUnder(prefix + longBytes(toTs))
        db.forEachUnder(byActorCf, prefix, reverse = true, from = from) { key, _ ->
            if (key.size != ACTOR_KEY_SIZE || timeAt(key, prefix.size) < fromTs) return@forEachUnder false
            if (blocks.size + entities.size >= wanted) return@forEachUnder false
            if (walked++ >= budget) {
                complete = false
                return@forEachUnder false
            }
            if (box != null) {
                val (x, y, z) = Zcode.decode(key, ACTOR_KEY_SIZE - Zcode.SIZE)
                if (!box.holds(x, y, z)) return@forEachUnder true
            }
            // Which plane the row is in the entry does not say; a block row is far the likelier.
            val row = rowKeyOf(key)
            val block = db.get(rowsCf, row)
            if (block != null) {
                blockRow(row, block)?.takeIf(keepBlock)?.let { blocks += it }
            } else {
                db.get(entitiesCf, row)?.let { entityRow(row, it) }?.takeIf(keepEntity)?.let { entities += it }
            }
            true
        }
        ActorRows(blocks, entities, complete)
    }

    private val writerThread =
        Thread(::runWriter, "pfauprotect-block-writer-${dir.fileName}").apply { isDaemon = true }

    init {
        cleaningUpOnFailure({ closeNatives() }) { writerThread.start() }
    }

    /**
     * Every change in the list shares one event id: one explosion, one piston firing, one tree
     * growing is one event across every position it touched, so all of them are findable together.
     * A change missing either side is refused and dropped on its own; the rest of the list is
     * written. False means the log took nothing and the caller still holds the only copy.
     */
    fun submit(written: List<WorldChange>): Boolean {
        val off = Settings.disabledCauses
        val changes = written.filter { it.cause !in off && keeps(it) }
        // Not `closed`: that is only set once the writer has been joined, and from the moment the
        // writer stops there is nobody left to take the queue. A change accepted in between would be
        // counted as submitted, sit in the queue and never be written, and `drain` would not wait for
        // it either.
        if (!running || closed || changes.isEmpty()) return false
        // A rollback's rows are kept even then, as the ledger keeps its transfers.
        if (!progress.offer(queue, changes, changes.size, bounded = changes.none { it.cause == Cause.ROLLBACK })) return false
        val blocks = changes.filterIsInstance<BlockChange>()
        if (blocks.isNotEmpty()) watch(blocks)
        return true
    }

    fun submit(one: WorldChange): Boolean = submit(listOf(one))

    fun drain() {
        if (!closed) progress.drain()
    }

    /**
     * Rows brought over from another journal (`importer/`), each event under the number its importer gave
     * it, written at once rather than through the writer. They are all older than anything this base was
     * told, so none is clamped; numbered below every number the writer hands out, they also sort before its
     * rows wherever the event number orders them; and numbered from the source, writing the same rows again
     * lands on the same keys with the same bytes. Nobody watches them and no plugin is asked: they happened
     * before either was there. Interned under the ledger writer's lock (see `RocksItemLog.importTransfers`) and
     * synced, as the mark that says how far an import got is. A change that cannot be written is dropped, as the
     * writer drops one, and so is a position touched more often in one event than an ordinal holds: the answer
     * is those changes.
     */
    fun importEvents(events: List<Pair<Long, List<WorldChange>>>): List<WorldChange> = dbLock.read {
        check(!closed) { "the block log is closed" }
        shared.holdingWriter {
            val dropped = ArrayList<WorldChange>()
            WriteBatch().use { batch ->
                for ((eventId, changes) in events) {
                    require(eventId < 0) { "imported events are numbered below the writer's" }
                    val seen = HashMap<Triple<Int, Int, Int>, Int>()
                    for (change in changes) {
                        val ordinal = seen.merge(Triple(change.x, change.y, change.z), 0) { old, _ -> old + 1 }!!
                        if (ordinal > BlockCodec.MAX_ORDINAL) {
                            dropped += change
                            continue
                        }
                        batch.setSavePoint()
                        try {
                            when (change) {
                                is BlockChange -> putChange(batch, change, eventId, ordinal, change.timestamp)
                                is EntityChange -> writeEntity(batch, change, eventId, ordinal)
                            }
                        } catch (failure: Exception) {
                            if (failure.isIoError()) throw failure
                            batch.rollbackToSavePoint()
                            dropped += change
                        }
                    }
                }
                WriteOptions().setSync(true).use { db.write(it, batch) }
            }
            dropped
        }
    }

    fun at(x: Int, y: Int, z: Int, fromTs: Long, toTs: Long, limit: Int, reverse: Boolean): List<BlockRow> = dbLock.read {
        val found = ArrayList<BlockRow>()
        if (closed || limit <= 0) return found
        val prefix = BlockCodec.positionPrefix(x, y, z)
        // The timestamp follows a position prefix directly, so the walk starts at the window's near end and is
        // already in time order: the window is nothing but the rows it drops, and past its far end nothing is kept.
        val from = if (reverse) {
            lastUnder(ByteWriter(prefix.size + 8).bytes(prefix).longBE(toTs).toByteArray())
        } else {
            ByteWriter(prefix.size + 8).bytes(prefix).longBE(fromTs).toByteArray()
        }
        db.forEachUnder(rowsCf, prefix, reverse, from) { key, value ->
            val ts = if (key.size >= BlockCodec.KEY_SIZE) timeAt(key, Zcode.SIZE) else null
            if (ts != null && (if (reverse) ts < fromTs else ts > toTs)) return@forEachUnder false
            val row = blockRow(key, value)
            if (row != null && row.timestamp in fromTs..toTs) found += row
            found.size < limit
        }
        found
    }

    // Inside a chunk the key sorts by position and only then by time, so a walk answers in position
    // order: `reverse` would mean the far corner of the chunk rather than the newest change, and a
    // limit would cut the answer off at a position rather than at a time. Every row under the prefix
    // has to be in hand and back in time order before either can be applied.
    fun inChunk(
        chunkX: Int,
        chunkZ: Int,
        fromTs: Long,
        toTs: Long,
        limit: Int,
        reverse: Boolean,
        // Applied before the limit for the same reason the limit waits for the whole chunk.
        within: (BlockRow) -> Boolean = { true },
    ): List<BlockRow> = dbLock.read {
        if (closed || limit <= 0) return emptyList()
        val found = ArrayList<BlockRow>()
        forEachUnder(Zcode.chunkPrefix(chunkX, chunkZ), reverse = false) { key, value ->
            val row = blockRow(key, value)
            if (row != null && row.timestamp in fromTs..toTs && within(row)) found += row
            true
        }
        val byTime = compareBy<BlockRow>({ it.timestamp }, { it.eventId }, { it.ordinal })
        found.sortedWith(if (reverse) byTime.reversed() else byTime).take(limit)
    }

    /**
     * The newest rows of either plane standing in the box that the filters keep, see [newestInBox], and the
     * rollback rows among them whatever the filters say: those mark a row given back, and take no place on
     * the page.
     */
    fun newestInBox(
        box: Box,
        fromTs: Long,
        toTs: Long,
        wanted: Int,
        steps: Steps,
        keepBlock: (BlockRow) -> Boolean,
        keepEntity: (EntityRow) -> Boolean,
    ): ActorRows {
        val counts = { row: Any -> kept(row, keepBlock, keepEntity) }
        val keep = { row: Any -> rollback(row) || counts(row) }
        // The chunk-time index orders a chunk by time alone, so a small box in a busy chunk steps over the whole
        // chunk's history to find its own rows, and a rare filter runs out of steps there. Read by position, a
        // small box costs a seek per position and plane and then only its own rows, newest first.
        if (box.positions > POSITION_READ_MAX) return inBox(box, fromTs, toTs, wanted, steps, keep, counts)
        return dbLock.read {
            if (closed) {
                ActorRows(emptyList(), emptyList(), false)
            } else {
                val planes = listOf(rowsCf to ::blockRow, entitiesCf to ::entityRow)
                PositionRead(fromTs..toTs, wanted, steps, keep, counts).read(db, box, planes)
            }
        }
    }

    /**
     * Every row of either plane in the window standing in the box, newest first, and the rows this build could
     * not decode counted apart: what a rollback reads around a place. By the chunk-time index the walk steps
     * only over the window's entries, where a chunk's own rows, keyed by position before time, would cost its
     * whole history. At most [wanted] rows that [counts] counts.
     */
    fun windowInBox(box: Box, fromTs: Long, toTs: Long, wanted: Int, steps: Steps, counts: (Any) -> Boolean): ActorRows =
        inBox(box, fromTs, toTs, wanted, steps, { true }, counts)

    private fun inBox(
        box: Box,
        fromTs: Long,
        toTs: Long,
        wanted: Int,
        steps: Steps,
        keep: (Any) -> Boolean,
        counts: (Any) -> Boolean,
    ): ActorRows = dbLock.read {
        if (closed) return ActorRows(emptyList(), emptyList(), false)
        var unreadable = 0
        val page = db.newestInBox<Any>(byChunkCf, NOTHING, box, fromTs, toTs, wanted, steps, { index ->
            val key = ChunkTime.rowKey(index, 0, NOTHING)
            val row = if (ChunkTime.tag(index) == ENTITY_PLANE) {
                db.get(entitiesCf, key)?.let { entityRow(key, it) ?: null.also { unreadable++ } }
            } else {
                db.get(rowsCf, key)?.let { blockRow(key, it) ?: null.also { unreadable++ } }
            }
            row
        }, keep, counts)
        ActorRows(page.rows.filterIsInstance<BlockRow>(), page.rows.filterIsInstance<EntityRow>(), page.complete, unreadable)
    }

    fun windowAt(x: Int, y: Int, z: Int, fromTs: Long, toTs: Long, budget: Int): Window<BlockRow> =
        window(rowsCf, BlockCodec.positionPrefix(x, y, z), fromTs, toTs, budget, { _, _, _ -> true }, ::blockRow)

    /**
     * The entity plane's rows of a chunk inside the window and the box, in key order, with `budget` the most
     * rows the walk may step over. A row that cannot be read counts wherever it lies, since its own bytes are
     * what would have said whether it was in the window.
     */
    fun entitiesInChunk(
        chunkX: Int,
        chunkZ: Int,
        fromTs: Long,
        toTs: Long,
        budget: Int,
        within: (Int, Int, Int) -> Boolean,
    ): Window<EntityRow> = window(entitiesCf, Zcode.chunkPrefix(chunkX, chunkZ), fromTs, toTs, budget, within, ::entityRow)

    fun entitiesAt(x: Int, y: Int, z: Int, fromTs: Long, toTs: Long, budget: Int): Window<EntityRow> =
        window(entitiesCf, BlockCodec.positionPrefix(x, y, z), fromTs, toTs, budget, { _, _, _ -> true }, ::entityRow)

    private fun indexActor(batch: WriteBatch, actor: UUID?, key: ByteArray) {
        if (actor != null) batch.put(byActorCf, actorKey(shared.registries.id(RegistryNamespace.PLAYER, actor), key), NOTHING)
    }

    private fun blockRow(key: ByteArray, value: ByteArray): BlockRow? = BlockCodec.decodeOrNull(key, value, shared.registries)

    private fun entityRow(key: ByteArray, value: ByteArray): EntityRow? = EntityCodec.decodeOrNull(key, value, shared.registries)

    private fun <T> window(
        cf: ColumnFamilyHandle,
        prefix: ByteArray,
        fromTs: Long,
        toTs: Long,
        budget: Int,
        within: (Int, Int, Int) -> Boolean,
        decode: (ByteArray, ByteArray) -> T?,
    ): Window<T> = dbLock.read {
        if (closed) return Window(emptyList(), 0, false, 0)
        val rows = ArrayList<T>()
        var unreadable = 0
        var walked = 0
        var complete = true
        forEachUnder(prefix, reverse = false, cf) { key, value ->
            if (walked >= budget) {
                complete = false
                return@forEachUnder false
            }
            walked++
            val row = decode(key, value)
            // The key alone says where and when, so a window and a box are asked of it, decoded or not.
            val at = if (key.size >= BlockCodec.KEY_SIZE) Zcode.decode(key) else null
            when {
                row == null -> unreadable++
                at != null && timeAt(key, Zcode.SIZE) in fromTs..toTs && within(at[0], at[1], at[2]) -> rows += row
            }
            true
        }
        Window(rows, unreadable, complete, walked)
    }

    /**
     * The last row of a position, which is what stands there now: the log is a journal of states, so
     * nothing has to be replayed to get at it.
     */
    fun standingAt(x: Int, y: Int, z: Int): BlockStanding = dbLock.read {
        if (closed) return BlockStanding(null, torn = true)
        var found = false
        var row: BlockRow? = null
        forEachUnder(BlockCodec.positionPrefix(x, y, z), reverse = true) { key, value ->
            found = true
            row = blockRow(key, value)
            false
        }
        BlockStanding(row, torn = found && row == null)
    }

    /**
     * The last row of a position older than `ts`: what stood there at that moment, and who left it so. The
     * walk steps back over the newer rows, which a caller asking this has just read anyway.
     */
    fun standingBefore(x: Int, y: Int, z: Int, ts: Long): BlockRow? = dbLock.read {
        if (closed) return null
        var found: BlockRow? = null
        forEachUnder(BlockCodec.positionPrefix(x, y, z), reverse = true) { key, value ->
            val row = blockRow(key, value) ?: return@forEachUnder true
            if (row.timestamp >= ts) return@forEachUnder true
            found = row
            false
        }
        found
    }

    /** The first row the position has, or null for none; what stood there before it is what the plane never saw. */
    fun oldestAt(x: Int, y: Int, z: Int): BlockRow? = dbLock.read {
        if (closed) return null
        var row: BlockRow? = null
        forEachUnder(BlockCodec.positionPrefix(x, y, z), reverse = false) { key, value ->
            row = blockRow(key, value)
            row == null
        }
        row
    }

    /**
     * The rows of a position older than `ts`, newest first, at most `limit` of them. One this build cannot
     * read comes back as null, where it stood, so a walk back over them stops there rather than past it.
     */
    fun rowsBefore(x: Int, y: Int, z: Int, ts: Long, limit: Int): List<BlockRow?> = dbLock.read {
        if (closed) return emptyList()
        val found = ArrayList<BlockRow?>()
        forEachUnder(BlockCodec.positionPrefix(x, y, z), reverse = true) { key, value ->
            val row = blockRow(key, value)
            // Its time is in the key, which decodes when the rest does not.
            if (row == null) found += null else if (row.timestamp < ts) found += row
            found.size < limit
        }
        found
    }

    // Reads run on any thread, so the native handles may only be freed once every reader has left,
    // and a write arriving from a region thread during shutdown would dereference a freed handle and
    // take the JVM down. Hence: writers first, handles after.
    override fun close() {
        running = false
        writerThread.join()
        // A writer that gave up has said what it lost.
        val unwritten = queue.sumOf { it.size }
        if (unwritten > 0 && progress.failure == null) {
            LOGGER.log(Level.SEVERE, "block writer stopped with $unwritten changes unwritten")
        }
        dbLock.write {
            if (closed) return
            closed = true
            runCatching { db.flushWal(true) }
            closeNatives()
        }
    }

    private inline fun forEachUnder(
        prefix: ByteArray,
        reverse: Boolean,
        cf: ColumnFamilyHandle = rowsCf,
        action: (ByteArray, ByteArray) -> Boolean,
    ) = db.forEachUnder(cf, prefix, reverse, action = action)

    private fun runWriter() = progress.run(db, stopping = { !running }, write = ::writeAll)

    // A change that cannot be written is dropped on its own, as a movement is in the ledger's writeAll,
    // and a base that cannot write fails the whole batch for the writer to try again. Its event numbers
    // and newest time go back with it: kept, the retry would clamp its rows against themselves.
    private fun writeAll(submissions: List<List<WorldChange>>) {
        val eventIdBefore = nextEventId
        val lastTsBefore = lastTs
        try {
            writeBatch(submissions)
        } catch (failure: Throwable) {
            nextEventId = eventIdBefore
            lastTs = lastTsBefore
            throw failure
        }
    }

    private fun writeBatch(submissions: List<List<WorldChange>>) {
        WriteBatch().use { batch ->
            // Nothing in the batch is readable until it is written, so a position this batch already
            // holds a row for can only be clamped against what is remembered here.
            val batchTs = HashMap<Triple<Int, Int, Int>, Long>()
            for (changes in submissions) {
                val eventId = nextEventId++
                batch.put(metaCf, META_EVENT_ID, longBytes(nextEventId))
                // Counted per position rather than across the whole event, because the ordinal is
                // one byte and an event is not small: an explosion changes thousands of positions,
                // but none of them more than a handful of times.
                val seen = HashMap<Triple<Int, Int, Int>, Int>()
                for (change in changes) {
                    batch.setSavePoint()
                    try {
                        val ordinal = seen.merge(Triple(change.x, change.y, change.z), 0) { old, _ -> old + 1 }!!
                        when (change) {
                            is BlockChange -> writeChange(batch, change, eventId, ordinal, batchTs)
                            is EntityChange -> writeEntity(batch, change, eventId, ordinal)
                        }
                    } catch (failure: Exception) {
                        if (failure.isIoError()) throw failure
                        batch.rollbackToSavePoint()
                        LOGGER.log(Level.SEVERE, "a block change could not be written and was dropped", failure)
                    }
                }
            }
            batch.put(metaCf, META_LAST_TS, longBytes(lastTs))
            db.write(writeOptions, batch)
        }
    }

    // An entity row is not a state of its position, so it needs none of the clamping a block row does:
    // two rows of one position order by their event, and the key keeps them apart by it.
    private fun writeEntity(batch: WriteBatch, change: EntityChange, eventId: Long, ordinal: Int) {
        val row = EntityRow(
            x = change.x, y = change.y, z = change.z,
            timestamp = change.timestamp, eventId = eventId, ordinal = ordinal,
            kind = change.kind, cause = change.cause, type = change.type, uuid = change.uuid,
            confidence = change.confidence, actor = change.actor,
            payloadBefore = change.before?.let { shared.payloads.idOf(it) },
            payloadAfter = change.after?.let { shared.payloads.idOf(it) },
            drops = change.drops, death = change.death, via = change.via,
        )
        val key = BlockCodec.key(change.x, change.y, change.z, change.timestamp, eventId, ordinal)
        batch.put(entitiesCf, key, EntityCodec.value(row, shared.registries))
        indexActor(batch, change.actor, key)
        if (diedOrPopped(change.kind) && change.uuid != change.actor) indexActor(batch, change.uuid, key)
        batch.put(byChunkCf, chunkKey(key, ENTITY_PLANE), NOTHING)
    }

    // A death is filed under the victim too, so `p:` finds a death nobody stands behind; a lookup of the
    // victim as an actor still names only what the victim did, since RowFilter keeps the row by its actor.
    private fun writeChange(
        batch: WriteBatch,
        change: BlockChange,
        eventId: Long,
        ordinal: Int,
        batchTs: MutableMap<Triple<Int, Int, Int>, Long>,
    ) {
        // Key order is time order, so a row filed late must not sort behind its position's newest.
        // `lastTs` is the fast path, and it is persisted so a clock stepped back cannot skip the
        // check after a restart.
        val here = Triple(change.x, change.y, change.z)
        val ts = if (change.timestamp >= lastTs) {
            change.timestamp
        } else {
            maxOf(change.timestamp, batchTs[here] ?: newestTsAt(change.x, change.y, change.z))
        }
        putChange(batch, change, eventId, ordinal, ts)
        lastTs = maxOf(lastTs, ts)
        batchTs[here] = ts
    }

    private fun putChange(batch: WriteBatch, change: BlockChange, eventId: Long, ordinal: Int, ts: Long) {
        val before = requireNotNull(change.before) { "the block at ${change.x} ${change.y} ${change.z} was changed from nothing known" }
        val after = requireNotNull(change.after) { "the block at ${change.x} ${change.y} ${change.z} was changed into nothing known" }
        val stateBefore = shared.registries.idForKey(RegistryNamespace.BLOCK_STATE, before)
        val stateAfter = shared.registries.idForKey(RegistryNamespace.BLOCK_STATE, after)
        val payloadBefore = change.payloadBefore?.let { shared.payloads.idOf(it) }
        val payloadAfter = change.payloadAfter?.let { shared.payloads.idOf(it) }
        val row = BlockRow(
            x = change.x,
            y = change.y,
            z = change.z,
            timestamp = ts,
            eventId = eventId,
            ordinal = ordinal,
            cause = change.cause,
            stateBefore = stateBefore,
            stateAfter = stateAfter,
            confidence = change.confidence,
            alongside = change.alongside,
            actor = change.actor,
            payloadBefore = payloadBefore,
            payloadAfter = payloadAfter,
        )
        val key = BlockCodec.key(change.x, change.y, change.z, ts, eventId, ordinal)
        batch.put(rowsCf, key, BlockCodec.value(row, shared.registries))
        // In the same batch as the row, so the index never names a row that is not there or misses one.
        indexActor(batch, change.actor, key)
        broken.file(row, key, batch::put)
        batch.put(byChunkCf, chunkKey(key, BLOCK_PLANE), NOTHING)
    }

    // The time is in the key, so a position whose newest row does not decode still bounds what may
    // be filed under it, and no row has to be decoded to ask.
    private fun newestTsAt(x: Int, y: Int, z: Int): Long {
        var ts = 0L
        forEachUnder(BlockCodec.positionPrefix(x, y, z), reverse = true) { key, _ ->
            if (key.size < BlockCodec.KEY_SIZE) return@forEachUnder true
            ts = timeAt(key, Zcode.SIZE)
            false
        }
        return ts
    }

    private fun closeNatives() {
        db.closeWithHandles(cfHandles)
        closeOptions()
    }

    private fun closeOptions() {
        writeOptions.close()
        rowsOptions.close()
        metaOptions.close()
        byActorOptions.close()
        // The table config holds the filter, so it may only go once nothing can reach it. The cache is
        // the ledger's to close.
        bloom.close()
        dbOptions.close()
        shared.returnShared()
    }
}

class BlockLogs(
    private val root: Path,
    private val shared: RocksItemLog,
    // Every accepted change, with the world it belongs to: a row that names somebody is also the
    // freshest thing that somebody did at that position.
    private val watch: (UUID, List<BlockChange>) -> Unit = { _, _ -> },
    // Asked of every change before a world's log accepts it.
    private val keeps: (UUID, WorldChange) -> Boolean = { _, _ -> true },
) : AutoCloseable {
    private val logs = ConcurrentHashMap<UUID, BlockLog>()

    // A world loaded once the bases have started to close would get one that nothing ever closes.
    private var closed = false

    @Synchronized
    fun open(world: UUID): BlockLog {
        check(!closed) { "the world bases are closed" }
        return logs.computeIfAbsent(world) { id ->
            BlockLog(dirOf(id), shared, { changes -> watch(id, changes) }) { change -> keeps(id, change) }
        }
    }

    fun get(world: UUID): BlockLog? = logs[world]

    val worlds: Set<UUID> get() = logs.keys.toSet()

    fun drain() {
        for (log in logs.values) log.drain()
    }

    @Synchronized
    fun close(world: UUID) {
        logs.remove(world)?.close()
    }

    // One world whose close throws still holds its own lock file, and stopping there would leave every
    // world after it holding one too, so the next start finds databases it cannot open.
    @Synchronized
    override fun close() {
        closed = true
        for (world in logs.keys.toList()) {
            runCatching { close(world) }.onFailure {
                LOGGER.log(Level.SEVERE, "the block log of world $world did not close", it)
            }
        }
    }

    private fun dirOf(world: UUID): Path = root.resolve(world.toString())
}

internal fun actorPrefix(actor: Int): ByteArray = ByteWriter(ACTOR_NO_SIZE).intBE(actor).toByteArray()

// The actor's number, then the row key turned round: time, event and ordinal, then the position.
internal fun actorKey(actor: Int, rowKey: ByteArray): ByteArray = ByteWriter(ACTOR_KEY_SIZE)
    .bytes(actorPrefix(actor))
    .bytes(rowKey.copyOfRange(Zcode.SIZE, BlockCodec.KEY_SIZE))
    .bytes(rowKey.copyOf(Zcode.SIZE))
    .toByteArray()

internal fun rowKeyOf(actorKey: ByteArray): ByteArray =
    actorKey.copyOfRange(ACTOR_KEY_SIZE - Zcode.SIZE, ACTOR_KEY_SIZE) + actorKey.copyOfRange(ACTOR_NO_SIZE, ACTOR_KEY_SIZE - Zcode.SIZE)

private fun chunkKey(key: ByteArray, plane: Int) = ChunkTime.key(NOTHING, plane, key, 0)

private fun rollback(row: Any) = (row as? BlockRow)?.cause == Cause.ROLLBACK || (row as? EntityRow)?.cause == Cause.ROLLBACK

private fun kept(row: Any, keepBlock: (BlockRow) -> Boolean, keepEntity: (EntityRow) -> Boolean) =
    if (row is BlockRow) keepBlock(row) else keepEntity(row as EntityRow)

private fun diedOrPopped(kind: EntityKind) = kind == EntityKind.PLAYER_DIED || kind == EntityKind.TOTEM_POPPED

private fun positionPrefixes(box: Box) = sequence {
    for (x in box.minX..box.maxX) for (y in box.minY..box.maxY) for (z in box.minZ..box.maxZ) yield(BlockCodec.positionPrefix(x, y, z))
}

// A plane's walk back through one position's rows, and how its rows decode.
private class PlaneWalk(val walk: ChunkWalk, val decode: (ByteArray, ByteArray) -> Any?)

// The newest row first: by the key's tail, time and then event and ordinal, as the log orders both planes.
private val NEWEST_ROW = Comparator<PlaneWalk> { a, b ->
    Arrays.compareUnsigned(b.walk.key, Zcode.SIZE, BlockCodec.KEY_SIZE, a.walk.key, Zcode.SIZE, BlockCodec.KEY_SIZE)
}

/**
 * [BlockLog.newestInBox] read by position: every position of the box is walked back in each plane at once and the
 * newest row of them all taken each time, as the index walk takes the newest entry of its chunks. A busy position is
 * read back no further than the page reaches, and a walk cut short by the [steps] has the newest rows of the box.
 * Each row read is one of the [steps]; the walks are not, two a position and [POSITION_READ_MAX] bounding them.
 */
private class PositionRead(
    private val window: LongRange,
    private val wanted: Int,
    private val steps: Steps,
    private val keep: (Any) -> Boolean,
    private val counts: (Any) -> Boolean,
) {
    fun read(db: RocksDB, box: Box, planes: List<Pair<ColumnFamilyHandle, (ByteArray, ByteArray) -> Any?>>): ActorRows {
        val walks = ArrayList<PlaneWalk>()
        // One snapshot for every walk: each iterator would take its own as it opens, and an event written between
        // two of them would be read at one position and not at another.
        val snapshot = db.snapshot
        try {
            ReadOptions().setTotalOrderSeek(true).setSnapshot(snapshot).use { options ->
                for (prefix in positionPrefixes(box)) {
                    planes.mapTo(walks) { (cf, decode) -> start(db.newIterator(cf, options), prefix, decode) }
                }
                return newest(walks.filterTo(PriorityQueue(NEWEST_ROW)) { it.inWindow() }).also {
                    walks.forEach { walk -> walk.walk.iter.status() }
                }
            }
        } finally {
            walks.forEach { it.walk.iter.close() }
            db.releaseSnapshot(snapshot)
        }
    }

    private fun start(iter: RocksIterator, prefix: ByteArray, decode: (ByteArray, ByteArray) -> Any?): PlaneWalk {
        val walk = PlaneWalk(ChunkWalk(iter, prefix, BlockCodec.KEY_SIZE), decode)
        iter.seekForPrev(lastUnder(prefix + longBytes(window.last)))
        return walk
    }

    // Onto the walk's next row, which counts only inside the window.
    private fun PlaneWalk.inWindow() = walk.settle() && timeAt(walk.key, Zcode.SIZE) >= window.first

    // Whole when the page did not fill or nothing of the window is left behind it; what is left may be only rows
    // the filter drops, which the index walk reads as left too.
    private fun newest(heads: PriorityQueue<PlaneWalk>): ActorRows {
        val rows = ArrayList<Any>()
        var counted = 0
        var unreadable = 0
        while (counted < wanted) {
            val head = heads.poll() ?: break
            if (!steps.take()) return page(rows, false, unreadable)
            val row = head.decode(head.walk.key, head.walk.iter.value())
            if (row == null) {
                unreadable++
            } else if (keep(row)) {
                rows += row
                if (counts(row)) counted++
            }
            head.walk.iter.prev()
            if (head.inWindow()) heads += head
        }
        return page(rows, counted < wanted || heads.isEmpty(), unreadable)
    }

    private fun page(rows: List<Any>, whole: Boolean, unreadable: Int) =
        ActorRows(rows.filterIsInstance<BlockRow>(), rows.filterIsInstance<EntityRow>(), whole, unreadable)
}
