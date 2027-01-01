#!/usr/bin/env python3
"""COM 전용 탱크 넷을 그린다.

에셋 팩에는 공격형 · 방어형 · 스피드형만 있다. 나머지는 여기서 같은 화풍으로 그린다.
검은 외곽선, 왼쪽 위에서 드는 빛, 회색 차체를 팩에서 그대로 따르고, 눈과 무기에만
색을 넣어 한눈에 갈라 보이게 한다.

위를 보는 모습 하나만 도형으로 적는다. 나머지 방향은 **도형을 돌린 뒤** 빛을 새로
입힌다. 그림을 돌리면 빛의 방향까지 돌아가 버린다.

    -> assets/sprites/monsters/enemy_{sniper,twin,ram,bomber}_{up,right,down,left}.png

사용법: tools/draw_monsters.py  (이어서 tools/build_atlas.py)
"""

import math
import os
import subprocess

OUT_DIR = "assets/sprites/monsters"
CANVAS = 96
LINE = (22, 22, 26)

STEEL = (150, 152, 156)
PALE = (186, 188, 190)
DARK = (110, 112, 118)
TRACK = (78, 79, 85)
PIT = (38, 38, 44)

CYAN = (70, 240, 226)
AMBER = (255, 170, 48)
RED = (255, 66, 58)
YELLOW = (250, 208, 52)
BONE = (236, 230, 210)


# --- 도형. 가운데가 (0, 0) 이고 y 는 아래로 자란다. 좌우 대칭은 both() 로 만든다. ---

def rect(x0, y0, x1, y1, cut=0):
    """모서리를 [cut] 만큼 깎은 사각형."""
    def inside(x, y):
        if not (x0 <= x <= x1 and y0 <= y <= y1):
            return False
        return min(x - x0, x1 - x) + min(y - y0, y1 - y) >= cut
    return inside


def circle(cx, cy, r):
    return lambda x, y: (x - cx) ** 2 + (y - cy) ** 2 <= r * r


def poly(*points):
    def inside(x, y):
        hit = False
        j = len(points) - 1
        for i in range(len(points)):
            (xi, yi), (xj, yj) = points[i], points[j]
            if (yi > y) != (yj > y) and x < (xj - xi) * (y - yi) / (yj - yi) + xi:
                hit = not hit
            j = i
        return hit
    return inside


def both(shape):
    return lambda x, y: shape(x, y) or shape(-x, y)


def spikes(count, inner, outer, width):
    """가운데에서 바깥으로 뻗는 가시."""
    def inside(x, y):
        r = math.hypot(x, y)
        if not inner <= r <= outer:
            return False
        step = 2 * math.pi / count
        angle = (math.atan2(y, x) + step / 2) % step - step / 2
        return abs(angle * r) <= width * (outer - r) / (outer - inner)
    return inside


# --- 무늬. 바탕색을 받아 자리마다 바꿔 준다. ---

def tread(color, x, y):
    """궤도 마디."""
    return PIT if int(y + 100) % 6 < 2 else color


def hazard(color, x, y):
    """노랑과 검정이 엇갈리는 위험 표시."""
    step = math.pi / 6
    return YELLOW if int((math.atan2(y, x) + 2 * math.pi) / step) % 2 == 0 else (48, 44, 40)


def grille(color, x, y):
    return PIT if int(y + 100) % 4 < 2 else color


class Part:
    """한 조각. 뒤에 적은 것이 위에 놓인다."""

    def __init__(self, shape, color, bevel=2, pattern=None, glow=False, line=True):
        self.shape, self.color, self.bevel = shape, color, bevel
        self.pattern, self.glow, self.line = pattern, glow, line


def tracks(inner, outer, top, bottom):
    return Part(both(rect(inner, top, outer, bottom, 4)), TRACK, 2, tread)


SNIPER = [
    tracks(17, 31, -27, 31),
    Part(rect(-19, -20, 19, 28, 7), DARK),
    # 포신이 캔버스 끝까지 뻗는다. 멀리서도 저격형인 줄 알아야 한다.
    Part(rect(-3, -46, 3, 0), PALE, 1),
    Part(rect(-6, -46, 6, -39, 1), STEEL, 1),
    Part(rect(-5, -24, 5, -17, 1), STEEL, 1),
    Part(poly((-12, -10), (0, -18), (12, -10), (12, 12), (0, 20), (-12, 12)), STEEL, 3),
    Part(rect(9, -16, 15, 8, 2), DARK, 1),
    Part(circle(0, -2, 7), PIT, 1),
    Part(circle(0, -2, 4.5), CYAN, glow=True, line=False),
    Part(circle(12, -13, 2), CYAN, glow=True, line=False),
    Part(both(rect(4, 21, 8, 30)), DARK, 1),
]

