package com.kophas.battlecity.net

import com.kophas.battlecity.core.Direction
import com.kophas.battlecity.gameplay.GameWorld
import com.kophas.battlecity.gameplay.MatchState
import com.kophas.battlecity.gameplay.Tank
import com.kophas.battlecity.map.TileType
import kotlin.math.abs

/**
 * 게임 상태와 패킷 사이를 옮긴다. (계획서 §35)
 *
 * Host 는 [capture] 로 지금 상태를 담고, Client 는 [apply] 로 받은 상태를 자기
 * [GameWorld] 에 얹는다. Client 는 규칙을 굴리지 않는다. 받은 것을 그리기만 한다.
 *
 * 맵 자체는 오가지 않는다. seed 가 같으면 어느 기기에서나 같은 맵이 나오기 때문이다.
 * 다만 **부서진 자리**는 보내야 한다. Client 는 규칙을 굴리지 않으므로 알려 주지
 * 않으면 사라진 벽이 화면에 그대로 남는다.
 */
object SnapshotBridge {

    fun capture(world: GameWorld, match: MatchState, tick: Long): Messages.Snapshot =
        Messages.Snapshot(
            tick = tick,
            phase = match.phase.ordinal,
            enemiesRemaining = match.enemiesRemaining,
            baseDestroyed = world.map.baseDestroyed,
            baseHits = world.map.baseHitsRemaining,
            tanks = world.tanks.filter { it.alive }.map { tank ->
                Messages.TankState(
                    id = tank.id,
                    slot = tank.ownerSlot,
                    faction = tank.faction.ordinal,
                    type = tank.type.ordinal,
                    x = tank.x,
                    y = tank.y,
                    direction = tank.direction.ordinal,
                    hp = tank.hp.coerceIn(0, 255),
                    specialActive = tank.specialActive,
                    specialReady = tank.specialReadyRatio,
                    shots = tank.shotCount and SHOT_MASK,
                )
            },
            projectiles = world.projectiles.active.filter { it.active }.map { projectile ->
                Messages.ProjectileState(
                    id = projectile.id,
                    x = projectile.x,
                    y = projectile.y,
                    direction = projectile.direction.ordinal,
                    piercing = projectile.piercing,
                )
            },
            scores = match.players.map { slot ->
                Messages.ScoreState(slot.index, slot.kills, slot.lives, slot.eliminated)
            },
            baseShielded = world.map.baseShielded,
            tiles = changedCells(world)
                .map { Messages.TileChange(it, world.map.typeAtIndex(it).id.toInt()) },
            endReason = match.endReason.ordinal,
            winners = match.winners,
        )

    /** 방금 바뀐 셀이 먼저다. 남는 자리에 예전에 바뀐 셀을 돌아가며 싣는다. */
    private fun changedCells(world: GameWorld): List<Int> {
        val fresh = world.map.collectChanges(Protocol.TILE_REDUNDANCY, Protocol.MAX_TILE_CHANGES)
        val room = minOf(Protocol.TILE_SWEEP, Protocol.MAX_TILE_CHANGES - fresh.size)
        return (fresh + world.map.sweepChanges(room)).distinct()
    }

    /**
     * 두 장에 걸친 같은 번호가 정말 같은 탱크인가.
     *
     * 번호는 돌려 쓴다. 부서진 자리에서 새로 나온 자리까지를 이어 그리면 탱크가 맵을
     * 가로질러 미끄러진다.
     *
     * @param ticks 두 장 사이의 틱. 몇 장을 잃었으면 그만큼 멀리 가 있어도 같은 탱크다.
     */
    fun isSameTank(before: Messages.TankState, after: Messages.TankState?, ticks: Long): Boolean =
        after != null && before.slot == after.slot &&
            before.faction == after.faction && before.type == after.type &&
            abs(before.x - after.x) + abs(before.y - after.y) < reach(ticks)

    /** 포탄은 꺾지 않는다. 방향이 다르거나 뒤로 갔으면 다른 포탄이다. */
    fun isSameProjectile(
        before: Messages.ProjectileState,
        after: Messages.ProjectileState?,
        ticks: Long,
    ): Boolean {
        if (after == null || before.direction != after.direction || before.piercing != after.piercing) return false
        val direction = Direction.VALUES[before.direction.coerceIn(0, 3)]
        val forward = (after.x - before.x) * direction.dx + (after.y - before.y) * direction.dy
        val aside = (after.x - before.x) * direction.dy + (after.y - before.y) * direction.dx
        return forward >= 0f && forward < reach(ticks) && abs(aside) < 1f
    }

    /** 그 사이에 갈 수 있는 거리. 이보다 멀면 옮겨 간 것이 아니라 새로 나온 것이다. */
    private fun reach(ticks: Long): Float =
        maxOf(TELEPORT_PX, minOf(ticks, MAX_GAP_TICKS) * MAX_PX_PER_TICK)

    /** 잃은 장이 없어도 이만큼은 봐준다. 두 블록. */
    private const val TELEPORT_PX = 128f

    /** 가장 빠른 관통탄(560px/s)이 한 틱에 9.3px 을 간다. */
    private const val MAX_PX_PER_TICK = 10f

    /** 이보다 오래 끊겼으면 두 장을 견주어도 그 사이를 알 수 없다. 0.5초. */
    const val MAX_GAP_TICKS = 30L

    /** [Messages.TankState.shots] 에 실리는 비트. */
    const val SHOT_MASK = 0x7

