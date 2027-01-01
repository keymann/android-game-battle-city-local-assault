package com.kophas.battlecity.net

/**
 * 로컬 Wi-Fi 대전 프로토콜. (계획서 §4, §35, §36)
 *
 * 인터넷 서버를 쓰지 않는다. 같은 공유기 아래에서 **Host 가 권위**를 갖고,
 * Client 는 입력만 보내고 상태를 받아 그린다. (계획서 §4.2)
 *
 * ```
 * Client -> Host   INPUT      방향 / 발사 / 특수기            60Hz, 바뀌지 않아도
 * Host -> Client   SNAPSHOT   탱크 / 포탄 / 본진 / 점수 / 국면  20Hz
 * ```
 *
 * ### 맵은 보내지 않는다
 *
 * 스테이지는 seed 하나로 어느 기기에서나 똑같이 만들어진다. 그래서 START 에
 * seed 와 [com.kophas.battlecity.map.StageData.gridHash] 만 실어 보내고, Client 가
 * 같은 맵을 스스로 만든 뒤 해시를 대조한다. 수백 KB 를 아끼고, 어긋나면 바로 안다.
 */
object Protocol {

    /** 패킷 앞머리. 같은 포트를 쓰는 남의 트래픽을 걸러 낸다. */
    const val MAGIC: Int = 0x42544C43 // "BTLC"

    /**
     * 프로토콜이 바뀌면 올린다. 다르면 접속을 거절한다.
     *
     * 2: 스냅샷에 바뀐 셀과 본진 보호막을 싣는다. START 에 이번 판 맵 해시를 싣는다.
     * 3: 스냅샷에 본진 남은 발수와 탱크가 고른 색을 싣는다.
     * 4: 스냅샷에 특수기 충전량 · 끝난 까닭 · 승자 · 쏜 횟수를 싣는다. START 의 시작 틱이 뜻을
     *    갖고 참가한 자리가 실린다. HEARTBEAT 에 결과 화면에 있는지를 싣는다.
     * 5: LOBBY 와 START 에 맵 종류를 싣는다. 탱크 종류에 COM 전용 넷이 늘었다.
     */
    const val VERSION: Int = 5

    /** 호스트가 여는 포트. */
    const val PORT: Int = 47654

    /** 호스트를 찾을 때 쓰는 브로드캐스트 포트. */
    const val DISCOVERY_PORT: Int = 47655

    /** 한 패킷의 최대 크기. 이더넷 MTU 안에 들어가야 쪼개지지 않는다. */
    const val MAX_PACKET: Int = 1200

    const val MAX_NAME: Int = 24

    /** 좌표를 접는 배율. 1 논리 px 을 4단계로 나눈다. */
    const val POSITION_SCALE: Float = 4f

    /** 상태 동기화 주기. 게임 로직 60Hz 를 3틱마다 한 번 내보낸다. (계획서 §36) */
    const val SNAPSHOT_HZ: Int = 20

    const val TICKS_PER_SNAPSHOT: Int = 60 / SNAPSHOT_HZ

    /** 이만큼 소식이 없으면 끊긴 것으로 본다. (계획서 §37) */
    const val TIMEOUT_MS: Long = 4000

    /** 살아 있다는 신호를 보내는 주기. */
    const val HEARTBEAT_MS: Long = 800

    /** 왕복 시간을 재는 주기. (계획서 §44.2 네트워크 상태 표시) */
    const val PING_INTERVAL_MS: Long = 1000

    /** 이 왕복 시간까지는 쾌적하다고 본다. */
    const val LATENCY_GOOD_MS: Int = 60

    /** 이 왕복 시간을 넘으면 끊길락 말락 한 것으로 본다. */
    const val LATENCY_POOR_MS: Int = 180

    /**
     * 바뀐 셀을 스냅샷 몇 장에 걸쳐 거듭 보낼지. (계획서 §36)
     *
     * 스냅샷은 최신 값 채널이라 재전송이 없다. 세 장에 걸쳐 같은 셀을 보내면
     * 연속 두 번 유실까지 견딘다.
     */
    const val TILE_REDUNDANCY: Int = 3

    /**
     * 스냅샷마다 덧붙여 훑는 셀 수.
     *
     * [TILE_REDUNDANCY] 는 짧은 유실만 견딘다. Wi-Fi 가 0.2초만 끊겨도 부서진 벽이
     * 참가자 화면에 영영 남는다. 지금까지 바뀐 셀을 조금씩 돌아가며 다시 보내면
     * 얼마나 끊겼든 몇 초 안에 맞아떨어진다.
     */
    const val TILE_SWEEP: Int = 16

