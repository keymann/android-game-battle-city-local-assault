package com.kophas.battlecity.gameplay

import com.kophas.battlecity.core.Constants
import com.kophas.battlecity.core.Direction
import com.kophas.battlecity.map.StageData
import com.kophas.battlecity.map.TileMap
import com.kophas.battlecity.map.TileType
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round

/**
 * 게임 상태와 규칙. (계획서 §5, §31, §41-1)
 *
 * 안드로이드 의존이 전혀 없다. 렌더러도, 네트워크도 모른다.
 * 오직 고정 틱 단위로 상태를 굴리며, 모든 판정이 결정론적이다. (계획서 §41-4)
 * Phase 6 에서 Host 가 이 클래스를 권위 있게 굴리고 결과만 내려보낸다.
 */
class GameWorld(
    stage: StageData,
    private val balance: BalanceConfig,
    private val config: Config = Config(),
) {
    data class Config(
        val maxProjectiles: Int = 64,
        val maxExplosions: Int = 48,
        val maxTanks: Int = 24,
        val projectileSpeed: Float = Constants.BLOCK_PX * 7f,
        /** 얼음 마찰. 초당 남는 속도 비율이라 작을수록 빨리 멈춘다. */
        val iceFriction: Float = 0.12f,
        /** 폭발성 프롭 기본 반경(셀). 매니페스트 값이 없을 때 쓴다. */
        val defaultBlastCells: Int = 2,
        /**
         * 아군 포탄에도 맞는가. 방 설정이 정한다.
         *
         * 끄면 같은 편 포탄은 그냥 통과한다. 네 명이 좁은 맵에서 뒤엉키면
         * 서로 쏴서 죽는 일이 더 많아지기 때문에 끄고 싶을 수 있다.
         */
        val friendlyFire: Boolean = true,
    )

    /** 규칙 판정 결과를 밖으로 알린다. 사운드/점수/네트워크가 여기에 붙는다. */
    interface Listener {
        fun onBrickDestroyed(cellX: Int, cellY: Int) = Unit
        fun onProjectileHit(x: Float, y: Float) = Unit

        /** HP 가 깎였지만 아직 살아 있다. (계획서 §12, §13) */
        fun onTankDamaged(tank: Tank, amount: Int, attackerId: Int) = Unit

        fun onTankDestroyed(tank: Tank, killerId: Int) = Unit

        /** 탱크가 나왔다. 소리와 연출이 여기에 붙는다. */
        fun onTankSpawned(tank: Tank) = Unit

        /** COM 이 나온 것만 안다. 스냅샷을 받는 쪽은 탱크를 놓기 전에 알아챈다. */
        fun onEnemyAppeared() = Unit

        /** 포탄이 나갔다. */
        fun onFired(tank: Tank) = Unit

        /** 강철에 튕겼다. 부수지 못했다는 것을 알린다. */
        fun onSteelHit(x: Float, y: Float) = Unit

        /** 특수기를 발동했다. (계획서 §6) */
        fun onSpecialActivated(tank: Tank, special: BalanceConfig.Special) = Unit

        /** 지속형 특수기가 끝났다. */
        fun onSpecialExpired(tank: Tank, special: BalanceConfig.Special) = Unit

        /** 본진 보호막이 한 발을 막아 냈다. */
        fun onBaseShieldHit() = Unit

        /** 본진이 맞았지만 아직 버틴다. 남은 발수를 함께 넘긴다. */
        fun onBaseDamaged(hitsRemaining: Int) = Unit

        fun onBaseDestroyed() = Unit
    }

    val map: TileMap = TileMap(stage)
    val stage: StageData get() = map.stage

    val tanks: MutableList<Tank> = ArrayList(config.maxTanks)
    val projectiles = ObjectPool(config.maxProjectiles) { Projectile(it) }
    val explosions = ObjectPool(config.maxExplosions) { Explosion(it) }

    var listener: Listener? = null

    var gameOver: Boolean = false
        private set

    /**
     * 탱크 번호는 **풀 자리 번호**다. 새 번호를 세지 않는다.
     *
     * Client 가 Host 가 부른 번호로 같은 자리를 꺼낼 수 있어야 하기 때문이다
     * ([ObjectPool.obtainAt]). 그래서 번호는 **돌려 쓴다** — 부서진 탱크의 번호를
     * 다음에 나오는 탱크가 물려받는다. 번호만 보고 같은 탱크라고 믿으면 안 된다.
     * (→ [com.kophas.battlecity.net.SnapshotBridge])
     */
    private val tankPool = ObjectPool(config.maxTanks) { Tank(it) }

    // -----------------------------------------------------------------------
    // 스폰
    // -----------------------------------------------------------------------

    /**
     * 능력치는 전부 [BalanceConfig] 에서 읽어 채운다. 호출자가 숫자를 넘기지 않는다.
     * (계획서 §7 중요 구현 원칙)
     */
    fun spawnTank(
        faction: Tank.Faction,
        type: Tank.Type,
        colorSlot: Int,
        blockIndex: Int,
        direction: Direction,
        ownerSlot: Int = -1,
    ): Tank? {
        val tank = tankPool.obtain() ?: return null
        val (px, py) = stage.blockToPx(blockIndex)

        equip(tank, faction, type)
        tank.colorSlot = colorSlot
        tank.ownerSlot = ownerSlot
        tank.spawnAt(px, py, direction)
        tank.spawnGuardRemaining = balance.rules.spawnGuardSeconds

        tanks += tank
        spawnExplosion(Explosion.Kind.SPAWN, tank.centerX, tank.centerY, Tank.SIZE)
        listener?.onTankSpawned(tank)
        return tank
    }

    /** 갈래와 종류에 맞는 능력치를 채운다. Host 와 Client 가 같은 표를 쓴다. */
    private fun equip(tank: Tank, faction: Tank.Faction, type: Tank.Type) {
        val stats = balance.statsFor(faction, type)
        tank.faction = faction
        tank.type = type
        tank.attackPower = stats.attackPower
        tank.defensePower = stats.defensePower
        tank.maxHp = balance.rules.maxHp
        // 갈래별 계수를 함께 먹인 값이다. COM 은 사람 탱크보다 조금 무디다.
        tank.moveSpeed = balance.moveSpeedFor(faction, type)
        tank.fireCooldown = balance.fireCooldownFor(faction, type)
        tank.special = stats.special
        tank.specialCooldown = stats.specialCooldownSeconds
        tank.specialDuration = stats.specialDurationSeconds
        tank.shieldDamageReduction = stats.damageReduction
        tank.dashSpeedMultiplier = stats.speedMultiplier
        tank.burstCount = stats.burstCount
        tank.burstInterval = stats.burstIntervalSeconds
        tank.shellSpeedScale = stats.shellSpeedScale
        tank.specialWindup = stats.specialWindupSeconds
        tank.specialPower = stats.specialPower
        tank.specialRadiusCells = stats.specialRadiusCells
    }

    /**
     * Host 가 보낸 탱크를 그대로 받아 놓는다. (계획서 §35 Host -> Client)
     *
     * Client 는 규칙을 굴리지 않는다. 화면에 그릴 것을 세계에 앉히기만 한다. id 는 Host 가 정한 것을 쓴다.
     * 그래야 다음 스냅샷에서 같은 탱크를 알아본다.
     */
    fun adoptRemoteTank(
        id: Int,
        faction: Tank.Faction,
        type: Tank.Type,
        ownerSlot: Int,
        /** 로비에서 고른 색. 자리 번호와 다를 수 있다. COM 은 -1. */
        colorSlot: Int,
        x: Float,
        y: Float,
        direction: Direction,
    ): Tank? {
        val tank = tankById(id) ?: tankPool.obtainAt(id)?.also { tanks += it } ?: return null
        // 풀에서 꺼낸 것에는 앞 주인의 능력치가 남아 있다. 같은 종류여도 한 번은 채운다.
        equip(tank, faction, type)
        dressRemoteTank(tank, faction, type, ownerSlot, colorSlot)
        tank.spawnAt(x, y, direction)
        tank.spawnGuardRemaining = 0f
        return tank
    }

    /**
     * 겉모습과 능력치를 Host 가 말한 대로 맞춘다.
     *
     * 번호를 돌려 쓰므로 같은 번호에 다른 종류가 올 수 있다. 특수기까지 갈아 끼우지
     * 않으면 방어형이 대시 잔상을 끌고, SPECIAL 버튼이 사라지기도 한다.
     */
    fun dressRemoteTank(tank: Tank, faction: Tank.Faction, type: Tank.Type, ownerSlot: Int, colorSlot: Int) {
        if (tank.faction != faction || tank.type != type) equip(tank, faction, type)
        tank.ownerSlot = ownerSlot
        tank.colorSlot = colorSlot
    }

    /**
     * [preferred] 부터 살펴 비어 있는 리스폰 자리를 고른다. 모두 찼으면 null.
     *
     * 선 탱크 위에 겹쳐 나오면 서로에게 막혀 둘 다 한 발짝도 못 움직인다. 제 자리가
     * 차 있으면 다른 사람 자리를, 그것도 차 있으면 가까운 빈 칸을 쓴다. 자리 하나를
     * 깔고 앉은 COM 때문에 영영 못 나오는 일이 없어야 한다.
     */
    fun freeSpawnBlock(preferred: Int): Int? {
        if (isBlockFree(preferred)) return preferred
        stage.playerSpawnBlocks.firstOrNull { isBlockFree(it) }?.let { return it }

        val px = preferred % stage.blocksX
        val py = preferred / stage.blocksX
        for (radius in 1..SPAWN_SEARCH_RADIUS) {
            for (dy in -radius..radius) {
                for (dx in -radius..radius) {
                    if (maxOf(abs(dx), abs(dy)) != radius) continue
                    val x = px + dx
                    val y = py + dy
                    if (x !in 0 until stage.blocksX || y !in 0 until stage.blocksY) continue
                    val block = y * stage.blocksX + x
                    if (isBlockFree(block)) return block
                }
            }
        }
        return null
    }

    private fun isBlockFree(block: Int): Boolean {
        val (x, y) = stage.blockToPx(block)
        val cellX = map.toCellX(x)
        val cellY = map.toCellY(y)
        for (dy in 0 until Constants.CELLS_PER_BLOCK) {
            for (dx in 0 until Constants.CELLS_PER_BLOCK) {
                if (map.typeAt(cellX + dx, cellY + dy).blocksTank) return false
            }
        }
        val size = Constants.BLOCK_PX
        return tanks.none {
            it.alive && it.x < x + size && it.x + Tank.SIZE > x && it.y < y + size && it.y + Tank.SIZE > y
        }
    }

    fun tankById(id: Int): Tank? = tanks.firstOrNull { it.id == id }

    fun despawn(tank: Tank) {
        tank.alive = false
        tanks.remove(tank)
        tankPool.release(tank)
    }

    // -----------------------------------------------------------------------
    // 틱
    // -----------------------------------------------------------------------

    fun update(deltaSeconds: Float) {
        if (gameOver) {
            // 규칙은 멈추되 터지던 것은 끝까지 터진다. 같이 멈추면 본진이 부서지는 순간의
            // 불꽃이 결과 화면으로 넘어갈 때까지 허공에 박혀 있다.
            updateEffectsOnly(deltaSeconds)
            return
        }

        for (tank in tanks) {
            if (!tank.alive) continue
            if (tank.spawnGuardRemaining > 0f) tank.spawnGuardRemaining -= deltaSeconds
            if (tank.fireCooldownRemaining > 0f || tank.burstFired > 0) {
                tank.fireCooldownRemaining -= deltaSeconds
                // 몰아 쏘다 표적을 놓쳤다. 다음에는 처음부터 다시 센다.
                if (tank.fireCooldownRemaining < -BURST_RESET_SECONDS) tank.burstFired = 0
            }
            updateSpecial(tank, deltaSeconds)
            // 도화선이 다 타서 방금 터졌을 수 있다.
            if (!tank.alive) continue
            moveTank(tank, deltaSeconds)
        }

        updateProjectiles(deltaSeconds)
        updateEffectsOnly(deltaSeconds)

        reportBaseDestroyed()
    }

    private fun reportBaseDestroyed() {
        if (!map.baseDestroyed || gameOver) return
        gameOver = true
        listener?.onBaseDestroyed()
    }

    /**
     * 연출만 흘려보낸다. Client 와, 승패가 갈린 뒤의 Host 가 쓴다. (계획서 §4.2)
     *
     * 이동도 충돌도 하지 않는다. Client 는 그것을 스냅샷으로 받는다.
     * 폭발 애니메이션까지 멈추면 화면이 죽은 것처럼 보이므로 그것만 굴린다.
     */
    fun updateEffectsOnly(deltaSeconds: Float) {
        for (explosion in explosions.active) explosion.update(deltaSeconds)
        explosions.releaseIf { it.finished.also { done -> if (done) it.active = false } }
    }

    // -----------------------------------------------------------------------
    // 이동 (계획서 §31 충돌 우선순위: Tile -> Tank)
    // -----------------------------------------------------------------------

    /**
     * 방향을 바꾼다.
     *
     * 수직 방향으로 꺾을 때는 반대 축을 셀 격자에 맞춘다. 원작에서 좁은 통로에
     * 정확히 들어갈 수 있는 이유가 이 스냅이다. 스냅한 자리가 막혀 있으면 되돌린다.
     */
    fun steer(tank: Tank, direction: Direction) {
        if (tank.direction == direction) return
        // 돌격과 자폭은 물릴 수 없다. 방향을 보고 비킨 사람이 손해를 보면 안 된다.
        if (tank.charging || tank.fused) return
        val turningPerpendicular = direction.isHorizontal != tank.direction.isHorizontal
        tank.direction = direction
        if (!turningPerpendicular) return

        val originalX = tank.x
        val originalY = tank.y
        if (direction.isHorizontal) {
            tank.y = snapToCell(tank.y)
        } else {
            tank.x = snapToCell(tank.x)
        }
        if (blocked(tank, tank.x, tank.y)) {
            tank.x = originalX
            tank.y = originalY
        }
    }

    private fun moveTank(tank: Tank, deltaSeconds: Float) {
        val slip = map.slipFactor(tank.x, tank.y, Tank.SIZE, Tank.SIZE)

        var velocityX: Float
        var velocityY: Float
        if (tank.moving) {
            velocityX = tank.direction.dx * tank.effectiveMoveSpeed
            velocityY = tank.direction.dy * tank.effectiveMoveSpeed
            tank.slideX = velocityX
            tank.slideY = velocityY
        } else if (slip > 0f) {
            // 얼음 위에서는 입력이 끊겨도 관성으로 미끄러진다.
            val retained = slip.pow(deltaSeconds)
            tank.slideX *= retained
            tank.slideY *= retained
            velocityX = tank.slideX
            velocityY = tank.slideY
            if (abs(velocityX) < SLIDE_EPSILON) velocityX = 0f
            if (abs(velocityY) < SLIDE_EPSILON) velocityY = 0f
        } else {
            tank.slideX = 0f
            tank.slideY = 0f
            return
        }

        if (velocityX == 0f && velocityY == 0f) return
        moveAxis(tank, velocityX * deltaSeconds, velocityY * deltaSeconds)
    }

    private fun moveAxis(tank: Tank, deltaX: Float, deltaY: Float) {
        val targetX = clampX(tank.x + deltaX)
        val targetY = clampY(tank.y + deltaY)
        if (tank.rushing) crash(tank, targetX, targetY)

        if (!blocked(tank, targetX, targetY)) {
            tank.x = targetX
            tank.y = targetY
            return
        }

        // 막혔으면 장애물 표면에 정확히 붙인다. 남은 관성은 버린다.
        val snappedX = if (deltaX > 0f) {
            floor((targetX + Tank.SIZE) / Constants.CELL_PX) * Constants.CELL_PX - Tank.SIZE
        } else if (deltaX < 0f) {
            kotlin.math.ceil(targetX / Constants.CELL_PX) * Constants.CELL_PX
        } else {
            tank.x
        }
        val snappedY = if (deltaY > 0f) {
            floor((targetY + Tank.SIZE) / Constants.CELL_PX) * Constants.CELL_PX - Tank.SIZE
        } else if (deltaY < 0f) {
            kotlin.math.ceil(targetY / Constants.CELL_PX) * Constants.CELL_PX
        } else {
            tank.y
        }

        val candidateX = clampX(if (deltaX != 0f) snappedX else tank.x)
        val candidateY = clampY(if (deltaY != 0f) snappedY else tank.y)
        if (!blocked(tank, candidateX, candidateY)) {
            tank.x = candidateX
            tank.y = candidateY
        }
        tank.slideX = 0f
        tank.slideY = 0f
    }

    /**
     * 돌격 중에 [x],[y] 로 나아가며 부딪히는 것을 처리한다.
     *
     * 벽돌은 부수고 계속 간다. 탱크나 부서지지 않는 것에 부딪히면 거기서 멈춘다.
     */
    private fun crash(tank: Tank, x: Float, y: Float) {
        var halted = (x == tank.x && y == tank.y)

        val right = map.toCellX(x + Tank.SIZE - CELL_EPSILON)
        val bottom = map.toCellY(y + Tank.SIZE - CELL_EPSILON)
        for (cy in map.toCellY(y)..bottom) {
            for (cx in map.toCellX(x)..right) {
                val type = map.typeAt(cx, cy)
                if (type == TileType.BRICK) {
                    val result = map.damageCell(cx, cy, piercing = false)
                    spawnExplosion(
                        Explosion.Kind.BRICK_BREAK,
                        (cx + 0.5f) * Constants.CELL_PX,
                        (cy + 0.5f) * Constants.CELL_PX,
                        Constants.CELL_PX * 1.5f,
                    )
                    listener?.onBrickDestroyed(cx, cy)
                    if (result == TileMap.DamageResult.EXPLODED) detonate(cx, cy)
                } else if (type.blocksTank) {
                    halted = true
                }
            }
        }
        for (other in tanks) {
            if (other === tank || !other.alive) continue
            if (x >= other.x + Tank.SIZE || x + Tank.SIZE <= other.x ||
                y >= other.y + Tank.SIZE || y + Tank.SIZE <= other.y
            ) {
                continue
            }
            halted = true
            if (other.faction != tank.faction) applyDamage(other, tank.specialPower, tank.id)
        }
        if (!halted) return

        tank.specialActiveRemaining = 0f
        tank.moving = false
        spawnExplosion(
            Explosion.Kind.STEEL_HIT,
            tank.centerX + tank.direction.dx * Tank.SIZE * 0.5f,
            tank.centerY + tank.direction.dy * Tank.SIZE * 0.5f,
            Constants.BLOCK_PX,
        )
        listener?.onSteelHit(tank.centerX, tank.centerY)
        listener?.onSpecialExpired(tank, tank.special)
    }

    private fun blocked(tank: Tank, x: Float, y: Float): Boolean {
        if (map.blocksTank(x, y, Tank.SIZE, Tank.SIZE)) return true
        for (other in tanks) {
            if (other === tank || !other.alive) continue
            if (x < other.x + Tank.SIZE && x + Tank.SIZE > other.x &&
                y < other.y + Tank.SIZE && y + Tank.SIZE > other.y
            ) {
                return true
            }
        }
        return false
    }

    private fun clampX(value: Float): Float = min(max(value, 0f), map.widthPx - Tank.SIZE)

    private fun clampY(value: Float): Float = min(max(value, 0f), map.heightPx - Tank.SIZE)

    private fun snapToCell(value: Float): Float =
        round(value / Constants.CELL_PX) * Constants.CELL_PX

    // -----------------------------------------------------------------------
    // 특수기 (계획서 §6)
    // -----------------------------------------------------------------------

    /**
     * 특수기를 쓴다.
     *
     * 타입별로 하는 일이 다르지만 쿨타임 규칙은 하나다.
     *   - 공격형 **관통탄** : 강철을 부수고 탱크를 관통하는 포탄 한 발 (즉발)
     *   - 방어형 **방어막** : 지속 시간 동안 받는 피해 감소 (지속)
     *   - 스피드형 **대시** : 지속 시간 동안 이동속도 배수 (지속)
     *   - 돌격형 **돌격** : 잠깐 멈췄다가 곧게 달려 들이받는다 (지속)
     *   - 자폭형 **폭탄** : 지속 시간이 끝나면 터진다 (지속)
     *
     * 즉발형은 발사 쿨타임과 무관하게 나간다. 특수기 쿨타임이 따로 있기 때문이다.
     *
     * @return 실제로 발동했으면 true
     */
    fun activateSpecial(tank: Tank): Boolean {
        if (!tank.canUseSpecial) return false

        when (tank.special) {
            BalanceConfig.Special.PIERCING -> {
                val projectile = launchProjectile(tank, tank.attackPower, piercing = true)
                    ?: return false
                // 관통탄은 발사 쿨타임을 소모하지 않는다. 특수기 쿨타임이 대신 잡아 준다.
                projectile.piercing = true
            }

            BalanceConfig.Special.SHIELD -> {
                tank.specialActiveRemaining = tank.specialDuration
                tank.damageReduction = tank.shieldDamageReduction
            }

            BalanceConfig.Special.DASH,
            BalanceConfig.Special.CHARGE,
            BalanceConfig.Special.BOMB,
            -> {
                tank.specialActiveRemaining = tank.specialDuration
            }

            BalanceConfig.Special.NONE -> return false
        }

        tank.specialCooldownRemaining = tank.specialCooldown
        listener?.onSpecialActivated(tank, tank.special)
        return true
    }

    private fun updateSpecial(tank: Tank, deltaSeconds: Float) {
        if (tank.specialCooldownRemaining > 0f) tank.specialCooldownRemaining -= deltaSeconds
        if (tank.specialActiveRemaining <= 0f) return

        tank.specialActiveRemaining -= deltaSeconds
        // 조종간이 무엇을 누르고 있든 돌격은 달리고 도화선이 붙은 탱크는 선다.
        if (tank.charging) tank.moving = tank.rushing
        if (tank.fused) tank.moving = false
        if (tank.specialActiveRemaining > 0f) return

        // 지속 효과를 되돌린다. 대시는 effectiveMoveSpeed 가 알아서 원래대로 돌아간다.
        tank.specialActiveRemaining = 0f
        if (tank.special == BalanceConfig.Special.SHIELD) tank.damageReduction = 0f
        listener?.onSpecialExpired(tank, tank.special)
        if (tank.special == BalanceConfig.Special.BOMB) destroyTank(tank, NOBODY, selfDestruct = true)
    }

    // -----------------------------------------------------------------------
    // 발사와 포탄
    // -----------------------------------------------------------------------

    /**
     * @param power 생략하면 탱크의 공격력을 그대로 쓴다.
     */
    fun fire(tank: Tank, power: Int = tank.attackPower, piercing: Boolean = false): Projectile? {
        if (!tank.canFire) return null
        val projectile = launchProjectile(tank, power, piercing) ?: return null
        tank.burstFired++
        if (tank.burstFired < tank.burstCount) {
            tank.fireCooldownRemaining = tank.burstInterval
        } else {
            tank.burstFired = 0
            tank.fireCooldownRemaining = tank.fireCooldown
        }
        muzzleFlash(tank)
        listener?.onFired(tank)
        return projectile
    }

    /** 쿨타임을 건드리지 않고 포탄만 내보낸다. 일반 발사와 특수기가 함께 쓴다. */
    private fun launchProjectile(tank: Tank, power: Int, piercing: Boolean): Projectile? {
        val projectile = projectiles.obtain() ?: return null

        // 포신 끝에서 나가도록 탱크 중심에서 반 블록 밀어낸다.
        val spawnX = tank.centerX + tank.direction.dx * (Tank.SIZE * 0.5f) - Projectile.SIZE * 0.5f
        val spawnY = tank.centerY + tank.direction.dy * (Tank.SIZE * 0.5f) - Projectile.SIZE * 0.5f
        projectile.launch(
            fromX = spawnX,
            fromY = spawnY,
            direction = tank.direction,
            owner = tank,
            speed = if (piercing) balance.units.piercingProjectileSpeed
            else balance.units.projectileSpeed * tank.shellSpeedScale,
            power = power,
            piercing = piercing,
        )
        tank.shotCount++
        return projectile
    }

    /** 총구 화염. 포신 끝에서 진행 방향으로 뻗는다. */
    fun muzzleFlash(tank: Tank) = muzzleFlash(tank.centerX, tank.centerY, tank.direction)

    fun muzzleFlash(centerX: Float, centerY: Float, direction: Direction) {
        val offset = Tank.SIZE * 0.55f
        spawnExplosion(
            kind = Explosion.Kind.MUZZLE,
            centerX = centerX + direction.dx * offset,
            centerY = centerY + direction.dy * offset,
            size = Constants.CELL_PX * 1.5f,
            direction = direction,
        )
    }

    private fun updateProjectiles(deltaSeconds: Float) {
        for (projectile in projectiles.active) {
            if (!projectile.active) continue

            // 셀보다 큰 폭으로 전진하면 벽을 뚫고 지나간다. 잘게 나눠 전진한다.
            val distance = projectile.speed * deltaSeconds
            val steps = max(1, kotlin.math.ceil(distance / MAX_SUBSTEP_PX).toInt())
            val stepDistance = distance / steps

            var step = 0
            while (step < steps && projectile.active) {
                projectile.x += projectile.direction.dx * stepDistance
                projectile.y += projectile.direction.dy * stepDistance
                resolveProjectile(projectile)
                step++
            }
        }

        resolveProjectileCollisions()
        projectiles.releaseIf { !it.active }
    }

    private fun resolveProjectile(projectile: Projectile) {
        val outside = projectile.centerX < 0f || projectile.centerY < 0f ||
            projectile.centerX >= map.widthPx || projectile.centerY >= map.heightPx
        if (outside) {
            explodeProjectile(projectile, Explosion.Kind.BULLET_HIT)
            return
        }
        // 탱크 충돌이 타일보다 먼저다. 벽에 붙어 있는 탱크를 맞힐 수 있어야 한다.
        if (hitTanks(projectile)) return
        hitTiles(projectile)
    }

    /** @return 탱크에 막혀 포탄이 사라졌으면 true. 관통탄은 맞히고도 계속 난다. */
    private fun hitTanks(projectile: Projectile): Boolean {
        for (tank in tanks) {
            if (!tank.alive) continue
            if (tank.id == projectile.ownerId) continue
            if (!config.friendlyFire && tank.faction == projectile.ownerFaction) continue
            if (tank.spawnGuardRemaining > 0f) continue
            if (!projectile.overlaps(tank)) continue

            applyDamage(tank, projectile.power, projectile.ownerId)
            if (!projectile.piercing) {
                explodeProjectile(projectile, Explosion.Kind.BULLET_HIT)
                return true
            }
        }
        return false
    }

    private fun hitTiles(projectile: Projectile) {
        val (cellX, cellY) = firstBlockedCell(projectile) ?: return

        var stopped = false
        var brokeSomething = false
        var steelHit = false
        // 원작처럼 탱크 폭만큼(셀 2칸) 뚫린다.
        for ((ix, iy) in impactCells(projectile, cellX, cellY)) {
            val result = map.damageCell(ix, iy, projectile.piercing)
            if (result.stopsBullet) stopped = true
            when (result) {
                TileMap.DamageResult.DESTROYED, TileMap.DamageResult.EXPLODED -> {
                    brokeSomething = true
                    listener?.onBrickDestroyed(ix, iy)
                    if (result == TileMap.DamageResult.EXPLODED) detonate(ix, iy)
                }

                TileMap.DamageResult.BLOCKED ->
                    if (map.typeAt(ix, iy) == TileType.STEEL) steelHit = true

                TileMap.DamageResult.BASE_SHIELDED,
                TileMap.DamageResult.BASE_DAMAGED,
                TileMap.DamageResult.BASE_HIT,
                -> {
                    // 본진은 여러 셀이지만 한 발은 한 번만 깎는다.
                    showBaseHit(result, ix, iy)
                    break
                }

                TileMap.DamageResult.NONE -> Unit
            }
        }
        if (!stopped) return

        // 무엇에 막혔는지가 눈에 보여야 한다. 강철에 튕긴 것과 벽돌을 부순 것은
        // 다음에 어디를 노려야 하는지가 달라진다.
        if (steelHit) listener?.onSteelHit(projectile.centerX, projectile.centerY)
        explodeProjectile(
            projectile,
            when {
                brokeSomething -> Explosion.Kind.BRICK_BREAK
                steelHit -> Explosion.Kind.STEEL_HIT
                else -> Explosion.Kind.BULLET_HIT
            },
        )
    }

    /**
     * 포탄이 걸친 셀 가운데 처음 막히는 곳.
     *
     * 포탄은 탱크 중앙에서 나가므로 셀 경계에 정확히 걸친다. 중심 셀 하나만 보면 옆
     * 셀에 있는 벽을 지나쳐 버린다. AABB 전체를 본다.
     */
    private fun firstBlockedCell(projectile: Projectile): Pair<Int, Int>? {
        val minCellX = map.toCellX(projectile.x)
        val maxCellX = map.toCellX(projectile.x + Projectile.SIZE - CELL_EPSILON)
        val minCellY = map.toCellY(projectile.y)
        val maxCellY = map.toCellY(projectile.y + Projectile.SIZE - CELL_EPSILON)
        for (cy in minCellY..maxCellY) {
            for (cx in minCellX..maxCellX) {
                if (map.typeAt(cx, cy).blocksBullet) return cx to cy
            }
        }
        return null
    }

    private fun showBaseHit(result: TileMap.DamageResult, cellX: Int, cellY: Int) {
        val (kind, size) = when (result) {
            TileMap.DamageResult.BASE_SHIELDED -> {
                listener?.onBaseShieldHit()
                Explosion.Kind.STEEL_HIT to Constants.BLOCK_PX
            }
            // 아직 버틴다. 부서지는 것보다 작게 터뜨려 둘을 구별한다.
            TileMap.DamageResult.BASE_DAMAGED -> {
                listener?.onBaseDamaged(map.baseHitsRemaining)
                Explosion.Kind.BRICK_BREAK to Constants.BLOCK_PX
            }
            else -> Explosion.Kind.TANK to Constants.BLOCK_PX * 1.5f
        }
        spawnExplosion(kind, (cellX + 0.5f) * Constants.CELL_PX, (cellY + 0.5f) * Constants.CELL_PX, size)
    }

    /** 진행 방향에 수직으로 탱크 폭만큼 걸치는 셀들. */
    private fun impactCells(projectile: Projectile, cellX: Int, cellY: Int): List<Pair<Int, Int>> {
        val half = Tank.SIZE * 0.5f
        return if (projectile.direction.isHorizontal) {
            val top = map.toCellY(projectile.centerY - half + 1f)
            val bottom = map.toCellY(projectile.centerY + half - 1f)
            (top..bottom).map { cellX to it }
        } else {
            val left = map.toCellX(projectile.centerX - half + 1f)
            val right = map.toCellX(projectile.centerX + half - 1f)
            (left..right).map { it to cellY }
        }
    }

    /** 포탄끼리 부딪히면 둘 다 사라진다. 원작과 같은 규칙이다. */
    private fun resolveProjectileCollisions() {
        val active = projectiles.active
        for (i in active.indices) {
            val a = active[i]
            if (!a.active) continue
            for (j in i + 1 until active.size) {
                val b = active[j]
                if (!b.active) continue
                if (a.ownerFaction == b.ownerFaction) continue
                if (!a.overlaps(b)) continue
                explodeProjectile(a, Explosion.Kind.BULLET_HIT)
                explodeProjectile(b, Explosion.Kind.BULLET_HIT)
                break
            }
        }
    }

    private fun explodeProjectile(projectile: Projectile, kind: Explosion.Kind) {
        projectile.active = false
        if (kind != Explosion.Kind.STEEL_HIT) {
            listener?.onProjectileHit(projectile.centerX, projectile.centerY)
        }
        spawnExplosion(kind, projectile.centerX, projectile.centerY, Constants.CELL_PX * 1.5f)
    }

    // -----------------------------------------------------------------------
    // 파괴와 폭발
    // -----------------------------------------------------------------------

    /**
     * 피해를 준다. (계획서 §13)
     *
     * ```
     * Damage = max(1, 공격력 - 방어력 x 계수)
     * ```
     * 공식과 계수는 balance.json 이 정한다. 여기서는 적용만 한다.
     *
     * @return 실제로 깎인 HP
     */
    fun applyDamage(tank: Tank, attackPower: Int, attackerId: Int): Int {
        if (!tank.alive || tank.spawnGuardRemaining > 0f) return 0

        var amount = balance.damageOf(attackPower, tank.defensePower)
        // 방어형 특수기(방어막)는 Phase 4 에서 켜진다. 여기서는 훅만 열어 둔다.
        amount = (amount * (1f - tank.damageReduction)).toInt().coerceAtLeast(1)

        val applied = kotlin.math.min(amount, tank.hp)
        tank.hp -= applied

        if (tank.hp <= 0) {
            destroyTank(tank, attackerId)
        } else {
            listener?.onTankDamaged(tank, applied, attackerId)
        }
        return applied
    }

    /** @param selfDestruct 도화선이 다 타서 스스로 터졌다. 맞아서 터진 것과 휘말리는 대상이 다르다. */
    fun destroyTank(tank: Tank, killerId: Int, selfDestruct: Boolean = false) {
        if (!tank.alive) return
        tank.alive = false
        spawnExplosion(Explosion.Kind.TANK, tank.centerX, tank.centerY, wreckSize(tank))
        // 폭발을 먼저 치른다. 마지막 COM 이면 아래 통보에서 승패가 갈리므로,
        // 뒤로 미루면 본진이 함께 부서져도 이긴 판이 된다.
        if (tank.special == BalanceConfig.Special.BOMB) blast(tank, killerId, selfDestruct)
        listener?.onTankDestroyed(tank, killerId)
    }

    /** 부서질 때의 불꽃 크기. 자폭형은 휘말리는 폭만큼 커야 어디까지 위험한지 보인다. */
    fun wreckSize(tank: Tank): Float =
        if (tank.special == BalanceConfig.Special.BOMB) {
            tank.specialRadiusCells * Constants.CELL_PX * 2.4f
        } else {
            Tank.SIZE * 1.6f
        }

    /**
     * 자폭형이 터진다.
     *
     * 스스로 터지면 사람과 본진만 다친다. 맞아서 터지면 둘레의 COM 도 휘말리고
     * 그 처치는 쏜 사람 몫이다. 멀리서 맞히면 이득이 되어야 먼저 노린다.
     */
    private fun blast(tank: Tank, killerId: Int, selfDestruct: Boolean) {
        val killer = tankById(killerId)
        val reach = tank.specialRadiusCells * Constants.CELL_PX + BLAST_SLACK_PX
        val cellX = map.toCellX(tank.centerX)
        val cellY = map.toCellY(tank.centerY)

        for (chained in map.explode(cellX, cellY, tank.specialRadiusCells, hitsBase = false)) {
            detonate(chained % map.cellsX, chained / map.cellsX)
        }
        listener?.onBrickDestroyed(cellX, cellY)

        for (other in tanks) {
            if (other === tank || !other.alive) continue
            if (abs(other.centerX - tank.centerX) > reach || abs(other.centerY - tank.centerY) > reach) continue
            if (selfDestruct && other.faction == tank.faction) continue
            val credit = if (killer != null && killer.faction != other.faction) killerId else NOBODY
            applyDamage(other, tank.specialPower, credit)
        }

        // 본진은 방벽에 막혀 바짝 붙을 수 없다. 가운데가 아니라 가장자리까지 잰다.
        val (baseX, baseY) = baseCellCenter()
        val baseReach = reach + Constants.BLOCK_PX * 0.5f
        if (selfDestruct && abs(baseX - tank.centerX) <= baseReach && abs(baseY - tank.centerY) <= baseReach) {
            val baseCellX = map.toCellX(baseX)
            val baseCellY = map.toCellY(baseY)
            showBaseHit(map.damageCell(baseCellX, baseCellY, piercing = false), baseCellX, baseCellY)
            // 틱 끝까지 미루면 이 탱크의 처치 통보가 먼저 나가 승리가 된다.
            reportBaseDestroyed()
        }
    }

    /** 폭발성 프롭의 연쇄 반응. 무한 재귀를 막기 위해 큐로 처리한다. */
    private fun detonate(cellX: Int, cellY: Int) {
        val queue = ArrayDeque<Int>()
        queue += cellY * map.cellsX + cellX
        var guard = 0

        while (queue.isNotEmpty() && guard < MAX_CHAIN) {
            guard++
            val index = queue.removeFirst()
            val cx = index % map.cellsX
            val cy = index / map.cellsX

            spawnExplosion(
                Explosion.Kind.TANK,
                (cx + 0.5f) * Constants.CELL_PX,
                (cy + 0.5f) * Constants.CELL_PX,
                Constants.BLOCK_PX * 1.2f,
            )

            for (chained in map.explode(cx, cy, config.defaultBlastCells)) {
                queue += chained
            }

            // 폭발 반경 안의 탱크도 휘말린다.
            val radiusPx = config.defaultBlastCells * Constants.CELL_PX
            val blastX = (cx + 0.5f) * Constants.CELL_PX
            val blastY = (cy + 0.5f) * Constants.CELL_PX
            for (tank in tanks) {
                if (!tank.alive || tank.spawnGuardRemaining > 0f) continue
                if (abs(tank.centerX - blastX) <= radiusPx && abs(tank.centerY - blastY) <= radiusPx) {
                    applyDamage(tank, BLAST_ATTACK_POWER, -1)
                }
            }
        }
    }

    fun spawnExplosion(
        kind: Explosion.Kind,
        centerX: Float,
        centerY: Float,
        size: Float,
        direction: Direction = Direction.UP,
    ) {
        val explosion = explosions.obtain() ?: return
        val frames = when (kind) {
            Explosion.Kind.TANK -> 8
            Explosion.Kind.SPAWN -> 4
            else -> 1
        }
        val fps = when (kind) {
            Explosion.Kind.TANK -> 20f
            Explosion.Kind.SPAWN -> 8f
            Explosion.Kind.MUZZLE -> 16f
            else -> 12f
        }
        explosion.start(kind, centerX, centerY, size, frames, fps, direction)
    }

    // -----------------------------------------------------------------------

    /** 본진에 인접한 걸을 수 있는 셀. AI 와 검증이 함께 쓴다. */
    fun baseCellCenter(): Pair<Float, Float> {
        val (px, py) = stage.blockToPx(stage.baseBlock)
        return px + Constants.BLOCK_PX * 0.5f to py + Constants.BLOCK_PX * 0.5f
    }

    fun tileAt(cellX: Int, cellY: Int): TileType = map.typeAt(cellX, cellY)

    private companion object {
        /** 포탄이 한 번에 전진할 수 있는 최대 거리. 셀(32px)의 1/4. */
        const val MAX_SUBSTEP_PX = 8f
        const val CELL_EPSILON = 0.001f

        /** 리스폰 자리가 찼을 때 둘레를 살피는 폭. 블록 수. */
        const val SPAWN_SEARCH_RADIUS = 3
        const val SLIDE_EPSILON = 1f
        const val MAX_CHAIN = 64

        /** 몰아 쏘기가 이만큼 끊기면 세던 발수를 버린다. */
        const val BURST_RESET_SECONDS = 0.5f

        /** 누구의 처치도 아니다. */
        const val NOBODY = -1

        /** 폭발 반경 끝에 딱 걸친 탱크를 놓치지 않을 만큼의 여유. */
        const val BLAST_SLACK_PX = 4f

        /** 폭발성 프롭의 공격력. 방어형도 두 방이면 터지도록 잡았다. */
        const val BLAST_ATTACK_POWER = 4
    }
}
