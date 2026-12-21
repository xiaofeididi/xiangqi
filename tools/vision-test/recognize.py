#!/usr/bin/env python3
"""离线识别测试：合成棋盘图 -> ncnn YOLO -> 复刻 YoloDetector 解码 -> 与真值 FEN 比对。

预处理与 yolo_jni.cpp 一致：letterbox 640、填充 114/255、RGB/255。
解码与 YoloDetector.kt 一致：阈值 0.5、棋子尺寸过滤、NMS 0.4、颜色校正、
棋盘框取最高置信度+宽高比校验、格点距离过滤 0.45 格。
"""
import sys
from pathlib import Path

import ncnn
import numpy as np
from PIL import Image

ROOT = Path(__file__).resolve().parents[2]
PARAM = ROOT / "android/app/src/main/assets/yolo/yolov13.param"
BIN = ROOT / "android/app/src/main/assets/yolo/yolov13.bin"
BOARD_IMG = ROOT / "assets/board/board.webp"
PIECES_DIR = ROOT / "android/app/src/main/assets/pieces"

FEN_CHARS = "RNBAKCP" + "rnbakcp"  # classId 0..13
BOARD_CLASS = 14
STRIDE = 22
NCLS = 18
MIN_SCORE = 0.5

# 合成画面参数：模拟 1080x2400 手机截屏，棋盘外框 1000x1100
W, H = 1080, 2400
RECT = (40, 650, 1040, 1750)  # left, top, right, bottom


def fen_to_grid(fen_board: str):
    grid = [[None] * 9 for _ in range(10)]
    for r, row in enumerate(fen_board.split("/")):
        f = 0
        for ch in row:
            if ch.isdigit():
                f += int(ch)
            else:
                grid[r][f] = ch
                f += 1
    return grid


def grid_to_fen(grid) -> str:
    rows = []
    for r in range(10):
        out, empty = "", 0
        for f in range(9):
            ch = grid[r][f]
            if ch is None:
                empty += 1
            else:
                if empty:
                    out += str(empty)
                    empty = 0
                out += ch
        if empty:
            out += str(empty)
        rows.append(out)
    return "/".join(rows)


def cell_center(rect, rank, file):
    left, top, right, bottom = rect
    cell_w = (right - left) / 10
    cell_h = (bottom - top) / 11
    cx = (left + right) / 2 + (file - 4) * cell_w
    if rank <= 4:
        cy = top + cell_h + rank * cell_h
    else:
        cy = bottom - cell_h - (9 - rank) * cell_h
    return cx, cy


def piece_image(ch: str) -> Image.Image:
    side = "w" if ch.isupper() else "b"
    return Image.open(PIECES_DIR / f"{side}{ch.lower()}.webp").convert("RGBA")


def render(fen_board: str, flip: bool = False) -> Image.Image:
    grid = fen_to_grid(fen_board)
    if flip:  # 黑方视角：整盘旋转 180 度
        grid = [[grid[9 - r][8 - f] for f in range(9)] for r in range(10)]
    canvas = Image.new("RGB", (W, H), (38, 42, 52))
    left, top, right, bottom = RECT
    board = Image.open(BOARD_IMG).convert("RGBA").resize((right - left, bottom - top))
    canvas.paste(board, (left, top), board)
    size = 92
    for r in range(10):
        for f in range(9):
            ch = grid[r][f]
            if not ch:
                continue
            cx, cy = cell_center(RECT, r, f)
            img = piece_image(ch).resize((size, size))
            canvas.paste(img, (int(cx - size / 2), int(cy - size / 2)), img)
    return canvas


