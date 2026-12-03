package io.pfaumc.pfauprotect.capture.block

import io.pfaumc.pfauprotect.T0
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.model.EntityKind
import io.pfaumc.pfauprotect.model.WorldBlock
import io.pfaumc.pfauprotect.storage.BlockChange
import io.pfaumc.pfauprotect.storage.EntityChange
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class PistonCyclesTest {
    private val world: UUID = UUID.fromString("00000000-0000-4000-8000-000000000004")

    // A stone in front of a piston, carried from one position to the next: `name` tells two moves that
    // change the same apart, as the player they name does.
    private fun carried(name: String, from: Int, to: Int) = PistonMove(
        name,
        mapOf(
            WorldBlock(world, from, 64, 0) to ("minecraft:stone" to "minecraft:air"),
            WorldBlock(world, to, 64, 0) to ("minecraft:air" to "minecraft:stone"),
        ),
    )

    private class Driven(world: UUID) {
        var now = T0
        val cycles = PistonCycles { now }
        val base = WorldBlock(world, 0, 64, 0)
        val filed = ArrayList<String>()

        fun move(move: PistonMove?, extending: Boolean, idle: Boolean = false, name: String = move!!.signature) {
            now += 150
            cycles.move(base, extending, idle, move) { filed += name }.forEach { it() }
        }

        fun stop() {
            now += PISTON_CYCLE_MILLIS + 1
            for (quiet in cycles.quiet()) cycles.takeQuiet(quiet).forEach { it() }
        }
    }

    // An idle clock moved its piston six times a second, every move a row, all day long.
    @Test
    fun `a piston repeating its round is filed once and ends where it stopped`() {
        val out = carried("out", 1, 2)
        val back = carried("in", 2, 1)
        val piston = Driven(world)

        repeat(5) {
            piston.move(out, true)
            piston.move(back, false)
        }
        piston.move(out, true)
        assertEquals(listOf("out", "in"), piston.filed)
        // Stopped out, while the journal ends in: the last move is filed after all, and only once.
        piston.stop()
        piston.stop()
        assertEquals(listOf("out", "in", "out"), piston.filed)

        piston.filed.clear()
        repeat(3) {
            piston.move(back, false)
            piston.move(out, true)
        }
        // Stopped where the journal already ends.
        piston.stop()
        assertEquals(listOf("in", "out"), piston.filed)

        piston.filed.clear()
        piston.move(back, false)
        piston.move(out, true)
        piston.move(back, false)
        // Somebody else drives it now: the held move goes first, then the new one is filed.
        piston.move(carried("out by bob", 1, 2), true)
        assertEquals(listOf("in", "out", "in", "out by bob"), piston.filed)
    }

    // A player breaks the stone where a held move left it: the break's row would sort ahead of the move
    // filed after it, and the journal would end with a stone in an empty place.
    @Test
    fun `a held move is filed ahead of any other row of its positions`() {
        val out = carried("out", 1, 2)
        val back = carried("in", 2, 1)
        val piston = Driven(world)
        piston.move(out, true)
        piston.move(back, false)
        piston.move(out, true)
        assertEquals(listOf("out", "in"), piston.filed)

        assertTrue(piston.cycles.heldOver(WorldBlock(world, 5, 64, 0)).isEmpty())
        piston.cycles.heldOver(WorldBlock(world, 2, 64, 0)).forEach { it() }
        assertEquals(listOf("out", "in", "out"), piston.filed)
        // Handed out once: neither the clock stopping nor another row there files it again.
        assertTrue(piston.cycles.heldOver(WorldBlock(world, 2, 64, 0)).isEmpty())
        piston.stop()
        assertEquals(listOf("out", "in", "out"), piston.filed)
    }

    // A mob dying by a clock is written off the region threads; filing the held move from there read the
    // world, threw, and lost the mob's row and the move with it.
    @Test
    fun `an entity row leaves a held move for the block row or the clock stopping`() {
        val piston = Driven(world)
        piston.move(carried("out", 1, 2), true)
        piston.move(carried("in", 2, 1), false)
        piston.move(carried("out", 1, 2), true)
        val died = EntityChange(2, 64, 0, EntityKind.REMOVED, Cause.ENTITY_KILLED, "minecraft:zombie", UUID.randomUUID(), T0)
        assertTrue(piston.cycles.heldBefore(world, died).isEmpty())

        val broken = BlockChange(2, 64, 0, "minecraft:stone", "minecraft:air", Cause.BLK_PLAYER_BREAK, timestamp = T0)
        piston.cycles.heldBefore(world, broken).forEach { it() }
        assertEquals(listOf("out", "in", "out"), piston.filed)
    }

    // Two clocks over one stone: the second piston's claim on the position must not hide the first one's,
    // and their moves go in in the order they were made.
    @Test
    fun `moves two pistons hold over one position are all filed, oldest first`() {
        var now = T0
        val cycles = PistonCycles { now }
        val first = WorldBlock(world, 0, 64, 0)
        val second = WorldBlock(world, 0, 64, 5)
        val filed = ArrayList<String>()
        fun move(base: WorldBlock, move: PistonMove, extending: Boolean, name: String) {
            now += 50
            cycles.move(base, extending, false, move) { filed += name }.forEach { it() }
        }
        val out = carried("out", 1, 2)
        val back = carried("in", 2, 1)
        move(first, out, true, "first out")
        move(first, back, false, "first in")
        move(second, out, true, "second out")
        move(second, back, false, "second in")
        move(first, out, true, "first out again")
        move(second, out, true, "second out again")
        assertEquals(listOf("first out", "first in", "second out", "second in"), filed)

        cycles.heldOver(WorldBlock(world, 2, 64, 0)).forEach { it() }
        assertEquals(listOf("first out again", "second out again"), filed.drop(4))
        assertTrue(cycles.heldOver(WorldBlock(world, 2, 64, 0)).isEmpty())
    }

    // A rollback of a running clock read the journal a move behind the world and took the stone it was
    // to put back for somebody's later change.
    @Test
    fun `a paused clock has its held moves filed and holds nothing more back`() {
        val out = carried("out", 1, 2)
        val back = carried("in", 2, 1)
        val piston = Driven(world)
        piston.move(out, true)
        piston.move(back, false)
        piston.move(out, true)

        val holding = piston.cycles.pause()
        assertEquals(listOf(piston.base), holding)
        piston.cycles.takeHeld(piston.base).forEach { it() }
        piston.move(back, false)
        piston.move(out, true)
        assertEquals(listOf("out", "in", "out", "in", "out"), piston.filed)

        piston.cycles.resume()
        piston.move(back, false)
        piston.move(out, true)
        assertEquals(listOf("out", "in", "out", "in", "out"), piston.filed)
    }

    // A flying machine stuck at a wall: one piston pushes the blocks on, the other drags them back, so each
    // piston repeats its own move without ever making a round of it. Every move has to be filed.
    @Test
    fun `a piston pushing the same way over and over is filed every time`() {
        val piston = Driven(world)
        repeat(4) { piston.move(carried("push", 1, 2), true) }
        assertEquals(4, piston.filed.size)
    }

    @Test
    fun `a piston pushing nothing is filed neither going out nor coming back`() {
        val piston = Driven(world)
        piston.move(null, true, idle = true, name = "out")
        piston.move(null, false, idle = true, name = "in")
        // A head that went out pushing a block is filed coming back, though it pulls nothing.
        piston.move(carried("push", 1, 2), true)
        piston.move(null, false, idle = true, name = "back")
        assertEquals(listOf("push", "back"), piston.filed)
    }

    // A sticky piston on a short pulse spits its stone and goes back in with no event; the next push finds
    // nothing in front, and the pull after it brings the stone back. Seen from here the round is three
    // moves. The idle push is filed the first time round all the same: the journal still has the piston
    // out from the push before, and a rollback reading it would put the piston back standing out.
    @Test
    fun `a sticky piston spitting its block is one round of three moves`() {
        val head = "minecraft:piston_head[facing=east,short=false,type=sticky]"
        val inside = "minecraft:sticky_piston[extended=false,facing=east]"
        val outside = "minecraft:sticky_piston[extended=true,facing=east]"
        val base = WorldBlock(world, 0, 64, 0)
        val front = WorldBlock(world, 1, 64, 0)
        val beyond = WorldBlock(world, 2, 64, 0)
        val push = PistonMove(
            "push",
            mapOf(
                front to ("minecraft:stone" to head),
                beyond to ("minecraft:air" to "minecraft:stone"),
                base to (inside to outside),
            ),
        )
        val idle = PistonMove("idle", mapOf(front to ("minecraft:air" to head), base to (inside to outside)))
        val pull = PistonMove(
            "pull",
            mapOf(
                beyond to ("minecraft:stone" to "minecraft:air"),
                front to ("minecraft:air" to "minecraft:stone"),
                base to (outside to inside),
            ),
        )
        val piston = Driven(world)
        repeat(10) {
            piston.move(push, true)
            piston.move(idle, true, idle = true)
            piston.move(pull, false)
        }
        assertEquals(listOf("push", "idle", "pull"), piston.filed)
        piston.stop()
        assertEquals(listOf("push", "idle", "pull"), piston.filed)
    }
}
