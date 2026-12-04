package io.pfaumc.pfauprotect.rollback

import io.pfaumc.pfauprotect.api.PfauProtectException
import io.pfaumc.pfauprotect.api.PreviewBlocks
import io.pfaumc.pfauprotect.api.PreviewEntities
import io.pfaumc.pfauprotect.api.PreviewResult
import io.pfaumc.pfauprotect.Places
import io.pfaumc.pfauprotect.say
import io.pfaumc.pfauprotect.sayNamed
import ca.spottedleaf.concurrentutil.util.Priority
import io.pfaumc.pfauprotect.attribution.blockNameOf
import io.pfaumc.pfauprotect.capture.block.Difference
import io.pfaumc.pfauprotect.capture.block.ranFrom
import io.pfaumc.pfauprotect.capture.block.shapeKeysOf
import io.pfaumc.pfauprotect.capture.block.standingAt
import io.pfaumc.pfauprotect.capture.block.Standing
import io.pfaumc.pfauprotect.check.emptied
import io.pfaumc.pfauprotect.model.LedgerEntry
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.command.Action
import io.pfaumc.pfauprotect.command.LookupQuery
import io.pfaumc.pfauprotect.command.allOf
import io.pfaumc.pfauprotect.command.LookupTarget
import io.pfaumc.pfauprotect.command.Lookups
import io.pfaumc.pfauprotect.command.RowFilter
import io.pfaumc.pfauprotect.command.offThread
import io.pfaumc.pfauprotect.command.placeText
import io.pfaumc.pfauprotect.command.targetOr
import io.pfaumc.pfauprotect.command.offlineName
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.Kind
import io.pfaumc.pfauprotect.model.PostingRef
import io.pfaumc.pfauprotect.model.Transfer
import io.pfaumc.pfauprotect.storage.BlockLogs
import io.pfaumc.pfauprotect.storage.ItemFormCodec
import io.pfaumc.pfauprotect.storage.PlacedForms
import io.pfaumc.pfauprotect.storage.RocksItemLog
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.IntArrayTag
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.TicketType
import ca.spottedleaf.moonrise.patches.chunk_system.scheduling.ChunkHolderManager
import net.minecraft.util.ProblemReporter
import net.minecraft.world.Clearable
import io.pfaumc.pfauprotect.capture.entity.VOLATILE
import io.pfaumc.pfauprotect.capture.item.Restock
import io.pfaumc.pfauprotect.capture.item.withContents
import io.pfaumc.pfauprotect.capture.entity.keepingOthersMarks
import io.pfaumc.pfauprotect.capture.entity.nbtOf
import io.pfaumc.pfauprotect.capture.entity.seatsOf
import io.pfaumc.pfauprotect.capture.entity.snapshotOf
import io.pfaumc.pfauprotect.capture.entity.changedBetween
import io.pfaumc.pfauprotect.model.EntityKind
import io.pfaumc.pfauprotect.model.Holder
import io.pfaumc.pfauprotect.model.ItemEntityRef
import io.pfaumc.pfauprotect.model.PlayerHolder
import io.pfaumc.pfauprotect.model.Void
import io.pfaumc.pfauprotect.storage.EntityChange
import io.pfaumc.pfauprotect.storage.EntityRow
import net.minecraft.world.entity.EntityProcessor
import net.minecraft.world.entity.EntitySpawnReason
import net.minecraft.world.entity.EntitySpawnRequest
import net.minecraft.world.entity.EntityType
import net.minecraft.world.entity.Leashable as NmsLeashable
import net.minecraft.world.entity.decoration.LeashFenceKnotEntity
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.ObserverBlock
import net.minecraft.world.level.block.ChestBlock
import net.minecraft.world.level.block.EntityBlock
import net.minecraft.world.level.block.state.properties.ChestType
import net.minecraft.world.level.block.LeavesBlock
import net.minecraft.world.level.levelgen.structure.BoundingBox
import net.minecraft.world.level.block.LiquidBlock
import net.minecraft.world.level.block.BaseFireBlock
import net.minecraft.tags.BlockTags
import org.bukkit.Location
import net.minecraft.world.phys.AABB
import org.bukkit.World
import org.bukkit.attribute.Attribute
import org.bukkit.craftbukkit.entity.CraftEntity
import org.bukkit.entity.Entity
import org.bukkit.entity.LivingEntity
import org.bukkit.event.entity.CreatureSpawnEvent
import net.minecraft.world.entity.LivingEntity as NmsLivingEntity
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.entity.CampfireBlockEntity
import net.minecraft.world.level.block.entity.ChiseledBookShelfBlockEntity
import net.minecraft.world.level.block.ChiseledBookShelfBlock
import net.minecraft.world.level.block.entity.LecternBlockEntity
import net.minecraft.world.level.storage.TagValueInput
import net.kyori.adventure.text.Component
import io.pfaumc.pfauprotect.Debug
import io.pfaumc.pfauprotect.Texts
import io.pfaumc.pfauprotect.Ui
import io.pfaumc.pfauprotect.tr
import org.bukkit.Bukkit
import org.bukkit.command.CommandSender
import org.bukkit.craftbukkit.CraftWorld
import org.bukkit.craftbukkit.block.data.CraftBlockData
import org.bukkit.craftbukkit.inventory.CraftItemStack
import org.bukkit.entity.Player
import org.bukkit.plugin.Plugin
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Level
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt
import io.pfaumc.pfauprotect.Metrics
import io.pfaumc.pfauprotect.Settings
import net.minecraft.server.level.ServerPlayer
import java.util.concurrent.ConcurrentLinkedQueue
import net.minecraft.world.Container as NmsContainer
import net.minecraft.world.item.ItemStack as NmsItemStack

// The flags vanilla `/fill` places with: the client is told, and a container taken away takes what it
// held with it instead of spilling it on the ground. The neighbours are told once everything is in.
private const val SHAPE_FLAGS = Block.UPDATE_CLIENTS or Block.UPDATE_SKIP_BLOCK_ENTITY_SIDEEFFECTS

// And the shape each row names is the shape put back, not one worked out anew from the neighbours: a
// rollback restores the shape the builder left.
private const val PLACE_FLAGS = SHAPE_FLAGS or Block.UPDATE_KNOWN_SHAPE

// How long a preview waits for `apply`. The world goes on changing under it, so apply reads it all
// again; this only bounds how stale the question can be.
internal const val PENDING_MILLIS = 5 * 60_000L

internal fun nameOrId(uuid: UUID): String = offlineName(uuid) ?: uuid.toString()

// How long the chunks a rollback holds get to load before it gives up on them.
private const val LOAD_MILLIS = 60_000L

// How long a rollback keeps its chunks after it is done, for the taking back queued behind it.
private const val HOLD_LINGER_TICKS = 200L

private const val DOUSE_REACH = 2

// How far above and below the plan's positions running liquid is looked for once the rollback is done: a
// cast's lava falls from the roofs to the street.
private const val DRAIN_SPAN = 40

// A running liquid bigger than this is a river someone feeds, not what is left of a griefer's bucket.
private const val FLOW_LIMIT = 8192

// Canvas loads an unloaded chunk for `canvas$loadOrRunAtChunksAsync` and then never calls back when no
// player keeps it loaded: the rollback waited for good and answered nothing. So a rollback holds its
// chunks itself, with a ticket of its own, each run under its own identifier so that two runs over the
// same chunk never take each other's hold away. Neither saved with the world nor timed out.
private val ROLLBACK_HOLD = TicketType<Long>(0L, TicketType.FLAG_LOADING or TicketType.FLAG_SIMULATION).apply {
    `moonrise$setIdentifierComparator`(Comparator.naturalOrder())
}
private val HOLDS = AtomicLong()

/**
 * The chunks one rollback works in, held loaded until it is done: each worked chunk and its neighbours,
 * which a block on its edge tells it changed.
 */
private class ChunkHold(private val work: List<Pair<ServerLevel, ChunkPlan>>) {
    private val id = HOLDS.incrementAndGet()
    // One step under full at the worked chunk is full one chunk around it.
    private val level = ChunkHolderManager.FULL_LOADED_TICKET_LEVEL - 1

    /** False when the chunks did not load in time; the hold is released then. */
    fun take(): Boolean {
        try {
            for ((world, chunk) in work) {
                val holders = world.`moonrise$getChunkTaskScheduler`().chunkHolderManager
                holders.addTicketAtLevel(ROLLBACK_HOLD, chunk.chunkX, chunk.chunkZ, level, id)
                holders.processTicketUpdates(chunk.chunkX, chunk.chunkZ)
            }
        } catch (failure: Throwable) {
            // Never timed out: a ticket left behind keeps its chunks loaded until the server stops.
            release()
            throw failure
        }
        val until = System.currentTimeMillis() + LOAD_MILLIS
        while (!work.all { (world, c) -> world.`moonrise$areChunksLoaded`(c.chunkX - 1, c.chunkZ - 1, c.chunkX + 1, c.chunkZ + 1) }) {
            if (System.currentTimeMillis() > until) {
                release()
                return false
            }
            Thread.sleep(50)
        }
        return true
    }

    fun release() {
        for ((world, chunk) in work) {
            world.`moonrise$getChunkTaskScheduler`().chunkHolderManager
                .removeTicketAtLevel(ROLLBACK_HOLD, chunk.chunkX, chunk.chunkZ, level, id)
        }
    }
}

private val TIME_FORMAT: DateTimeFormatter =
    DateTimeFormatter.ofPattern(Ui.DATE_PATTERN).withZone(ZoneId.systemDefault())

/**
 * Something a rollback gave back, and where it had gone: `qty` above zero was put back and is followed
 * from `lead` to whoever holds it now; below zero it was taken back out of what `lead` had put in, which
 * is that much of the lead's debt already settled.
 */
class Trace(val lead: Holder, val formId: Long, val qty: Int)

