package io.pfaumc.pfauprotect.command

import io.pfaumc.pfauprotect.AIR
import io.pfaumc.pfauprotect.BothPlanes
import io.pfaumc.pfauprotect.STONE
import io.pfaumc.pfauprotect.T0
import io.pfaumc.pfauprotect.alice
import io.pfaumc.pfauprotect.bob
import io.pfaumc.pfauprotect.model.Cause
import io.pfaumc.pfauprotect.storage.BlockChange
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.util.UUID

private val carol: UUID = UUID.fromString("00000000-0000-4000-8000-0000000000c3")
private val ORES = mapOf("diamond" to listOf("diamond_ore", "deepslate_diamond_ore"), "gold" to listOf("gold_ore"))

class XrayTest : BothPlanes() {
    private var ts = T0

    private fun broke(player: UUID, block: String, x: Int, y: Int, z: Int) {
        log.submit(listOf(BlockChange(x, y, z, block, AIR, Cause.BLK_PLAYER_BREAK, ts++, actor = player)))
    }

    private fun tunnel(player: UUID, blocks: Int, z: Int) = repeat(blocks) { broke(player, STONE, it, 12, z) }

    // Ore touching by a corner is one vein, as a vein is generated; a vein mined twice over is still one.
    @Test
    fun `ore that touches is one vein`() {
        assertEquals(2, veins(setOf(Triple(0, 0, 0), Triple(1, 1, 1), Triple(0, 1, 0), Triple(5, 0, 0))))
    }

    // A tunnel through rock finds a vein now and then; someone who sees through stone digs straight from one to
    // the next. Little rock says nothing either way, so that player goes last whatever their rate.
    @Test
    fun `players are ranked by veins per rock, the ones with little rock last`() {
        tunnel(alice, 1000, 0)
        broke(alice, "minecraft:diamond_ore", 0, 11, 0)
        broke(alice, "minecraft:deepslate_diamond_ore", 1, 11, 0)
        broke(alice, "minecraft:diamond_ore", 50, 11, 0)
        // More veins than Carol's, in more rock: the rate, not the count, puts Carol first.
        broke(alice, "minecraft:diamond_ore", 100, 11, 0)
        broke(alice, "minecraft:diamond_ore", 150, 11, 0)
        broke(alice, "minecraft:diamond_ore", 200, 11, 0)
        tunnel(carol, 300, 10)
        listOf(0, 20, 40).forEach { broke(carol, "minecraft:diamond_ore", it, 11, 10) }
        broke(carol, "minecraft:diamond_ore", 0, 11, 10) // put back and mined again: one block, one vein
        broke(carol, "minecraft:gold_ore", 5, 11, 10)
        tunnel(bob, 20, 20)
        broke(bob, "minecraft:diamond_ore", 0, 11, 20)
        log.drain()

        val (miners, whole) = digging(log, ORES, listOf("stone"), 0..Long.MAX_VALUE, emptySet())
        val ranks = ranked(miners, "diamond", 200)

        assertEquals(true, whole)
        assertEquals(listOf(carol, alice, bob), ranks.map { it.player })
        assertEquals(Ore(3, 3), ranks[0].ores["diamond"])
        assertEquals(Ore(1, 1), ranks[0].ores["gold"])
        assertEquals(Ore(6, 5), ranks[1].ores["diamond"])
        assertEquals(listOf(300, 1000, 20), ranks.map { it.rock })
        assertEquals(listOf(carol), ranked(miners, "gold", 200).map { it.player })
        // Named players only, as `user:` asks.
        val bobs = digging(log, ORES, listOf("stone"), 0..Long.MAX_VALUE, setOf(bob)).first
        assertEquals(listOf(bob), bobs.map { it.player })
    }

    // A stone generator mined in one spot is one block of rock: thousands of breaks there would hide a miner's rate.
    @Test
    fun `rock broken over and over in one spot counts once`() {
        repeat(500) { broke(alice, STONE, 0, 12, 0) }
        broke(alice, STONE, 1, 12, 0)
        broke(alice, "minecraft:diamond_ore", 0, 11, 0)
        log.drain()

        val (miners, _) = digging(log, ORES, listOf("stone"), 0..Long.MAX_VALUE, emptySet())

        assertEquals(listOf(2), miners.map { it.rock })
    }

    @Test
    fun `include picks the group by its name or one of its blocks`() {
        assertEquals("diamond", groupAsked(LookupQuery(), ORES).getOrThrow())
        assertEquals("gold", groupAsked(LookupQuery(included = listOf("gold")), ORES).getOrThrow())
        assertEquals("diamond", groupAsked(LookupQuery(included = listOf("deepslate_diamond_ore")), ORES).getOrThrow())
        assertEquals("emerald", groupAsked(LookupQuery(included = listOf("emerald")), ORES).exceptionOrNull()?.message)
    }
}
