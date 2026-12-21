package com.xqassist.vision

import com.xqassist.core.Position
import com.xqassist.core.Quad
import com.xqassist.game.Rules

/**
 * 识别结果验收：局面合法性 + 与上一局面的连续性。
 *
 * 约定：传入的局面已 orient（红方在底，rank 9 为红方底线，rank 0 为黑方底线）。
 * 认错子 / 漏子大多会留下痕迹：子数超限、相仕兵出现在不可能的位置、
 * 将帅照面，或与上一局面之间差了不止一步合法走法。用分数而不是一刀切，
 * 是为了让双路识别（YOLO / 模板）能按分数择优，而不是按子数择优。
 */
object BoardValidator {

    data class Report(val score: Int, val issues: List<String>) {
        /** 分数过低视为硬伤局面（缺将、子数严重超限等），不应直接送分析 */
        val hardInvalid: Boolean get() = score < 50
    }

    enum class TransitionKind { SAME, ONE_MOVE, NEW_GAME, IMPLAUSIBLE }

    data class Transition(
        val kind: TransitionKind,
        val moverSide: String? = null,
        val move: Quad? = null,
        val changedCells: Int = 0,
    ) {
        val plausible: Boolean get() = kind != TransitionKind.IMPLAUSIBLE
    }

    private val MAX_COUNT = mapOf('k' to 1, 'r' to 2, 'n' to 2, 'c' to 2, 'a' to 2, 'b' to 2, 'p' to 5)

    // 仕的全部可达点（红 / 黑）
    private val RED_ADVISOR = setOf(7 to 3, 7 to 5, 8 to 4, 9 to 3, 9 to 5)
    private val BLACK_ADVISOR = setOf(0 to 3, 0 to 5, 1 to 4, 2 to 3, 2 to 5)

    // 相的全部可达点（红 / 黑）
    private val RED_BISHOP = setOf(5 to 2, 5 to 6, 7 to 0, 7 to 4, 7 to 8, 9 to 2, 9 to 6)
    private val BLACK_BISHOP = setOf(0 to 2, 0 to 6, 2 to 0, 2 to 4, 2 to 8, 4 to 2, 4 to 6)

    fun validate(board: Position): Report {
        var score = 100
        val issues = mutableListOf<String>()
        val counts = mutableMapOf<String, Int>()
        var redKing: Pair<Int, Int>? = null
        var blackKing: Pair<Int, Int>? = null

        for (r in 0 until 10) {
            for (f in 0 until 9) {
                val piece = board.pieceAt(r, f) ?: continue
                counts[piece] = (counts[piece] ?: 0) + 1
                val red = piece[0] == 'w'
                when (piece[1]) {
                    'k' -> {
                        if (red) redKing = r to f else blackKing = r to f
                        val inPalace = f in 3..5 && (if (red) r in 7..9 else r in 0..2)
                        if (!inPalace) {
                            score -= 25
                            issues += if (red) "红帅不在宫内" else "黑将不在宫内"
                        }
                    }
                    'a' -> {
                        val ok = (r to f) in (if (red) RED_ADVISOR else BLACK_ADVISOR)
                        if (!ok) {
                            score -= 12
                            issues += if (red) "红仕位置不可能" else "黑士位置不可能"
                        }
                    }
                    'b' -> {
                        val ok = (r to f) in (if (red) RED_BISHOP else BLACK_BISHOP)
                        if (!ok) {
                            score -= 12
                            issues += if (red) "红相位置不可能" else "黑象位置不可能"
                        }
                    }
                    'p' -> {
                        // 红兵 rank 只会减小（6 起步），黑卒 rank 只会增大（3 起步）；
                        // 未过河时只能在偶数路
                        val impossible = if (red) {
                            r > 6 || (r >= 5 && f % 2 == 1)
                        } else {
                            r < 3 || (r <= 4 && f % 2 == 1)
                        }
                        if (impossible) {
                            score -= 12
                            issues += if (red) "红兵位置不可能" else "黑卒位置不可能"
                        }
                    }
                }
            }
        }

        for ((piece, n) in counts) {
            val max = MAX_COUNT[piece[1]] ?: continue
            if (n > max) {
                score -= 18 * (n - max)
                issues += "${pieceName(piece)}数量超限($n)"
            }
        }
        for (side in listOf('w', 'b')) {
            val total = counts.entries.filter { it.key[0] == side }.sumOf { it.value }
            if (total > 16) {
                score -= 20
                issues += if (side == 'w') "红方子数超限($total)" else "黑方子数超限($total)"
            }
        }
        if (redKing == null) {
            score -= 45
            issues += "缺红帅"
        }
        if (blackKing == null) {
            score -= 45
            issues += "缺黑将"
        }
        // 将帅照面：同路且中间无子
        val rk = redKing
        val bk = blackKing
        if (rk != null && bk != null && rk.second == bk.second) {
            val file = rk.second
            var blocked = false
            for (r in bk.first + 1 until rk.first) {
                if (board.pieceAt(r, file) != null) {
                    blocked = true
                    break
                }
            }
            if (!blocked) {
                score -= 30
                issues += "将帅照面"
            }
        }
        return Report(score.coerceIn(0, 100), issues.distinct())
    }

