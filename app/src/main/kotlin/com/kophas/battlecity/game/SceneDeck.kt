package com.kophas.battlecity.game

import com.kophas.battlecity.render.ControlsRenderer
import com.kophas.battlecity.render.MenuBackdrop
import com.kophas.battlecity.render.SpriteCatalog

/**
 * 그림이 올라온 뒤에야 만들 수 있는 화면들.
 *
 * 서피스와 함께 태어나고 함께 사라진다. [GameHost] 가 하나씩 들고 있으면 화면을 하나
 * 더할 때마다 크기 맞추기 · 손가락 놓기 · 치우기를 빠짐없이 고쳐야 하고, 하나를 빠뜨리면
 * 그 화면만 회전한 뒤 어긋난다.
 */
class SceneDeck(art: SpriteCatalog) {
    val backdrop = MenuBackdrop(art)
    val controls = ControlsRenderer(art)
    val menu = MainMenuScene(art)
    val rooms = RoomListScene(art)
    val lobby = LobbyScene(art)
    val result = ResultScene(art)
    val gameSettings = GameSettingsScene(art)
    val soundSettings = SoundSettingsScene(art)

    fun resize(width: Int, height: Int) {
        menu.resize(width, height)
        rooms.resize(width, height)
        lobby.resize(width, height)
        result.resize(width, height)
        gameSettings.resize(width, height)
        soundSettings.resize(width, height)
    }

    /** 시스템이 손가락을 가로챘다. 눌린 채로 남는 것이 없게 모두 놓는다. */
    fun cancelTouch() {
        menu.onRelease()
        rooms.onCancelTouch()
        lobby.onRelease()
        result.onCancelTouch()
        gameSettings.onCancelTouch()
        soundSettings.onCancelTouch()
    }
}