class Recognizer:
    def __init__(self):
        self.net = ncnn.Net()
        self.net.opt.use_vulkan_compute = False
        self.net.opt.num_threads = 4
        assert self.net.load_param(str(PARAM)) == 0
        assert self.net.load_model(str(BIN)) == 0

    def detect(self, img: Image.Image):
        """返回 [(cls, score, cx, cy, w, h)]，坐标为原图坐标（复刻 YoloDetector.detectPieces）"""
        w, h = img.size
        s = 640
        sc = s / max(w, h)
        nw, nh = int(w * sc), int(h * sc)
        ox, oy = (s - nw) / 2, (s - nh) / 2
        resized = img.resize((nw, nh), Image.BILINEAR)
        canvas = Image.new("RGB", (s, s), (114, 114, 114))
        canvas.paste(resized, (int(ox), int(oy)))
        mat = ncnn.Mat.from_pixels(canvas.tobytes(), ncnn.Mat.PixelType.PIXEL_RGB, s, s)
        mat.substract_mean_normalize([], [1 / 255.0] * 3)
        ex = self.net.create_extractor()
        ex.input("in0", mat)
        ret, out = ex.extract("out0")
        assert ret == 0, f"extract ret={ret}"
        raw = np.array(out)  # (22, 8400)：channel-major
        dets_raw = raw.T if raw.ndim == 2 and raw.shape[0] == STRIDE else raw.reshape(-1, STRIDE)
        dets = []
        for row in dets_raw:
            if len(row) < 4 + NCLS:
                continue
            cls = int(np.argmax(row[4:4 + NCLS]))
            score = float(row[4 + cls])
            if score < MIN_SCORE:
                continue
            bw, bh = float(row[2]), float(row[3])
            if cls != 7:  # 原始类别 7 = 棋盘框，豁免棋子尺寸过滤
                sz = min(bw, bh)
                if sz < 18 or sz > 90:
                    continue
            cx = (float(row[0]) - ox) / sc
            cy = (float(row[1]) - oy) / sc
            dets.append([cls, score, cx, cy, bw / sc, bh / sc])
        dets = self._nms(dets)
        dets = self._color_correct(img, dets)
        return dets

    @staticmethod
    def _iou(a, b):
        ax1, ay1 = a[2] - a[4] / 2, a[3] - a[5] / 2
        ax2, ay2 = a[2] + a[4] / 2, a[3] + a[5] / 2
        bx1, by1 = b[2] - b[4] / 2, b[3] - b[5] / 2
        bx2, by2 = b[2] + b[4] / 2, b[3] + b[5] / 2
        inter = max(0.0, min(ax2, bx2) - max(ax1, bx1)) * max(0.0, min(ay2, by2) - max(ay1, by1))
        union = a[4] * a[5] + b[4] * b[5] - inter
        return inter / union if union > 0 else 0.0

    def _nms(self, dets, iou_th=0.4):
        keep = []
        for d in sorted(dets, key=lambda x: -x[1]):
            if all(self._iou(d, k) <= iou_th for k in keep):
                keep.append(d)
        return keep

    def _color_correct(self, img, dets):
        # 模型原始类别表（离线实测两套皮肤确认）：
        # 0=车(红黑共用) 1=马(共用) 2=B 3=A 4=K 5=炮(共用) 6=P 7=棋盘
        # 8=b 9=a 10=k 11=p 12=c，13 及以上未使用
        # 输出统一成 FEN 顺序：0..6 红 RNBAKCP，7..13 黑 rnbakcp，14=棋盘
        fixed = {2: 2, 3: 3, 4: 4, 6: 6, 8: 9, 9: 10, 10: 11, 11: 13, 12: 12}
        out = []
        for d in dets:
            cls = d[0]
            if cls == 7:
                out.append([BOARD_CLASS] + d[1:])
            elif cls in (0, 1, 5):
                is_red = self._sample_is_red(img, d)
                canon = {0: 0 if is_red else 7, 1: 1 if is_red else 8,
                         5: 5 if is_red else 12}[cls]
                out.append([canon] + d[1:])
            elif cls in fixed:
                out.append([fixed[cls]] + d[1:])
            # 13+ 未知类别丢弃
        return out

    @staticmethod
    def _sample_is_red(img, d):
        _, _, cx, cy, w, h = d
        x1 = max(0, int(cx - w / 2)); x2 = min(img.width - 1, int(cx + w / 2))
        y1 = max(0, int(cy - h / 2)); y2 = min(img.height - 1, int(cy + h / 2))
        if x2 - x1 < 3 or y2 - y1 < 3:
            return True
        xa = x1 + (x2 - x1) // 3; xb = x1 + (x2 - x1) * 2 // 3
        ya = y1 + (y2 - y1) // 3; yb = y1 + (y2 - y1) * 2 // 3
        ymid = (y1 + y2) // 2
        px = img.load()
        red = black = 0

        def count(p):
            nonlocal red, black
            r, g, b = p[0], p[1], p[2]
            lum = (r * 299 + g * 587 + b * 114) / 1000
            if r > 120 and r > g * 1.5 and r > b * 1.5 and r - g > 60 and r - b > 60:
                red += 1
            elif lum < 60 and abs(r - g) < 30 and abs(r - b) < 30:
                black += 1

        for x in range(xa, xb):
            count(px[x, ya]); count(px[x, yb]); count(px[x, ymid])
        for y in range(ya, yb):
            count(px[xa, y]); count(px[xb, y])
        return red > black

    @staticmethod
    def find_board_rect(dets, min_score=0.7):
        cands = [d for d in dets if d[0] == BOARD_CLASS and d[1] > min_score
                 and d[4] > 50 and d[5] > 50 and 0.72 <= d[4] / d[5] <= 1.12]
        if not cands:
            return None
        d = max(cands, key=lambda x: x[1])
        # 模型棋盘框 ≈ 网格交叉点范围，不是 10x11 外框；实测外扩 1.2 倍对齐外框约定
        hw, hh = d[4] * 1.2 / 2, d[5] * 1.2 / 2
        return (d[2] - hw, d[3] - hh, d[2] + hw, d[3] + hh)

    @staticmethod
    def cell_of(rect, cx, cy):
        left, top, right, bottom = rect
        cell_w = (right - left) / 10
        cell_h = (bottom - top) / 11
        if cell_w < 4 or cell_h < 4:
            return None
        center_x = (left + right) / 2
        file = round(4 - (center_x - cx) / cell_w)
        first, last = top + cell_h, bottom - cell_h
        if abs(first - cy) < abs(last - cy):
            rank = round(abs(cy - first) / cell_h)
        else:
            rank = 9 - round(abs(cy - last) / cell_h)
        if not (0 <= rank <= 9 and 0 <= file <= 8):
            return None
        grid_cx, grid_cy = cell_center(rect, rank, file)
        if abs(cx - grid_cx) > cell_w * 0.45 or abs(cy - grid_cy) > cell_h * 0.45:
            return None
        return rank, file

    def recognize(self, img: Image.Image):
        """返回 (fen_board, info_dict)"""
        dets = self.detect(img)
        rect = self.find_board_rect(dets)
        info = {"dets": len(dets), "rect": rect}
        if rect is None:
            return None, info
        grid = [[None] * 9 for _ in range(10)]
        conf = [[-1.0] * 9 for _ in range(10)]
        for d in dets:
            if d[0] == BOARD_CLASS:
                continue
            cell = self.cell_of(rect, d[2], d[3])
            if cell is None:
                continue
            r, f = cell
            if d[1] >= conf[r][f]:
                grid[r][f] = FEN_CHARS[d[0]]
                conf[r][f] = d[1]
        confs = [conf[r][f] for r in range(10) for f in range(9) if grid[r][f]]
        # orient：红帅在上半区则旋转 180
        red_king_rank = next((r for r in range(10) for f in range(9) if grid[r][f] == "K"), -1)
        if 0 <= red_king_rank <= 4:
            grid = [[grid[9 - r][8 - f] for f in range(9)] for r in range(10)]
            info["flipped"] = True
        info["avg_conf"] = sum(confs) / len(confs) if confs else 0
        return grid_to_fen(grid), info


