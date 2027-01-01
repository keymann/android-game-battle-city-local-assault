package com.kophas.battlecity.game

import com.kophas.battlecity.map.MapGenProfile
import com.kophas.battlecity.map.MapLayout
import com.kophas.battlecity.net.LoopbackNetwork
import com.kophas.battlecity.net.Messages
import com.kophas.battlecity.net.PacketWriter
import com.kophas.battlecity.net.Peer
import com.kophas.battlecity.net.Protocol
import com.kophas.battlecity.render.AssetManifest
import com.kophas.battlecity.render.AssetSource
import com.kophas.battlecity.render.GameAssets
import com.kophas.battlecity.render.TextureAtlas
import com.kophas.battlecity.sim.MatchSimulator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 방장과 참가자가 **같은 맵**에서 판을 여는가. (계획서 §35)
 *
 * 세션만 붙이거나 씬만 띄우면 보이지 않는다. 맵을 미리 만드는 일이 [NetDriver] 와
 * [BattleScene] 사이에서 벌어지기 때문이다. 그래서 둘을 실제로 이어 놓고 본다.
 */
class MatchStartTest {

    private val assets: GameAssets = AssetSource.ofDirectory(MatchSimulator.assetsDir).let { source ->
        val manifest = AssetManifest.load(source)
        val descriptor = manifest.atlases.getValue("game").descriptor!!
        // 그림은 쓰지 않는다. 텍스처 크기는 좌표 계산에만 들어간다.
        GameAssets(
            manifest, MapGenProfile.load(source),
            TextureAtlas.parse(source.readText(descriptor), 1, 2048, 2048, 0.02f),
        )
    }

    private val network = LoopbackNetwork()
    private var now = 1_000L

    private inner class Device(role: NetRole, number: Int, port: Int) {
        val peer = Peer("10.0.0.$number", port)
        val driver = NetDriver(
            role, "P$number", "10.0.0.1",
            transportFactory = { network.open(peer.address, port) }, clock = { now },
        )
        val scene = BattleScene(
            assets, MatchSimulator.defaultBalance, Protocol.MAX_PLAYERS,
            role = role, humanSlots = driver.humanSlots,
        )
        var starts = 0
        var rejected = false
        var lost = false

        init {
            driver.attachScene(scene)
            driver.onMatchStarted = { starts++ }
            driver.onStartRejected = { rejected = true }
            driver.onDisconnected = { lost = true }
        }
    }

    private val host = Device(NetRole.HOST, 1, Protocol.PORT)
    private val devices = arrayListOf(host)

    private fun run(ticks: Int) = repeat(ticks) {
        devices.forEach { it.driver.onTick() }
        now += 17
    }

    private fun join(): Device {
        val device = Device(NetRole.CLIENT, devices.size + 1, 50400 + devices.size)
        devices += device
        run(10)
        device.driver.toggleReady()
        run(5)
        return device
    }

    private val countdown = Protocol.COUNTDOWN_SECONDS * 60

    private fun assertSameMap(vararg clients: Device) {
        for (client in clients) {
            assertFalse("맵이 어긋나 튕겼다", client.rejected)
            assertEquals(host.starts, client.starts)
            assertEquals(host.scene.stageGridHash, client.scene.stageGridHash)
            assertEquals(host.scene.logicalWidth, client.scene.logicalWidth, 0f)
        }
    }

    @Test
    fun `START 를 잃었다가 다시 받아도 같은 맵이다`() {
        val client = join()
        assertTrue(host.driver.startMatch(host.scene))
        run(countdown - 1)
        network.dropNext = 1
        run(1)
        assertEquals("첫 장은 사라졌다", 0, client.starts)
        run(20)
        assertEquals(1, client.starts)
        assertSameMap(client)
    }

    @Test
    fun `한 사람이 떠난 뒤 다시 해도 남은 사람은 같은 맵이다`() {
        val stay = join()
        val left = join()
        assertTrue(host.driver.startMatch(host.scene))
        run(countdown + 5)
        assertSameMap(stay, left)

        stay.driver.setResultPresence(true)
        run(3)
        assertTrue(host.driver.playAgain(host.scene))
        run(countdown + 5)
        assertEquals(2, host.starts)
        assertSameMap(stay)
        assertTrue(left.lost)
    }

    @Test
    fun `방장이 고른 맵 크기가 모두에게 먹는다`() {
        val client = join()
        assertTrue(host.driver.startMatch(host.scene))
        run(countdown + 5)
        val standard = host.scene.logicalWidth

        client.driver.returnToLobby()
        host.driver.returnToLobby()
        host.driver.roomSettings = RoomSettings(mapSize = RoomSettings.MapSize.LARGE)
        run(5)
        client.driver.toggleReady()
        run(5)
        assertTrue(host.driver.startMatch(host.scene))
        run(countdown + 5)
        assertSameMap(client)
        assertNotEquals(standard, host.scene.logicalWidth, 1f)
    }

    @Test
    fun `방장이 고른 맵 종류가 모두에게 먹는다`() {
        val client = join()
        host.driver.roomSettings = RoomSettings(mapLayout = MapLayout.GLACIER)
        run(5)
        // 규칙이 바뀌면 준비가 풀린다.
        client.driver.toggleReady()
        run(5)
        assertTrue(host.driver.startMatch(host.scene))
        run(countdown + 5)
        assertSameMap(client)
        assertEquals(MapLayout.GLACIER, client.driver.roomSettings.mapLayout)
    }

    @Test
    fun `가운데 자리가 비면 판 번호는 당겨지고 사람 자리로 남는다`() {
        val middle = join()
        val last = join()
        middle.driver.close()
        devices -= middle
        run(5)
        assertTrue(host.driver.startMatch(host.scene))
        run(countdown + 5)
        assertSameMap(last)
        assertEquals(1, last.driver.localSlot)
        assertEquals(setOf(0, 1), host.driver.humanSlots)
    }

    @Test
    fun `결과 화면 알림을 잃어도 다시 할 수 있다`() {
        val client = join()
        assertTrue(host.driver.startMatch(host.scene))
        run(countdown + 5)
        network.dropNext = 1
        client.driver.setResultPresence(true)
        run(1)
        assertEquals(0, host.driver.resultPeerCount)
        run(60)
        assertEquals(1, host.driver.resultPeerCount)
    }

    @Test
    fun `자리 번호가 엉터리인 패킷에 앱이 죽지 않는다`() {
        val client = join()
        val writer = PacketWriter(ByteArray(Protocol.MAX_PACKET))
        fun send(packet: PacketWriter) =
            network.deliver(host.peer, client.peer, packet.buffer, packet.length)

        send(Messages.writeLobby(writer, Messages.LobbyUpdate(listOf(Messages.LobbySlot(200, "X", 0, 0, true, true, false)), 0)))
        send(Messages.writeStart(writer, Messages.Start(5, 0, 2, 0, 99, seats = 0xF0)))
        send(Messages.writeStart(writer, Messages.Start(5, 0, 9, 0, 99)))
        run(1)
        assertEquals(0, client.starts)
        assertFalse(client.rejected)
    }
}
