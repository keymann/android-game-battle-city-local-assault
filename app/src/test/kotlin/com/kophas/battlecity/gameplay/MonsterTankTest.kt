package com.kophas.battlecity.gameplay

import com.kophas.battlecity.ai.AiDirector
import com.kophas.battlecity.ai.AiFixture
import com.kophas.battlecity.ai.AiFixture.readyTank
import com.kophas.battlecity.ai.NavGrid
import com.kophas.battlecity.ai.TankAi
import com.kophas.battlecity.core.Constants
import com.kophas.battlecity.core.Direction
import com.kophas.battlecity.map.Rng
import com.kophas.battlecity.map.TileMap
import com.kophas.battlecity.map.TileType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** COM 전용 탱크 넷의 규칙과 행동. */
class MonsterTankTest {

    private val tick = Constants.TICK_SECONDS

    private fun GameWorld.run(seconds: Float, each: () -> Unit = {}) {
        repeat((seconds * Constants.LOGIC_HZ).toInt()) {
            each()
            update(tick)
        }
    }

    private fun aiFor(world: GameWorld, tank: Tank, attacksBase: Boolean = true): TankAi =
        TankAi(NavGrid(world.map), AiFixture.settings, Rng(7L)).apply {
            attach(tank, AiFixture.settings.profileOf(tank.type), attacksBase = attacksBase)
        }

    private fun wall(world: GameWorld, blockX: Int, blockY: Int, type: TileType) {
        for (dy in 0..1) for (dx in 0..1) world.map.setType(blockX * 2 + dx, blockY * 2 + dy, type)
    }

    // --- 연사형 -----------------------------------------------------------

    @Test
    fun `연사형은 세 발을 몰아 쏘고 쉰다`() {
        val world = AiFixture.world()
        val twin = world.readyTank(3, 1, type = Tank.Type.TWIN)
        val shotAt = ArrayList<Int>()
        var now = 0
        world.run(3f) {
            if (world.fire(twin) != null) shotAt += now
            now++
        }
        assertTrue("$shotAt", shotAt.size >= 4)
        val burst = shotAt[2] - shotAt[0]
        val rest = shotAt[3] - shotAt[2]
        assertTrue("세 발이 늘어졌다 $shotAt", burst <= 30)
        assertTrue("쉬지 않는다 $shotAt", rest > burst)
    }

    // --- 저격형 -----------------------------------------------------------

    @Test
    fun `저격형 포탄은 보통 포탄보다 빠르지만 관통탄을 넘지 않는다`() {
        // 참가자 화면은 관통탄 속도까지만 같은 포탄으로 이어 그린다.
        val world = AiFixture.world()
        val normal = world.fire(world.readyTank(1, 1))!!.speed
        val sniper = world.fire(world.readyTank(3, 1, type = Tank.Type.SNIPER))!!.speed
        assertTrue(sniper > normal)
        assertTrue(sniper <= AiFixture.balance.units.piercingProjectileSpeed)
    }

    @Test
    fun `저격형은 다가온 상대에게서 물러난다`() {
        val world = AiFixture.world()
        val sniper = world.readyTank(4, 4, type = Tank.Type.SNIPER)
        world.readyTank(4, 6, faction = Tank.Faction.PLAYER)
        val ai = aiFor(world, sniper)
        val before = sniper.y
        world.run(0.5f) { ai.update(world, sniper, tick) }
        assertEquals(TankAi.State.AVOID, ai.state)
        assertTrue("물러나지 않았다", sniper.y < before)
    }

    // --- 돌격형 -----------------------------------------------------------

    @Test
    fun `돌격형은 먼저 멈춰 서고 나서 달려 들이받는다`() {
        val world = AiFixture.world()
        val ram = world.readyTank(4, 1, type = Tank.Type.RAM)
        val victim = world.readyTank(4, 5, faction = Tank.Faction.PLAYER)
        val start = ram.y

        assertTrue(world.activateSpecial(ram))
        world.run(ram.specialWindup - 0.1f)
        assertEquals("예고 동안은 서 있어야 한다", start, ram.y, 0.01f)
        assertEquals(victim.maxHp, victim.hp)

        world.run(1.5f)
        assertTrue("부딪히지 않았다", victim.hp < victim.maxHp)
        assertTrue("한 번에 죽이면 안 된다", victim.alive)
        assertFalse("부딪힌 뒤에도 달린다", ram.charging)
        assertFalse(ram.overlaps(victim))
    }

