package com.kophas.battlecity.render

import com.kophas.battlecity.core.Constants
import kotlin.math.ceil

/**
 * 전투가 아닌 화면 뒤에 까는 어두운 전장.
 *
 * 메뉴와 로비는 검은 바탕에 판만 떠 있어서, 게임을 켠 것인지 덜 읽힌 것인지 알기
 * 어려웠다. 게임 안의 바닥과 벽을 그대로 어둡게 깔면 새 그림 없이도 같은 세계로 읽힌다.
 *
 * 16:9 조각이 아니라 **화면 전체**를 덮는다. 누를 것이 없는 그림이라 단말마다 보이는
 * 넓이가 달라도 된다. 덕분에 긴 화면의 양옆 검은 띠도 사라진다.
 */
class MenuBackdrop(catalog: SpriteCatalog) {

    private val ground = catalog.resolveAll(GROUND)
    private val props = catalog.resolveAll(PROPS)

    fun render(batch: SpriteBatch, screenWidth: Int, screenHeight: Int) {
        if (screenWidth <= 0 || screenHeight <= 0) return
        val size = screenHeight / ROWS.toFloat()
        val columns = ceil(screenWidth / size).toInt()
        for (row in 0 until ROWS) {
            for (column in 0 until columns) {
                // 자리로 무늬를 정한다. 매 프레임 뽑으면 바닥이 들끓는다.
                val pick = scatter(column, row)
                tile(batch, ground[pick % ground.size], column * size, row * size, size, Constants.Layer.GROUND)
                // 가운데는 비워 둔다. 글자와 단추 뒤에 벽이 있으면 읽기 어렵다.
                val edge = row == 0 || row == ROWS - 1 || column < EDGE || column >= columns - EDGE
                if (edge && pick % PROP_EVERY == 0) {
                    val prop = props[(pick / PROP_EVERY) % props.size]
                    tile(batch, prop, column * size, row * size, size, Constants.Layer.OBJECT)
                }
            }
        }
    }

    private fun tile(batch: SpriteBatch, region: TextureRegion, x: Float, y: Float, size: Float, layer: Int) {
        batch.draw(
            region = region, x = x, y = y, width = size, height = size, layer = layer,
            red = SHADE, green = SHADE, blue = SHADE * COOL,
        )
    }

    private fun scatter(column: Int, row: Int): Int {
        val mixed = (column * 73_856_093) xor (row * 19_349_663)
        return (mixed xor (mixed ushr 13)) and 0x7FFFFFFF
    }

    private companion object {
        const val ROWS = 9
        const val EDGE = 2
        const val PROP_EVERY = 3

        /** 판과 글자가 먼저 읽혀야 한다. 바닥은 있는 줄만 알면 된다. */
        const val SHADE = 0.3f
        const val COOL = 1.15f

        val GROUND = arrayOf("ground_dirt_clean_a", "ground_dirt_stones_b", "ground_cracked_a", "ground_dirt_clean_a")
        val PROPS = arrayOf("brick_intact_a", "brick_damage_1a", "steel_clean_a", "sandbag_straight", "crate_intact", "bush_cluster")
    }
}