/** Work on a live entity, done on its own thread once every chunk has had its turn. */
class EntityJob(val entity: Entity, val run: (Tally) -> Unit)

/** What a rollback did, or in a preview would do, counted over every chunk it touched. */
class Tally {
    // When the window opened; set on the total, for following what a thief put away since.
    var since = 0L
    var changed = 0
    var unchanged = 0
    var conflicts = 0
    var slots = 0
    var missed = 0
    var failed = 0
    // Positions of chunks a /pp cancel stopped before they began.
    var skipped = 0
    var entitiesBack = 0
    var entitiesTaken = 0
    var entitiesReverted = 0
    var entitiesAlready = 0
    var entitiesGoneSince = 0

    // What a rollback gave back, for taking it back from whoever carried it off: positions whose block
    // came back, what moved in slots, the item entities that fell out of what came back, and the breaks
    // the plan read there.
    val restored = ArrayList<WorldBlock>()
    // Every position whose block the rollback changes: a block a thief set there from what they owe goes
    // with it, and is not owed again.
    val undone = ArrayList<WorldBlock>()
    val traces = ArrayList<Trace>()
    val piles = ArrayList<UUID>()
    val breaks = ArrayList<LedgerEntry>()
    val jobs = ArrayList<EntityJob>()

    // Players killed by those the filter names, whose drops go back to them.
    val deaths = ArrayList<EntityRow>()

    // What crossed the hands of the players `action:inventory` or `action:item` names.
    internal val hands = ArrayList<HandMove>()

    // Mobs brought back out of a bucket, whose bucket goes back to what it was.
    val buckets = ArrayList<Bucketed>()

    // What a preview would put back, for the previewing player to see.
    val ghosts = ArrayList<Ghost>()

    // What the containers a preview gives back to would hold after it, for a right click to show.
    val contents = HashMap<WorldBlock, Contents>()

    @Synchronized
    fun add(other: Tally) {
        changed += other.changed
        unchanged += other.unchanged
        conflicts += other.conflicts
        slots += other.slots
        missed += other.missed
        failed += other.failed
        skipped += other.skipped
        entitiesBack += other.entitiesBack
        entitiesTaken += other.entitiesTaken
        entitiesReverted += other.entitiesReverted
        entitiesAlready += other.entitiesAlready
        entitiesGoneSince += other.entitiesGoneSince
        restored += other.restored
        undone += other.undone
        traces += other.traces
        piles += other.piles
        breaks += other.breaks
        jobs += other.jobs
        deaths += other.deaths
        buckets += other.buckets
        ghosts += other.ghosts
        contents += other.contents
    }
}

/** What a rollback does at one position given what stands there: `target` is the state it puts back. */
internal class Decision(val settled: Settled, val target: String?, val reshaped: Boolean, val retagged: Boolean)

internal fun decide(standing: String, payload: ByteArray?, hasSlots: () -> Boolean, plan: PositionPlan): Decision {
    val settled = settle(standing, plan.steps, plan.origin)
    val target = settled.back?.before?.let { if (backAsAir(it)) "minecraft:air" else quiet(it) }
    // A signal is the neighbours' to set, not the rollback's to put back or to count as a difference.
    val reshaped = target != null && target != quiet(standing)
    // A container standing where it stood keeps what it holds: its contents are the slot
    // postings' business, and its tag would hand back what they already give back.
    val retagged = !reshaped && settled.back?.payloadBefore?.contentEquals(payload) == false && !hasSlots()
    return Decision(settled, target, reshaped, retagged)
}

/** Counts the position in the tally, and says whether the rollback changes anything there. */
internal fun Tally.count(plan: PositionPlan, decision: Decision): Boolean {
    if (decision.settled.conflict) conflicts++
    if (!decision.reshaped && !decision.retagged) {
        // One stopped by a later change is counted there, not again as already as it was.
        if (plan.steps.isNotEmpty() && !decision.settled.conflict) unchanged++
        return false
    }
    changed++
    if (decision.reshaped) undone += plan.at
    return true
}

/** The postings a chunk gives back, and the form a bare mark of them is written under when no slot moves to carry it. */
internal class GivenBack {
    val postings = ArrayList<PostingRef>()
    var marker: ByteArray? = null

    fun add(refill: Refill) {
        postings += refill.posting
        marker = marker ?: refill.form
    }
}

/** Gives one slot posting back into `container`, through `move`, or writes it off with the container gone. */
internal fun Tally.giveBack(refill: Refill, container: Slots?, removedHere: Boolean, given: GivenBack, move: (Slots) -> Int) {
    // What arrived in a container this rollback took away went with it, and the reading
    // below writes it off: that is this posting given back, not one that found nothing.
    // What left it went somewhere whose own posting is undone there: a hopper the
    // griefer set under a chest is a stop on the way, and both ends of the stop are done.
    if (container == null && removedHere) {
        given.add(refill)
        // What a player or a pile carried out of it is in their hands, not at another stop: the
        // griefer who emptied his own hopper kept the owner's diamonds.
        if (refill.qty < 0 || refill.lead is PlayerHolder || refill.lead is ItemEntityRef) {
            traces += Trace(refill.lead, refill.formId, refill.qty)
        }
        return
    }
    val moved = if (container == null) 0 else move(container)
    if (moved < abs(refill.qty)) missed++
    if (moved > 0) {
        // What went in and came out again leaves the container as it was: nothing moves to carry
        // the mark on.
        given.add(refill)
        traces += Trace(refill.lead, refill.formId, if (refill.qty > 0) moved else -moved)
    }
}

private const val CONCURRENT_CHUNKS = 8

// How far around an event's own position and either side of its time a rollback of it reads.
private const val EVENT_RADIUS = 8
private const val EVENT_MILLIS = 1_000L

// What a dead entity carries that a living one must not: it would die again on its first tick. And how
// it first came into the world: a stand summoned by a command would read as summoned again, and have what
// it holds booked to it a second time on top of what the rollback gives back.
private val DYING = listOf(
    "DeathTime", "HurtTime", "HurtByTimestamp", "Fire", "fire", "FallDistance", "fall_distance", "Paper.SpawnReason",
    // Snapshots from before passengers were left out of them.
    "Passengers",
)

// How far a mob that lived may stand from what it sat in and still be seated in it again.
private const val SEAT_REACH = 8.0

// How long a campfire cooks what is put back on it: what every vanilla campfire recipe takes.
private const val CAMPFIRE_COOK_TICKS = 600

/**
 * A block's item slots, as capture reads them and a rollback puts things into them and takes them out. A
 * container is its own; a lectern keeps its book behind a container of its own, which sets the book and the
 * lectern's state together; a campfire keeps its food in a list no container wraps, one item a slot. The
 * item plane books all of them to the block as `Container` slots.
 */
internal interface Slots {
    val size: Int
    fun get(slot: Int): NmsItemStack
    fun set(slot: Int, stack: NmsItemStack)
    fun canPlace(slot: Int, stack: NmsItemStack): Boolean
    fun room(stack: NmsItemStack): Int
    fun changed()
}

internal class ContainerSlots(private val container: NmsContainer) : Slots {
    override val size: Int get() = container.containerSize
    override fun get(slot: Int): NmsItemStack = container.getItem(slot)
    override fun set(slot: Int, stack: NmsItemStack) = container.setItem(slot, stack)
    override fun canPlace(slot: Int, stack: NmsItemStack) = container.canPlaceItem(slot, stack)
    override fun room(stack: NmsItemStack) = minOf(stack.maxStackSize, container.getMaxStackSize(stack))
    override fun changed() = container.setChanged()
}

internal class CampfireSlots(private val campfire: CampfireBlockEntity) : Slots {
    override val size: Int get() = campfire.items.size
    override fun get(slot: Int): NmsItemStack = campfire.items[slot]
    override fun set(slot: Int, stack: NmsItemStack) {
        campfire.items[slot] = stack
        campfire.cookingProgress[slot] = 0
        campfire.cookingTime[slot] = CAMPFIRE_COOK_TICKS
    }
    override fun canPlace(slot: Int, stack: NmsItemStack) = true
    override fun room(stack: NmsItemStack) = 1
    override fun changed() {
        campfire.setChanged()
        campfire.level?.sendBlockUpdated(campfire.blockPos, campfire.blockState, campfire.blockState, Block.UPDATE_ALL)
    }
}

internal fun slotsOf(entity: BlockEntity?): Slots? = when (entity) {
    is NmsContainer -> ContainerSlots(entity)
    is LecternBlockEntity -> ContainerSlots(entity.bookAccess)
    is CampfireBlockEntity -> CampfireSlots(entity)
    else -> null
}

private fun owned(level: ServerLevel, pos: BlockPos) = Bukkit.isOwnedByCurrentRegion(level.world, pos.x shr 4, pos.z shr 4)

/**
 * What the chest halves among [put] need to stand as a pair again. Each half is put back from its own rows, and
 * the plan may hold only one of them: a radius that takes in one half, a filter or a later change that keeps the
 * other where it stands, left single by the break. Applied, the world reshapes a neighbour outside the plan; a
 * preview's ghost has nothing to reshape it, and the client drew half a chest beside a single one. A half that
 * names a partner which is no half of it is drawn so and taken apart at the next update. So a single chest it can
 * join becomes its other half, and with none it is single itself. Two chests put side by side as singles name no
 * partner and stay as they are.
 */
internal fun pairChests(put: Collection<BlockPos>, stateAt: (BlockPos) -> BlockState, reachable: (BlockPos) -> Boolean): Map<BlockPos, BlockState> {
    val fixes = LinkedHashMap<BlockPos, BlockState>()
    for (pos in put) {
        val state = fixes[pos] ?: stateAt(pos)
        val chest = state.block as? ChestBlock ?: continue
        val type = state.getValue(ChestBlock.TYPE)
        if (type == ChestType.SINGLE) continue
        val at = ChestBlock.getConnectedBlockPos(pos, state)
        if (!reachable(at)) continue
        val partner = fixes[at] ?: stateAt(at)
        val joins = partner.block is ChestBlock && chest.chestCanConnectTo(partner) &&
            partner.getValue(ChestBlock.FACING) == state.getValue(ChestBlock.FACING)
        when {
            joins && partner.getValue(ChestBlock.TYPE) == type.opposite -> Unit
            joins && partner.getValue(ChestBlock.TYPE) == ChestType.SINGLE -> fixes[at] = partner.setValue(ChestBlock.TYPE, type.opposite)
            else -> fixes[pos] = state.setValue(ChestBlock.TYPE, ChestType.SINGLE)
        }
    }
    return fixes
}

