package com.kophas.battlecity.map

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 맵마다 다른 큰 모양을 찍는다.
 *
 * 통로를 낸 **뒤에** 부른다. 예약된 칸은 [Canvas] 가 거절하므로 강을 통째로 그어도
 * 길이 지나는 자리는 저절로 다리로 남는다. 모자란 지형은 생성기가 이어서 채운다.
 */
internal object LayoutStamps {

    /** 블록을 놓는 붓. 놓지 못한 칸은 조용히 넘어간다. */
    interface Canvas {
        val blocksX: Int
        val blocksY: Int
        fun water(bx: Int, by: Int)
        fun steel(bx: Int, by: Int)
        fun brick(bx: Int, by: Int)
        fun forest(bx: Int, by: Int)

        /** 얼음은 지나갈 수 있으므로 통로 위에도 깔린다. */
        fun ice(bx: Int, by: Int)
    }

    fun draw(layout: MapLayout, canvas: Canvas, rng: Rng) {
        when (layout) {
            MapLayout.FIELD -> Unit
            MapLayout.RIVER -> river(canvas, rng)
            MapLayout.FORTRESS -> fortress(canvas)
            MapLayout.CITY -> city(canvas, rng)
            MapLayout.JUNGLE -> jungle(canvas, rng)
            MapLayout.GLACIER -> glacier(canvas, rng)
        }
    }

    /** 두 칸 너비의 강이 좌우로 흐른다. 가운데를 축으로 접어 양쪽이 공평하다. */
    private fun river(canvas: Canvas, rng: Rng) {
        val axis = canvas.blocksX / 2
        var y = canvas.blocksY / 2 - 3
        for (step in 0..axis) {
            if (step > 0 && step % RIVER_BEND == 0) {
                y = (y + rng.nextInt(3) - 1).coerceIn(2, canvas.blocksY / 2 - 2)
            }
            for (side in intArrayOf(axis - step, axis + step)) {
                canvas.water(side, y)
                canvas.water(side, y + 1)
            }
        }
    }

    /** 모서리는 강철, 변은 벽돌인 성벽. 통로가 지나는 자리가 성문이 된다. */
    private fun fortress(canvas: Canvas) {
        val cx = canvas.blocksX / 2
        val cy = canvas.blocksY / 2
        val halfX = max(4, canvas.blocksX / 5)
        val halfY = max(2, canvas.blocksY / 5)
        for (dx in -halfX..halfX) {
            for (dy in -halfY..halfY) {
                val onX = abs(dx) == halfX
                val onY = abs(dy) == halfY
                if (!onX && !onY) continue
                val corner = halfX - abs(dx) + (halfY - abs(dy)) <= 1
                if (corner) canvas.steel(cx + dx, cy + dy) else canvas.brick(cx + dx, cy + dy)
            }
        }
        // 성 밖 네 귀퉁이의 망루.
        for (sx in intArrayOf(-1, 1)) {
            for (sy in intArrayOf(-1, 1)) {
                val tx = cx + sx * (halfX + 3)
                val ty = cy + sy * (halfY + 2)
                canvas.steel(tx, ty)
                canvas.brick(tx + sx, ty)
                canvas.brick(tx, ty - sy)
            }
        }
    }

    /** 2x2 건물을 한 칸 골목을 두고 늘어놓는다. 가끔 빈터를 남겨 숨통을 틔운다. */
    private fun city(canvas: Canvas, rng: Rng) {
        val axis = canvas.blocksX / 2
        for (by in 1 until canvas.blocksY - 2 step CITY_PITCH) {
            for (step in 1..axis step CITY_PITCH) {
                val roll = rng.nextInt(10)
                if (roll == 0) continue
                for (dy in 0..1) {
                    for (dx in 0..1) {
                        // 은행처럼 단단한 건물이 드문드문 섞여야 벽 뒤가 안전한 자리가 된다.
                        for (side in intArrayOf(axis - step - dx, axis + step + dx)) {
                            if (roll <= 2) canvas.steel(side, by + dy) else canvas.brick(side, by + dy)
                        }
                    }
                }
            }
        }
    }

    /** 큰 숲 셋. 사이의 빈터가 사격장이 된다. */
    private fun jungle(canvas: Canvas, rng: Rng) {
        val w = canvas.blocksX
        val h = canvas.blocksY
        val side = w * (0.20f + rng.nextFloat() * 0.06f)
        val y = h * (0.42f + rng.nextFloat() * 0.16f)
        ellipse(canvas, side, y, w * 0.15f, h * 0.30f, canvas::forest)
        ellipse(canvas, w - 1 - side, y, w * 0.15f, h * 0.30f, canvas::forest)
        ellipse(canvas, w / 2f, h * 0.32f, w * 0.13f, h * 0.20f, canvas::forest)
    }

    /** 한가운데 언 호수와, 그 둘레에 솟은 얼음 바위. */
    private fun glacier(canvas: Canvas, rng: Rng) {
        val w = canvas.blocksX
        val h = canvas.blocksY
        val cx = w / 2
        ellipse(canvas, cx.toFloat(), h * 0.48f, w * 0.30f, h * 0.27f, canvas::ice)
        for (i in 0 until ICE_ROCKS) {
            val dx = (w * (0.12f + 0.09f * i)).roundToInt()
            val by = (h * (0.28f + rng.nextFloat() * 0.34f)).roundToInt()
            for (side in intArrayOf(cx - dx, cx + dx)) {
                canvas.steel(side, by)
                canvas.steel(side, by + 1)
            }
        }
    }

    private inline fun ellipse(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        rx: Float,
        ry: Float,
        put: (Int, Int) -> Unit,
    ) {
        for (by in max(0, (cy - ry).toInt())..min(canvas.blocksY - 1, (cy + ry).roundToInt())) {
            for (bx in max(0, (cx - rx).toInt())..min(canvas.blocksX - 1, (cx + rx).roundToInt())) {
                val nx = (bx - cx) / rx
                val ny = (by - cy) / ry
                if (nx * nx + ny * ny <= 1f) put(bx, by)
            }
        }
    }

    private const val RIVER_BEND = 4
    private const val CITY_PITCH = 3
    private const val ICE_ROCKS = 3
}
