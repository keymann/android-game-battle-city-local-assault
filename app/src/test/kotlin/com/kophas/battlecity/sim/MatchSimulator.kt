package com.kophas.battlecity.sim

import com.kophas.battlecity.ai.AiDirector
import com.kophas.battlecity.ai.AiSettings
import com.kophas.battlecity.core.Constants
import com.kophas.battlecity.core.Direction
import com.kophas.battlecity.gameplay.BalanceConfig
import com.kophas.battlecity.gameplay.GameWorld
import com.kophas.battlecity.gameplay.MatchState
import com.kophas.battlecity.gameplay.PlayerProfile
import com.kophas.battlecity.gameplay.Tank
import com.kophas.battlecity.map.MapGenProfile
import com.kophas.battlecity.map.MapLayout
import com.kophas.battlecity.map.StageData
import com.kophas.battlecity.map.StageGenerator
import com.kophas.battlecity.render.AssetManifest
import com.kophas.battlecity.render.AssetSource
import com.kophas.battlecity.util.JsonValue
import java.io.File

/** 한 판의 조건. 방 설정 기본값은 앱의 RoomSettings 와 같게 둔다. */
data class MatchSetup(
    val seed: Long,
    val playerCount: Int,
    val friendlyFire: Boolean = true,
    val baseShield: Boolean = true,
    /** 0 이면 balance.json 값. */
    val maxActiveEnemies: Int = 0,
    /** 비면 로비 기본값(자리 번호 순)이다. */
    val playerTypes: List<Tank.Type> = emptyList(),
    /** null 이면 앱의 AUTO 처럼 seed 가 정한다. */
    val layout: MapLayout? = null,
    /** 끝나지 않는 판을 잘라 내는 상한(게임 초). */
    val timeCapSeconds: Int = 900,
)

data class TypeTally(val appearances: Int = 0, val kills: Int = 0, val deaths: Int = 0) {
    operator fun plus(o: TypeTally) =
        TypeTally(appearances + o.appearances, kills + o.kills, deaths + o.deaths)
}

/** data class 동등 비교가 곧 결정론 검사다. 배열 대신 List 를 쓰는 이유다. */
data class MatchResult(
    val phase: MatchState.Phase,
    val endReason: MatchState.EndReason,
    val durationSeconds: Float,
    val killsPerSlot: List<Int>,
    val livesLostPerSlot: List<Int>,
    val enemiesDestroyed: Int,
    val totalEnemies: Int,
    /** 본진 내구도가 깎인 횟수. 보호막이 먹은 발은 뺀다. */
    val baseHitsTaken: Int,
    val baseHitsByPlayers: Int,
    /** 본진이 처음 깎인 시각. 없으면 -1. */
    val firstBaseHitSeconds: Float,
    /** 본진이 부서진 판에서 처음 깎인 뒤 버틴 시간. 달려갈 짬이다. 그 밖에는 -1. */
    val baseWindowSeconds: Float,
    /** 플레이어가 부서진 원인. 적 / 아군 / 폭발물. */
    val deathsByEnemy: Int,
    val deathsByFriend: Int,
    val deathsByBlast: Int,
    val playerTypes: Map<Tank.Type, TypeTally>,
    val enemyTypes: Map<Tank.Type, TypeTally>,
    /** 처치·사망·본진 피격이 하나도 없던 가장 긴 구간. 막힘을 드러낸다. */
    val longestQuietSeconds: Float,
    /** 나올 COM 이 남았는데 필드가 빈 가장 긴 구간. 스폰 실패를 드러낸다. */
    val longestEmptyFieldSeconds: Float,
    val deferredSpawns: Int,
    /** 다른 탱크 위에 겹쳐 나온 플레이어 리스폰. */
    val overlappedRespawns: Int,
    val longestOverlapSeconds: Float,
    val firstOverlapAtSeconds: Float,
    /** 매초 탱크 위치를 접은 값. 결과가 같아도 경로가 갈리면 드러난다. */
    val trace: Long,
) {
    val timedOut: Boolean get() = phase == MatchState.Phase.PLAYING
    val victory: Boolean get() = phase == MatchState.Phase.VICTORY
    val livesLost: Int get() = livesLostPerSlot.sum()
}