/**
 * Puts back (`qty` above zero) or takes out (below zero) one slot posting: in its own slot first, then
 * wherever else in the same block the item fits or is found. Returns how much of it moved; the rest had
 * no room or was not there.
 */
internal fun putBack(slots: Slots, slot: Int, template: NmsItemStack, qty: Int, same: (NmsItemStack) -> Boolean): Int {
    val order = listOf(slot).filter { it < slots.size } + (0 until slots.size).filter { it != slot }
    var left = abs(qty)
    for (i in order) {
        if (left == 0) break
        val here = slots.get(i)
        if (qty > 0) {
            val room = slots.room(template)
            if (here.isEmpty) {
                // The slot the row names held this item once; any other has to take it.
                if (i != slot && !slots.canPlace(i, template)) continue
                val n = minOf(left, room)
                slots.set(i, template.copyWithCount(n))
                left -= n
            } else if (NmsItemStack.isSameItemSameComponents(here, template)) {
                val n = minOf(left, room - here.count)
                if (n <= 0) continue
                slots.set(i, here.copyWithCount(here.count + n))
                left -= n
            }
        } else {
            if (here.isEmpty || !same(here)) continue
            val n = minOf(left, here.count)
            slots.set(i, if (n == here.count) NmsItemStack.EMPTY else here.copyWithCount(here.count - n))
            left -= n
        }
    }
    slots.changed()
    return abs(qty) - left
}

internal fun rollbackDifference(world: UUID, actor: UUID?, timestamp: Long) =
    Difference(world, Cause.ROLLBACK, Cause.ROLLBACK, Cause.ROLLBACK, Kind.TRANSFER, actor, timestamp)

internal fun givenBackRows(difference: Difference, given: GivenBack, actor: UUID?): List<Transfer> = when {
    difference.moved -> difference.transfers(given.postings)
    given.postings.isEmpty() -> emptyList()
    // Containers taken away empty, the griefer's dispensers fired out: nothing moves, but the postings are
    // given back all the same, or every rollback after this one counts them again.
    else -> listOf(Transfer(Cause.ROLLBACK, Void, Void, given.marker!!, null, 1, difference.timestamp, actor = actor, reverts = given.postings))
}

/**
 * One chunk of a rollback, on the thread of the region that owns it. Nothing here touches the ledger:
 * the plan was read before, and the rows go to the writers' queues.
 */