    /**
     * 받은 상태를 세계에 얹는다.
     *
     * [previous] 가 있으면 그 사이를 [alpha] 만큼 메워 그린다. 상태는 20Hz 로 오는데
     * 화면은 60Hz 라 그대로 놓으면 초당 스무 번씩 뚝뚝 끊긴다.
     *
     * 세계의 탱크 목록을 스냅샷에 맞춰 늘리고 줄인다. Host 에서 부서진 탱크는
     * 스냅샷에서 빠지므로 여기서도 사라진다.
     */
    fun apply(
        world: GameWorld,
        latest: Messages.Snapshot,
        previous: Messages.Snapshot?,
        alpha: Float,
        /**
         * 자리 번호 -> 그 사람이 로비에서 고른 색.
         *
         * 색은 패킷에 실리지 않는다. START 로 이미 받은 것이라 여기서 되짚는다.
         * 자리 번호를 그대로 색으로 쓰면 로비에서 색을 바꾼 사람이 남의 색으로 보인다.
         */
        colorOf: (Int) -> Int = { it },
    ) {
        applyTiles(world, latest)
        val ticks = latest.tick - (previous?.tick ?: latest.tick)

        val before = previous?.tanks?.associateBy { it.id }.orEmpty()

        val seen = HashSet<Int>()
        for (state in latest.tanks) {
            seen += state.id
            val tank = world.tanks.firstOrNull { it.id == state.id }
                ?: spawnGhost(world, state, colorOf)
                ?: continue
            val old = before[state.id]?.takeIf { isSameTank(it, state, ticks) }
            // 겉모습도 매번 다시 맞춘다. 번호는 풀에서 돌려 쓰므로, 부서진 탱크가
            // 쓰던 번호를 다음 탱크가 물려받는다. 자리와 갈래와 색을 갱신하지 않으면
            // 다시 나온 탱크가 **앞사람 모습**으로 그려진다.
            world.dressRemoteTank(
                tank, factionOf(state), typeOf(state), state.slot, colorSlotOf(state, colorOf),
            )
            tank.specialCooldownRemaining = tank.specialCooldown * (1f - state.specialReady)
            // 규칙을 굴리지 않아도 이동 소리와 궤도는 움직이는지를 물어본다.
            tank.moving = old != null && (old.x != state.x || old.y != state.y)
            tank.x = blend(old?.x, state.x, alpha)
            tank.y = blend(old?.y, state.y, alpha)
            tank.direction = Direction.VALUES[state.direction.coerceIn(0, 3)]
            tank.hp = state.hp
            tank.specialActiveRemaining = if (state.specialActive) 1f else 0f
            tank.alive = true
        }

        // 스냅샷에 없는 탱크는 Host 에서 사라진 것이다.
        for (tank in world.tanks.toList()) {
            if (tank.id !in seen) world.despawn(tank)
        }

        applyProjectiles(world, latest, previous, alpha)
    }

    /**
     * 부서진 자리와 본진 상태를 그대로 놓는다.
     *
     * 셀마다 지금 종류를 받으므로 순서가 뒤바뀌어도 다음 스냅샷이 바로잡는다.
     */
    private fun applyTiles(world: GameWorld, latest: Messages.Snapshot) {
        for (tile in latest.tiles) {
            world.map.applyRemoteCell(tile.index, TileType.fromId(tile.type.toByte()))
        }
        world.map.applyRemoteBase(latest.baseDestroyed, latest.baseShielded, latest.baseHits)
    }

    private fun applyProjectiles(
        world: GameWorld,
        latest: Messages.Snapshot,
        previous: Messages.Snapshot?,
        alpha: Float,
    ) {
        val ticks = latest.tick - (previous?.tick ?: latest.tick)
        val before = previous?.projectiles?.associateBy { it.id }.orEmpty()
        // 포탄은 수가 자주 바뀐다. 전부 걷어내고 다시 놓는 편이 짝을 맞추는 것보다 싸다.
        for (projectile in world.projectiles.active.toList()) projectile.active = false
        world.projectiles.releaseIf { !it.active }

        for (state in latest.projectiles) {
            val projectile = world.projectiles.obtain() ?: break
            val old = before[state.id]?.takeIf { isSameProjectile(it, state, ticks) }
            projectile.launch(
                fromX = blend(old?.x, state.x, alpha),
                fromY = blend(old?.y, state.y, alpha),
                direction = Direction.VALUES[state.direction.coerceIn(0, 3)],
                owner = null,
                speed = 0f,
                power = 0,
                piercing = state.piercing,
            )
        }
    }

    private fun blend(from: Float?, to: Float, alpha: Float): Float =
        if (from == null) to else from + (to - from) * alpha.coerceIn(0f, 1f)

    private fun spawnGhost(
        world: GameWorld,
        state: Messages.TankState,
        colorOf: (Int) -> Int,
    ): Tank? = world.adoptRemoteTank(
        id = state.id,
        faction = factionOf(state),
        type = typeOf(state),
        ownerSlot = state.slot,
        colorSlot = colorSlotOf(state, colorOf),
        x = state.x,
        y = state.y,
        direction = Direction.VALUES[state.direction.coerceIn(0, 3)],
    )

    private fun factionOf(state: Messages.TankState): Tank.Faction =
        Tank.Faction.entries[state.faction.coerceIn(0, 1)]

    private fun typeOf(state: Messages.TankState): Tank.Type =
        if (factionOf(state) == Tank.Faction.PLAYER) {
            Tank.Type.playable(state.type)
        } else {
            Tank.Type.entries[state.type.coerceIn(0, Tank.Type.entries.lastIndex)]
        }

    /** COM 은 자리가 없다(-1). 그때는 COM 색을 쓰라는 뜻으로 -1 을 그대로 넘긴다. */
    private fun colorSlotOf(state: Messages.TankState, colorOf: (Int) -> Int): Int =
        if (state.slot < 0) -1 else colorOf(state.slot)
}