    /** 스냅샷 한 장에 실을 수 있는 셀 수. 패킷이 MTU 를 넘지 않게 잡았다. */
    const val MAX_TILE_CHANGES: Int = 100

    /**
     * 이 시간 동안 새 입력이 없으면 이동을 멈춘다. (계획서 §37)
     *
     * 참가자는 매 틱 입력을 보내므로 정상 상황에서는 걸리지 않는다. 연결이 끊기고
     * 타임아웃으로 자리가 비기까지 4초 동안 탱크가 계속 달리는 것을 막는다.
     */
    const val INPUT_IDLE_MS: Long = 300

    /**
     * START 를 거듭 보내는 간격. 참가자의 첫 입력이 올 때까지 보낸다.
     *
     * 한 번만 보내면 그 한 장을 잃은 사람만 로비에 남고 판은 그대로 시작된다.
     */
    const val START_RETRY_MS: Long = 200

    /** 입장 답을 이만큼 기다린다. 넘으면 목록으로 돌려보낸다. */
    const val JOIN_TIMEOUT_MS: Long = 5000

    /** 로비에서 START 를 누른 뒤 세는 시간. (계획서 §38) */
    const val COUNTDOWN_SECONDS: Int = 3

    /** 최소 인원. (계획서 §28) */
    const val MIN_PLAYERS: Int = 2

    const val MAX_PLAYERS: Int = 4

    object Type {
        /** Client -> 브로드캐스트. 이 근처에 방이 있나? */
        const val DISCOVER: Int = 1

        /** Host -> Client. 여기 방이 있다. */
        const val ANNOUNCE: Int = 2

        /** Client -> Host. 들어가겠다. */
        const val JOIN: Int = 3

        /** Host -> Client. 몇 번 자리를 쓰라. */
        const val JOIN_ACK: Int = 4

        /** Host -> Client. 못 들어온다. */
        const val JOIN_DENY: Int = 5

        /** Host -> Client. 로비 현황. */
        const val LOBBY: Int = 6

        /** Client -> Host. 준비됐다 / 탱크를 골랐다. */
        const val READY: Int = 7

        /** Host -> Client. 시작한다. seed 와 시작 틱. */
        const val START: Int = 8

        /** Client -> Host. 조종 입력. */
        const val INPUT: Int = 9

        /** Host -> Client. 게임 상태. */
        const val SNAPSHOT: Int = 10

        /** 양쪽. 살아 있다. */
        const val HEARTBEAT: Int = 11

        /** Client -> Host. 나간다. */
        const val LEAVE: Int = 12

        /** Host -> Client. 방을 닫는다. (계획서 §37 Host 연결 종료) */
        const val HOST_CLOSED: Int = 13

        /** 양쪽. 보낸 시각을 실어 보낸다. 받은 쪽은 그대로 되돌려 준다. */
        const val PING: Int = 14

        /** 양쪽. PING 에 실려 온 시각을 그대로 돌려준다. 왕복 시간을 잰다. */
        const val PONG: Int = 15

        /** Client -> Host. 결과 화면에 있는가 / 떠났는가. (계획서 §33) */
        const val PRESENCE: Int = 16
    }

    object Deny {
        /** 답이 없다. 패킷에 실리는 값이 아니라 참가자가 스스로 내린 결론이다. */
        const val NO_RESPONSE: Int = 0
        const val VERSION_MISMATCH: Int = 1
        const val ROOM_FULL: Int = 2
        const val ALREADY_STARTED: Int = 3
    }

    /** 패킷 머리를 쓴다. 모든 패킷이 같은 머리로 시작한다. */
    fun header(writer: PacketWriter, type: Int): PacketWriter =
        writer.reset().int(MAGIC).byte(VERSION).byte(type)

    /**
     * 머리를 검사하고 종류를 돌려준다. 우리 패킷이 아니면 -1.
     *
     * @return 패킷 종류. 판별 실패 시 -1
     */
    fun readType(reader: PacketReader): Int {
        if (reader.remaining < HEADER_SIZE) return -1
        if (reader.int() != MAGIC) return -1
        if (reader.byte() != VERSION) return -1
        return reader.byte()
    }

    const val HEADER_SIZE: Int = 6
}
