package com.kophas.battlecity.net

import com.kophas.battlecity.ai.AiFixture
import com.kophas.battlecity.core.Direction
import com.kophas.battlecity.game.LobbyScene
import com.kophas.battlecity.game.NetDriver
import com.kophas.battlecity.game.NetRole
import com.kophas.battlecity.gameplay.Explosion
import com.kophas.battlecity.gameplay.GameWorld
import com.kophas.battlecity.gameplay.MatchState
import com.kophas.battlecity.gameplay.Tank
import com.kophas.battlecity.map.TileType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 잃어버리고, 뒤바뀌고, 거듭 오는 패킷. (계획서 §35, §36)
 *
 * 에뮬레이터 두 대를 붙여 놀아 보며 찾은 것들이다. 같은 방 안의 Wi-Fi 에서는 드물어서
 * 손으로는 다시 만들기 어렵다. 여기서 붙잡아 둔다.
 */
class LossyPlayTest {

    private val network = LoopbackNetwork()
    private var now = 1_000L
    private val clock = { now }
    private val hostPeer = Peer("10.0.0.1", Protocol.PORT)
    private val host = HostSession(network.open("10.0.0.1", Protocol.PORT), "HST", 0, clock)

    private fun pump(vararg clients: ClientSession, times: Int = 4, stepMs: Long = 50) {
        repeat(times) {
            host.update()
            for (client in clients) client.update()
            now += stepMs
        }
    }

    private class Starts : ClientSession.Listener {
        val received = ArrayList<Messages.Start>()
        var disconnected = 0
        var denied = -1

        override fun onMatchStart(start: Messages.Start) {
            received += start
        }

        override fun onDisconnected() {
            disconnected++
        }

        override fun onDenied(reason: Int) {
            denied = reason
        }
    }

    private fun joined(port: Int, starts: Starts = Starts()): ClientSession {
        val client = ClientSession(network.open("10.0.0.$port", port), "C$port", clock)
        client.listener = starts
        client.join(hostPeer, 0)
        pump(client)
        client.setReady(true, 0, 1, "C")
        pump(client)
        return client
    }

    private fun countDown() {
        assertTrue(host.requestStart())
        repeat(Protocol.COUNTDOWN_SECONDS * 60 - 1) { host.update() }
    }

    private fun input(tick: Long, fire: Boolean = false, moving: Boolean = false) =
        Messages.Input(tick, 1, moving, fire, special = false)

    private fun snapshot(tick: Long, phase: Int = 0) = Messages.Snapshot(
        tick = tick, phase = phase, enemiesRemaining = 40, baseDestroyed = false,
        tanks = emptyList(), projectiles = emptyList(), scores = emptyList(),
    )

    // --- START ------------------------------------------------------------

    @Test
    fun `START 를 잃어버려도 판에 들어간다`() {
        val starts = Starts()
        val client = joined(50201, starts)
        countDown()
        network.dropNext = 1
        host.update()
        client.update()
        assertTrue("첫 START 는 사라졌다", starts.received.isEmpty())

        now += Protocol.START_RETRY_MS
        pump(client)
        assertEquals(1, starts.received.size)
        assertEquals(ClientSession.State.PLAYING, client.state)
    }

    @Test
    fun `거듭 온 START 로 판을 두 번 열지 않는다`() {
        val starts = Starts()
        val client = joined(50202, starts)
        countDown()
        // 입력을 보내지 않는 동안 방장은 계속 다시 보낸다.
        pump(client, times = 20, stepMs = 100)
        assertEquals(1, starts.received.size)
    }

    @Test
    fun `지난 판 장면은 새 판에 얹히지 않는다`() {
        val starts = Starts()
        val client = joined(50203, starts)
        countDown()
        pump(client)
        host.sendSnapshot(snapshot(tick = 90L, phase = 1))
        pump(client)
        assertEquals(90L, client.latest?.tick)

        client.sendPresence(true)
        pump(client)
        assertTrue(host.playAgain(now))
        repeat(Protocol.COUNTDOWN_SECONDS * 60) { host.update() }
        client.update()

        assertEquals(2, starts.received.size)
        assertNull("이긴 장면이 남아 있으면 열리자마자 끝난다", client.latest)
        assertTrue(starts.received[1].startTick > 90L)
    }

