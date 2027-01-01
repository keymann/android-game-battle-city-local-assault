package com.kophas.battlecity.net

import com.kophas.battlecity.core.Constants
import com.kophas.battlecity.core.Direction
import com.kophas.battlecity.gameplay.Explosion
import com.kophas.battlecity.gameplay.GameWorld
import com.kophas.battlecity.gameplay.Projectile
import com.kophas.battlecity.gameplay.Tank
import com.kophas.battlecity.map.TileType
import kotlin.math.abs

/**
 * 잇따른 두 스냅샷을 견주어 그 사이에 **무슨 일이 있었는지** 되살린다.
 *
 * Client 는 규칙을 굴리지 않는다. 폭발과 효과음은 규칙이 만들어 내는 것이라, 그대로
 * 두면 참가자 화면에서만 탱크가 소리 없이 사라진다. 사건을 따로 보내면 잃어버렸을 때
 * 되찾을 길이 없지만, 상태의 차이에서 끌어내면 다음 스냅샷이 알아서 메운다.
 *
 * 세계를 바꾸지 않는다. 연출을 얹고 [GameWorld.Listener] 로 소리만 낸다.
 */
class RemoteEffects {

    private var last: Messages.Snapshot? = null

    /** 새 판이다. 지난 판과 견주면 모든 탱크가 한꺼번에 터진다. */
    fun reset() {
        last = null
    }

    /**
     * [next] 가 새 스냅샷이면 연출을 낸다. 같은 것을 다시 받으면 아무 일도 없다.
     *
     * [SnapshotBridge.apply] **보다 먼저** 부른다. 벽돌이 방금 부서졌는지는 세계에 아직
     * 옛 셀이 남아 있을 때만 알 수 있다.
     */
    fun observe(world: GameWorld, next: Messages.Snapshot) {
        val before = last
        if (before != null && next.tick <= before.tick) return
        last = next
        if (before == null) return

        val broken = brokenCells(world, next)
        tanks(world, before, next)
        projectiles(world, before, next, broken)
        broken.forEach { world.listener?.onBrickDestroyed(it % world.map.cellsX, it / world.map.cellsX) }
        base(world, before, next)
    }

    private fun brokenCells(world: GameWorld, next: Messages.Snapshot): List<Int> =
        next.tiles.filter {
            it.type == TileType.EMPTY.id.toInt() && world.map.typeAtIndex(it.index) != TileType.EMPTY
        }.map { it.index }

    // --- 탱크 -------------------------------------------------------------

    private fun tanks(world: GameWorld, before: Messages.Snapshot, next: Messages.Snapshot) {
        val old = before.tanks.associateBy { it.id }
        val now = next.tanks.associateBy { it.id }

        for (gone in before.tanks) {
            if (SnapshotBridge.isSameTank(gone, now[gone.id])) continue
            val half = Tank.SIZE * 0.5f
            world.spawnExplosion(Explosion.Kind.TANK, gone.x + half, gone.y + half, Tank.SIZE * 1.6f)
            // 세계의 탱크는 아직 앞 상태 그대로다. 소리 쪽이 누구였는지 물어볼 수 있다.
            world.tankById(gone.id)?.let { world.listener?.onTankDestroyed(it, NOBODY) }
        }

        for (state in next.tanks) {
            val previous = old[state.id]
            if (previous == null || !SnapshotBridge.isSameTank(previous, state)) {
                val half = Tank.SIZE * 0.5f
                world.spawnExplosion(Explosion.Kind.SPAWN, state.x + half, state.y + half, Tank.SIZE)
                if (state.faction == Tank.Faction.ENEMY.ordinal) world.listener?.onEnemyAppeared()
                continue
            }
            val tank = world.tankById(state.id) ?: continue
            if (state.hp < previous.hp) {
                world.listener?.onTankDamaged(tank, previous.hp - state.hp, NOBODY)
            }
            if (state.specialActive && !previous.specialActive) {
                world.listener?.onSpecialActivated(tank, tank.special)
            }
        }
    }

    // --- 포탄 -------------------------------------------------------------

    private fun projectiles(
        world: GameWorld,
        before: Messages.Snapshot,
        next: Messages.Snapshot,
        broken: List<Int>,
    ) {
        val old = before.projectiles.associateBy { it.id }
        val now = next.projectiles.associateBy { it.id }

        for (gone in before.projectiles) {
            if (!SnapshotBridge.isSameProjectile(gone, now[gone.id])) impact(world, gone, broken)
        }
        for (shot in next.projectiles) {
            val previous = old[shot.id]
            if (previous == null || !SnapshotBridge.isSameProjectile(previous, shot)) launch(world, shot)
        }
    }