CASES = [
    ("开局", "rnbakabnr/9/1c5c1/p1p1p1p1p/9/9/P1P1P1P1P/1C5C1/9/RNBAKABNR", False),
    ("开局-黑方视角", "rnbakabnr/9/1c5c1/p1p1p1p1p/9/9/P1P1P1P1P/1C5C1/9/RNBAKABNR", True),
    ("中局", "r1bakabnr/9/1cn1c4/p1p1p3p/6p2/2P6/P3P1P1P/4C1N2/9/R1BAKAB1R", False),
    ("残局少子", "4k4/9/9/9/9/3P5/9/9/4R4/3K5", False),
    ("残局-黑方视角", "4k4/9/9/9/9/3P5/9/9/4R4/3K5", True),
]


def diff_report(truth: str, got: str):
    t, g = fen_to_grid(truth), fen_to_grid(got)
    errors = []
    for r in range(10):
        for f in range(9):
            if t[r][f] != g[r][f]:
                errors.append(f"({r},{f}) 真值={t[r][f] or '空'} 识别={g[r][f] or '空'}")
    return errors


def main():
    rec = Recognizer()
    if len(sys.argv) > 1:  # 真实截图：recognize.py <图片> [真值FEN棋盘部分]
        img = Image.open(sys.argv[1]).convert("RGB")
        got, info = rec.recognize(img)
        print("识别 FEN:", got)
        print("info:", {k: ([round(x) for x in v] if k == "rect" and v else v)
                        for k, v in info.items()})
        if len(sys.argv) > 2 and got:
            errors = diff_report(sys.argv[2], got)
            print("完全一致" if not errors else f"{len(errors)} 处错误:")
            for e in errors:
                print(" ", e)
            return 0 if not errors else 1
        return 0 if got else 1
    out_dir = Path(__file__).parent / "samples"
    out_dir.mkdir(exist_ok=True)
    all_ok = True
    for name, fen, flip in CASES:
        img = render(fen, flip)
        img.save(out_dir / f"{name}.png")
        got, info = rec.recognize(img)
        if got is None:
            print(f"[{name}] ✗ 未找到棋盘框 dets={info['dets']}")
            all_ok = False
            continue
        errors = diff_report(fen, got)
        status = "✓ 完全一致" if not errors else f"✗ {len(errors)} 处错误"
        if errors:
            all_ok = False
        print(f"[{name}] {status} dets={info['dets']} avg_conf={info['avg_conf']:.2f} "
              f"rect={[round(x) for x in info['rect']]}")
        for e in errors:
            print(f"    {e}")
    print("\n全部通过" if all_ok else "\n有失败用例")
    return 0 if all_ok else 1


if __name__ == "__main__":
    sys.exit(main())