/**
 * [com.kophas.battlecity.game.BattleScene] 의 판 굴리기를 화면 없이 옮긴 것.
 *
 * BattleScene 은 아틀라스와 안드로이드 로그를 물고 있어 JVM 에서 못 만든다.
 * 그쪽의 buildStage / update / MatchBridge 가 바뀌면 여기도 맞춰야 한다.
 * 사람 자리는 모두 플레이어 AI 가 몬다.
 */
class MatchSimulator(private val balance: BalanceConfig) {

    private val aiSettings = AiSettings.from(balance)

    /** [onEnd] 는 멈춘 판을 들여다볼 때 마지막 상태를 넘겨받는다. */
    fun run(setup: MatchSetup, onEnd: (GameWorld, AiDirector) -> Unit = { _, _ -> }): MatchResult {
        val match = Run(setup)
        return match.play().also { onEnd(match.world, match.director) }
    }

    private inner class Run(val setup: MatchSetup) : GameWorld.Listener {
        private val stage = stageOf(setup.seed, setup.playerCount, setup.layout ?: MapLayout.roll(setup.seed, 0))
        private val match = MatchState(
            setup.playerCount,
            balance,
            List(setup.playerTypes.size) { i ->
                PlayerProfile.default(i).copy(type = setup.playerTypes[i])
            },
            setup.maxActiveEnemies,
        )
        val world =
            GameWorld(stage, balance, GameWorld.Config(friendlyFire = setup.friendlyFire))
        val director = AiDirector(balance, aiSettings, setup.seed)
        private val slotOfTank = HashMap<Int, Int>()

        private val playerTally = HashMap<Tank.Type, TypeTally>()
        private val enemyTally = HashMap<Tank.Type, TypeTally>()
        private var baseHitsByPlayers = 0
        private var firstBaseHitTick = -1
        private var deathsByEnemy = 0
        private var deathsByFriend = 0
        private var deathsByBlast = 0
        private var tick = 0
        private var lastProgressTick = 0
        private var longestQuiet = 0
        private var emptyTicks = 0
        private var longestEmpty = 0
        private var overlappedRespawns = 0
        private val overlapTicks = HashMap<Int, Int>()
        private var longestOverlap = 0
        private var firstOverlapTick = -1
        private var trace = 0L

        fun play(): MatchResult {
            world.map.configureBase(balance.rules.baseHits, setup.baseShield)
            world.listener = this
            director.bind(world)
            match.players.forEach {
                tally(playerTally, it.tankType, TypeTally(appearances = 1))
                spawnPlayer(it)
            }
            director.fillInitialEnemies(world, match)

            val cap = setup.timeCapSeconds * Constants.LOGIC_HZ
            val dt = Constants.TICK_SECONDS
            while (match.phase == MatchState.Phase.PLAYING && tick < cap) {
                tick++
                director.update(world, match, dt)
                world.update(dt)
                match.update(dt)
                reap()
                if (match.phase == MatchState.Phase.PLAYING) {
                    match.players.filter { it.canRespawn }.forEach { spawnPlayer(it) }
                }
                observe()
            }
            longestQuiet = maxOf(longestQuiet, tick - lastProgressTick)

            return MatchResult(
                phase = match.phase,
                endReason = match.endReason,
                durationSeconds = seconds(tick),
                killsPerSlot = match.players.map { it.kills },
                livesLostPerSlot = match.players.map { it.deaths },
                enemiesDestroyed = match.enemiesDestroyed,
                totalEnemies = match.totalEnemies,
                baseHitsTaken = world.map.baseMaxHits - world.map.baseHitsRemaining,
                baseHitsByPlayers = baseHitsByPlayers,
                firstBaseHitSeconds = if (firstBaseHitTick < 0) -1f else seconds(firstBaseHitTick),
                baseWindowSeconds = if (match.endReason == MatchState.EndReason.BASE_DESTROYED) {
                    seconds(tick - firstBaseHitTick)
                } else {
                    -1f
                },
                deathsByEnemy = deathsByEnemy,
                deathsByFriend = deathsByFriend,
                deathsByBlast = deathsByBlast,
                playerTypes = playerTally.toSortedMap(),
                enemyTypes = enemyTally.toSortedMap(),
                longestQuietSeconds = seconds(longestQuiet),
                longestEmptyFieldSeconds = seconds(longestEmpty),
                deferredSpawns = director.deferredSpawns,
                overlappedRespawns = overlappedRespawns,
                longestOverlapSeconds = seconds(longestOverlap),
                firstOverlapAtSeconds = if (firstOverlapTick < 0) -1f else seconds(firstOverlapTick),
                trace = trace,
            )
        }

        private fun seconds(ticks: Int) = ticks.toFloat() / Constants.LOGIC_HZ

        private fun spawnPlayer(slot: MatchState.Slot) {
            val own = stage.playerSpawnBlocks[slot.index % stage.playerSpawnBlocks.size]
            val block = world.freeSpawnBlock(own) ?: return
            val tank = world.spawnTank(
                faction = Tank.Faction.PLAYER,
                type = slot.tankType,
                colorSlot = slot.colorIndex,
                blockIndex = block,
                direction = Direction.UP,
                ownerSlot = slot.index,
            ) ?: return
            if (world.tanks.any { it !== tank && it.alive && it.overlaps(tank) }) {
                overlappedRespawns++
            }
            slotOfTank[tank.id] = slot.index
            match.onPlayerSpawned(slot.index, tank.id)
            director.attach(tank)
        }

        private fun reap() {
            for (tank in world.tanks.filter { !it.alive }) {
                director.detach(tank.id)
                slotOfTank.remove(tank.id)
                world.despawn(tank)
            }
        }

        private fun observe() {
            val empty = match.enemiesActive == 0 && match.enemiesPending > 0
            emptyTicks = if (empty) emptyTicks + 1 else 0
            longestEmpty = maxOf(longestEmpty, emptyTicks)

            val tanks = world.tanks
            for (i in tanks.indices) {
                for (j in i + 1 until tanks.size) {
                    val key = tanks[i].id * 64 + tanks[j].id
                    if (tanks[i].overlaps(tanks[j])) {
                        val held = (overlapTicks[key] ?: 0) + 1
                        overlapTicks[key] = held
                        longestOverlap = maxOf(longestOverlap, held)
                        if (firstOverlapTick < 0) firstOverlapTick = tick
                    } else {
                        overlapTicks.remove(key)
                    }
                }
            }
            if (tick % Constants.LOGIC_HZ == 0) {
                for (tank in tanks) {
                    trace = trace * 31 + tank.x.toRawBits()
                    trace = trace * 31 + tank.y.toRawBits()
                }
            }
        }

        private fun progressed() {
            longestQuiet = maxOf(longestQuiet, tick - lastProgressTick)
            lastProgressTick = tick
        }

        private fun tally(into: HashMap<Tank.Type, TypeTally>, type: Tank.Type, add: TypeTally) {
            into[type] = (into[type] ?: TypeTally()) + add
        }

        /** 본진 근처에 있는 포탄의 주인을 본다. 폭발로 깎인 것은 통보가 없다. */
        private fun noteBaseShooter() {
            val (x, y) = world.baseCellCenter()
            val shooter = world.projectiles.active
                .filter { it.active }
                .minByOrNull { kotlin.math.abs(it.centerX - x) + kotlin.math.abs(it.centerY - y) }
            if (shooter?.ownerFaction == Tank.Faction.PLAYER) baseHitsByPlayers++
        }

        // --- BattleScene.MatchBridge 와 같은 배선 ---------------------------

        override fun onTankSpawned(tank: Tank) {
            if (tank.faction == Tank.Faction.ENEMY) {
                tally(enemyTally, tank.type, TypeTally(appearances = 1))
            }
        }

        override fun onTankDamaged(tank: Tank, amount: Int, attackerId: Int) {
            val dealer = slotOfTank[attackerId] ?: -1
            if (tank.faction == Tank.Faction.ENEMY) {
                match.onEnemyDamaged(dealer, amount)
            } else {
                match.onPlayerDamaged(tank.ownerSlot, dealer, amount, tank.hp)
            }
        }

        override fun onTankDestroyed(tank: Tank, killerId: Int) {
            progressed()
            val killerSlot = slotOfTank[killerId] ?: -1
            val killer = world.tanks.firstOrNull { it.id == killerId }
            if (tank.faction == Tank.Faction.ENEMY) {
                tally(enemyTally, tank.type, TypeTally(deaths = 1))
                match.players.getOrNull(killerSlot)
                    ?.let { tally(playerTally, it.tankType, TypeTally(kills = 1)) }
                match.onEnemyDestroyed(killerSlot)
            } else {
                tally(playerTally, tank.type, TypeTally(deaths = 1))
                when {
                    killerId < 0 -> deathsByBlast++
                    killer?.faction == Tank.Faction.PLAYER -> deathsByFriend++
                    else -> {
                        deathsByEnemy++
                        killer?.let { tally(enemyTally, it.type, TypeTally(kills = 1)) }
                    }
                }
                match.onPlayerDestroyed(tank.ownerSlot, killerSlot)
            }
        }

        override fun onBrickDestroyed(cellX: Int, cellY: Int) = director.onMapChanged()

        override fun onBaseDamaged(hitsRemaining: Int) {
            progressed()
            if (firstBaseHitTick < 0) firstBaseHitTick = tick
            noteBaseShooter()
        }

        override fun onBaseDestroyed() {
            progressed()
            if (firstBaseHitTick < 0) firstBaseHitTick = tick
            match.onBaseDestroyed()
        }
    }

