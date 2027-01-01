package com.kophas.battlecity.map

/**
 * 맵의 뼈대. 지형을 어떤 모양으로 놓을지 정한다. (docs/STAGE_GENERATION.md)
 *
 * 밀도와 바닥색은 mapgen.json 의 `layouts` 가 정하고, 모양은 [LayoutStamps] 가 찍는다.
 * 차례가 곧 패킷에 실리는 번호다. 새 맵은 **맨 뒤에** 붙인다.
 */
enum class MapLayout {
    /** 지형 덩어리가 고루 흩어진 들판. 처음부터 있던 맵이다. */
    FIELD,

    /** 가로지르는 강. 다리에서 부딪힌다. */
    RIVER,

    /** 한가운데 성벽. 안을 차지하면 네 방향을 겨눈다. */
    FORTRESS,

    /** 바둑판처럼 늘어선 건물. 골목이 좁아 모퉁이 싸움이 된다. */
    CITY,

    /** 넓은 숲. 숨은 상대를 코앞에서 만난다. */
    JUNGLE,

    /** 얼어붙은 호수. 멈추려 해도 미끄러진다. */
    GLACIER,
    ;

    companion object {
        /**
         * seed 로 맵을 고른다. 방장이 고르지 않았을 때 쓴다.
         *
         * 지형을 만드는 난수와 따로 굴린다. 섞어 쓰면 같은 seed 의 들판 맵까지 달라진다.
         */
        fun roll(seed: Long, stageIndex: Int): MapLayout =
            entries[Rng(seed xor LAYOUT_SALT xor (stageIndex * STAGE_STEP)).nextInt(entries.size)]

        private const val LAYOUT_SALT = 0x4c41594f5554L
        private const val STAGE_STEP = 104729L
    }
}
