package com.kophas.battlecity.game

import com.kophas.battlecity.audio.AudioDirector
import com.kophas.battlecity.core.Constants

/**
 * 카운트다운 소리. (계획서 §38)
 *
 * 방장이 시작을 누르면 세 번 울리고 판이 열리며 출발 신호가 난다. 화면의 숫자만 두면
 * 조이스틱에 손을 올려 둔 사람이 못 본다.
 */
class CountdownSounds(private val play: (String) -> Unit) {

    /** 마지막으로 울린 초. 같은 초에 두 번 울리지 않게 한다. */
    private var lastSecond = NONE

    fun reset() {
        lastSecond = NONE
    }

    /** [ticks] 는 남은 틱. 0 이면 세고 있지 않다. 취소된 것일 수도 있어 조용히 넘긴다. */
    fun update(ticks: Int) {
        if (ticks <= 0) {
            lastSecond = NONE
            return
        }
        val second = (ticks + Constants.LOGIC_HZ - 1) / Constants.LOGIC_HZ
        if (second == lastSecond) return
        lastSecond = second
        play(AudioDirector.Event.COUNTDOWN_TICK)
    }

    /** 판이 열렸다. 세던 중이었을 때만 출발을 알린다. */
    fun go() {
        if (lastSecond != NONE) play(AudioDirector.Event.COUNTDOWN_GO)
        lastSecond = NONE
    }

    private companion object {
        const val NONE = -1
    }
}