    /**
     * 与上一确认局面比对：相同 / 只差一步合法走法 / 新开局 / 不合理跳变。
     * 一步走法（含吃子）恰好改变 2 个格子：起点变空，终点变成走子的棋子。
     */
    fun transition(prev: Position?, cur: Position): Transition {
        if (prev == null) return Transition(TransitionKind.NEW_GAME)
        val changed = mutableListOf<Pair<Int, Int>>()
        for (r in 0 until 10) {
            for (f in 0 until 9) {
                if (prev.pieceAt(r, f) != cur.pieceAt(r, f)) changed += r to f
            }
        }
        if (changed.isEmpty()) return Transition(TransitionKind.SAME)
        // 新开局：子数突然回到接近满盘
        if (countPieces(cur) >= 30 && countPieces(prev) <= 26) {
            return Transition(TransitionKind.NEW_GAME, changedCells = changed.size)
        }
        if (changed.size == 2) {
            val (a, b) = changed
            for ((from, to) in listOf(a to b, b to a)) {
                val moving = prev.pieceAt(from.first, from.second) ?: continue
                if (cur.pieceAt(from.first, from.second) != null) continue
                if (cur.pieceAt(to.first, to.second) != moving) continue
                val captured = prev.pieceAt(to.first, to.second)
                if (captured != null && captured[0] == moving[0]) continue
                if (Rules.isLegal(prev, from.first, from.second, to.first, to.second)) {
                    return Transition(
                        kind = TransitionKind.ONE_MOVE,
                        moverSide = moving[0].toString(),
                        move = Quad(from.first, from.second, to.first, to.second),
                        changedCells = 2,
                    )
                }
            }
        }
        return Transition(TransitionKind.IMPLAUSIBLE, changedCells = changed.size)
    }

    /**
     * 双路择优综合分：合法性为主，置信度与连续性为辅。
     * avgConf 传 -1 表示未知（模板路），不加不减。
     */
    fun combinedScore(board: Position, prev: Position?, avgConf: Float): Int {
        var score = validate(board).score
        if (avgConf >= 0f) {
            score += ((avgConf - 0.7f) * 20f).toInt().coerceIn(-10, 6)
        }
        score += when (transition(prev, board).kind) {
            TransitionKind.SAME, TransitionKind.ONE_MOVE -> 10
            TransitionKind.NEW_GAME -> 0
            TransitionKind.IMPLAUSIBLE -> -15
        }
        return score
    }

    fun countPieces(board: Position): Int {
        var n = 0
        for (r in 0 until 10) for (f in 0 until 9) if (board.pieceAt(r, f) != null) n++
        return n
    }

    private fun pieceName(piece: String): String {
        val side = if (piece[0] == 'w') "红" else "黑"
        val name = when (piece[1]) {
            'k' -> if (piece[0] == 'w') "帅" else "将"
            'r' -> "车"
            'n' -> "马"
            'c' -> "炮"
            'a' -> if (piece[0] == 'w') "仕" else "士"
            'b' -> if (piece[0] == 'w') "相" else "象"
            'p' -> if (piece[0] == 'w') "兵" else "卒"
            else -> piece
        }
        return side + name
    }
}