    private fun launch(world: GameWorld, shot: Messages.ProjectileState) {
        val direction = Direction.VALUES[shot.direction.coerceIn(0, 3)]
        val x = shot.x + Projectile.SIZE * 0.5f
        val y = shot.y + Projectile.SIZE * 0.5f
        val shooter = world.tanks
            .filter { it.alive && it.direction == direction }
            .minByOrNull { abs(it.centerX - x) + abs(it.centerY - y) }
            ?.takeIf { abs(it.centerX - x) + abs(it.centerY - y) < SHOOTER_REACH }

        if (shooter == null) {
            // 누가 쐈는지 모를 만큼 멀리 나갔다. 포탄 자리에서 불꽃이 나면 더 이상하다.
            world.listener?.onShotHeard()
            return
        }
        world.muzzleFlash(shooter)
        if (shot.piercing) {
            world.listener?.onSpecialActivated(shooter, shooter.special)
        } else {
            world.listener?.onFired(shooter)
        }
    }

    /** 사라진 포탄이 무엇에 부딪혔는지는 나아가던 쪽 바로 앞을 보면 안다. */
    private fun impact(world: GameWorld, shot: Messages.ProjectileState, broken: List<Int>) {
        val direction = Direction.VALUES[shot.direction.coerceIn(0, 3)]
        var x = shot.x + Projectile.SIZE * 0.5f
        var y = shot.y + Projectile.SIZE * 0.5f
        var kind = Explosion.Kind.BULLET_HIT

        for (step in 0..IMPACT_STEPS) {
            val cellX = world.map.toCellX(x)
            val cellY = world.map.toCellY(y)
            if (!world.map.inBounds(cellX, cellY)) break
            if (cellY * world.map.cellsX + cellX in broken) {
                kind = Explosion.Kind.BRICK_BREAK
                break
            }
            if (world.map.typeAt(cellX, cellY) == TileType.STEEL) {
                kind = Explosion.Kind.STEEL_HIT
                break
            }
            if (step == IMPACT_STEPS) break
            x += direction.dx * IMPACT_STEP_PX
            y += direction.dy * IMPACT_STEP_PX
        }
        if (kind == Explosion.Kind.BULLET_HIT) {
            // 앞에서 벽을 못 찾았다. 탱크나 다른 포탄과 부딪힌 것이니 마지막 자리에 둔다.
            x = shot.x + Projectile.SIZE * 0.5f
            y = shot.y + Projectile.SIZE * 0.5f
        }
        if (kind == Explosion.Kind.STEEL_HIT) {
            world.listener?.onSteelHit(x, y)
        } else {
            world.listener?.onProjectileHit(x, y)
        }
        world.spawnExplosion(kind, x, y, Constants.CELL_PX * 1.5f)
    }

    // --- 본진 -------------------------------------------------------------

    private fun base(world: GameWorld, before: Messages.Snapshot, next: Messages.Snapshot) {
        val (x, y) = world.baseCellCenter()
        when {
            next.baseDestroyed && !before.baseDestroyed -> {
                world.spawnExplosion(Explosion.Kind.TANK, x, y, Constants.BLOCK_PX * 1.5f)
                world.listener?.onBaseDestroyed()
            }
            next.baseHits < before.baseHits -> {
                world.spawnExplosion(Explosion.Kind.BRICK_BREAK, x, y, Constants.BLOCK_PX)
                world.listener?.onBaseDamaged(next.baseHits)
            }
            before.baseShielded && !next.baseShielded -> {
                world.spawnExplosion(Explosion.Kind.STEEL_HIT, x, y, Constants.BLOCK_PX)
                world.listener?.onBaseShieldHit()
            }
        }
    }

    private companion object {
        /** 누가 그랬는지는 스냅샷에 없다. 점수는 Host 가 따로 내려 준다. */
        const val NOBODY = -1

        /** 쏜 탱크로 볼 거리. 포신 끝에서 스냅샷 한두 장만큼 날아간 거리까지다. */
        const val SHOOTER_REACH = Constants.BLOCK_PX * 1.8f

        /** 사라지기 직전 자리에서 앞으로 더듬어 보는 폭. 스냅샷 한 장에 28px 을 간다. */
        const val IMPACT_STEP_PX = 8f
        const val IMPACT_STEPS = 5
    }
}
