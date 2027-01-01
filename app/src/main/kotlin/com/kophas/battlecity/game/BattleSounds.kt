package com.kophas.battlecity.game

import com.kophas.battlecity.audio.AudioDirector
import com.kophas.battlecity.gameplay.BalanceConfig
import com.kophas.battlecity.gameplay.GameWorld
import com.kophas.battlecity.gameplay.MatchState
import com.kophas.battlecity.gameplay.Tank

/**
 * 판에서 일어난 일을 소리와 진동으로 옮긴다. (계획서 §34)
 *
 * 점수와 승패는 모른다. Host 는 규칙과 함께, Client 는 이것만 [GameWorld] 에 붙인다.
 * 둘이 한 클래스에 섞여 있으면 Client 에서 소리를 내려다 점수까지 두 번 올리게 된다.
 */
class BattleSounds(
    private val audio: () -> AudioDirector?,
    private val localSlot: () -> Int,
) : GameWorld.Listener {

    private fun play(event: String) {
        audio()?.play(event)
    }

    private fun vibrate(haptic: String) {
        audio()?.vibrate(haptic)
    }

    /** 진동은 이 기기를 쥔 사람 일에만 준다. */
    private fun vibrateIfMine(tank: Tank, haptic: String) {
        if (tank.ownerSlot == localSlot()) vibrate(haptic)
    }

    override fun onTankSpawned(tank: Tank) {
        if (tank.faction == Tank.Faction.ENEMY) onEnemyAppeared()
    }

    override fun onEnemyAppeared() = play(AudioDirector.Event.ENEMY_SPAWN)

    override fun onFired(tank: Tank) {
        play(AudioDirector.Event.TANK_FIRE)
        vibrateIfMine(tank, AudioDirector.Haptic.TANK_FIRE)
    }

    override fun onSteelHit(x: Float, y: Float) = play(AudioDirector.Event.BULLET_HIT_STEEL)

    override fun onProjectileHit(x: Float, y: Float) = play(AudioDirector.Event.BULLET_HIT_BRICK)

    override fun onSpecialActivated(tank: Tank, special: BalanceConfig.Special) {
        when (special) {
            BalanceConfig.Special.PIERCING -> play(AudioDirector.Event.SPECIAL_PIERCING)
            BalanceConfig.Special.SHIELD -> play(AudioDirector.Event.SPECIAL_SHIELD)
            BalanceConfig.Special.DASH,
            BalanceConfig.Special.CHARGE,
            -> play(AudioDirector.Event.SPECIAL_DASH)
            // 도화선 타는 소리를 대신한다. 째깍 소리에 돌아보면 피할 틈이 있다.
            BalanceConfig.Special.BOMB -> play(AudioDirector.Event.COUNTDOWN_TICK)
            BalanceConfig.Special.NONE -> return
        }
        vibrateIfMine(tank, AudioDirector.Haptic.SPECIAL)
    }

    override fun onTankDamaged(tank: Tank, amount: Int, attackerId: Int) =
        vibrateIfMine(tank, AudioDirector.Haptic.TAKE_DAMAGE)

    override fun onTankDestroyed(tank: Tank, killerId: Int) {
        if (tank.faction == Tank.Faction.PLAYER) {
            play(AudioDirector.Event.PLAYER_DEATH)
            vibrateIfMine(tank, AudioDirector.Haptic.PLAYER_DEATH)
        } else {
            play(AudioDirector.Event.TANK_EXPLOSION)
        }
    }

    override fun onBrickDestroyed(cellX: Int, cellY: Int) = play(AudioDirector.Event.BRICK_DESTROY)

    override fun onBaseShieldHit() {
        // 막아 냈다는 것을 알려야 한다. 조용하면 그냥 빗나간 줄 안다.
        play(AudioDirector.Event.BULLET_HIT_STEEL)
        vibrate(AudioDirector.Haptic.TAKE_DAMAGE)
    }

    override fun onBaseDamaged(hitsRemaining: Int) {
        // 본진이 깎였다는 것은 판이 기울었다는 뜻이다. 조용히 넘기면 모르고 지나간다.
        // 파괴음(BASE_DESTROY)은 쓰지 않는다. 아직 끝난 것이 아니다.
        play(AudioDirector.Event.BRICK_DESTROY)
        vibrate(AudioDirector.Haptic.TAKE_DAMAGE)
    }

    override fun onBaseDestroyed() {
        play(AudioDirector.Event.BASE_DESTROY)
        vibrate(AudioDirector.Haptic.BASE_DESTROY)
    }

    /** 승패가 갈렸다. 돌던 소리를 끄고 한 번만 알린다. */
    fun announceResult(phase: MatchState.Phase) {
        audio()?.stopAllLoops()
        play(
            if (phase == MatchState.Phase.VICTORY) AudioDirector.Event.VICTORY
            else AudioDirector.Event.GAME_OVER,
        )
    }
}