    @Test
    fun `끝난 판에 다음 판 장면이 얹히지 않는다`() {
        val client = joined(50213)
        countDown()
        pump(client)
        host.sendSnapshot(snapshot(tick = 90L, phase = 1))
        host.sendSnapshot(snapshot(tick = 93L, phase = 0))
        pump(client)
        assertEquals(90L, client.latest?.tick)
    }

    // --- 순서와 중복 -------------------------------------------------------

    @Test
    fun `늦게 온 옛 장면과 옛 입력은 버린다`() {
        val client = joined(50204)
        countDown()
        pump(client)
        host.sendSnapshot(snapshot(20L))
        host.sendSnapshot(snapshot(17L))
        pump(client, times = 1)
        assertEquals(20L, client.latest?.tick)

        val moves = ArrayList<Long>()
        host.listener = object : HostSession.Listener {
            override fun onInput(slot: Int, input: Messages.Input) {
                moves += input.tick
            }
        }
        client.sendInput(input(8L))
        client.sendInput(input(7L))
        pump(client, times = 1)
        assertEquals(listOf(8L), moves)
    }

    @Test
    fun `늦은 입장 답이 판을 깨지 않는다`() {
        val client = joined(50205)
        countDown()
        pump(client)
        assertEquals(ClientSession.State.PLAYING, client.state)

        val writer = PacketWriter(ByteArray(Protocol.MAX_PACKET))
        val ack = Messages.writeJoinAck(writer, Messages.JoinAck(1, 0, 1))
        network.deliver(hostPeer, Peer("10.0.0.50205", 50205), ack.buffer, ack.length)
        client.update()
        assertEquals(ClientSession.State.PLAYING, client.state)
    }

    @Test
    fun `쏜 한 장을 잃어도 쏜 것으로 친다`() {
        val client = joined(50206)
        countDown()
        pump(client)
        var fired = false
        host.listener = object : HostSession.Listener {
            override fun onInput(slot: Int, input: Messages.Input) {
                fired = fired || input.fire
            }
        }
        network.dropNext = 1
        client.sendInput(input(5L, fire = true))
        client.sendInput(input(6L))
        host.update()
        assertTrue(fired)
    }

    @Test
    fun `잘린 패킷이 와도 방이 내려가지 않는다`() {
        val client = joined(50207)
        val writer = PacketWriter(ByteArray(Protocol.MAX_PACKET))
        for (type in 1..16) {
            val packet = Protocol.header(writer, type)
            network.deliver(client.peerOf(50207), hostPeer, packet.buffer, packet.length)
            network.deliver(hostPeer, client.peerOf(50207), packet.buffer, packet.length)
            if (type == Protocol.Type.LEAVE - 1) break
        }
        pump(client)
        assertEquals(2, host.lobby.connectedCount)
    }

    private fun ClientSession.peerOf(port: Int) = Peer("10.0.0.$port", port)

    // --- 들고 남 ----------------------------------------------------------

    @Test
    fun `답 없는 방은 기다리다 그만둔다`() {
        val starts = Starts()
        val client = ClientSession(network.open("10.0.0.9", 50209), "C", clock)
        client.listener = starts
        client.join(Peer("10.0.0.77", 59999), 0)
        repeat(60) {
            client.update()
            now += 100
        }
        assertEquals(Protocol.Deny.NO_RESPONSE, starts.denied)
    }

    @Test
    fun `빠진 사람을 다음 판에 끌고 가지 않는다`() {
        val stayStarts = Starts()
        val leftStarts = Starts()
        val stay = joined(50210, stayStarts)
        val left = joined(50211, leftStarts)
        countDown()
        pump(stay, left)

        stay.sendPresence(true)
        pump(stay, left)
        assertTrue(host.playAgain(now))
        repeat(Protocol.COUNTDOWN_SECONDS * 60) { host.update() }
        pump(stay, left)

        assertEquals(2, stayStarts.received.size)
        assertEquals("자리가 없는 사람에게는 오지 않는다", 1, leftStarts.received.size)
        assertEquals("빠졌다는 것은 알린다", 1, leftStarts.disconnected)
    }