    @Test
    fun `돌격 중에는 방향을 못 바꾼다`() {
        val world = AiFixture.world()
        val ram = world.readyTank(4, 1, type = Tank.Type.RAM)
        world.activateSpecial(ram)
        world.steer(ram, Direction.LEFT)
        assertEquals(Direction.DOWN, ram.direction)
    }

    @Test
    fun `돌격은 벽돌을 뚫고 강철에서 멈춘다`() {
        val world = AiFixture.world()
        val ram = world.readyTank(4, 1, type = Tank.Type.RAM)
        wall(world, 4, 2, TileType.BRICK)
        wall(world, 4, 4, TileType.STEEL)
        world.activateSpecial(ram)
        world.run(1.5f)
        assertEquals(TileType.EMPTY, world.tileAt(8, 4))
        assertEquals(TileType.STEEL, world.tileAt(8, 8))
        assertEquals("강철 바로 앞에 서야 한다", 3 * Constants.BLOCK_PX, ram.y, 1f)
    }

    @Test
    fun `돌격형 AI 는 줄이 맞으면 달린다`() {
        val world = AiFixture.world()
        val ram = world.readyTank(4, 1, type = Tank.Type.RAM)
        world.readyTank(4, 5, faction = Tank.Faction.PLAYER)
        val ai = aiFor(world, ram)
        var charged = false
        world.run(1f) {
            ai.update(world, ram, tick)
            charged = charged || ram.charging
        }
        assertTrue(charged)
    }

    // --- 자폭형 -----------------------------------------------------------

    @Test
    fun `자폭형은 붙으면 불을 붙이고 잠시 뒤 터진다`() {
        val world = AiFixture.world()
        val bomber = world.readyTank(4, 3, type = Tank.Type.BOMBER)
        val victim = world.readyTank(4, 4, faction = Tank.Faction.PLAYER)
        val ai = aiFor(world, bomber)

        world.run(0.5f) { ai.update(world, bomber, tick) }
        assertTrue("불이 안 붙었다", bomber.fused)
        assertEquals("터지기 전에는 다치지 않는다", victim.maxHp, victim.hp)

        world.run(1.4f) { ai.update(world, bomber, tick) }
        assertFalse(bomber.alive)
        assertTrue(victim.hp < victim.maxHp)
    }

    @Test
    fun `도화선이 타는 동안 벗어나면 다치지 않는다`() {
        val world = AiFixture.world()
        val bomber = world.readyTank(4, 3, type = Tank.Type.BOMBER)
        val victim = world.readyTank(4, 4, faction = Tank.Faction.PLAYER, type = Tank.Type.DEFENSE)
        world.activateSpecial(bomber)
        victim.direction = Direction.RIGHT
        victim.moving = true
        world.run(1.5f)
        assertFalse(bomber.alive)
        assertEquals("가장 느린 탱크도 피할 수 있어야 한다", victim.maxHp, victim.hp)
    }

    @Test
    fun `쏘아 터뜨리면 둘레의 COM 도 휘말리고 처치는 쏜 사람 몫이다`() {
        val world = AiFixture.world()
        val bomber = world.readyTank(4, 3, type = Tank.Type.BOMBER)
        val near = world.readyTank(5, 3)
        near.hp = 1
        val shooter = world.readyTank(1, 7, faction = Tank.Faction.PLAYER)
        val kills = HashMap<Int, Int>()
        world.listener = object : GameWorld.Listener {
            override fun onTankDestroyed(tank: Tank, killerId: Int) {
                kills[tank.id] = killerId
            }
        }
        world.destroyTank(bomber, shooter.id)
        assertEquals(mapOf(bomber.id to shooter.id, near.id to shooter.id), kills)
    }