class ChunkRollback(
    private val plugin: Plugin,
    private val codec: ItemFormCodec,
    private val logs: BlockLogs,
    private val placed: PlacedForms,
    private val sink: (List<Transfer>) -> Unit,
    // The ledger's forms, from memory: nothing here may read the database.
    private val formOf: (Long) -> ByteArray?,
    // Tells the entity capture that a removal is the rollback's own and written by it.
    private val forget: (UUID) -> Unit,
) {
    // `planned` is every position of the run in this world, whichever chunk puts it back.
    fun run(level: ServerLevel, chunk: ChunkPlan, actor: UUID?, apply: Boolean, planned: Set<WorldBlock> = emptySet()): Tally {
        val tally = Tally()
        val world = level.world.uid
        val positions = chunk.positions
        val spots = positions.map { BlockPos(it.at.x, it.at.y, it.at.z) }
        val before = spots.map { standingAt(level, it, codec) }
        val touched = BooleanArray(positions.size)
        val beforeStates = before.map { it.state.asBlockData().asString }
        val decisions = positions.mapIndexed { i, plan ->
            decide(beforeStates[i], before[i].payload, { slotsOf(level.getBlockEntity(spots[i])) != null }, plan)
        }
        val targets = decisions.map { it.target }
        // What a source being taken away had run into goes with it, before anything is put back, and so does a
        // flow the players' rows stand in: lava left running sets fire to the house the rollback puts back.
        val drained = if (!apply) emptyList() else positions.indices.flatMap { i ->
            val was = before[i].state
            val removed = was.block is LiquidBlock && was.fluidState.isSource &&
                targets[i].let { it != null && it != beforeStates[i] }
            when {
                running(was) && positions[i].steps.isNotEmpty() -> listOf(spots[i] to was)
                !removed -> emptyList()
                else -> ranFrom(spots[i], level::getBlockState) { owned(level, it) }
            }
        }
        for ((pos, _) in drained) level.setBlock(pos, Blocks.AIR.defaultBlockState(), PLACE_FLAGS)
        positions.forEachIndexed { i, plan ->
            val decision = decisions[i]
            if (!tally.count(plan, decision)) return@forEachIndexed
            val back = decision.settled.back
            // Null where only the tag goes back.
            val target = decision.target.takeIf { decision.reshaped }
            // A block back where one stands again is what lets the drops of its break be taken back.
            val returnsBlock = target != null && !emptied(target)
            if (!apply) {
                if (returnsBlock) restored(tally, plan)
                if (target != null) tally.ghosts += Ghost(plan.at.copy(world = world), Bukkit.createBlockData(target))
                return@forEachIndexed
            }
            try {
                put(level, spots[i], target, back?.payloadBefore, keep = plan.refills.isEmpty())
                touched[i] = true
                if (returnsBlock) restored(tally, plan)
            } catch (failure: Exception) {
                tally.failed++
                plugin.logger.log(Level.WARNING, "a rollback could not put back the block at ${spots[i]}", failure)
            }
        }
        // The halves of a chest go back as a pair, in the preview as in the world.
        // A partner another chunk of the plan puts back is that chunk's to pair: read here, it is not back yet.
        val reachable = { pos: BlockPos ->
            owned(level, pos) && (pos.x shr 4 == chunk.chunkX && pos.z shr 4 == chunk.chunkZ || WorldBlock(world, pos.x, pos.y, pos.z) !in planned)
        }
        val paired = ArrayList<Pair<BlockPos, Standing>>()
        val shown = HashMap<BlockPos, BlockState>()
        if (!apply) {
            for (ghost in tally.ghosts) shown[BlockPos(ghost.at.x, ghost.at.y, ghost.at.z)] = (ghost.data as CraftBlockData).state
            val fixes = pairChests(shown.keys.toList(), { shown[it] ?: level.getBlockState(it) }, reachable)
            if (fixes.isNotEmpty()) {
                tally.ghosts.removeAll { BlockPos(it.at.x, it.at.y, it.at.z) in fixes }
                for ((pos, state) in fixes) tally.ghosts += Ghost(WorldBlock(world, pos.x, pos.y, pos.z), state.asBlockData())
                shown += fixes
            }
        }
        if (apply) {
            val put = spots.filterIndexed { i, _ -> touched[i] }
            for ((pos, state) in pairChests(put, level::getBlockState, reachable)) {
                paired += pos to standingAt(level, pos, codec)
                level.setBlock(pos, state, SHAPE_FLAGS)
            }
            reshapeAround(level, put)
            // Leaves put back at distance 1 count their way to a log again: the tick sets the distance and tells the
            // leaves beside it, which count on from there.
            for (spot in put) {
                val state = level.getBlockState(spot)
                if (state.block is LeavesBlock && !state.getValue(LeavesBlock.PERSISTENT)) level.scheduleTick(spot, state.block, 1)
            }
            lift(level, put)
            // An observer sees the rollback put a block in front of it, or take the griefer's trigger away, and fires:
            // the flying machine it is part of, just put back, set off again under the rollback's name.
            for (spot in put) {
                for (face in Direction.entries) {
                    val at = spot.relative(face)
                    val state = level.getBlockState(at)
                    if (state.block is ObserverBlock && at.relative(state.getValue(ObserverBlock.FACING)) == spot) {
                        level.blockTicks.clearArea(BoundingBox(at))
                    }
                }
            }
        }
        val doused = if (!apply) emptyList() else douse(level, spots)
        // After the blocks, so a chest that came back is there to take its contents.
        val givenBack = GivenBack()
        // ponytail: a box given back twice in one run (out, in and out again) restocks its name twice.
        val restock = ArrayList<Restock>()
        positions.forEachIndexed { i, plan ->
            for (refill in plan.refills) {
                tally.slots++
                if (!apply) {
                    tally.traces += Trace(refill.lead, refill.formId, refill.qty)
                    continue
                }
                val container = slotsOf(level.getBlockEntity(BlockPos(refill.at.x, refill.at.y, refill.at.z)))
                tally.giveBack(refill, container, removedHere = touched[i], givenBack) {
                    putBack(it, refill.at.slot, refill.made?.stack ?: codec.decode(refill.form, 1, refill.damage), refill.qty) { stack ->
                        codec.encode(stack).form.contentEquals(refill.form)
                    }.also { moved -> if (moved > 0) refill.made?.let { made -> restock += made.restock } }
                }
            }
        }
        if (!apply) positions.forEachIndexed { i, plan ->
            if (plan.refills.isNotEmpty()) contentsAfter(level, spots[i], plan, decisions[i], shown[spots[i]])?.let { tally.contents[plan.at.copy(world = world)] = it }
        }
        // After the blocks, so a frame comes back to a wall that is there again.
        val seats = ArrayList<Pair<UUID, UUID>>()
        val aboard = ArrayList<Pair<UUID, UUID>>()
        val brought = HashSet<UUID>()
        for (plan in positions) for (entity in plan.entities) entity(level, entity, actor, apply, tally, seats, aboard, brought)
        // A standing vehicle's riders are seated only when this run brought them back: one taken out of the
        // cart since stays out on a second run of the same rollback.
        seat(seats + aboard.filter { it.first in brought })
        for (plan in positions) if (plan.at in tally.restored) tally.piles += plan.dropped
        if (!apply) return tally
        val difference = rollbackDifference(world, actor, System.currentTimeMillis())
        // A position of the plan that was only doused is one row, written here with the rest of the plan.
        val dousedAt = doused.mapTo(HashSet()) { it.first }
        val pairedAt = paired.mapTo(HashSet()) { it.first }
        positions.forEachIndexed { i, plan ->
            difference.add(
                plan.at.x, plan.at.y, plan.at.z, before[i], standingAt(level, spots[i], codec),
                blockRow = touched[i] || spots[i] in dousedAt || spots[i] in pairedAt,
            )
        }
        val ours = spots.toHashSet()
        // A partner outside the plan made the other half again: a row of its own, like a fire put out beside it.
        val besides = LinkedHashMap<BlockPos, Standing>()
        for ((pos, was) in paired + doused) if (pos !in ours) besides.putIfAbsent(pos, was)
        for ((pos, was) in besides) difference.add(pos.x, pos.y, pos.z, was, standingAt(level, pos, codec), blockRow = true)
        if (difference.rows.isNotEmpty()) logs.get(world)?.submit(difference.rows)
        givenBackRows(difference, givenBack, actor).takeIf { it.isNotEmpty() }?.let(sink)
        if (restock.isNotEmpty()) sink(restock.map { it.row(difference.timestamp, actor) })
        difference.writeOff(plugin, placed, sink)
        // Last, and after the rows: what the neighbours do now is theirs, and the capture files it.
        for (i in positions.indices) if (touched[i]) level.updateNeighboursOnBlockSet(spots[i], before[i].state)
        for ((pos, was) in drained) level.updateNeighboursOnBlockSet(pos, was)
        for ((pos, was) in doused) level.updateNeighboursOnBlockSet(pos, was.state)
        return tally
    }

    /**
     * Once every chunk is done, the running liquid in the chunk that no source feeds any more: a chunk put back
     * first is flowed into again from a neighbour's sources not yet taken. A flow a source still feeds is left
     * to the game.
     */
    fun drainLeft(level: ServerLevel, chunk: ChunkPlan) {
        if (chunk.positions.isEmpty()) return
        val low = maxOf(level.minY, chunk.positions.minOf { it.at.y } - DRAIN_SPAN)
        val high = minOf(level.maxY - 1, chunk.positions.maxOf { it.at.y } + DRAIN_SPAN)
        val seen = HashSet<BlockPos>()
        val orphaned = LinkedHashMap<BlockPos, BlockState>()
        for (x in chunk.chunkX * 16 until chunk.chunkX * 16 + 16) for (z in chunk.chunkZ * 16 until chunk.chunkZ * 16 + 16) {
            for (y in low..high) {
                val pos = BlockPos(x, y, z)
                if (pos in seen || !running(level.getBlockState(pos))) continue
                val (flow, fed) = flowFrom(pos, level, seen)
                if (!fed) orphaned.putAll(flow)
            }
        }
        for (pos in orphaned.keys) level.setBlock(pos, Blocks.AIR.defaultBlockState(), PLACE_FLAGS)
        for ((pos, was) in orphaned) level.updateNeighboursOnBlockSet(pos, was)
    }

    private fun running(state: BlockState) = state.block is LiquidBlock && !state.fluidState.isSource

    // The running liquid joined to `start`, and whether a source of it touches any of it. One too big to walk is
    // taken as fed.
    private fun flowFrom(
        start: BlockPos, level: ServerLevel, seen: MutableSet<BlockPos>,
    ): Pair<Map<BlockPos, BlockState>, Boolean> {
        val fluid = level.getBlockState(start).fluidState.type
        val flow = LinkedHashMap<BlockPos, BlockState>()
        val queue = ArrayDeque(listOf(start))
        seen += start
        var fed = false
        while (queue.isNotEmpty()) {
            val at = queue.removeFirst()
            flow[at] = level.getBlockState(at)
            for (direction in Direction.entries) {
                val near = at.relative(direction)
                // Another region's block cannot be read here, and a source may stand there: left as fed.
                if (!owned(level, near)) return flow to true
                val state = level.getBlockState(near)
                if (!state.fluidState.type.isSame(fluid)) continue
                if (state.fluidState.isSource) fed = true
                else if (state.block is LiquidBlock && seen.add(near)) queue += near
            }
            if (flow.size > FLOW_LIMIT) return flow to true
        }
        return flow to fed
    }

    /**
     * Fire within [DOUSE_REACH] of every plan position, put out once the blocks are in, or it burns them
     * again. Fire on an infiniburn block is somebody's hearth and stays.
     */
    private fun douse(level: ServerLevel, back: List<BlockPos>): List<Pair<BlockPos, Standing>> {
        val out = LinkedHashMap<BlockPos, Standing>()
        for (spot in back) for (pos in BlockPos.betweenClosed(spot.offset(-DOUSE_REACH, -DOUSE_REACH, -DOUSE_REACH), spot.offset(DOUSE_REACH, DOUSE_REACH, DOUSE_REACH))) {
            if (pos in out) continue
            if (!owned(level, pos)) continue
            val state = level.getBlockState(pos)
            if (state.block !is BaseFireBlock) continue
            val below = level.getBlockState(pos.below())
            if (below.`is`(BlockTags.INFINIBURN_OVERWORLD) || below.`is`(BlockTags.INFINIBURN_NETHER) || below.`is`(BlockTags.INFINIBURN_END)) continue
            val at = pos.immutable()
            out[at] = standingAt(level, at, codec)
            level.setBlock(at, Blocks.AIR.defaultBlockState(), PLACE_FLAGS)
        }
        return out.toList()
    }

    /**
     * One entity, by what its oldest row in the window says it was before: brought back if
     * it went, taken away if a player brought it in, changed back or brought back to where it stood. One
     * that is already as it should be is left alone, so a second rollback does nothing twice. A live
     * entity may stand in another region by now, so what is done to it waits for its own thread.
     */
    private fun entity(
        level: ServerLevel, plan: EntityPlan, actor: UUID?, apply: Boolean, tally: Tally,
        seats: MutableList<Pair<UUID, UUID>>, aboard: MutableList<Pair<UUID, UUID>>, brought: MutableSet<UUID>,
    ) {
        val alive = Bukkit.getEntity(plan.uuid)?.takeIf { it.isValid }
        val kind = plan.oldest.kind
        // Gone, or changed or led away and then killed or broken in the same window: brought back as it was
        // before the first change.
        if (alive == null && (kind == EntityKind.REMOVED || kind != EntityKind.CREATED && plan.removed)) {
            tally.entitiesBack++
            plan.bucket?.let { tally.buckets += it }
            if (apply && bringBack(level, plan, actor, tally, seats)) brought += plan.uuid
            return
        }
        when (kind) {
            EntityKind.CREATED -> {
                // Gone already, but what fell out of it lies there: wool and mutton of a sheep the griefer let
                // loose on a roof, which fell off it and died.
                if (alive == null) return run {
                    tally.entitiesAlready++
                    tally.piles += plan.drops
                }
                tally.entitiesTaken++
                if (apply) tally.jobs += EntityJob(alive) { takeAway(alive, plan, actor) }
            }
            EntityKind.REMOVED -> {
                tally.entitiesAlready++
                // Back already, from an earlier rollback: a cart `action:explosion` brought back without the
                // golem killed in it. Who sat in it is on the cart's snapshot alone, taken before the blast
                // threw the golem out, so a golem this run brings back finds its seat through it.
                if (apply) aboard += seatsOf(plan.uuid, nbtOf(plan.before!!))
            }
            else -> {
                if (alive == null) return run { tally.entitiesGoneSince++ }
                tally.entitiesReverted++
                // Whether it already is what it was can only be read on its own thread, so the preview asks
                // there too, and one already as it was is neither counted nor written again.
                tally.jobs += EntityJob(alive) { reverted ->
                    if (asItWas(alive, plan, level.world)) {
                        synchronized(reverted) {
                            reverted.entitiesReverted--
                            reverted.entitiesAlready++
                        }
                    } else {
                        synchronized(reverted) { reverted.piles += plan.drops }
                        if (apply) revert(alive, plan, actor, reverted, level.world)
                    }
                }
            }
        }
    }

    // On the region that owns the place it went from.
    private fun bringBack(level: ServerLevel, plan: EntityPlan, actor: UUID?, tally: Tally, seats: MutableList<Pair<UUID, UUID>>): Boolean {
        val tag = nbtOf(plan.before!!)
        for (key in DYING) tag.remove(key)
        seats += seatsOf(plan.uuid, tag)
        val entity = EntityType.loadEntityRecursive(tag, level, EntitySpawnRequest(EntitySpawnReason.LOAD, true), EntityProcessor.NOP)
        (entity as? NmsLivingEntity)?.let { it.health = it.maxHealth }
        if (entity == null || !level.tryAddFreshEntityWithPassengers(entity, CreatureSpawnEvent.SpawnReason.CUSTOM)) {
            tally.failed++
            plugin.logger.warning("a rollback could not bring back ${plan.type} ${plan.uuid}")
            return false
        }
        slotsBack(plan, actor, tally)
        tally.piles += plan.drops
        filed(plan, EntityKind.CREATED, actor)
        return true
    }

    /**
     * Once the chunk's entities are back, a mob goes back into what it sat in, whichever of the two came back:
     * a cart blown up under a golem, or a golem killed in a cart that stood. One that lived is seated again
     * only from close by, and only where nothing else took its seat. A player is never seated, and nothing is
     * seated beside one: the player's ride would lead it off under their name.
     */
    private fun seat(seats: List<Pair<UUID, UUID>>) {
        for ((riderId, vehicleId) in seats) {
            val rider = Bukkit.getEntity(riderId)?.takeIf { it.isValid && it !is Player && Bukkit.isOwnedByCurrentRegion(it) } ?: continue
            val vehicle = Bukkit.getEntity(vehicleId)?.takeIf { it.isValid && Bukkit.isOwnedByCurrentRegion(it) } ?: continue
            if (rider.isInsideVehicle || vehicle.passengers.any { it is Player }) continue
            if (rider.location.distanceSquared(vehicle.location) > SEAT_REACH * SEAT_REACH) continue
            vehicle.addPassenger(rider)
        }
    }

    // On the entity's own thread. Its slots go with it, and the capture writes them off as it does for
    // any entity taken out of the world.
    private fun takeAway(entity: Entity, plan: EntityPlan, actor: UUID?) {
        if (!entity.isValid) return
        val before = snapshotOf(entity)
        forget(entity.uniqueId)
        entity.remove()
        filed(plan, EntityKind.REMOVED, actor, before = before)
    }

    // On the entity's own thread: what a hand changed goes back, and a mob led away goes back to where it
    // stood, in the world it stood in: one taken through a portal is in another by now. What changes by
    // itself stays as it is now.
    private fun revert(entity: Entity, plan: EntityPlan, actor: UUID?, tally: Tally, home: World) {
        if (!entity.isValid) return
        val handle = (entity as CraftEntity).handle
        val now = snapshotOf(handle) ?: return
        val before = nbtOf(plan.before!!)
        // Set only once the rest is loaded: the load puts back health as `now` read it.
        val heal = healthBack(entity, plan)
        if (plan.healOnly) {
            heal?.let { (entity as LivingEntity).health = it }
            filed(plan, EntityKind.CHANGED, actor, before = now, after = snapshotOf(handle))
            return
        }
        if (plan.oldest.kind == EntityKind.MOVED) {
            heal?.let { (entity as LivingEntity).health = it }
            entity.leaveVehicle()
            // The one who rode it off gets off here; a teleport would carry them back along with it.
            entity.eject()
            (entity as? LivingEntity)?.setLeashHolder(null)
            // Home, it gets back into what it sat in: a cow in a boat the griefer rode off. Whichever of the
            // two gets home second seats them, the other is not there yet. One that did not get home stays out.
            // One let go from a fence is tied to it again.
            homeOf(before, home)?.let { at ->
                entity.teleportAsync(at).thenAccept { arrived ->
                    if (!arrived) return@thenAccept
                    seat(seatsOf(entity.uniqueId, before))
                    knotOf(before)?.let { tieBack(entity, it) }
                }
            }
            filed(plan, EntityKind.MOVED, actor, before = now)
            return
        }
        val merged = nbtOf(now)
        val wanted = keepingOthersMarks(before, merged)
        for (key in wanted.keySet()) if (key !in VOLATILE) merged.put(key, wanted.get(key)!!.copy())
        for (key in merged.keySet().toList()) if (key !in VOLATILE && !wanted.contains(key)) merged.remove(key)
        handle.load(TagValueInput.create(ProblemReporter.DISCARDING, handle.registryAccess(), merged))
        heal?.let { (entity as LivingEntity).health = it }
        slotsBack(plan, actor, tally)
        filed(plan, EntityKind.CHANGED, actor, before = now, after = snapshotOf(handle))
    }

    // On the entity's own thread: led back where it stood, let go and seated as it sat, or every key a hand
    // can change as it was.
    private fun asItWas(entity: Entity, plan: EntityPlan, home: World): Boolean {
        if (!entity.isValid) return true
        val before = nbtOf(plan.before!!)
        if (healthBack(entity, plan) != null) return false
        if (plan.healOnly) return true
        if (plan.oldest.kind == EntityKind.MOVED) {
            val pos = homeOf(before, home)
            // A player aboard is never in the snapshot, so one still riding it is not as it was.
            val seated = listOfNotNull(entity.vehicle?.let { entity.uniqueId to it.uniqueId }) + entity.passengers.map { it.uniqueId to entity.uniqueId }
            val tied = ((entity as CraftEntity).handle as? NmsLeashable)?.leashHolder
            // A fence that is gone cannot be tied to again, and a mob let go there is as it can be.
            val knot = knotOf(before)?.takeIf { fenceAt(entity, it) }
            val leashed = if (knot == null) tied != null else (tied as? LeashFenceKnotEntity)?.pos != knot
            if (pos == null || entity.world != home || seated.toSet() != seatsOf(entity.uniqueId, before).toSet() || leashed) return false
            val at = entity.location
            return abs(at.x - pos.x) < 1 && abs(at.y - pos.y) < 1 && abs(at.z - pos.z) < 1
        }
        val now = snapshotOf(entity) ?: return true
        return !changedBetween(plan.before, now)
    }

    // The health a struck mob had before the blows, where it has less now; health is otherwise left as it is.
    private fun healthBack(entity: Entity, plan: EntityPlan): Double? {
        val living = entity as? LivingEntity ?: return null
        val was = (plan.health ?: return null).toDouble().coerceAtMost(living.getAttribute(Attribute.MAX_HEALTH)?.value ?: 0.0)
        return was.takeIf { it > living.health + 0.01 }
    }

    // The fence it stood tied to: a lead on a knot is kept as the knot's block.
    private fun knotOf(tag: CompoundTag): BlockPos? =
        (tag.get("leash") as? IntArrayTag)?.asIntArray?.takeIf { it.size == 3 }?.let { BlockPos(it[0], it[1], it[2]) }

    // Only to a fence that stands: one broken with the knot is back by now if the same rollback put it back.
    private fun tieBack(entity: Entity, fence: BlockPos) {
        val handle = (entity as CraftEntity).handle
        val level = handle.level() as? ServerLevel ?: return
        if (handle !is NmsLeashable || !fenceAt(entity, fence)) return
        handle.setLeashedTo(LeashFenceKnotEntity.getOrCreateKnot(level, fence), true)
    }

    // Read only where this thread owns it.
    private fun fenceAt(entity: Entity, fence: BlockPos): Boolean =
        Bukkit.isOwnedByCurrentRegion(entity.world, fence.x shr 4, fence.z shr 4) &&
            ((entity as CraftEntity).handle.level().getBlockState(fence).`is`(BlockTags.FENCES))

    private fun homeOf(tag: CompoundTag, world: World): Location? {
        val pos = tag.getListOrEmpty("Pos")
        if (pos.size != 3) return null
        return Location(world, pos.getDoubleOr(0, 0.0), pos.getDoubleOr(1, 0.0), pos.getDoubleOr(2, 0.0))
    }

    // What the entity's own slots did after the moment it went back to: the NBT already holds them as
    // they were, so here they are only written, and what left is followed to whoever has it.
    private fun slotsBack(plan: EntityPlan, actor: UUID?, tally: Tally) {
        val now = System.currentTimeMillis()
        val moves = plan.slots.mapNotNull { posting ->
            val form = formOf(posting.itemFormId) ?: return@mapNotNull null
            val qty = -posting.qty
            tally.traces += Trace(posting.counterparty, posting.itemFormId, qty)
            Transfer(
                Cause.ROLLBACK, if (qty > 0) Void else posting.holder, if (qty > 0) posting.holder else Void,
                form, posting.damage, abs(qty), now, actor = actor, reverts = listOf(posting.ref),
            )
        }
        if (moves.isNotEmpty()) sink(moves)
    }

    private fun filed(plan: EntityPlan, kind: EntityKind, actor: UUID?, before: ByteArray? = null, after: ByteArray? = null) {
        logs.get(plan.at.world)?.submit(
            listOf(EntityChange(plan.at.x, plan.at.y, plan.at.z, kind, Cause.ROLLBACK, plan.type, plan.uuid, actor = actor, before = before, after = after))
        )
    }

    private fun restored(tally: Tally, plan: PositionPlan) {
        tally.restored += plan.at
        tally.breaks += plan.breaks
    }

    /**
     * What a container will hold once the rollback is through, for the preview: what it holds now, or nothing
     * where the block goes back anew or with its tag (`put` empties those), and then the slot postings given
     * back, on a copy that no world knows. [shown] is the block the preview draws there, a chest's half paired.
     */
    private fun contentsAfter(level: ServerLevel, pos: BlockPos, plan: PositionPlan, decision: Decision, shown: BlockState?): Contents? {
        val target = decision.target.takeIf { decision.reshaped }
        val standing = level.getBlockState(pos)
        val state = target?.let { (Bukkit.createBlockData(it) as CraftBlockData).state } ?: standing
        val copy = slotsOf((state.block as? EntityBlock)?.newBlockEntity(pos, state)) ?: return null
        val now = slotsOf(level.getBlockEntity(pos))
        val kept = target == null || decision.settled.back?.payloadBefore == null && standing.block == state.block
        if (now != null && kept) for (i in 0 until minOf(now.size, copy.size)) copy.set(i, now.get(i).copy())
        for (refill in plan.refills) {
            putBack(copy, refill.at.slot, refill.made?.stack ?: codec.decode(refill.form, 1, refill.damage), refill.qty) { codec.encode(it).form.contentEquals(refill.form) }
        }
        return Contents((shown ?: state).asBlockData(), (0 until copy.size).map { CraftItemStack.asBukkitCopy(copy.get(it)) })
    }

    /**
     * The neighbours outside the plan told of what came back beside them, the way the game tells them of any
     * block set: leaves count their way to a log again. One that takes its shape from what is beside it is
     * left as it stands, since what a griefer made of it is a row of its own and in the plan: worked out
     * again it would lose a shape no rule of the game gives, which a builder's tool put there. Before the
     * observers are quietened, which this would set off.
     */
    private fun reshapeAround(level: ServerLevel, put: List<BlockPos>) {
        val planned = put.toHashSet()
        for (pos in planned) {
            val state = level.getBlockState(pos)
            for (face in Direction.entries) {
                val near = pos.relative(face)
                if (near in planned || !owned(level, near)) continue
                if (shapeKeysOf(blockNameOf(level.getBlockState(near).asBlockData().asString)).isNotEmpty()) continue
                level.neighborShapeChanged(face.opposite, near, pos, state, SHAPE_FLAGS, Block.UPDATE_LIMIT - 1)
            }
        }
    }

    /**
     * A player standing where a wall came back is inside it and chokes: lifted to the first space above
     * that holds them. Only players of this region; a mob in a restored wall is pushed out by the world.
     */
    private fun lift(level: ServerLevel, put: List<BlockPos>) {
        if (put.isEmpty()) return
        // The players standing over this chunk's positions, found in its own sections: the world's list of
        // players is every region's.
        val around = AABB(put.first()).let { first -> put.fold(first) { box, pos -> box.minmax(AABB(pos)) } }.inflate(1.0)
        for (player in level.getEntitiesOfClass(ServerPlayer::class.java, around)) {
            val box = player.boundingBox
            if (put.none { box.intersects(AABB(it)) } || level.noCollision(player, box)) continue
            var up = 1.0
            while (box.minY + up < level.maxY && !level.noCollision(player, box.move(0.0, up, 0.0))) up++
            val at = player.bukkitEntity.location
            player.bukkitEntity.teleportAsync(at.clone().add(0.0, floor(box.minY + up) - at.y, 0.0))
        }
    }

    private fun put(level: ServerLevel, pos: BlockPos, state: String?, payload: ByteArray?, keep: Boolean) {
        val next = state?.let { (Bukkit.createBlockData(it) as CraftBlockData).state }
        // A container an earlier rollback already put back and filled, reshaped again by a second one (a chest
        // half paired otherwise): its postings were given back then and are not given again (`keep`: nothing
        // left to refill here), so what it holds now stays in it. Cleared with the tag below, the store went
        // empty. Where postings still refill it they rebuild it whole, and keeping it too would double it.
        val held = (level.getBlockEntity(pos) as? BaseContainerBlockEntity)
            ?.takeIf { keep && (next == null || level.getBlockState(pos).block == next.block) }
            ?.let { box -> List(box.containerSize) { box.getItem(it).copy() } }
        if (next != null) level.setBlock(pos, next, PLACE_FLAGS)
        val entity = level.getBlockEntity(pos) ?: return
        if (payload != null) {
            val tag = nbtOf(payload)
            entity.loadWithComponents(TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), tag))
            // The tag still holds what the block held when the row was written, and the slot postings give
            // that back; loading it as well would hand everything out twice.
            (entity as? Clearable)?.clearContent()
            if (held != null && entity is BaseContainerBlockEntity && entity.containerSize == held.size) held.forEachIndexed(entity::setItem)
            entity.setChanged()
            level.chunkSource.blockChanged(pos)
        }
        // A shelf's logged state shows the books it held, but only the slot postings put books back, each
        // marking its own slot. A slot no posting refills would show a book that is not there, can't be taken
        // and drops nothing, and taking from an empty slot never clears the mark.
        if (entity is ChiseledBookShelfBlockEntity) {
            val shown = level.getBlockState(pos)
            val held = shelfState(shown, entity)
            if (held != shown) level.setBlock(pos, held, PLACE_FLAGS)
        }
    }
}