    companion object {
        val assetsDir: File = sequenceOf(File("src/main/assets"), File("app/src/main/assets"))
            .firstOrNull { it.isDirectory } ?: error("assets 디렉터리를 찾지 못했다")

        private val source = AssetSource.ofDirectory(assetsDir)

        val defaultBalance: BalanceConfig = BalanceConfig.load(source)

        private val generator =
            StageGenerator(AssetManifest.load(source), MapGenProfile.load(source))

        private val stages = HashMap<Triple<Long, Int, MapLayout>, StageData>()

        /**
         * 맵은 밸런스와 무관하므로 변형끼리 같이 쓴다. 혼자 하는 판은 앱처럼
         * 2인 격자를 쓴다 (RoomSettings.gridPlayerCount).
         */
        private fun stageOf(seed: Long, playerCount: Int, layout: MapLayout): StageData {
            val grid = playerCount.coerceIn(2, 4)
            return stages.getOrPut(Triple(seed, grid, layout)) { generator.generate(seed, grid, layout = layout) }
        }

        /** `rules.baseHits` 같은 경로의 값만 바꾼 사본. balance.json 은 건드리지 않는다. */
        fun variant(overrides: Map<String, Double>, base: BalanceConfig = defaultBalance) =
            BalanceConfig(
                overrides.entries.fold(base.root) { root, (path, value) ->
                    patch(root, path.split('.'), JsonValue.Num(value))
                },
            )

        private fun patch(node: JsonValue, path: List<String>, value: JsonValue): JsonValue {
            if (path.isEmpty()) return value
            val fields = LinkedHashMap(node.asObject)
            val child = fields[path.first()]
            // 오타가 조용히 새 키가 되면 "효과 없음" 으로 잘못 읽는다.
            require(child != null) { "balance.json 에 없는 경로: ${path.first()}" }
            fields[path.first()] = patch(child, path.drop(1), value)
            return JsonValue.Obj(fields)
        }
    }
}