    @Test
    fun `스스로 터지면 다른 COM 은 다치지 않는다`() {
        val world = AiFixture.world()
        val bomber = world.readyTank(4, 3, type = Tank.Type.BOMBER)
        val friend = world.readyTank(5, 3)
        world.activateSpecial(bomber)
        world.run(1.5f)
        assertFalse(bomber.alive)
        assertEquals(friend.maxHp, friend.hp)
    }

    @Test
    fun `본진 옆에서 터지면 한 발만 깎는다`() {
        // 본진은 네 셀이다. 셀마다 깎으면 한 번에 네 발이 날아간다.
        val world = AiFixture.world()
        world.map.configureBase(8, shielded = false)
        val block = world.stage.baseBlock
        val bx = block % world.stage.blocksX
        val by = block / world.stage.blocksX
        val bomber = world.readyTank(bx, by - 1, type = Tank.Type.BOMBER)
        world.activateSpecial(bomber)
        world.run(1.5f)
        assertFalse(bomber.alive)
        assertEquals(7, world.map.baseHitsRemaining)
    }

    // --- 다가와서 실제로 맞히는가 ------------------------------------------

    @Test
    fun `걸어온 자폭형이 가만히 있는 상대를 맞힌다`() {
        // 점화 거리가 폭발 반경보다 길면 늘 한 발 앞에서 터진다.
        for (offset in 0..7) {
            val world = AiFixture.world()
            val bomber = world.readyTank(4, 1, type = Tank.Type.BOMBER)
            bomber.y += offset * 0.3f
            val victim = world.readyTank(4, 6, faction = Tank.Faction.PLAYER)
            val ai = aiFor(world, bomber)
            world.run(8f) { if (bomber.alive) ai.update(world, bomber, tick) }
            assertFalse("터지지 않았다", bomber.alive)
            assertTrue("offset=$offset 헛터졌다", victim.hp < victim.maxHp)
        }
    }

    @Test
    fun `걸어온 자폭형이 본진을 한 발 깎는다`() {
        val world = AiFixture.world()
        world.map.configureBase(8, shielded = false)
        val bomber = world.readyTank(1, 1, type = Tank.Type.BOMBER)
        val ai = aiFor(world, bomber)
        world.run(20f) { if (bomber.alive) ai.update(world, bomber, tick) }
        assertFalse("터지지 않았다", bomber.alive)
        assertEquals(7, world.map.baseHitsRemaining)
    }

    @Test
    fun `걸어온 돌격형이 가만히 있는 상대를 들이받는다`() {
        val world = AiFixture.world()
        val ram = world.readyTank(4, 0, type = Tank.Type.RAM)
        val victim = world.readyTank(4, 7, faction = Tank.Faction.PLAYER)
        ram.fireCooldownRemaining = 99f
        // 본진 임무를 받으면 상대를 지나쳐 간다. 여기서는 상대만 쫓게 한다.
        val ai = aiFor(world, ram, attacksBase = false)
        world.run(4.5f) { ai.update(world, ram, tick) }
        assertTrue("코앞에서 멈췄다", victim.hp < victim.maxHp)
    }

    @Test
    fun `거리 값끼리 어긋나지 않는다`() {
        val world = AiFixture.world()
        val ram = world.readyTank(1, 1, type = Tank.Type.RAM)
        val dash = ram.moveSpeed * ram.dashSpeedMultiplier * (ram.specialDuration - ram.specialWindup)
        val charge = AiFixture.settings.profileOf(Tank.Type.RAM).chargeRangeBlocks * Constants.BLOCK_PX
        assertTrue("돌격이 모자란다 $dash", dash + Tank.SIZE > charge)

        val bomber = world.readyTank(3, 1, type = Tank.Type.BOMBER)
        val fuse = AiFixture.settings.profileOf(Tank.Type.BOMBER).fuseRangeBlocks * Constants.BLOCK_PX
        assertTrue("폭발이 모자란다", bomber.specialRadiusCells * Constants.CELL_PX > fuse)
    }