/** The shelf's state with each slot marked occupied exactly when its block entity holds a book there. */
internal fun shelfState(state: BlockState, shelf: NmsContainer): BlockState =
    ChiseledBookShelfBlock.SLOT_OCCUPIED_PROPERTIES.withIndex()
        .fold(state) { acc, (slot, property) -> acc.setValue(property, !shelf.getItem(slot).isEmpty) }

internal fun refusalOf(query: LookupQuery): String? = when {
    // A player's hands have no position, and a block or a chest undone beside them is a rollback of its own.
    query.crosses && (query.event != null || query.users.isEmpty() || query.radius != null && !query.global || !query.handsOnly) ->
        "action:inventory and action:item roll back what crossed the hands of the players user: names, wherever they were: give user:, and no radius:, event: or other action:."
    query.event != null -> null
    !query.hasFrom -> "A rollback needs time: how far back to undo, for example time:1h."
    query.players.isNotEmpty() -> "player: reads what a player carries and has no place to roll back; use user:."
    query.radius == null && !query.crosses -> "A rollback needs radius: the blocks around you it covers, or user: for all they did."
    query.global && query.users.isEmpty() -> "radius:global undoes what named players did; give user: as well."
    // These narrow only what a lookup shows: a rollback would read past them and undo more, or less, than
    // the lookup it was checked against.
    query.amount != null -> "amount: narrows a lookup to item rows; a rollback does not take it."
    query.rolledBack != null -> "rolledback: narrows what a lookup shows; a rollback does not take it."
    query.steal -> "action:steal is worked out for a lookup only; roll back action:withdraw instead."
    else -> null
}