TWIN = [
    tracks(18, 32, -29, 31),
    Part(rect(-21, -25, 21, 28, 5), DARK),
    Part(both(rect(6, -43, 13, -8)), PALE, 2),
    Part(both(rect(4.5, -44, 14.5, -37, 1)), STEEL, 1),
    # 어깨의 탄통.
    Part(both(circle(20, 6, 9)), STEEL, 2),
    Part(both(circle(20, 6, 3.5)), PIT, 1),
    Part(rect(-17, -14, 17, 20, 9), STEEL, 3),
    Part(both(poly((3, -4), (13, -9), (13, -2), (5, 1))), AMBER, glow=True),
    Part(rect(-8, 7, 8, 16, 2), DARK, 1, grille),
]

RAM = [
    tracks(19, 32, -25, 32),
    Part(rect(-23, -22, 23, 30, 4), DARK),
    # 이빨 달린 충각. 앞이 어디인지가 곧 어디로 달려들지다.
    Part(both(poly((1, -28), (7, -43), (12, -28))), BONE, 1),
    Part(both(poly((12, -27), (19, -40), (23, -26))), BONE, 1),
    Part(both(poly((23, -26), (33, -45), (32, -18))), BONE, 1),
    Part(poly((-33, -18), (-24, -31), (24, -31), (33, -18), (24, -15), (-24, -15)), STEEL, 3),
    Part(rect(-17, -12, 17, 24, 6), STEEL, 3),
    Part(both(poly((3, -2), (13, -8), (14, -2), (6, 3))), RED, glow=True),
    Part(rect(-3, -14, 3, 20, 1), PALE, 1),
    Part(both(rect(7, 10, 13, 20, 1)), DARK, 1, grille),
]

BOMBER = [
    tracks(15, 27, -25, 27),
    Part(spikes(8, 24, 38, 7), BONE, 1),
    Part(circle(0, 0, 27), DARK, 3),
    Part(circle(0, 0, 22), YELLOW, 2, hazard),
    Part(circle(0, 0, 15), STEEL, 3),
    # 앞에만 달린 짧은 포구. 길을 막은 벽돌을 쏜다.
    Part(rect(-5, -38, 5, -20, 1), STEEL, 2),
    Part(circle(0, 1, 9), PIT, 1),
    Part(circle(0, 1, 6), RED, glow=True, line=False),
    Part(circle(0, 1, 2.5), YELLOW, glow=True, line=False),
]

MONSTERS = {"sniper": SNIPER, "twin": TWIN, "ram": RAM, "bomber": BOMBER}

#: 화면 좌표를 위를 보는 그림의 좌표로 되돌린다.
UNROTATE = {
    "up": lambda x, y: (x, y),
    "right": lambda x, y: (y, -x),
    "down": lambda x, y: (-x, -y),
    "left": lambda x, y: (-y, x),
}


def shade(color, amount):
    return tuple(max(0, min(255, round(c * amount))) for c in color)


def draw(parts, direction):
    turn = UNROTATE[direction]
    half = CANVAS / 2
    pixels = [(0, 0, 0, 0)] * (CANVAS * CANVAS)

    for part in parts:
        mask = [part.shape(*turn(x + 0.5 - half, y + 0.5 - half))
                for y in range(CANVAS) for x in range(CANVAS)]

        def has(x, y):
            return 0 <= x < CANVAS and 0 <= y < CANVAS and mask[y * CANVAS + x]

        for y in range(CANVAS):
            for x in range(CANVAS):
                i = y * CANVAS + x
                edge = any(has(x + dx, y + dy) for dx, dy in ((0, -1), (1, 0), (0, 1), (-1, 0)))
                if not mask[i]:
                    # 외곽선은 조각 바깥으로 한 줄 두른다. 얇은 포신도 속이 남는다.
                    if part.line and edge:
                        pixels[i] = LINE + (255,)
                    continue
                color = part.color
                if part.pattern:
                    color = part.pattern(color, *turn(x + 0.5 - half, y + 0.5 - half))
                if not part.glow:
                    b = part.bevel
                    lit = not (has(x - b, y) and has(x, y - b))
                    dim = not (has(x + b, y) and has(x, y + b))
                    color = shade(color, 1.28 if lit and not dim else 0.66 if dim and not lit else 1.0)
                pixels[i] = color + (255,)
    return pixels


def main():
    os.makedirs(OUT_DIR, exist_ok=True)
    for name, parts in MONSTERS.items():
        for direction in UNROTATE:
            raw = bytes(v for pixel in draw(parts, direction) for v in pixel)
            out = f"{OUT_DIR}/enemy_{name}_{direction}.png"
            subprocess.run(["magick", "-size", f"{CANVAS}x{CANVAS}", "-depth", "8", "rgba:-",
                            "-strip", f"PNG32:{out}"], input=raw, check=True)
    print(f"{len(MONSTERS)}종 x {len(UNROTATE)}방향 -> {OUT_DIR}")


if __name__ == "__main__":
    main()
