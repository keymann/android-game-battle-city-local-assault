package com.kophas.battlecity.render

import com.kophas.battlecity.core.Constants

/** `0xRRGGBB` 를 배치가 받는 0..1 로 쪼갠다. 그리는 곳마다 같은 식을 다시 쓰지 않는다. */
internal fun red(color: Int): Float = ((color ushr 16) and 0xFF) / 255f

internal fun green(color: Int): Float = ((color ushr 8) and 0xFF) / 255f

internal fun blue(color: Int): Float = (color and 0xFF) / 255f

/**
 * 비트맵 글자 한 줄. 좌표는 화면 픽셀이다.
 *
 * 폰트에 없는 글자(공백, 빗금)는 자리만 비운다. 메뉴와 HUD 가 함께 쓴다.
 */
@Suppress("LongParameterList")
internal fun SpriteBatch.drawGlyphs(
    catalog: SpriteCatalog,
    text: String,
    x: Float,
    y: Float,
    size: Float,
    color: Int = 0xFFFFFF,
    alpha: Float = 1f,
    layer: Int = Constants.Layer.HUD,
) {
    val r = red(color)
    val g = green(color)
    val b = blue(color)
    var cursor = x
    for (char in text) {
        catalog.glyph(char)?.let { glyph ->
            draw(
                region = glyph, x = cursor, y = y, width = size, height = size,
                layer = layer, red = r, green = g, blue = b, alpha = alpha,
            )
        }
        cursor += size * TextLayout.ADVANCE
    }
}
