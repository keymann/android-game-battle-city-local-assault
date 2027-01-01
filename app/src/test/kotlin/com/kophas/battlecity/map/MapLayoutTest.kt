package com.kophas.battlecity.map

import com.kophas.battlecity.ai.NavGrid
import com.kophas.battlecity.core.Constants
import com.kophas.battlecity.render.AssetManifest
import com.kophas.battlecity.render.AssetSource
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 맵 종류마다 놀 수 있는 맵이 나오고, 서로 다르게 생겼는가. */
class MapLayoutTest {

    private val source = AssetSource.ofDirectory(
        sequenceOf(File("src/main/assets"), File("app/src/main/assets")).first { it.isDirectory },
    )
    private val generator = StageGenerator(AssetManifest.load(source), MapGenProfile.load(source))

    private fun share(stage: StageData, type: TileType): Float =
        stage.cells.count { it == type.id }.toFloat() / stage.cells.size

    private fun average(layout: MapLayout, type: TileType): Float =
        (1L..8L).map { share(generator.generate(it * 131L, 3, layout = layout), type) }.average().toFloat()

    @Test
    fun `어느 맵이든 검증을 통과하고 모든 스폰이 본진과 이어진다`() {
        for (layout in MapLayout.entries) {
            for (players in 2..4) {
                for (seed in 1L..15L) {
                    val stage = generator.generate(seed * 977L, players, layout = layout)
                    val where = "$layout players=$players seed=${stage.seed}"

                    assertEquals(where, layout, stage.theme.layout)
                    // 3인 판은 한쪽에 둘이 서므로 어느 맵이든 거리 편차 기준을 넘는다.
                    // 그때는 수선만 거친 맵이 나온다. 길이 이어지는지는 아래에서 본다.
                    if (players != 3) assertTrue("$where ${stage.report}", stage.report!!.passed)

                    val nav = NavGrid(TileMap(stage))
                    val (bx, by) = stage.blockToPx(stage.baseBlock)
                    val goals = nav.freeNodesAround(nav.nodeAt(bx, by), 4)
                    for (spawn in stage.playerSpawnBlocks + stage.comSpawnBlocks) {
                        val (x, y) = stage.blockToPx(spawn)
                        val from = nav.nodeAt(x, y)
                        assertTrue(
                            "$where 스폰 $spawn 에서 본진으로 못 간다",
                            from in goals || nav.findPath(from, goals, allowSoft = false, out = IntArray(512)) > 0,
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `같은 seed 와 맵이면 어느 기기에서나 같다`() {
        for (layout in MapLayout.entries) {
            val again = StageGenerator(AssetManifest.load(source), MapGenProfile.load(source))
            assertEquals(
                generator.generate(4242L, 4, 2, layout).gridHash,
                again.generate(4242L, 4, 2, layout).gridHash,
            )
        }
    }

    @Test
    fun `같은 seed 라도 맵 종류가 다르면 다른 맵이다`() {
        val hashes = MapLayout.entries.map { generator.generate(77L, 4, layout = it).gridHash }
        assertEquals(hashes.size, hashes.toSet().size)
    }

    @Test
    fun `맵마다 내세우는 지형이 들판보다 뚜렷이 많다`() {
        val water = average(MapLayout.RIVER, TileType.WATER) to average(MapLayout.FIELD, TileType.WATER)
        assertTrue("강 $water", water.first > water.second * 1.3f)
        val forest = average(MapLayout.JUNGLE, TileType.FOREST) to average(MapLayout.FIELD, TileType.FOREST)
        assertTrue("정글 $forest", forest.first > forest.second * 1.5f)
        val ice = average(MapLayout.GLACIER, TileType.ICE) to average(MapLayout.FIELD, TileType.ICE)
        assertTrue("빙판 $ice", ice.first > ice.second * 2f)
        val brick = average(MapLayout.CITY, TileType.BRICK) to average(MapLayout.FIELD, TileType.BRICK)
        assertTrue("시가지 $brick", brick.first > brick.second)
    }

    @Test
    fun `요새는 가운데를 벽이 둘러싼다`() {
        val stage = generator.generate(9L, 4, layout = MapLayout.FORTRESS)
        val cx = stage.blocksX / 2
        val cy = stage.blocksY / 2
        val halfX = maxOf(4, stage.blocksX / 5)
        val halfY = maxOf(2, stage.blocksY / 5)
        var wall = 0
        var ring = 0
        for (dx in -halfX..halfX) for (dy in -halfY..halfY) {
            if (kotlin.math.abs(dx) != halfX && kotlin.math.abs(dy) != halfY) continue
            ring++
            val type = stage.typeAt((cx + dx) * Constants.CELLS_PER_BLOCK, (cy + dy) * Constants.CELLS_PER_BLOCK)
            if (type == TileType.STEEL || type == TileType.BRICK) wall++
        }
        assertTrue("성벽 $wall / $ring", wall * 2 >= ring)
    }

    @Test
    fun `자동이면 여섯 맵이 고루 나온다`() {
        val counts = (1L..600L).groupingBy { MapLayout.roll(Rng.advanceSeed(it), 0) }.eachCount()
        for (layout in MapLayout.entries) assertTrue("$counts", (counts[layout] ?: 0) in 60..140)
        // 재대전은 seed 가 그대로여도 맵이 바뀔 수 있어야 한다.
        assertNotEquals(1, (0..9).map { MapLayout.roll(5L, it) }.toSet().size)
    }
}