    @Test
    fun `방장이 탱크나 색을 바꿔도 시작할 수 있다`() {
        joined(50212)
        host.lobby.setReady(0, ready = false, tankType = 2, colorIndex = 3, name = "HST", nowMs = now)
        assertTrue("START 가 켜져 있는데 눌리지 않으면 고장이다", host.requestStart())

        host.lobby.setReady(0, ready = false, tankType = 1, colorIndex = 3, name = "HST", nowMs = now)
        assertEquals("고르는 중에는 세던 것을 멈춘다", 0, host.lobby.countdownTicks)
    }

    // --- 참가자 화면 -------------------------------------------------------

    private val stage = AiFixture.stage(paint = { set -> set(10, 6, TileType.BRICK) })
    private val hostWorld = GameWorld(stage, AiFixture.balance)
    private val clientWorld = GameWorld(stage, AiFixture.balance)
    private val hostMatch = MatchState(2, AiFixture.balance)
    private val effects = RemoteEffects()
    private var tick = 0L
    private var earlier: Messages.Snapshot? = null

    private fun sync(alpha: Float = 1f): Messages.Snapshot {
        tick += 3
        val shot = SnapshotBridge.capture(hostWorld, hostMatch, tick)
        effects.observe(clientWorld, shot)
        SnapshotBridge.apply(clientWorld, shot, earlier, alpha)
        earlier = shot
        return shot
    }

    private fun effectKinds() = clientWorld.explosions.active.map { it.kind }

    private fun spawn(type: Tank.Type = Tank.Type.ATTACK, block: Int = 2 * stage.blocksX + 2): Tank =
        hostWorld.spawnTank(Tank.Faction.ENEMY, type, -1, block, Direction.RIGHT)!!
            .also { it.spawnGuardRemaining = 0f }

    @Test
    fun `참가자 화면에서도 나오고 쏘고 터진다`() {
        sync()
        val tank = spawn()
        sync()
        assertTrue("나왔다", Explosion.Kind.SPAWN in effectKinds())

        hostWorld.fire(tank)
        sync()
        assertTrue("쐈다", Explosion.Kind.MUZZLE in effectKinds())

        hostWorld.destroyTank(tank, -1)
        hostWorld.despawn(tank)
        sync()
        assertTrue("터졌다", Explosion.Kind.TANK in effectKinds())
    }

    private inner class Heard : GameWorld.Listener {
        var fired = 0
        var hits = 0
        var destroyed = 0

        override fun onFired(tank: Tank) {
            fired++
        }

        override fun onProjectileHit(x: Float, y: Float) {
            hits++
        }

        override fun onTankDestroyed(tank: Tank, killerId: Int) {
            destroyed++
        }
    }

    @Test
    fun `벽에 붙어 쏜 포탄도 소리와 연출이 난다`() {
        val heard = Heard().also { clientWorld.listener = it }
        val tank = spawn()
        for (y in 4..5) hostWorld.map.setType(6, y, TileType.BRICK)
        sync()
        // 쏘고 나서 세계가 돈 뒤에야 담긴다. 포탄은 이미 벽에 부딪혀 사라졌다.
        hostWorld.fire(tank)
        repeat(3) { hostWorld.update(1f / 60f) }
        val shot = sync()
        assertTrue("포탄은 실리지 않았다", shot.projectiles.isEmpty())
        assertEquals(1, heard.fired)
        assertEquals(1, heard.hits)
        assertTrue(Explosion.Kind.MUZZLE in effectKinds())
    }

    @Test
    fun `몇 장을 잃어도 살아 있는 탱크가 터지지 않는다`() {
        val heard = Heard().also { clientWorld.listener = it }
        val tank = spawn()
        sync()
        sync()
        // 대시(448px/s)로 0.4초 달린 만큼 옮겨 갔다.
        tank.x += 180f
        tick += 21
        sync()
        assertEquals(0, heard.destroyed)
    }

