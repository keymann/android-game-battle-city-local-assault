package com.kophas.battlecity.sim

import com.kophas.battlecity.gameplay.MatchState
import com.kophas.battlecity.gameplay.Tank
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 난이도 수치를 믿으려면 시뮬레이터가 먼저 앱처럼, 매번 같게 돌아야 한다. */
class MatchSimulatorTest {

    private val simulator = MatchSimulator(MatchSimulator.defaultBalance)

    @Test
    fun `같은 seed 는 같은 판이 된다`() {
        for (players in listOf(1, 4)) {
            val setup = MatchSetup(seed = 11L, playerCount = players)
            assertEquals(simulator.run(setup), MatchSimulator(MatchSimulator.defaultBalance).run(setup))
        }
    }

    @Test
    fun `모든 판은 상한 안에 끝나고 멈추지 않는다`() {
        for (players in 1..4) {
            for (seed in 1L..3L) {
                val setup = MatchSetup(seed = seed, playerCount = players)
                val result = simulator.run(setup)
                val where = "seed=$seed players=$players $result"

                assertTrue("끝나지 않았다: $where", !result.timedOut)
                assertTrue("진행이 멎었다: $where", result.longestQuietSeconds < 60f)
                assertTrue("COM 이 안 나왔다: $where", result.longestEmptyFieldSeconds < 10f)
                assertEquals(where, result.enemiesDestroyed, result.enemyTypes.values.sumOf { it.deaths })
                if (result.victory) assertEquals(where, result.totalEnemies, result.enemiesDestroyed)
                if (result.endReason == MatchState.EndReason.ALL_PLAYERS_ELIMINATED) {
                    assertEquals(where, players * 3, result.livesLost)
                }
            }
        }
    }

    @Test
    fun `벽돌에 갇힌 COM 도 길을 낸다`() {
        // 벽을 부수지 않는 성향만 남아 900초 내내 서 있던 판이다.
        val result = simulator.run(MatchSetup(seed = 104L, playerCount = 1, playerTypes = listOf(Tank.Type.SPEED)))
        assertTrue("$result", !result.timedOut)
        assertTrue("$result", result.longestQuietSeconds < 60f)
    }

    @Test
    fun `다시 나온 탱크가 다른 탱크에 겹치지 않는다`() {
        val types = Tank.Type.PLAYABLE
        val setup = MatchSetup(seed = 49L, playerCount = 4, playerTypes = List(4) { types[(49 + it) % 3] })
        assertEquals(0, simulator.run(setup).overlappedRespawns)
    }

    @Test
    fun `변형 값은 사본에만 적용된다`() {
        val changed = MatchSimulator.variant(mapOf("rules.baseHits" to 9.0))

        assertEquals(9, changed.rules.baseHits)
        assertEquals(8, MatchSimulator.defaultBalance.rules.baseHits)
        assertEquals(
            MatchSimulator.defaultBalance.enemyTanks[Tank.Type.SPEED],
            changed.enemyTanks[Tank.Type.SPEED],
        )
    }
}
