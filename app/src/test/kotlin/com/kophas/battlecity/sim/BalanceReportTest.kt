package com.kophas.battlecity.sim

import com.kophas.battlecity.gameplay.MatchState
import com.kophas.battlecity.gameplay.Tank
import com.kophas.battlecity.map.MapLayout
import java.io.File
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * 난이도 표. 오래 걸려서 환경 변수를 줄 때만 돈다. gradle 은 환경 변수를 입력으로
 * 보지 않으므로 `--rerun` 을 함께 준다.
 *
 * ```
 * BATTLECITY_SIM_REPORT=1 ./gradlew :app:testDebugUnitTest --tests '*BalanceReportTest' --rerun
 * ```
 * - `BATTLECITY_SIM_SEEDS` : 인원별 판 수 (기본 60)
 * - `BATTLECITY_SIM_VARIANTS` : `이름:경로=값,경로=값;이름:...`
 *
 * 결과는 app/build/reports/sim/balance.txt 에 남는다.
 */
class BalanceReportTest {

    private fun median(values: List<Float>): Float =
        values.sorted().getOrElse(values.size / 2) { -1f }

    @Test
    fun `난이도 표를 뽑는다`() {
        assumeTrue(System.getenv("BATTLECITY_SIM_REPORT") != null)
        val seeds = System.getenv("BATTLECITY_SIM_SEEDS")?.toInt() ?: 60

        val variants = listOf("current" to emptyMap<String, Double>()) +
            System.getenv("BATTLECITY_SIM_VARIANTS").orEmpty().split(';')
                .filter { it.isNotBlank() }
                .map { spec ->
                    val (name, body) = spec.split(':', limit = 2)
                    name.trim() to body.split(',').associate {
                        val (path, value) = it.split('=')
                        path.trim() to value.trim().toDouble()
                    }
                }

        val out = StringBuilder()
        for ((name, overrides) in variants) {
            val simulator = MatchSimulator(MatchSimulator.variant(overrides))
            out.appendLine("=== $name $overrides (seed 1..$seeds) ===")
            out.appendLine(
                "P  win%  base%  elim%  cap%  dur_s(med)  1stBaseHit  baseWindow  livesLost  kill%  " +
                    "baseHit(own)  deaths enemy/friend/blast  overlapSpawn  stuck>5s",
            )
            val players = HashMap<Tank.Type, TypeTally>()
            val enemies = HashMap<Tank.Type, TypeTally>()
            for (count in 1..4) {
                // 탱크 타입을 seed 마다 돌려 타입별 수치가 자리 순서에 묶이지 않게 한다.
                val results = (1..seeds).map { seed ->
                    simulator.run(
                        MatchSetup(
                            seed = seed.toLong(),
                            playerCount = count,
                            playerTypes = List(count) { Tank.Type.PLAYABLE[(seed + it) % 3] },
                        ),
                    )
                }
                results.forEach { r ->
                    r.playerTypes.forEach { (k, v) -> players[k] = (players[k] ?: TypeTally()) + v }
                    r.enemyTypes.forEach { (k, v) -> enemies[k] = (enemies[k] ?: TypeTally()) + v }
                }
                fun percent(match: (MatchResult) -> Boolean) = 100.0 * results.count(match) / seeds
                fun mean(value: (MatchResult) -> Int) = results.sumOf(value).toDouble() / seeds
                out.appendLine(
                    "%d %5.0f %6.0f %6.0f %5.0f %11.0f %11.1f %11.1f %10s %6.0f %8.2f(%.2f) %12.2f/%.2f/%.2f %13d %9d".format(
                        count,
                        percent { it.victory },
                        percent { it.endReason == MatchState.EndReason.BASE_DESTROYED },
                        percent { it.endReason == MatchState.EndReason.ALL_PLAYERS_ELIMINATED },
                        percent { it.timedOut },
                        median(results.map { it.durationSeconds }),
                        median(results.map { it.firstBaseHitSeconds }.filter { it >= 0f }),
                        median(results.map { it.baseWindowSeconds }.filter { it >= 0f }),
                        "%.1f/%d".format(mean { it.livesLost }, count * 3),
                        100.0 * results.sumOf { it.enemiesDestroyed } / results.sumOf { it.totalEnemies },
                        mean { it.baseHitsTaken },
                        mean { it.baseHitsByPlayers },
                        mean { it.deathsByEnemy },
                        mean { it.deathsByFriend },
                        mean { it.deathsByBlast },
                        results.sumOf { it.overlappedRespawns },
                        results.count { it.longestOverlapSeconds > 5f },
                    ),
                )
                results.withIndex().filter { it.value.timedOut }.take(3).forEach {
                    out.appendLine(
                        "    stall: seed=${it.index + 1} players=$count " +
                            "quiet=${it.value.longestQuietSeconds}s base=${it.value.baseHitsTaken}",
                    )
                }
                results.withIndex().filter { it.value.longestOverlapSeconds > 5f }.take(3).forEach {
                    out.appendLine(
                        "    stuck: seed=${it.index + 1} players=$count " +
                            "first=${it.value.firstOverlapAtSeconds}s held=${it.value.longestOverlapSeconds}s",
                    )
                }
            }
            out.appendLine("map (2P)   win%  base%  elim%  cap%  dur_s(med)  kill%  livesLost")
            for (layout in MapLayout.entries) {
                val results = (1..seeds / 2).map { simulator.run(MatchSetup(it.toLong(), 2, layout = layout)) }
                fun percent(match: (MatchResult) -> Boolean) = 100.0 * results.count(match) / results.size
                out.appendLine(
                    "%-9s %5.0f %6.0f %6.0f %5.0f %11.0f %6.0f %10.1f".format(
                        layout,
                        percent { it.victory },
                        percent { it.endReason == MatchState.EndReason.BASE_DESTROYED },
                        percent { it.endReason == MatchState.EndReason.ALL_PLAYERS_ELIMINATED },
                        percent { it.timedOut },
                        median(results.map { it.durationSeconds }),
                        100.0 * results.sumOf { it.enemiesDestroyed } / results.sumOf { it.totalEnemies },
                        results.sumOf { it.livesLost }.toDouble() / results.size,
                    ),
                )
            }
            out.appendLine("player type  games  kills  deaths  kills/game  deaths/game  K/D")
            players.toSortedMap().forEach { (type, t) ->
                out.appendLine(
                    "%-11s %6d %6d %7d %11.1f %12.2f %5.1f".format(
                        type, t.appearances, t.kills, t.deaths,
                        t.kills.toDouble() / t.appearances, t.deaths.toDouble() / t.appearances,
                        t.kills.toDouble() / maxOf(1, t.deaths),
                    ),
                )
            }
            out.appendLine("COM type     spawned  destroyed  playerKills  kills/100spawn")
            enemies.toSortedMap().forEach { (type, t) ->
                out.appendLine(
                    "%-11s %8d %10d %12d %15.1f".format(
                        type, t.appearances, t.deaths, t.kills, 100.0 * t.kills / t.appearances,
                    ),
                )
            }
            out.appendLine()
        }

        println(out)
        val dir = File("build/reports/sim").apply { mkdirs() }
        File(dir, "balance.txt").writeText(out.toString())
    }
}
