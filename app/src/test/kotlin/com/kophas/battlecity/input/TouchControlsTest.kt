package com.kophas.battlecity.input

import com.kophas.battlecity.core.Direction
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 조작 UI. (계획서 §18, §19)
 *
 * 안드로이드 없이 손가락만 흉내 낸다. 화면도 기기도 필요 없다.
 */
class TouchControlsTest {

    private val controls = TouchControls().apply { resize(2400, 1080) }

    private fun stickCenter() = 300f to 800f

    // --- 조이스틱 ---------------------------------------------------------

    @Test
    fun `짚은 자리가 조이스틱 중심이 된다`() {
        // 고정된 자리에 두면 화면을 보지 않고는 정확히 짚기 어렵다.
        controls.onDown(0, 250f, 900f)
        assertTrue(controls.state.stickActive)
        assertEquals(250f, controls.state.stickOriginX, 0.01f)
        assertEquals(900f, controls.state.stickOriginY, 0.01f)
    }

    @Test
    fun `아날로그로 밀면 가장 가까운 네 방향으로 접힌다`() {
        val (x, y) = stickCenter()
        val push = controls.stickRadius()

        val cases = listOf(
            Triple(0f, -push, Direction.UP),
            Triple(push, 0f, Direction.RIGHT),
            Triple(0f, push, Direction.DOWN),
            Triple(-push, 0f, Direction.LEFT),
            // 비스듬히 밀어도 더 많이 민 쪽으로 접힌다. (계획서 §19)
            Triple(push, -push * 0.4f, Direction.RIGHT),
            Triple(push * 0.4f, -push, Direction.UP),
        )
        for ((dx, dy, expected) in cases) {
            controls.onDown(0, x, y)
            controls.onMove(0, x + dx, y + dy)
            assertEquals("($dx,$dy)", expected, controls.state.direction)
            assertTrue(controls.state.moving)
            controls.onUp(0)
        }
    }

    @Test
    fun `가운데 조금은 움직이지 않는다`() {
        // 손가락을 얹어만 두어도 굴러가면 조작이 안 된다.
        val (x, y) = stickCenter()
        controls.onDown(0, x, y)
        controls.onMove(0, x + controls.stickRadius() * 0.2f, y)

        assertNull(controls.state.direction)
        assertFalse(controls.state.moving)
    }

    @Test
    fun `멀리 밀면 중심이 따라와 손잡이가 테두리를 넘지 않는다`() {
        val (x, y) = stickCenter()
        val radius = controls.stickRadius()
        controls.onDown(0, x, y)
        controls.onMove(0, x + radius * 3f, y)

        assertEquals("손잡이는 손가락 밑이다", x + radius * 3f, controls.state.stickKnobX, 0.5f)
        assertEquals(radius, controls.state.stickKnobX - controls.state.stickOriginX, 0.5f)
    }

    @Test
    fun `멀리 밀었어도 조금만 되돌리면 반대로 간다`() {
        val (x, y) = stickCenter()
        val radius = controls.stickRadius()
        controls.onDown(0, x, y)
        controls.onMove(0, x + radius * 3f, y)
        // 중심이 따라오지 않으면 세 배를 되돌아와야 한다.
        controls.onMove(0, x + radius * 1.5f, y)
        assertEquals(Direction.LEFT, controls.state.direction)
    }

    @Test
    fun `대각선에서 손끝이 떨려도 방향이 흔들리지 않는다`() {
        val (x, y) = stickCenter()
        val push = controls.stickRadius() * 0.6f
        controls.onDown(0, x, y)
        controls.onMove(0, x + push, y - push * 0.9f)
        assertEquals(Direction.RIGHT, controls.state.direction)
        controls.onMove(0, x + push * 0.95f, y - push)
        assertEquals("가던 쪽을 지킨다", Direction.RIGHT, controls.state.direction)
        controls.onMove(0, x + push * 0.6f, y - push)
        assertEquals("확실히 꺾으면 바뀐다", Direction.UP, controls.state.direction)
    }

    @Test
    fun `손을 떼면 멈춘다`() {
        val (x, y) = stickCenter()
        controls.onDown(0, x, y)
        controls.onMove(0, x, y - controls.stickRadius())
        controls.onUp(0)

        assertFalse(controls.state.moving)
        assertNull(controls.state.direction)
        assertFalse(controls.state.stickActive)
    }

    @Test
    fun `오른쪽 절반을 짚어도 조이스틱이 생기지 않는다`() {
        // 거기는 버튼 자리다. 조이스틱이 생기면 버튼을 누를 때마다 탱크가 움직인다.
        controls.onDown(0, 2000f, 900f)
        assertFalse(controls.state.stickActive)
    }

    // --- 버튼 -------------------------------------------------------------

    @Test
    fun `FIRE 를 누르고 있으면 이어서 쏜다`() {
        // 간격은 탱크 쿨타임이 정한다. 여기서는 쏘고 싶다는 뜻만 이어 준다.
        controls.onDown(0, controls.fireCenterX(), controls.fireCenterY())
        assertTrue("누른 틱에 나간다", controls.consume().fire)
        assertTrue("누르고 있는 동안 이어진다", controls.consume().fire)
        controls.onUp(0)
        assertFalse("떼면 멈춘다", controls.consume().fire)
    }

    @Test
    fun `한 틱 안에 눌렀다 떼도 한 발은 나간다`() {
        controls.onDown(0, controls.fireCenterX(), controls.fireCenterY())
        controls.onUp(0)
        assertTrue(controls.consume().fire)
        assertFalse(controls.consume().fire)
    }