    @Test
    fun `물 건너 상대에게는 돌격하지 않는다`() {
        val world = AiFixture.world()
        wall(world, 4, 3, TileType.WATER)
        val ram = world.readyTank(4, 1, type = Tank.Type.RAM)
        world.readyTank(4, 5, faction = Tank.Faction.PLAYER)
        val ai = aiFor(world, ram)
        world.run(0.5f) {
            ai.update(world, ram, tick)
            assertFalse(ram.charging)
        }
    }

    // --- 리뷰에서 찾은 경계 -------------------------------------------------

    @Test
    fun `마지막 자폭형이 본진과 함께 터지면 진다`() {
        val world = AiFixture.world()
        world.map.configureBase(1, shielded = false)
        val events = ArrayList<String>()
        world.listener = object : GameWorld.Listener {
            override fun onTankDestroyed(tank: Tank, killerId: Int) { events += "tank" }
            override fun onBaseDestroyed() { events += "base" }
        }
        val block = world.stage.baseBlock
        val bomber = world.readyTank(
            block % world.stage.blocksX, block / world.stage.blocksX - 1, type = Tank.Type.BOMBER,
        )
        world.activateSpecial(bomber)
        world.run(1.5f)
        // 승리는 탱크 통보에서 갈린다. 본진이 먼저 알려져야 진 판이 된다.
        assertEquals(listOf("base", "tank"), events)
    }

    @Test
    fun `쏜 사람이 사라진 뒤에 맞아도 둘레의 COM 이 휘말린다`() {
        val world = AiFixture.world()
        world.map.configureBase(8, shielded = false)
        val bomber = world.readyTank(4, 3, type = Tank.Type.BOMBER)
        val near = world.readyTank(5, 3)
        world.destroyTank(bomber, killerId = 99)
        assertTrue(near.hp < near.maxHp)
        assertEquals(8, world.map.baseHitsRemaining)
    }

    @Test
    fun `몰아 쏘다 끊기면 다음에는 다시 세 발을 쏜다`() {
        val world = AiFixture.world()
        val twin = world.readyTank(3, 1, type = Tank.Type.TWIN)
        var shots = 0
        world.run(1f) { if (shots < 2 && world.fire(twin) != null) shots++ }
        assertEquals(2, shots)
        world.run(1f)
        shots = 0
        world.run(0.6f) { if (world.fire(twin) != null) shots++ }
        assertEquals(3, shots)
    }

    // --- 맞붙음 -----------------------------------------------------------

    @Test
    fun `어긋난 채 맞붙어도 서로 밀기만 하지 않는다`() {
        for (offset in listOf(23f, Constants.CELL_PX)) {
            val world = AiFixture.world()
            val com = world.readyTank(4, 3)
            val victim = world.readyTank(4, 4, faction = Tank.Faction.PLAYER)
            com.x += offset
            val ai = aiFor(world, com)
            world.run(3f) { ai.update(world, com, tick) }
            assertTrue("$offset 어긋난 상대를 쏘지 않는다", victim.hp < victim.maxHp)
        }
    }

    // --- 나오는 차례 ------------------------------------------------------

    @Test
    fun `처음 나오는 무리에는 낯선 COM 이 없다`() {
        for (seed in 1L..20L) {
            val world = AiFixture.world()
            val match = MatchState(4, AiFixture.balance)
            AiDirector(AiFixture.balance, AiFixture.settings, seed).apply {
                bind(world)
                fillInitialEnemies(world, match)
            }
            val types = world.tanks.map { it.type }
            assertTrue("$types", types.isNotEmpty() && Tank.Type.PLAYABLE.containsAll(types))
        }
    }

    @Test
    fun `사람은 COM 전용 탱크를 고를 수 없다`() {
        for (type in Tank.Type.entries) {
            assertTrue(Tank.Type.playable(type.ordinal) in Tank.Type.PLAYABLE)
        }
        assertEquals(Tank.Type.PLAYABLE.toSet(), AiFixture.balance.playerTanks.keys)
        assertEquals(Tank.Type.entries.toSet(), AiFixture.balance.enemyTanks.keys)
    }
}