    @Test
    fun `같은 장면을 거듭 그려도 연출은 한 번이다`() {
        sync()
        spawn()
        val shot = sync()
        val count = clientWorld.explosions.activeCount
        repeat(5) { effects.observe(clientWorld, shot) }
        assertEquals(count, clientWorld.explosions.activeCount)
    }

    @Test
    fun `번호를 물려받은 탱크가 맵을 가로지르지 않는다`() {
        val first = spawn(block = 0)
        sync()
        hostWorld.despawn(first)
        // 같은 번호가 돌아올 때까지 뽑는다.
        var next = spawn(block = stage.blocksX * stage.blocksY - 1)
        while (next.id != first.id) {
            hostWorld.despawn(next)
            next = spawn(block = stage.blocksX * stage.blocksY - 1)
        }
        sync(alpha = 0.5f)
        assertEquals(next.x, clientWorld.tankById(next.id)!!.x, 0.5f)
    }

    @Test
    fun `번호를 물려받으면 특수기도 갈아 끼운다`() {
        fun player(type: Tank.Type) =
            hostWorld.spawnTank(Tank.Faction.PLAYER, type, 0, 0, Direction.UP, ownerSlot = 0)!!

        val first = player(Tank.Type.SPEED)
        sync()
        hostWorld.despawn(first)
        var next = player(Tank.Type.DEFENSE)
        while (next.id != first.id) {
            hostWorld.despawn(next)
            next = player(Tank.Type.DEFENSE)
        }
        next.specialCooldownRemaining = next.specialCooldown * 0.5f
        sync()
        val seen = clientWorld.tankById(next.id)!!
        assertEquals(next.special, seen.special)
        assertEquals("버튼이 반쯤 찼다", 0.5f, seen.specialReadyRatio, 0.01f)
    }

    @Test
    fun `오래 끊겼다 돌아와도 부서진 벽이 맞아떨어진다`() {
        sync()
        hostWorld.map.setType(10, 6, TileType.EMPTY)
        // 0.5초 동안의 스냅샷을 통째로 잃었다.
        repeat(10) { tick += 3; SnapshotBridge.capture(hostWorld, hostMatch, tick) }
        sync()
        assertEquals(TileType.EMPTY, clientWorld.map.typeAt(10, 6))
    }

    @Test
    fun `끝난 까닭과 승자가 참가자에게 닿는다`() {
        val writer = PacketWriter(ByteArray(Protocol.MAX_PACKET))
        val sent = snapshot(5L).copy(endReason = 1, winners = listOf(1, 3))
        val packet = Messages.writeSnapshot(writer, sent)
        val reader = PacketReader(packet.buffer, packet.length)
        Protocol.readType(reader)
        assertEquals(sent, Messages.readSnapshot(reader))
    }

    // --- 자리 번호 ---------------------------------------------------------

    @Test
    fun `중간 자리가 비어도 사람 자리와 로비 자리가 섞이지 않는다`() {
        val net = LoopbackNetwork()
        fun driver(role: NetRole, address: String, port: Int?) = NetDriver(
            role = role, playerName = "P", hostAddress = "10.0.0.1",
            transportFactory = { net.open(address, port ?: it) }, clock = clock,
        )
        val hostDriver = driver(NetRole.HOST, "10.0.0.1", null)
        val middle = driver(NetRole.CLIENT, "10.0.0.2", 50301)
        fun run(times: Int, vararg drivers: NetDriver) = repeat(times) {
            hostDriver.onTick()
            drivers.forEach { it.onTick() }
            now += 40
        }
        run(6, middle)
        val last = driver(NetRole.CLIENT, "10.0.0.3", 50302)
        run(6, middle, last)
        middle.close()
        run(6, last)

        val view = LobbyScene.View().also { last.fillLobbyView(it) }
        assertEquals("로비에서는 세 번째 카드다", 2, view.localSlot)
        assertFalse(view.slots[1].connected)
    }
}