private fun refused(reason: String) = PreviewResult("refused", reason)

/** The query as [sender] may read it, and the target labelled the way their heading says it: a token for someone hidden from coordinates. */
internal fun previewAsk(sender: CommandSender, target: LookupTarget, query: LookupQuery): Pair<LookupQuery, LookupTarget> {
    val asked = query.copy(hide = Places.hidden(sender))
    return asked to asked.targetOr(target)
}

/**
 * `/pp rollback`, `apply` and `cancel`. A rollback is previewed first and applied on a second word; the
 * preview is the same reading run against the world without touching it, and apply reads it all again.
 */
class Rollbacks(
    private val plugin: Plugin,
    private val ledger: RocksItemLog,
    private val blocks: BlockLogs,
    private val lookups: Lookups,
    private val chunks: ChunkRollback,
    private val confiscations: Confiscations,
    private val codec: ItemFormCodec,
    // Around every reading: what the captures hold back from the journal is filed first, and nothing more
    // is held back until the reading is done. False when some of it could not be filed in time.
    private val holdStill: () -> Boolean = { true },
    private val letGo: () -> Unit = {},
) {
    private val slot = RollbackSlot()
    private val reader = RollbackReader(ledger, blocks) { form, damage, at -> withContents(ledger, codec, form, 1, damage, at) }
    val ghosts = Ghosts(plugin)

    /**
     * [done] hears what the preview would do once it has read it, or why it was refused; a preview waiting for
     * apply is said to lapse [PENDING_MILLIS] after it was read.
     */
    fun preview(sender: CommandSender, where: LookupTarget, wanted: LookupQuery, done: (PreviewResult) -> Unit = {}) {
        // The one place that decides what the sender may read: the heading and every later line of this rollback,
        // apply included (the slot keeps what was asked here), come off this query and target.
        val (query, target) = previewAsk(sender, where, wanted)
        refusalOf(query)?.let {
            sender.say(it)
            done(refused(it))
            return
        }
        val key = keyOf(sender)
        val asked = slot.preview(key, target, query)
        // Once: a failure after the counts were told must not take them back.
        val told = AtomicBoolean()
        run(sender, target, query, apply = false) { result ->
            if (!told.compareAndSet(false, true)) return@run
            if (result.blocks == null) {
                slot.failed(key, asked)
                return@run done(result)
            }
            done(result.copy(expiresAt = (slot.ready(key, asked) ?: asked.at) + PENDING_MILLIS))
        }
    }

    /** When the preview of [player] waiting for apply was asked, or null when none waits. */
    fun pendingSince(player: UUID): Long? = slot.pendingAt(player.toString())

    fun applyPreview(sender: CommandSender) {
        when (val taken = slot.take(keyOf(sender))) {
            Taking.NothingPending -> sender.say("Nothing to apply: preview a rollback with /pp rollback first.")
            Taking.Reading -> sender.say("The preview is still being read; apply once it has reported.")
            Taking.Busy -> sender.say("Another rollback is still running; apply again once it has reported.")
            is Taking.Started -> {
                hide(sender)
                // The permission may have been taken away since the preview: the place and filters stay, the heading is drawn again.
                val (query, target) = previewAsk(sender, taken.asked.target, taken.asked.query)
                run(sender, target, query, apply = true, startedAt = taken.at)
            }
        }
    }

    fun runningSince(): Long? = slot.runningSince()

    fun cancelPreview(sender: CommandSender) {
        if (slot.drop(keyOf(sender))) {
            hide(sender)
            return sender.say("Rollback preview dropped.")
        }
        if (slot.stop()) {
            return sender.say("Stopping the rollback that runs now: the chunks it has not reached yet stay as they are.")
        }
        sender.say("No rollback preview to drop.")
    }

    private fun keyOf(sender: CommandSender) = (sender as? Player)?.uniqueId?.toString() ?: sender.name

    private fun run(
        sender: CommandSender,
        target: LookupTarget,
        query: LookupQuery,
        apply: Boolean,
        startedAt: Long = 0,
        done: (PreviewResult) -> Unit = {},
    ) {
        val release = { if (apply) slot.release(startedAt) }
        plugin.offThread(sender, "the rollback at ${target.label} failed", "The rollback failed; the server log has the details.") {
            // From before the read, which on a long window is most of the time a rollback takes.
            val began = System.nanoTime()
            Debug.log { "rollback ${if (apply) "apply" else "preview"} by ${sender.name} at ${target.label}: $query" }
            try {
                val users = try {
                    lookups.idsOf(query.users)
                } catch (unknown: PfauProtectException) {
                    sender.say(unknown.message!!)
                    done(refused(unknown.message!!))
                    release()
                    return@offThread
                }
                val keeps = lookups.rowFilter(query, rollback = true)
                val now = System.currentTimeMillis()
                val event = query.event
                // One event: a second either side of it, around where it happened. A window that ends in the
                // past, an event's or a span's, treats what came after as somebody's later change, which stops it.
                val from = event?.let { it.at - EVENT_MILLIS } ?: query.fromTs(now)
                val to = event?.let { it.at + EVENT_MILLIS } ?: minOf(query.toTs(now), now)
                val radius = if (event != null) query.radius ?: EVENT_RADIUS else query.radius
                val at = if (event != null) {
                    val world = event.world ?: target.world
                    LookupTarget(world, event.x, event.y, event.z, "event ${event.id} at ${placeText(world, event.x, event.y, event.z, query.hide)}")
                } else target
                Debug.log { "  users $users, window $from..$to, radius $radius around ${at.label}" }
                val since = TIME_FORMAT.format(Instant.ofEpochMilli(from)) +
                    if (query.hasUntil) " until ${TIME_FORMAT.format(Instant.ofEpochMilli(to))}" else ""
                var hands: List<HandMove> = emptyList()
                val readings = try {
                    // The writers run on threads of their own, and what they still hold is history the
                    // rollback would not see; so is a clock's move held back.
                    if (!holdStill()) {
                        // A plan read a move behind a running clock takes the clock's own move for somebody's
                        // later change, and leaves its blocks where they stand.
                        "Rollback refused: a running clock could not file the moves it held back in time, and the journal would be read a move behind; try again.".let {
                            sender.say(it)
                            done(refused(it))
                        }
                        release()
                        return@offThread
                    }
                    ledger.drain()
                    blocks.drain()
                    if (query.crosses) {
                        val spent = HashMap<Any, Int>()
                        val crossings = query.actions.flatMap(::allOf).mapNotNull { Action.of(it.lowercase())?.crossing }
                        val inward = crossings.any { it.inward }
                        val outward = crossings.any { it.outward }
                        val read = users.map { handMoves(ledger, it, from, to, users, spent, inward, outward, keeps::keeps) }
                        hands = read.filterNotNull().flatten()
                        if (null in read) listOf(Refused("those players did more in that window than one rollback reads; narrow the time")) else emptyList()
                    } else if (query.global) {
                        everywhere(users, from, to, keeps)
                    } else {
                        listOf(reader.around(at.world, at.x, at.y, at.z, radius!!, from, to, keeps, column = users.isNotEmpty()))
                    }
                } finally {
                    letGo()
                }
                val where = when {
                    event != null -> at.label
                    query.crosses -> "what crossed the hands of ${query.users.joinToString(", ")} since $since"
                    query.global -> "everything ${query.users.joinToString(", ")} did since $since"
                    else -> "${query.radius} blocks around ${target.label} since $since"
                }
                val refused = readings.filterIsInstance<Refused>().firstOrNull()
                val plans = readings.filterIsInstance<Planned>()
                val positions = plans.sumOf { it.positions }
                val limit = Settings.maxRollbackPositions
                Debug.log {
                    "  read in ${(System.nanoTime() - began) / 1_000_000} ms: ${plans.size} worlds, $positions positions, " +
                        "${refused?.reason?.let { "refused: $it" } ?: "limit $limit"}"
                }
                when {
                    refused != null || positions > limit -> {
                        "Rollback refused: ${(refused ?: reader.tooMany(positions)).reason}.".let {
                            sender.say(it)
                            done(refused(it))
                        }
                        val over = refused?.positions ?: positions.takeIf { it > limit }
                        if (over != null && event == null && !query.global && radius != null) {
                            val pieces = ceil(sqrt(over.toDouble() / limit)).toInt()
                            val side = (2 * radius + 1 + pieces - 1) / pieces
                            sender.say("  cut it into $pieces×$pieces squares: radius:${side / 2} around points $side apart.")
                        }
                        release()
                    }
                    else -> {
                        val leftBefore = if (apply || users.isEmpty()) 0 else reader.leftByThemBefore(plans, users, from)
                        dispatch(sender, plans, where, apply, release, rows = rowsOf(query, target), leftBefore = leftBefore, since = from, began = began, done = done, hands = hands)
                    }
                }
            } catch (failure: Throwable) {
                done(refused("The rollback failed; the server log has the details."))
                release()
                throw failure
            }
        }
    }

    // Every loaded world, read at the positions the players' rows stand at.
    private fun everywhere(users: Set<UUID>, from: Long, now: Long, keeps: RowFilter): List<Reading> {
        val touched = reader.touchedBy(users, from, now)
        Debug.log { "  positions the players touched: ${touched?.mapValues { it.value.size } ?: "more than $MAX_ROLLBACK_ROWS rows, refused"}" }
        if (touched == null) return listOf(Refused("those players did more in that window than one rollback reads; narrow the time"))
        return touched.map { (world, positions) -> reader.at(world, positions, from, now, keeps) }
    }

    private fun dispatch(
        sender: CommandSender,
        plans: List<Planned>,
        where: String,
        apply: Boolean,
        release: () -> Unit,
        rows: String?,
        leftBefore: Int,
        since: Long,
        began: Long,
        done: (PreviewResult) -> Unit,
        hands: List<HandMove> = emptyList(),
    ) {
        val work = plans.mapNotNull { plan -> (Bukkit.getWorld(plan.world) as? CraftWorld)?.handle?.let { it to plan } }
            .flatMap { (level, plan) -> plan.chunks.map { level to it } }
        val blockRows = plans.sumOf { it.rows }
        val slotRows = plans.sumOf { it.postings }
        // The number after its word: "1 rows" and «1 строк» both read wrong.
        val read = tr("rows read: blocks $blockRows, slots $slotRows", "прочитано строк: блоков $blockRows, слотов $slotRows")
        if (work.isEmpty() && plans.all { it.deaths.isEmpty() } && hands.isEmpty()) {
            sender.say("Nothing to roll back: $where.")
            done(PreviewResult("ready", "Nothing to roll back: $where.", PreviewBlocks(0, 0, 0), 0, PreviewEntities(0, 0, 0, 0)))
            release()
            return
        }
        val total = Tally()
        total.since = since
        total.deaths += plans.flatMap { it.deaths }
        total.hands += hands
        total.slots += hands.count { it.back }
        val run = Run(sender, total, read, where, apply, rows, leftBefore, began, done)
        // Where the piles to take back fell, held with the rest: a pile in a chunk nobody is near reads as gone,
        // and would be given out of nothing while it still lies there.
        val fell = hands.flatMap { it.piles } + plans.flatMap { plan -> plan.deaths.map { WorldBlock(plan.world, it.x, it.y, it.z) } }
        val piles = if (!apply) emptyList() else fell
            .mapNotNull { at -> (Bukkit.getWorld(at.world) as? CraftWorld)?.handle?.let { it to (at.x shr 4 to (at.z shr 4)) } }
            .distinct()
            .filter { (level, chunk) -> work.none { (l, w) -> l == level && w.chunkX == chunk.first && w.chunkZ == chunk.second } }
            .map { (level, chunk) -> level to ChunkPlan(chunk.first, chunk.second, emptyList()) }
        val hold = ChunkHold(work + piles)
        if (!hold.take()) {
            "Rollback refused: the chunks it works in did not load within ${LOAD_MILLIS / 1000} s.".let {
                sender.say(it)
                done(refused(it))
            }
            release()
            return
        }
        try {
            // Only deaths or hands to give back for, and no place to touch: straight on to them.
            if (work.isEmpty()) run.finishing(run.freeing(release, hold)) else run.start(work, release, hold)
        } catch (failure: Throwable) {
            hold.release()
            throw failure
        }
    }

    // The liquid left running, every chunk on its own region, once all of them are put back.
    private fun drainAll(work: List<Pair<ServerLevel, ChunkPlan>>, apply: Boolean, then: () -> Unit) {
        if (!apply) return then()
        val left = AtomicInteger(work.size)
        for ((level, chunk) in work) {
            level.`canvas$loadOrRunAtChunksAsync`(chunk.chunkX, chunk.chunkX, chunk.chunkZ, chunk.chunkZ, Priority.NORMAL) {
                try {
                    chunks.drainLeft(level, chunk)
                } catch (failure: Throwable) {
                    plugin.logger.log(Level.WARNING, "a rollback could not drain the chunk at ${chunk.chunkX} ${chunk.chunkZ}", failure)
                } finally {
                    if (left.decrementAndGet() == 0) then()
                }
            }
        }
    }

    // Live entities are worked on their own threads once every chunk is done; the rest waits for them.
    private fun entityJobs(total: Tally, then: () -> Unit) {
        val jobs = synchronized(total) { total.jobs.toList() }
        if (jobs.isEmpty()) return then()
        val left = AtomicInteger(jobs.size)
        val done = { if (left.decrementAndGet() == 0) then() }
        for (job in jobs) {
            job.entity.scheduler.run(plugin, {
                try {
                    job.run(total)
                } catch (failure: Throwable) {
                    plugin.logger.log(Level.SEVERE, "a rollback could not change ${job.entity.uniqueId}", failure)
                    synchronized(total) { total.failed++ }
                } finally {
                    done()
                }
            }, done) ?: done()
        }
    }

    private fun hide(sender: CommandSender) {
        (sender as? Player)?.let(ghosts::hide)
    }

    /** One rollback from its reading on: what it reports and to whom, and the tally its chunks add to. */
    private inner class Run(
        val sender: CommandSender,
        val total: Tally,
        val read: String,
        val where: String,
        val apply: Boolean,
        val rows: String?,
        // Positions that stood as the rolled-back players left them when the window opened.
        val leftBefore: Int,
        // When its read began, for the time the whole of it took.
        val began: Long,
        val done: (PreviewResult) -> Unit,
    ) {
        val actor = (sender as? Player)?.uniqueId

        // Held through the taking back too: the piles it takes back lie in these chunks, and taking them is
        // queued on the global region and then on the pile's own, after this returns. The chunks must stay
        // loaded until then, or the piles read as gone while they still lie there.
        fun freeing(release: () -> Unit, hold: ChunkHold): () -> Unit = {
            release()
            Bukkit.getGlobalRegionScheduler().runDelayed(plugin, { hold.release() }, HOLD_LINGER_TICKS)
        }

        fun start(work: List<Pair<ServerLevel, ChunkPlan>>, release: () -> Unit, hold: ChunkHold) {
            val freed = freeing(release, hold)
            val left = AtomicInteger(work.size)
            val progress = Progress((sender as? Player)?.takeIf { apply }, work.size)
            val done = {
                val n = left.decrementAndGet()
                progress.step(work.size - n)
                if (n == 0) drainAll(work, apply) { entityJobs(total) { finishing(freed) } }
            }
            // A few chunks at a time, each starting the next as it ends: a /pp cancel then reaches the chunks not
            // begun yet, and a big rollback does not land on every region in the same tick.
            val queue = ConcurrentLinkedQueue(work)
            val planned = work.flatMapTo(HashSet()) { (_, chunk) -> chunk.positions.map { it.at } }
            fun next() {
                while (true) {
                    val (level, chunk) = queue.poll() ?: return
                    if (apply && slot.stopRequested) {
                        total.add(Tally().apply { skipped = chunk.positions.size })
                        done()
                        continue
                    }
                    // Loaded by the hold, so this runs on the chunk's region rather than waiting for a load.
                    level.`canvas$loadOrRunAtChunksAsync`(
                        chunk.chunkX - 1, chunk.chunkX + 1, chunk.chunkZ - 1, chunk.chunkZ + 1, Priority.NORMAL,
                    ) {
                        try {
                            total.add(chunks.run(level, chunk, actor, apply, planned))
                        } catch (failure: Throwable) {
                            plugin.logger.log(Level.SEVERE, "a rollback chunk at ${chunk.chunkX} ${chunk.chunkZ} failed", failure)
                            total.add(Tally().apply { failed = chunk.positions.size })
                        } finally {
                            done()
                            next()
                        }
                    }
                    return
                }
            }
            repeat(minOf(CONCURRENT_CHUNKS, work.size)) { next() }
        }

        // Following what was given back to whoever holds it reads the ledger, which a region thread may not.
        fun finishing(release: () -> Unit) {
            plugin.offThread(
                sender,
                "taking back what the rollback at $where gave back failed",
                "Taking back what the rollback gave back failed; the server log has the details.",
            ) {
                try {
                    finish()
                } catch (failure: Throwable) {
                    done(refused("The rollback failed; the server log has the details."))
                    throw failure
                } finally {
                    Metrics.rollbacks.labelValues(if (apply) "apply" else "preview").observe((System.nanoTime() - began) / 1e9)
                    release()
                }
            }
        }

        private fun finish() {
            val owed = owedFor(ledger, total)
            report()
            if (!apply) (sender as? Player)?.let { ghosts.show(it, total.ghosts, total.contents) }
            // A killed player gets back what fell out of them, wherever it went.
            for (death in total.deaths.distinctBy { it.eventId to it.uuid }) {
                val fallen = Fallen(ledger, death)
                val back = fallen.restitution()
                if (back.isEmpty()) continue
                val victim = nameOrId(death.uuid)
                sender.sayNamed("  ${if (apply) "giving back" else "would give back"} to $victim what they lost: ${confiscations.describe(back, Places.hidden(sender))}")
                if (apply) confiscations.restore(death.uuid, back, actor, sender, fallen.births().values.flatten(), fallen.slots(), death.timestamp)
            }
            // What crossed a player's hands: one line each way per player, then each crossing on its own.
            for ((player, moves) in total.hands.groupBy { it.player }) {
                val who = nameOrId(player)
                val (back, away) = moves.partition { it.back }
                if (back.isNotEmpty()) {
                    sender.sayNamed("  ${if (apply) "giving back" else "would give back"} to $who what they lost: ${confiscations.describe(merged(back.flatMap { it.owed }), Places.hidden(sender))}")
                }
                if (away.isNotEmpty()) {
                    val whom = confiscations.describe(merged(away.flatMap { it.owed }), Places.hidden(sender))
                    sender.sayNamed(if (apply) "  taking back from $whom:" else "  would take back from $whom.")
                }
                if (!apply) continue
                for (move in back) confiscations.restore(player, move.owed, actor, sender, move.marks, move.slots, move.at)
                for (move in away) confiscations.takeAway(move.owed, move.marks, actor, sender)
            }
            // A mob let out of a bucket is no longer in it: the bucket with the mob for the one it was before.
            for (bucket in total.buckets) {
                val who = nameOrId(bucket.player)
                val swap = "${confiscations.name(bucket.withMob)} from $who for ${confiscations.name(bucket.empty)}"
                if (!apply) {
                    sender.sayNamed("  would swap back $swap.")
                    continue
                }
                sender.sayNamed("  swapping back $swap:")
                confiscations.exchange(bucket.player, bucket.withMob, bucket.empty, actor, sender)
            }
            if (owed.isEmpty()) return
            val whom = confiscations.describe(owed, Places.hidden(sender))
            if (!apply) {
                sender.sayNamed("  would take back from $whom.")
                return
            }
            sender.sayNamed("  taking back from $whom:")
            confiscations.take(owed, actor, sender)
        }

        private fun report() {
            fun parts(vararg counts: Pair<Int, String>) = counts.filter { it.first > 0 }.joinToString(" · ") { "${it.second} ${it.first}" }
            val blocks = parts(
                total.changed to (if (apply) tr("put back", "возвращено") else tr("to change", "изменится")),
                total.unchanged to tr("already as they were", "уже как были"),
                total.conflicts to tr("stopped by a later change", "остановлено поздней переменой"),
            )
            val slots = parts(total.slots to (if (apply) tr("given back", "возвращено") else tr("to give back", "вернуть")))
            val entities = parts(
                total.entitiesBack to (if (apply) tr("brought back", "возвращено") else tr("to bring back", "вернуть")),
                total.entitiesTaken to (if (apply) tr("taken away", "убрано") else tr("to take away", "убрать")),
                total.entitiesReverted to (if (apply) tr("changed back", "изменено обратно") else tr("to change back", "изменить обратно")),
                total.entitiesAlready to tr("already as they were", "уже как были"),
            )
            val title = if (apply) tr("Rolled back", "Откачено") else tr("Rollback preview", "Предпросмотр отката")
            sender.sendMessage(Component.text().append(Ui.text("PfauProtect · ", Ui.FAINT)).append(Ui.text("$title: ")).append(Ui.text(Texts.translate(where), Ui.MUTED)).build())
            for ((label, counts) in listOf(tr("blocks", "блоки") to blocks, tr("slots", "слоты") to slots, tr("entities", "сущности") to entities)) {
                if (counts.isNotEmpty()) sender.sendMessage(Component.text().append(Ui.text("  $label: ", Ui.MUTED)).append(Ui.text(counts)).build())
            }
            if (!apply) {
                done(
                    PreviewResult(
                        "ready", null, PreviewBlocks(total.changed, total.unchanged, total.conflicts), total.slots,
                        PreviewEntities(total.entitiesBack, total.entitiesTaken, total.entitiesReverted, total.entitiesAlready),
                    )
                )
                sender.sendMessage(Ui.text("  " + read, Ui.FAINT))
                if (leftBefore > 0) sender.say(
                    "  the window may be shorter than a full rollback needs: $leftBefore of these positions stood " +
                        "as the same player had left them when it opened, and go back to that; a longer time: reaches further.",
                )
                val minutes = PENDING_MILLIS / 60_000
                if (sender !is Player) {
                    sender.say("  /pp apply within $minutes minutes runs it, /pp cancel drops it${if (rows == null) "" else "; /pp lookup with the same words shows the rows"}.")
                    return
                }
                val buttons = Component.text().append(Ui.text("  "))
                    .append(Ui.button(tr("[apply]", "[применить]"), "/pp apply", Ui.GAINED, tr("Run this rollback", "Выполнить откат"), "/pp apply"))
                    .append(Ui.text(" "))
                    .append(Ui.button(tr("[cancel]", "[отменить]"), "/pp cancel", Ui.LOST, tr("Drop the preview", "Сбросить предпросмотр"), "/pp cancel"))
                if (rows != null) buttons.append(Ui.text(" "))
                    .append(Ui.button(tr("[rows]", "[строки]"), rows, Ui.WHO, tr("The rows it undoes", "Строки, которые он отменяет"), rows))
                buttons.append(Ui.text(tr("  expires in $minutes min", "  действует $minutes мин"), Ui.FAINT))
                sender.sendMessage(buttons.build())
                return
            }
            if (total.entitiesGoneSince > 0) sender.say("  ${total.entitiesGoneSince} entities to change back are gone since.")
            if (total.missed > 0) sender.say("  ${total.missed} slot postings found no room or nothing left to take out.")
            if (total.failed > 0) sender.say("  ${total.failed} positions failed; the server log has the details.")
            if (total.skipped > 0) sender.say("  stopped by /pp cancel: ${total.skipped} positions in chunks it had not reached are left as they were.")
        }
    }

    // The lookup that shows what a rollback undoes. None for a global rollback, which reads every loaded world
    // and the containers the players' own rows reach, where a global lookup reads only this world's actor index;
    // nor for an event, which is read around the event and not where the preview was asked.
    private fun rowsOf(query: LookupQuery, target: LookupTarget): String? =
        if (query.global || query.event != null) null else query.pageCommand(target, 1)
}

/** How far an apply has got, above the hotbar of whoever ran it, at most a few times a second. */
private class Progress(private val player: Player?, private val chunks: Int) {
    private val shown = AtomicLong()

    fun step(done: Int) {
        if (player == null) return
        val now = System.currentTimeMillis()
        val last = shown.get()
        if (done < chunks && (now - last < PROGRESS_MILLIS || !shown.compareAndSet(last, now))) return
        val percent = done * 100 / chunks
        player.sendActionBar(Ui.text(tr("Rollback: $percent% ($done/$chunks chunks)", "Откат: $percent% ($done/$chunks чанков)"), Ui.CHANGED))
    }
}

private const val PROGRESS_MILLIS = 250L
