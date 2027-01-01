package com.kophas.battlecity.net

import com.kophas.battlecity.gameplay.MatchState

/**
 * 방에 들어가는 쪽. (계획서 §35, §36, §37)
 *
 * 게임 규칙을 굴리지 않는다. 조종 입력만 올리고 Host 가 내려 준 상태를 그린다.
 * 상태는 20Hz 로 오는데 화면은 60Hz 이므로, 마지막 두 장 사이를 메워 그린다.
 * 그러지 않으면 초당 스무 번씩 뚝뚝 끊겨 보인다.
 */
class ClientSession(
    private val transport: Transport,
    private val playerName: String,
    private val clock: () -> Long,
) {
    enum class State {
        /** 방을 찾는 중. */
        SEARCHING,

        /** 들어가겠다고 보내고 답을 기다리는 중. */
        JOINING,

        /** 로비에서 기다리는 중. */
        LOBBY,

        /** 판이 돌아가는 중. */
        PLAYING,

        /** 방이 닫혔거나 소식이 끊겼다. */
        DISCONNECTED,
    }

    interface Listener {
        fun onHostFound(peer: Peer, announce: Messages.Announce) = Unit
        fun onJoined(slot: Int) = Unit
        fun onDenied(reason: Int) = Unit
        fun onLobby(update: Messages.LobbyUpdate) = Unit
        fun onMatchStart(start: Messages.Start) = Unit
        fun onDisconnected() = Unit
    }

    var state: State = State.SEARCHING
        private set

    var slot: Int = -1
        private set

    var listener: Listener? = null

    var host: Peer = Peer.NONE
        private set

    /**
     * Host 까지의 왕복 시간. 아직 못 쟀으면 -1.
     *
     * 화면에 보여 주는 값이라 튀는 것을 그대로 두면 숫자가 쉴 새 없이 바뀌어
     * 읽을 수 없다. 새 값을 조금씩만 반영해 흔들림을 눌러 준다.
     */
    var latencyMs: Int = -1
        private set

    /** 최근 두 장. 그 사이를 메워 그린다. */
    var previous: Messages.Snapshot? = null
        private set

    var latest: Messages.Snapshot? = null
        private set

    private val writer = PacketWriter(ByteArray(Protocol.MAX_PACKET))
    private var lastHeardMs = 0L
    private var lastHeartbeatMs = 0L
    private var lastDiscoverMs = 0L
    private var lastJoinMs = 0L
    private var joinStartedMs = 0L
    private var lastSnapshotMs = 0L

    /** 지금 판의 첫 틱. 거듭 온 START 와 지난 판 스냅샷을 이것으로 가린다. */
    private var startTick = 0L

    /** 결과 화면에 있는가. HEARTBEAT 마다 함께 실어 보낸다. */
    private var inResult = false

    /** 누름을 앞으로 몇 번 더 실어 보낼지. (→ [sendInput]) */
    private var fireRepeats = 0
    private var specialRepeats = 0
    private var lastPingMs = 0L
    private var tankType = 0
    private var colorIndex = 0
    private var chosenName = playerName

    /** 같은 망에 방이 있는지 물어본다. */
    fun search() {
        state = State.SEARCHING
        host = Peer.NONE
        slot = -1
    }

    /** 찾은 방에 들어간다. */
    fun join(peer: Peer, tankType: Int, colorIndex: Int = 0) {
        host = peer
        this.tankType = tankType
        this.colorIndex = colorIndex
        state = State.JOINING
        startTick = 0L
        inResult = false
        lastHeardMs = clock()
        joinStartedMs = lastHeardMs
        sendJoin()
    }

    /** 준비 상태와 고른 것을 함께 올린다. */
    fun setReady(ready: Boolean, tankType: Int, colorIndex: Int = this.colorIndex, name: String = chosenName) {
        this.tankType = tankType
        this.colorIndex = colorIndex
        this.chosenName = name
        if (host == Peer.NONE) return
        send(Messages.writeReady(writer, Messages.Ready(ready, tankType, colorIndex, name)))
    }

    /**
     * 이번 틱의 조종 입력. 바뀐 것이 없어도 보낸다. UDP 는 잃어버리기 때문이다.
     *
     * 방향은 다음 틱이 덮어 주지만 누름은 한 틱뿐이라, 그 한 장을 잃으면 쏘지 않은 것이
     * 된다. 그래서 누름만 [PRESS_REPEATS] 장에 걸쳐 싣는다. Host 가 여러 번 받아도
     * 쿨타임이 막으므로 두 번 나가지 않는다.
     */
    fun sendInput(input: Messages.Input) {
        if (state != State.PLAYING) return
        if (input.fire) fireRepeats = PRESS_REPEATS
        if (input.special) specialRepeats = PRESS_REPEATS
        send(
            Messages.writeInput(
                writer,
                input.copy(fire = fireRepeats > 0, special = specialRepeats > 0),
            ),
        )
        if (fireRepeats > 0) fireRepeats--
        if (specialRepeats > 0) specialRepeats--
    }

    /** 결과 화면에 있는지 알린다. 방장이 PLAY AGAIN 을 열어 둘지 정한다. (계획서 §33) */
    fun sendPresence(present: Boolean) {
        inResult = present
        if (host == Peer.NONE) return
        send(Messages.writePresence(writer, present))
    }

    /** 판이 끝나고 로비로 돌아간다. 다음 START 를 기다린다. */
    fun returnToLobby() {
        if (state == State.PLAYING) state = State.LOBBY
    }

    fun leave() {
        if (host != Peer.NONE) send(Protocol.header(writer, Protocol.Type.LEAVE))
        state = State.DISCONNECTED
    }

    // -----------------------------------------------------------------------

    fun update() {
        val now = clock()
        transport.poll { from, data, length -> receive(from, data, length, now) }

        when (state) {
            State.SEARCHING -> discover(now)
            // 답이 없으면 다시 보낸다. 첫 패킷이 사라지면 영영 기다리게 된다.
            State.JOINING -> when {
                now - joinStartedMs >= Protocol.JOIN_TIMEOUT_MS -> {
                    // 방이 사라졌다. 끝없이 기다리면 화면이 "들어가는 중" 에 멈춘다.
                    state = State.DISCONNECTED
                    listener?.onDenied(Protocol.Deny.NO_RESPONSE)
                }
                now - lastJoinMs >= JOIN_RETRY_MS -> sendJoin()
            }
            State.LOBBY, State.PLAYING -> {
                heartbeat(now)
                ping(now)
            }
            State.DISCONNECTED -> Unit
        }

        if (state == State.LOBBY || state == State.PLAYING) {
            if (now - lastHeardMs > Protocol.TIMEOUT_MS) disconnect()
        }
    }

    /**
     * 두 스냅샷 사이 어디쯤을 그릴지. 0 이면 이전, 1 이면 최신.
     *
     * 방금 받은 장면을 곧바로 그리지 않고 **한 간격 뒤에서 따라간다.** 최신 것을
     * 바로 그리면 다음 장이 올 때까지 그릴 것이 없어 멈췄다가 튄다. 한 장 늦게
     * 따라가면 그 사이를 메울 수 있다. 대신 화면이 50ms 만큼 과거다.
     *
     * 간격은 도착한 시각이 아니라 **Host 의 틱**으로 잰다. Wi-Fi 는 몇 장을 모았다가
     * 한꺼번에 주기도 하는데, 도착 시각으로 재면 간격이 0 이 되어 화면이 튄다.
     *
     * 다음 장이 늦으면 1 에서 멈춘다. 앞질러 갔다가 되돌아오는 것보다 덜 거슬린다.
     */
    fun interpolation(): Float {
        val from = previous ?: return 1f
        val to = latest ?: return 1f
        val spanMs = ((to.tick - from.tick) * 1000f / TICKS_PER_SECOND).coerceIn(1f, MAX_SPAN_MS)
        return ((clock() - lastSnapshotMs) / spanMs).coerceIn(0f, 1f)
    }

    // -----------------------------------------------------------------------

    private fun receive(from: Peer, data: ByteArray, length: Int, now: Long) {
        try {
            handle(from, data, length, now)
        } catch (_: MalformedPacketException) {
            // 잘린 패킷은 없던 것으로 친다.
        }
    }

    private fun handle(from: Peer, data: ByteArray, length: Int, now: Long) {
        val reader = PacketReader(data, length)
        val type = Protocol.readType(reader)
        // 방에 들어간 뒤에는 그 방장 말만 듣는다. 같은 망의 다른 방이 보낸 것에
        // 끌려가지 않는다. 들어가는 중에는 방장이 다른 주소로 답할 수 있어 열어 둔다.
        val joined = state == State.LOBBY || state == State.PLAYING
        if (joined && from != host) return

        when (type) {
            Protocol.Type.ANNOUNCE -> if (state == State.SEARCHING) {
                listener?.onHostFound(from, Messages.readAnnounce(reader))
            }

            // 들어가는 중일 때만 받는다. JOIN 을 거듭 보내면 답도 여러 장 온다. 늦은 답에
            // 반응하면 판이 도는 중에 로비로 되돌아가 입력이 더 나가지 않는다.
            Protocol.Type.JOIN_ACK -> if (state == State.JOINING) {
                val ack = Messages.readJoinAck(reader)
                slot = ack.slot
                // 색은 Host 가 정한 것을 따른다. 원한 색을 남이 먼저 쥐었을 수 있다.
                colorIndex = ack.colorIndex
                host = from
                state = State.LOBBY
                lastHeardMs = now
                listener?.onJoined(ack.slot)
            }

            Protocol.Type.JOIN_DENY -> if (state == State.JOINING) {
                state = State.SEARCHING
                listener?.onDenied(reader.byte())
            }

            Protocol.Type.LOBBY -> if (joined) {
                lastHeardMs = now
                listener?.onLobby(Messages.readLobby(reader))
            }

            Protocol.Type.START -> if (joined) {
                lastHeardMs = now
                val start = Messages.readStart(reader)
                // 방장은 내 첫 입력을 볼 때까지 거듭 보낸다. 같은 판을 두 번 열지 않는다.
                if (start.startTick > startTick) {
                    startTick = start.startTick
                    // 지난 판 마지막 장면을 새 판에 얹으면 열리자마자 끝난 판이 된다.
                    previous = null
                    latest = null
                    inResult = false
                    fireRepeats = 0
                    specialRepeats = 0
                    state = State.PLAYING
                    listener?.onMatchStart(start)
                }
            }

            Protocol.Type.SNAPSHOT -> if (joined) {
                lastHeardMs = now
                if (state == State.PLAYING) acceptSnapshot(Messages.readSnapshot(reader), now)
            }

            Protocol.Type.HEARTBEAT -> lastHeardMs = now

            Protocol.Type.PING -> {
                lastHeardMs = now
                send(Messages.writePong(writer, Messages.readStamp(reader)))
            }

            Protocol.Type.PONG -> {
                lastHeardMs = now
                val sample = (now - Messages.readStamp(reader)).toInt().coerceIn(0, MAX_LATENCY_MS)
                latencyMs = if (latencyMs < 0) sample else {
                    (latencyMs * (1f - SMOOTHING) + sample * SMOOTHING).toInt()
                }
            }

            Protocol.Type.HOST_CLOSED -> disconnect()

            else -> Unit
        }
    }

    /** 앞선 것만 받는다. 뒤바뀌어 온 옛 장면을 그리면 탱크가 뒤로 튄다. */
    private fun acceptSnapshot(snapshot: Messages.Snapshot, now: Long) {
        val newest = latest?.tick ?: (startTick - 1)
        if (snapshot.tick <= newest) return
        // 끝난 판이 다시 움직이면 다음 판이다. 그 START 가 아직 안 왔으니 기다린다.
        val playing = MatchState.Phase.PLAYING.ordinal
        if (snapshot.phase == playing && latest?.let { it.phase != playing } == true) return
        previous = latest
        latest = snapshot
        lastSnapshotMs = now
    }

    private fun discover(now: Long) {
        if (now - lastDiscoverMs < DISCOVER_INTERVAL_MS) return
        lastDiscoverMs = now
        val packet = Protocol.header(writer, Protocol.Type.DISCOVER)
        transport.broadcast(Protocol.PORT, packet.buffer, packet.length)
    }

    private fun sendJoin() {
        lastJoinMs = clock()
        send(Messages.writeJoin(writer, Messages.Join(chosenName, tankType, colorIndex)))
    }

    private fun ping(now: Long) {
        if (host == Peer.NONE) return
        if (now - lastPingMs < Protocol.PING_INTERVAL_MS) return
        lastPingMs = now
        send(Messages.writePing(writer, now))
    }

    private fun heartbeat(now: Long) {
        if (now - lastHeartbeatMs < Protocol.HEARTBEAT_MS) return
        lastHeartbeatMs = now
        send(Messages.writeHeartbeat(writer, inResult))
    }

    private fun disconnect() {
        if (state == State.DISCONNECTED) return
        state = State.DISCONNECTED
        listener?.onDisconnected()
    }

    private fun send(packet: PacketWriter) {
        transport.send(host, packet.buffer, packet.length)
    }

    private companion object {
        const val DISCOVER_INTERVAL_MS = 700L
        const val JOIN_RETRY_MS = 400L
        const val MAX_LATENCY_MS = 9999
        const val TICKS_PER_SECOND = 60

        /** 누름 하나를 실어 보내는 장수. 연속 두 장을 잃어도 닿는다. */
        const val PRESS_REPEATS = 3

        /** 몇 장을 잇달아 잃은 뒤 이보다 길게 늘여 그리면 느린 화면처럼 보인다. */
        const val MAX_SPAN_MS = 200f

        /** 새 측정값을 이만큼만 반영한다. 숫자가 덜 흔들린다. */
        const val SMOOTHING = 0.3f
    }
}