    @Test
    fun `SPECIAL 도 한 번만 나간다`() {
        controls.onDown(1, controls.specialCenterX(), controls.specialCenterY())
        assertTrue(controls.consume().special)
        assertFalse(controls.consume().special)
    }

    @Test
    fun `떼었다 누르면 다시 나간다`() {
        val x = controls.fireCenterX()
        val y = controls.fireCenterY()
        controls.onDown(0, x, y)
        controls.consume()
        controls.onUp(0)
        controls.onDown(0, x, y)
        assertTrue(controls.consume().fire)
    }

    @Test
    fun `버튼을 누르는 동안 눌린 상태가 유지된다`() {
        // 그림을 눌린 모양으로 바꾸려면 이 값이 필요하다.
        controls.onDown(0, controls.fireCenterX(), controls.fireCenterY())
        controls.consume()
        assertTrue(controls.state.firePressed)
        controls.onUp(0)
        assertFalse(controls.state.firePressed)
    }

    @Test
    fun `버튼 판정이 그림보다 조금 넉넉하다`() {
        // 손가락 끝은 정확하지 않다. 딱 맞게 잡으면 자꾸 헛눌린다.
        val radius = controls.buttonRadius()
        controls.onDown(0, controls.fireCenterX() + radius * 1.1f, controls.fireCenterY())
        assertTrue(controls.consume().fire)
    }

    // --- 여러 손가락 ------------------------------------------------------

    @Test
    fun `움직이면서 쏠 수 있다`() {
        val (x, y) = stickCenter()
        controls.onDown(0, x, y)
        controls.onMove(0, x, y - controls.stickRadius())
        controls.onDown(1, controls.fireCenterX(), controls.fireCenterY())

        val state = controls.consume()
        assertEquals(Direction.UP, state.direction)
        assertTrue(state.moving)
        assertTrue(state.fire)
    }

    @Test
    fun `버튼에서 손을 떼도 조이스틱은 그대로다`() {
        val (x, y) = stickCenter()
        controls.onDown(0, x, y)
        controls.onMove(0, x + controls.stickRadius(), y)
        controls.onDown(1, controls.fireCenterX(), controls.fireCenterY())
        controls.onUp(1)

        assertTrue(controls.state.stickActive)
        assertEquals(Direction.RIGHT, controls.state.direction)
    }

    @Test
    fun `창을 벗어나면 모두 놓는다`() {
        val (x, y) = stickCenter()
        controls.onDown(0, x, y)
        controls.onMove(0, x, y - controls.stickRadius())
        controls.onDown(1, controls.fireCenterX(), controls.fireCenterY())
        controls.onCancel()

        assertFalse(controls.state.stickActive)
        assertFalse(controls.state.moving)
        assertFalse(controls.state.firePressed)
        assertFalse("놓친 누름이 다음 판에 나가지 않는다", controls.consume().fire)
    }

    // --- 화면 크기 --------------------------------------------------------

    @Test
    fun `버튼 크기가 화면에 따라 함께 커진다`() {
        // 픽셀로 고정하면 태블릿에서 손톱만 해진다.
        val phone = TouchControls().apply { resize(2400, 1080) }
        val tablet = TouchControls().apply { resize(3200, 2000) }
        assertTrue(tablet.buttonRadius() > phone.buttonRadius())
        assertTrue(tablet.stickRadius() > phone.stickRadius())
    }

    @Test
    fun `버튼은 오른쪽 아래에 조이스틱은 왼쪽에 있다`() {
        assertTrue(controls.fireCenterX() > 2400f * 0.5f)
        assertTrue(controls.specialCenterY() < controls.fireCenterY())
        assertTrue(controls.restingStickX() < 2400f * 0.5f)
    }

    // --- 16:9 유지 (계획서 §21, §22) --------------------------------------

    @Test
    fun `단추는 화면비와 무관하게 같은 자리다`() {
        val wide = TouchControls().apply { resize(2856, 1280) }
        val square = TouchControls().apply { resize(1440, 1080) }

        // 조각 안에서 재면 두 기기가 같은 값이다. 화면 너비로 재면 어긋난다.
        val wideRatio = (wide.fireCenterX() - wide.stageBox.x) / wide.stageBox.width
        val squareRatio = (square.fireCenterX() - square.stageBox.x) / square.stageBox.width
        assertEquals(wideRatio, squareRatio, 0.001f)
    }

    @Test
    fun `가로로 긴 화면에서 단추가 조각 안에 있다`() {
        val controls = TouchControls().apply { resize(2856, 1280) }
        val box = controls.stageBox

        assertTrue("발사 단추가 조각을 벗어났다", controls.fireCenterX() <= box.x + box.width)
        assertTrue("발사 단추가 조각을 벗어났다", controls.fireCenterX() >= box.x)
        assertTrue("띠가 생겨야 한다", box.x > 0f)
    }

    @Test
    fun `조이스틱 구역도 조각 기준이다`() {
        val controls = TouchControls().apply { resize(2856, 1280) }
        val box = controls.stageBox

        // 왼쪽 검은 띠를 짚어도 조이스틱이 서지 않아야 한다... 는 아니다.
        // 띠는 조각 왼쪽이므로 구역 안이다. 조각 오른쪽 끝은 구역 밖이어야 한다.
        controls.onDown(1, box.x + box.width * 0.9f, box.centerY)
        assertFalse("오른쪽 끝은 조이스틱 자리가 아니다", controls.state.stickActive)

        controls.onDown(2, box.x + box.width * 0.1f, box.centerY)
        assertTrue("왼쪽은 조이스틱 자리다", controls.state.stickActive)
    }
}
