package com.kophas.battlecity.game

import android.util.Log
import com.kophas.battlecity.gameplay.PlayerProfile
import com.kophas.battlecity.gameplay.Tank
import com.kophas.battlecity.map.Rng
import com.kophas.battlecity.net.ClientSession
import com.kophas.battlecity.net.HostSession
import com.kophas.battlecity.net.Messages
import com.kophas.battlecity.net.Peer
import com.kophas.battlecity.net.Protocol
import com.kophas.battlecity.net.Transport
import com.kophas.battlecity.net.UdpTransport

/**
 * 게임 루프와 네트워크 세션을 잇는다. (계획서 §35, §36)
 *
 * 세션은 규칙을 모르고 씬은 네트워크를 모른다. 그 둘을 이 자리에서만 잇는다.
 * 그래야 세션은 통로만 갈아 끼워 시험할 수 있고, 씬은 혼자서도 돌아간다.
 *
 * 상태는 20Hz 로 내보낸다. 게임 로직 60Hz 를 3틱마다 한 번이다. (계획서 §36)
 */
class NetDriver(
    /** 이 기기가 맡은 역할. 화면이 무엇을 보여 줄지 가른다. */
    val role: NetRole,
    private val playerName: String,
    private val hostAddress: String?,
    /** 고를 수 있는 색의 수. 매니페스트 팔레트 크기다. */
    private val paletteSize: Int = Protocol.MAX_PLAYERS + 2,
    transportFactory: (Int) -> Transport = { UdpTransport(it) },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private var host: HostSession? = null
    private var client: ClientSession? = null
    private var scene: BattleScene? = null
    private var tick = 0L

    /**
     * **로비** 자리. Host 는 0번, Client 는 배정받는다. 방에 있는 동안 바뀌지 않는다.
     *
     * 판의 자리([localSlot])와 나눠 둔다. 중간 자리가 비면 판에서는 번호가 당겨지는데,
     * 한 변수에 담으면 로비로 돌아왔을 때 남의 카드를 제 것으로 안다.
     */
    private var seat: Int = 0

    /** **판**에서 이 기기가 조종하는 자리. 판이 열릴 때마다 다시 정해진다. */
    var localSlot: Int = 0
        private set

    /** 판에서 사람이 잡은 자리. 여기에는 AI 를 붙이지 않는다. 조종간이 둘이 되기 때문이다. */
    val humanSlots = HashSet<Int>()

    /**
     * 이 기기가 고른 것. 로비 현황이 아직 안 왔어도 누른 것이 사라지지 않게 들고 있는다.
     *
     * 예전에는 현황이 없으면 아무 일도 하지 않고 돌아섰다. 그러면 화면에서 눌러도
     * 반응이 없고, 왜 안 되는지 알 길이 없다. 아는 값이 있으면 그것을 쓰고,
     * 없으면 들고 있던 것에서 이어 간다.
     */
    private var myTankType = 0
    private var myColorIndex = 0
    private var myName = playerName
    private var myReady = false

    /** 카운트다운에 남은 틱. 0 이면 세고 있지 않다. 소리를 낼 때 쓴다. */
    val countdownTicks: Int
        get() = (host?.lobby?.countdownTicks ?: lastLobby?.countdownTicks) ?: 0

    /** 아직 로비에 있는가. 판이 시작되면 false 가 된다. */
    val inLobby: Boolean
        get() = role != NetRole.LOCAL && !started

    private var started = false
    private var lastLobby: Messages.LobbyUpdate? = null

    /** 로비 화면에 그릴 값을 채운다. Host 는 제 로비에서, Client 는 받은 것에서. */
    fun fillLobbyView(view: LobbyScene.View) {
        val update = host?.lobby?.snapshot() ?: lastLobby
        view.slots = update?.slots.orEmpty()
        view.countdownTicks = update?.countdownTicks ?: 0
        view.localSlot = seat
        view.host = role == NetRole.HOST
        view.connected = client?.state != ClientSession.State.DISCONNECTED
        view.searching = client?.state == ClientSession.State.SEARCHING
    }

    /** 자기 자리의 준비 상태를 뒤집는다. */
    fun toggleReady() {
        val slot = lobbySlot()
        publish(
            ready = !(slot?.ready ?: myReady),
            tankType = slot?.tankType ?: myTankType,
            colorIndex = slot?.colorIndex ?: myColorIndex,
            name = slot?.name ?: myName,
        )
    }

    /** 탱크 종류를 넘긴다. 바꾸면 준비는 풀린다. 고르는 중에 판이 시작되면 곤란하다. */
    fun cycleTankType() {
        val slot = lobbySlot()
        val next = ((slot?.tankType ?: myTankType) + 1) % Tank.Type.PLAYABLE.size
        publish(false, next, slot?.colorIndex ?: myColorIndex, slot?.name ?: myName)
    }

    /**
     * 색을 넘긴다. **이미 남이 쓰는 색은 건너뛴다.**
     *
     * 눌렀는데 아무 일도 일어나지 않으면 고장 난 것으로 보인다. Host 가 되돌리기
     * 전에 여기서 먼저 비어 있는 색을 찾는다.
     */
    fun cycleColor() {
        val slot = lobbySlot()
        val taken = (host?.lobby?.snapshot() ?: lastLobby)?.slots.orEmpty()
            .filter { it.connected && it.index != seat }
            .map { it.colorIndex }
            .toSet()

        var next = slot?.colorIndex ?: myColorIndex
        repeat(paletteSize) {
            next = (next + 1) % paletteSize
            if (next !in taken) {
                publish(false, slot?.tankType ?: myTankType, next, slot?.name ?: myName)
                return
            }
        }
    }

    fun setName(name: String) {
        val slot = lobbySlot()
        publish(
            ready = slot?.ready ?: myReady,
            tankType = slot?.tankType ?: myTankType,
            colorIndex = slot?.colorIndex ?: myColorIndex,
            name = name,
        )
    }

    private fun lobbySlot(): Messages.LobbySlot? =
        (host?.lobby?.snapshot() ?: lastLobby)?.slots?.getOrNull(seat)

    private fun publish(ready: Boolean, tankType: Int, colorIndex: Int, name: String) {
        myReady = ready
        myTankType = tankType
        myColorIndex = colorIndex
        if (name.isNotBlank()) myName = name
        when (role) {
            NetRole.HOST ->
                host?.lobby?.setReady(seat, ready, tankType, colorIndex, name, clock())

            NetRole.CLIENT -> client?.setReady(ready, tankType, colorIndex, name)

            NetRole.LOCAL -> Unit
        }
    }

    /**
     * 방을 열 때 정한 규칙. 방장만 바꿀 수 있고 START 에 실려 모두에게 간다.
     *
     * 참가자 쪽 값은 START 를 받는 순간 덮어써진다. 여기 담긴 것은 화면에 보여
     * 주기 위한 사본일 뿐, 판을 여는 데 쓰이지 않는다. (계획서 §44.2)
     */
    var roomSettings: RoomSettings = RoomSettings()
        set(value) {
            field = value
            // 방장이 바꾸는 즉시 로비 현황에 실린다. START 를 기다리지 않는다.
            host?.let { prepareStart(it, scene) }
        }

    /** START. Host 만 누를 수 있다. (계획서 §28) */
    fun startMatch(currentScene: BattleScene?): Boolean {
        val session = host ?: return false
        prepareStart(session, currentScene)
        return session.requestStart()
    }

    private fun prepareStart(session: HostSession, currentScene: BattleScene?) {
        // 시드를 정해 두었으면 그 판을 그대로 다시 만든다. 0 이면 매번 새로 뽑는다.
        val seed = if (roomSettings.randomSeed != 0L) {
            roomSettings.randomSeed
        } else {
            Rng.advanceSeed(clock())
        }
        // 이번 판 맵을 미리 만들어 그 해시를 싣는다. 지난 판 해시를 실으면 참가자가
        // 무엇과 견주어야 할지 알 수 없다. 만들어 둔 맵은 판을 열 때 그대로 쓴다.
        val players = session.lobby.connectedCount
        session.prepareMatch(
            Messages.Start(
                seed = seed,
                stageIndex = stageIndex,
                playerCount = players,
                gridHash = currentScene?.prepareStage(seed, stageIndex, players, roomSettings) ?: 0L,
                startTick = 0,
                mapSize = roomSettings.mapSize.ordinal,
                mapLayout = roomSettings.mapLayoutCode,
                friendlyFire = roomSettings.friendlyFire,
                maxActiveEnemies = roomSettings.maxActiveEnemies,
                baseProtection = roomSettings.baseProtection,
            ),
        )
    }

    /** 이번에 열 스테이지 번호. PLAY AGAIN 을 누를 때마다 하나씩 올라간다. */
    private var stageIndex = 0

    /** 이 기기가 겪는 왕복 지연. 못 쟀으면 -1. (계획서 §44.2) */
    val latencyMs: Int
        get() = when (role) {
            NetRole.LOCAL -> -1
            NetRole.HOST -> host?.latencyMs ?: -1
            NetRole.CLIENT -> client?.latencyMs ?: -1
        }

    /** 접속이 살아 있는가. 화면 구석의 신호 아이콘이 쓴다. */
    val connected: Boolean
        get() = when (role) {
            NetRole.LOCAL -> false
            NetRole.HOST -> true
            NetRole.CLIENT -> client?.state != ClientSession.State.DISCONNECTED
        }

    /** 결과 화면에 남아 있는 다른 사람 수. 방장만 셀 수 있다. (계획서 §33) */
    val resultPeerCount: Int get() = host?.resultPeerCount ?: 0

    /**
     * 그 자리 사람이 아직 결과 화면에 있는가. 방장만 알 수 있다.
     *
     * 참가자에게는 이 정보가 오지 않는다. PLAY AGAIN 을 누르는 사람은 방장뿐이라,
     * 누가 남았는지 알아야 할 사람도 방장뿐이다.
     */
    fun isPresentInResult(slot: Int): Boolean =
        host?.isInResult(gameSlotOf.indexOf(slot)) ?: false

    /** 결과 화면에 들어왔다 / 떠났다고 알린다. */
    fun setResultPresence(present: Boolean) {
        client?.sendPresence(present)
    }

    /** 판이 끝났다. 로비를 다시 열어 다음 판을 기다린다. */
    fun returnToLobby() {
        started = false
        when (role) {
            NetRole.HOST -> host?.reopenLobby(clock())
            NetRole.CLIENT -> client?.returnToLobby()
            NetRole.LOCAL -> Unit
        }
    }

    /** 방장이 PLAY AGAIN 을 눌렀다. 결과 화면에 남은 사람들과 다음 판을 연다. */
    fun playAgain(currentScene: BattleScene?): Boolean {
        val session = host ?: return false
        if (session.resultPeerCount == 0) return false
        started = false
        return session.playAgain(clock()) {
            stageIndex++
            prepareStart(session, currentScene)
        }
    }

    /** 판이 시작될 때 부른다. 화면이 전투로 넘어가는 신호다. */
    var onMatchStarted: (() -> Unit)? = null

    /** 호스트와 끊겼을 때 부른다. (계획서 §37) */
    var onDisconnected: (() -> Unit)? = null

    /** 맵이 어긋나 판을 열지 못했을 때 부른다. (계획서 §35) */
    var onStartRejected: (() -> Unit)? = null

    /** 자리를 받았을 때. 방 목록에서 로비로 넘어가는 신호다. */
    var onJoined: (() -> Unit)? = null

    /** 입장을 거절당했을 때. 까닭은 [Protocol.Deny]. */
    var onDenied: ((Int) -> Unit)? = null

    /** 이 기기의 조종 입력. Host/LOCAL 은 바로 먹이고 Client 는 올려 보낸다. */
    fun submitLocalInput(scene: BattleScene, input: Messages.Input) {
        when (role) {
            NetRole.CLIENT -> client?.sendInput(input)
            else -> scene.applyRemoteInput(localSlot, input)
        }
    }

    private val transport: Transport? = when (role) {
        NetRole.LOCAL -> null
        NetRole.HOST -> runCatching { transportFactory(Protocol.PORT) }.getOrNull()
        NetRole.CLIENT -> runCatching { transportFactory(0) }.getOrNull()
    }

    init {
        when (role) {
            NetRole.LOCAL -> Unit
            NetRole.HOST -> transport?.let { openRoom(it) }
            NetRole.CLIENT -> transport?.let { joinRoom(it) }
        }
        if (role != NetRole.LOCAL && transport == null) {
            Log.e(TAG, "소켓을 열지 못했다. 혼자 진행한다.")
        }
    }

    fun attachScene(scene: BattleScene) {
        this.scene = scene
    }

    /** 게임 루프가 매 틱 부른다. 절대 기다리지 않는다. */
    fun onTick() {
        tick++
        when (role) {
            NetRole.LOCAL -> Unit
            NetRole.HOST -> driveHost()
            NetRole.CLIENT -> driveClient()
        }
    }

    fun close() {
        host?.close()
        client?.leave()
        transport?.close()
    }

    // -----------------------------------------------------------------------

    private fun openRoom(transport: Transport) {
        val session = HostSession(transport, playerName, 0, clock)
        session.listener = object : HostSession.Listener {
            override fun onPlayerJoined(slot: Int, name: String) {
                Log.i(TAG, "$name 님이 ${slot + 1}번 자리에 들어왔다")
            }

            override fun onPlayerLeft(slot: Int) {
                Log.i(TAG, "${slot + 1}번 자리가 끊겼다. 남은 사람은 계속한다")
                // 판이 돌고 있으면 그 자리를 탈락으로 굳히고 탱크를 걷어낸다.
                if (started) gameSlotOf.getOrNull(slot)?.takeIf { it >= 0 }?.let { scene?.dropSlot(it) }
            }

            override fun onMatchStart(start: Messages.Start) {
                Log.i(TAG, "판 시작 seed=${start.seed} 인원=${start.playerCount}")
                started = true
                beginWithProfiles(start)
            }

            override fun onInput(slot: Int, input: Messages.Input) {
                val gameSlot = gameSlotOf.getOrNull(slot) ?: -1
                if (gameSlot >= 0) scene?.applyRemoteInput(gameSlot, input)
            }
        }
        host = session
        seat = 0
    }

    private fun joinRoom(transport: Transport) {
        val session = ClientSession(transport, playerName, clock)
        session.listener = object : ClientSession.Listener {
            override fun onHostFound(peer: Peer, announce: Messages.Announce) {
                Log.i(TAG, "방을 찾았다: ${announce.hostName} (${announce.players}명)")
                session.join(peer, 0)
            }

            override fun onJoined(slot: Int) {
                seat = slot
                Log.i(TAG, "${slot + 1}번 자리를 받았다")
                onJoined?.invoke()
            }

            override fun onLobby(update: Messages.LobbyUpdate) {
                lastLobby = update
                // 방 규칙은 방장 것이다. 받은 그대로 덮어쓴다.
                roomSettings = roomSettings.withHostRules(
                    update.mapSize, update.mapLayout, update.friendlyFire, update.maxActiveEnemies, update.baseProtection,
                )
            }

            override fun onDenied(reason: Int) {
                Log.w(TAG, "입장을 거절당했다 (사유 $reason)")
                onDenied?.invoke(reason)
            }

            override fun onMatchStart(start: Messages.Start) {
                applyHostRules(start)
                // 판을 열기 전에 맵부터 맞춰 본다. 같은 seed 로 다른 맵이 나왔다면
                // 그대로 두면 서로 다른 벽에 부딪히며 판이 어긋난다. (계획서 §35)
                val expected = scene?.prepareStage(
                    start.seed, start.stageIndex, start.playerCount, roomSettings,
                )
                if (expected != null && expected != start.gridHash) {
                    Log.e(TAG, "맵이 어긋났다 host=${start.gridHash} client=$expected")
                    onStartRejected?.invoke()
                    return
                }
                started = true
                beginWithProfiles(start)
            }

            override fun onDisconnected() {
                Log.w(TAG, "호스트와 끊겼다. 로비로 돌아간다")
                // 화면만으로는 알아채기 어렵다. 소리로도 알린다. (계획서 §37)
                onDisconnected?.invoke()
            }
        }
        client = session
        if (hostAddress != null) {
            session.join(Peer(hostAddress, Protocol.PORT), 0)
        } else {
            session.search()
        }
    }

    /**
     * 로비 자리 번호 -> 게임 자리 번호. 없으면 -1.
     *
     * 접속한 자리만 앞에서부터 채우므로 두 번호가 어긋난다. 2번이 비고 3번만 들어와
     * 있으면 그 사람은 게임에서 2번이다. 입력과 끊김 처리가 이 표를 거쳐야 엉뚱한
     * 탱크를 건드리지 않는다.
     */
    private val gameSlotOf = IntArray(Protocol.MAX_PLAYERS) { -1 }

    /**
     * 방 규칙은 START 한 통에 실려 온다. 참가자가 맵을 만들기 **전에** 입힌다.
     *
     * 방장은 부르지 않는다. 제 규칙을 다시 넣으면 다음 판 준비가 돌아 맵을 새로 뽑는다.
     */
    private fun applyHostRules(start: Messages.Start) {
        roomSettings = roomSettings.withHostRules(
            start.mapSize, start.mapLayout, start.friendlyFire, start.maxActiveEnemies, start.baseProtection,
        )
    }

    /**
     * 로비에서 고른 것을 씬에 넘기고 판을 연다.
     *
     * START 에 적힌 자리만 추려서 앞에서부터 채운다. 2번 자리가 비고 3번만 들어와 있으면
     * 그 사람이 게임에서는 2번이 된다. 빈 자리를 그대로 두면 아무도 조종하지 않는
     * 탱크가 맵에 서 있게 된다.
     */
    private fun beginWithProfiles(start: Messages.Start) {
        val currentScene = scene ?: return
        stageIndex = start.stageIndex
        currentScene.room = roomSettings
        val slots = (host?.lobby?.snapshot() ?: lastLobby)?.slots.orEmpty()
        val seats = (0 until Protocol.MAX_PLAYERS).filter { start.seats and (1 shl it) != 0 }

        currentScene.profiles = seats.map { index ->
            val slot = slots.getOrNull(index) ?: return@map PlayerProfile.default(index)
            PlayerProfile(
                name = PlayerProfile.sanitize(slot.name, slot.index),
                type = Tank.Type.playable(slot.tankType),
                colorIndex = slot.colorIndex,
            )
        }
        gameSlotOf.fill(-1)
        seats.forEachIndexed { ordinal, index -> gameSlotOf[index] = ordinal }

        // 자리 번호가 밀렸을 수 있다. 사람이 잡은 자리도 **판의 번호**로 다시 적는다.
        // 로비 번호를 그대로 두면 밀린 사람의 탱크에 AI 가 함께 붙어 조종간을 다툰다.
        gameSlotOf[seat].takeIf { it >= 0 }?.let { localSlot = it }
        humanSlots.clear()
        humanSlots += seats.indices
        currentScene.beginStage(start.seed, start.stageIndex, start.playerCount)
        onMatchStarted?.invoke()
    }

    private fun driveHost() {
        val session = host ?: return
        val currentScene = scene

        session.update()

        // 로비에서는 보낼 판이 없다. 지난 판 장면을 계속 내보내지 않는다.
        if (currentScene != null && started && tick % Protocol.TICKS_PER_SNAPSHOT == 0L) {
            session.sendSnapshot(currentScene.captureSnapshot(tick))
        }
    }

    private fun driveClient() {
        val session = client ?: return
        session.update()

        val currentScene = scene ?: return
        val latest = session.latest ?: return
        currentScene.applySnapshot(latest, session.previous, session.interpolation())
    }

    private companion object {
        const val TAG = "BattleCity"
    }
}
