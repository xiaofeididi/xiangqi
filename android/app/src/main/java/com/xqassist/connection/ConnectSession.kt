package com.xqassist.connection

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.xqassist.book.BookManager
import com.xqassist.capture.CaptureService
import com.xqassist.core.Position
import com.xqassist.core.Quad
import com.xqassist.engine.EngineResult
import com.xqassist.engine.UcciEngine
import com.xqassist.overlay.OverlayService
import com.xqassist.vision.BoardAutoDetector
import com.xqassist.vision.BoardRect
import com.xqassist.vision.BoardValidator
import com.xqassist.vision.ChessboardReader
import com.xqassist.vision.PieceFirstReader
import com.xqassist.vision.TemplateBankLoader
import com.xqassist.vision.YoloDetector
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 连线分析会话（对齐 Pro FloatingWindowService 的识别线程）。
 * 不依赖 Activity：引擎/识别器由 OverlayService 注入，状态直接刷到悬浮窗。
 */
object ConnectSession {

    private const val TAG = "Connect"
    /** 多数投票窗口：最近 3 帧里同一局面出现 2 次即确认（A-B-A 不再清零重来） */
    private const val VOTE_WINDOW = 3
    private const val VOTE_NEED = 2
    /** 与上一局面不合理跳变时，要求连续 3 帧一致才确认 */
    private const val IMPLAUSIBLE_NEED = 3
    /** YOLO 综合分低于此值时跑模板路交叉验证 */
    private const val CROSS_CHECK_BELOW = 100
    private const val AUTO_COOLDOWN_MS = 900L
    private const val PREFS = "connect_session"
    private const val KEY_LEFT = "rect_left"
    private const val KEY_TOP = "rect_top"
    private const val KEY_RIGHT = "rect_right"
    private const val KEY_BOTTOM = "rect_bottom"
    private const val KEY_SIDE = "side"
    private const val KEY_AUTO = "auto_move"
    private const val KEY_INTERVAL = "interval_ms"

    /** 棋盘 rect 约定版本：2 = 外框（宽 10 格、高 11 格）；3 = 0.2.103 起作废旧存框重新定位 */
    private const val KEY_RECT_VER = "rect_ver"
    private const val RECT_VER = 3

    enum class State {
        IDLE, WAITING_FRAME, RECOGNIZING, ANALYZING, AUTO_PLAYING, PAUSED, ERROR
    }

    @Volatile
    var boardRect: BoardRect? = null
        private set

    @Volatile
    var sideToMove: String = "w"

    /** 屏幕是否为黑方视角（帅在上半区）；出子坐标需 180° 镜像 */
    @Volatile
    var screenFlipped: Boolean = false
        private set

    @Volatile
    var autoMoveOn: Boolean = false

    @Volatile
    var intervalMs: Int = 2000

    @Volatile
    var tapGapMs: Int = 150

    @Volatile
    var thinkMs: Int = 3000

    @Volatile
    var searchDepth: Int = 0

    @Volatile
    var useEngineLimits: Boolean = false

    @Volatile
    var isRunning: Boolean = false
        private set

    @Volatile
    var lastFen: String = ""
        private set

    @Volatile
    var lastResult: EngineResult = EngineResult()
        private set

    @Volatile
    var lastBoard: Position? = null
        private set

    @Volatile
    var lastMessage: String = ""
        private set

    @Volatile
    var lastRecognizedOk: Boolean = false
        private set

    @Volatile
    var lastRecognizedSummary: String = ""
        private set

    /** 短诊断：识别来源 + 子数 + 合法性问题，进悬浮窗状态行，截图即可定位 */
    @Volatile
    var lastDiag: String = ""
        private set

    /** 迷你棋盘箭头：引擎 PV 前 2 步 */
    @Volatile
    var lastHintMoves: List<com.xqassist.core.Quad> = emptyList()
        private set

    /** 主界面可选监听（本地棋盘跟随）；悬浮窗由 publish 直接刷新 */
    var onSnapshot: ((State, String, String, EngineResult) -> Unit)? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var loopJob: Job? = null
    private var engine: UcciEngine? = null
    private var reader: ChessboardReader? = null
    private var appContext: Context? = null

    private val voteWindow = ArrayDeque<String>()
    private var consecutiveFen = ""
    private var consecutiveHits = 0
    /** 上次自动走子后的局面（只存棋盘部分，不含行棋方） */
    private var lastAutoFen = ""
    /** 上次自动走子前的局面，用于检测点子未生效 */
    private var lastAutoPreFen = ""
    private var lastAutoAt = 0L

    @Volatile
    private var emptyBoardTicks = 0

    @Volatile
    private var lastDetectNote = ""

    fun clearBoardRect() {
        boardRect = null
        appContext?.let { savePrefs(it) }
        publish("棋盘范围已清空，将重新自动找盘")
    }


    fun attach(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        loadPrefs(appContext!!)
    }

    fun setBoardRect(rect: BoardRect?) {
        boardRect = rect
        appContext?.let { savePrefs(it) }
        if (rect != null) publish("棋盘范围已更新") else publish("棋盘范围已清空，将自动找盘")
    }

    fun provideEngine(e: UcciEngine?) {
        engine = e
    }

    fun provideReader(r: ChessboardReader?) {
        reader = r
    }

    fun toggleSide() {
        sideToMove = if (sideToMove == "w") "b" else "w"
        appContext?.let { savePrefs(it) }
        publish("行棋方：${if (sideToMove == "w") "红方" else "黑方"}")
    }

    fun setAutoMove(enabled: Boolean) {
        autoMoveOn = enabled
        appContext?.let { savePrefs(it) }
        publish(if (enabled) "自动走：开" else "自动走：关")
    }

    fun applyIntervalMs(value: Int) {
        intervalMs = value.coerceIn(400, 8000)
        appContext?.let { savePrefs(it) }
        publish("识别间隔 ${intervalMs}ms")
    }

    /** 启动识别循环（对齐 Pro 的 g 线程） */
    fun start() {
        if (isRunning) {
            stop()
            return
        }
        if (engine?.isReady != true) {
            publish("引擎未就绪", State.ERROR)
            return
        }
        if (!YoloDetector.isReady && reader == null) {
            publish("识别器未就绪", State.ERROR)
            return
        }
        if (!CaptureService.isRunning) {
            publish("屏幕识别未开，请回助手授权", State.ERROR)
            return
        }
        resetVotes()
        lastAutoFen = ""
        lastAutoPreFen = ""
        lastRecognizedOk = false
        lastRecognizedSummary = ""
        isRunning = true
        loopJob = scope.launch {
            publish("连线分析已启动" + if (boardRect == null) "，自动找棋盘…" else "")
            while (isActive && isRunning) {
                tick()
                delay(intervalMs.toLong())
            }
        }
    }

    fun stop() {
        isRunning = false
        loopJob?.cancel()
        loopJob = null
        resetVotes()
        lastRecognizedOk = false
        lastRecognizedSummary = ""
        publish("连线分析已停止", State.IDLE)
    }

    private fun resetVotes() {
        voteWindow.clear()
        consecutiveFen = ""
        consecutiveHits = 0
    }

    /** FEN 的棋盘部分（投票与比对不看行棋方，行棋方由局面变化推断） */
    private fun boardKey(fen: String): String = fen.trim().split(Regex("\\s+")).firstOrNull() ?: ""

    /**
     * 自己自动走子后，把确认局面同步推进到走子后：
     * 下一帧识别只需与「对方走了一步」比对，行棋方也随之翻转，
     * 避免两步合并成不合理跳变、被迫多等几帧。
     */
    private fun noteOwnMove(board: Position, iccs: String) {
        val next = board.copy()
        try {
            next.applyIccs(iccs)
        } catch (t: Throwable) {
            Log.w(TAG, "noteOwnMove failed: $iccs", t)
            return
        }
        lastBoard = next
        sideToMove = if (sideToMove == "w") "b" else "w"
        lastAutoPreFen = boardKey(board.toFen())
        lastAutoFen = boardKey(next.toFen())
        lastAutoAt = System.currentTimeMillis()
        resetVotes()
    }

    /** 手动出招：用当前分析结果点子 */
    fun playBestNow(onDone: ((Boolean) -> Unit)? = null) {
        val eng = engine
        val fen = lastFen
        val rect = boardRect
        if (eng?.isReady != true || fen.isBlank() || rect == null) {
            onDone?.invoke(false)
            return
        }
        scope.launch {
            val result = eng.analyze(
                fen = fen,
                movetimeMs = thinkMs,
                depth = searchDepth,
                multiPv = 1,
                infinite = false,
                history = emptyList(),
            )
            val iccs = result.bestmove
            if (iccs.isBlank()) {
                withContext(Dispatchers.Main) { onDone?.invoke(false) }
                return@launch
            }
            lastResult = result
            val ok = autoPlay(iccs, rect)
            if (ok) {
                val board = lastBoard
                if (board != null && boardKey(board.toFen()) == boardKey(fen)) {
                    noteOwnMove(board, iccs)
                } else {
                    lastAutoAt = System.currentTimeMillis()
                }
                publish("已出子 ${iccs}", State.AUTO_PLAYING, fen = fen, result = result)
            }
            withContext(Dispatchers.Main) { onDone?.invoke(ok) }
        }
    }

    private suspend fun tick() {
        val eng = engine
        val yoloOk = YoloDetector.isReady
        val rd = reader
        // 0.2.97: 识别与引擎解耦——引擎没就绪也必须能识别局面
        @Suppress("UNUSED_VARIABLE") val engineReady = eng?.isReady == true
        if (!yoloOk && rd == null) {
            publish("识别器未就绪", State.ERROR)
            return
        }
        if (!CaptureService.isRunning) {
            publish("屏幕识别已断开，请回助手重新授权", State.ERROR)
            return
        }
        if (autoMoveOn && System.currentTimeMillis() - lastAutoAt < AUTO_COOLDOWN_MS) {
            publish("走子冷却中…", State.PAUSED)
            return
        }

        val frame = withContext(Dispatchers.IO) { CaptureService.copyLatestBitmap() }
        if (frame == null) {
            publish("等待截屏画面…", State.WAITING_FRAME)
            return
        }

        val started = System.currentTimeMillis()
        // 双路识别：YOLO 先行，局面干净且与上一局面连续时直接采用；
        // 可疑（合法性扣分 / 不合理跳变 / 低置信）时跑模板路交叉验证，
        // 按综合分（合法性 + 置信度 + 连续性）择优，不再按子数择优——
        // 多认出假子的错误局面子数反而更多。
        var prevBoard = lastBoard
        val recognized = withContext(Dispatchers.IO) {
            val yolo: RecognizeResult = if (yoloOk) {
                runCatching { recognizeByYolo(frame) }
                    .getOrElse { RecognizeResult.Fail("YOLO 异常：" + it.message) }
            } else RecognizeResult.Fail("YOLO 未就绪")
            val yoloScore = if (yolo is RecognizeResult.Ok) {
                BoardValidator.combinedScore(yolo.board, prevBoard, yolo.avgConf)
            } else Int.MIN_VALUE
            if (yolo is RecognizeResult.Ok && yoloScore >= CROSS_CHECK_BELOW) {
                yolo
            } else {
                val tpl: RecognizeResult = runCatching { recognizeByTemplate(frame, rd) }
                    .getOrElse { RecognizeResult.Fail("模板识别异常：" + it.message) }
                when {
                    tpl is RecognizeResult.Ok && yolo is RecognizeResult.Ok -> {
                        val tplScore = BoardValidator.combinedScore(tpl.board, prevBoard, tpl.avgConf)
                        Log.i(TAG, "cross-check yolo=$yoloScore tpl=$tplScore")
                        if (tplScore > yoloScore) tpl else yolo
                    }
                    tpl is RecognizeResult.Ok -> tpl
                    yolo is RecognizeResult.Ok -> yolo
                    else -> tpl
                }
            }
        }
        val elapsed = System.currentTimeMillis() - started

        if (recognized is RecognizeResult.NeedRect) {
            clearStaleResult()
            publish(recognized.message, State.ERROR)
            return
        }
        if (recognized is RecognizeResult.Fail) {
            clearStaleResult()
            publish(recognized.message, State.ERROR)
            return
        }
        val ok = recognized as RecognizeResult.Ok
        val board = ok.board
        val pieceCount = countPieces(board)
        val hasWhiteKing = hasKing(board, "w")
        val hasBlackKing = hasKing(board, "b")
        // 0.2.97: 预览/提示模式放宽；自动下棋才要求双方将帅齐全
        val bothKings = hasWhiteKing && hasBlackKing
        if (pieceCount < 4 || (autoMoveOn && !bothKings)) {
            lastRecognizedOk = false
            lastRecognizedSummary = ""
            clearStaleResult()
            if (pieceCount < 2) {
                emptyBoardTicks++
                if (emptyBoardTicks >= 5 && boardRect != null) {
                    emptyBoardTicks = 0
                    boardRect = null
                    appContext?.let { savePrefs(it) }
                    publish("连续未识别到棋子，已清空棋盘范围并重新找盘", State.ERROR)
                    return
                }
            } else {
                emptyBoardTicks = 0
            }
            val why = when {
                pieceCount < 4 -> "子数过少(${pieceCount})·请对准棋盘"
                !hasWhiteKing && !hasBlackKing -> "未识别到双方将帅(${pieceCount}子)"
                !hasWhiteKing -> "未识别到红帅(${pieceCount}子)"
                else -> "未识别到黑将(${pieceCount}子)"
            }
            publish("非有效局面：$why", State.ERROR)
            return
        }
        emptyBoardTicks = 0

        // 验收：合法性 + 与上一确认局面的连续性
        val report = BoardValidator.validate(board)
        var transition = BoardValidator.transition(prevBoard, board)
        val key = boardKey(board.toFen())
        // 自己刚走完、对方还没动：等对方走子，绝不能把对方局面当自己的分析/自动走
        if (key == lastAutoFen && lastAutoFen.isNotBlank()) {
            publish("等待对方走子…", State.PAUSED)
            return
        }
        // 点子未生效：过了冷却期画面还是走子前局面，回滚确认局面重新分析
        if (key == lastAutoPreFen && lastAutoPreFen.isNotBlank() &&
            System.currentTimeMillis() - lastAutoAt > AUTO_COOLDOWN_MS * 3
        ) {
            Log.w(TAG, "auto move did not take effect, reverting")
            lastBoard = board
            prevBoard = board
            sideToMove = if (sideToMove == "w") "b" else "w"
            lastAutoFen = ""
            lastAutoPreFen = ""
            lastResult = EngineResult()
            transition = BoardValidator.transition(prevBoard, board)
            publish("出子未生效，重新分析…", State.RECOGNIZING)
        }
        // 硬伤局面（缺将、子数严重超限等）不进入投票，等下一帧
        if (report.hardInvalid && autoMoveOn) {
            publish(
                "局面可疑（${report.issues.firstOrNull() ?: "合法性不足"}），等待下一帧…",
                State.RECOGNIZING,
            )
            return
        }

        // 确认规则：
        // - 与确认局面相同，或只差一步合法走法且局面干净：立即确认（快）
        // - 一般情况：最近 3 帧多数投票（A-B-A 也能确认 A）
        // - 不合理跳变（差了多步 / 认错子痕迹）：连续 3 帧一致才确认（稳）
        val fastConfirm = transition.kind == BoardValidator.TransitionKind.SAME ||
            (transition.kind == BoardValidator.TransitionKind.ONE_MOVE && report.score >= 85 &&
                (ok.avgConf < 0f || ok.avgConf >= 0.75f))
        if (!fastConfirm) {
            voteWindow.addLast(key)
            while (voteWindow.size > VOTE_WINDOW) voteWindow.removeFirst()
            if (key == consecutiveFen) consecutiveHits++ else {
                consecutiveFen = key
                consecutiveHits = 1
            }
            val votes = voteWindow.count { it == key }
            val confirmed = if (transition.plausible) {
                votes >= VOTE_NEED
            } else {
                consecutiveHits >= IMPLAUSIBLE_NEED
            }
            if (!confirmed) {
                val needText = if (transition.plausible) {
                    "校验 $votes/$VOTE_NEED"
                } else {
                    "局面跳变，校验 $consecutiveHits/$IMPLAUSIBLE_NEED"
                }
                publish(
                    "识别中…（$needText · ${pieceCount}子 · ${ok.source}" +
                        (if (report.issues.isNotEmpty()) " · ⚠${report.issues.first()}" else "") +
                        " · ${elapsed}ms）",
                    State.RECOGNIZING,
                )
                return
            }
        }
        resetVotes()

        // 行棋方自动推断：只差一步走法时，轮到走子方的对手；
        // 不再依赖手动切换（手动切换仍可纠正首帧 / 新开局）
        if (transition.kind == BoardValidator.TransitionKind.ONE_MOVE && transition.moverSide != null) {
            sideToMove = if (transition.moverSide == "w") "b" else "w"
        }
        val boardFen = boardFenWithSide(board)
        lastBoard = board
        lastFen = boardFen
        lastRecognizedOk = true
        lastDiag = "${ok.source} ${pieceCount}子" +
            if (report.issues.isNotEmpty()) " ⚠${report.issues.first()}" else ""
        lastRecognizedSummary = summarizeBoard(board, elapsed) +
            " · ${ok.source}" +
            (if (report.issues.isNotEmpty()) " · ⚠${report.issues.joinToString("、")}" else "") +
            if (YoloDetector.isReady) " · ${YoloDetector.lastDetectSummary}" else ""
        Log.i(TAG, "ok pieces=$pieceCount fen=$boardFen")

        // 局面变了：立刻清掉旧着法，避免悬浮窗一直显示上一步「象四进六」
        if (lastResult.fen != boardFen) {
            lastResult = EngineResult()
            lastHintMoves = emptyList()
            BookManager.clearHit()
        }
        publish("已正常识别 · ${lastRecognizedSummary}", State.RECOGNIZING, fen = boardFen, board = board)

        // 同一 FEN 已有结果：直接复用，不再 YOLO/查库/引擎
        if (boardFen == lastResult.fen && lastResult.bestmove.isNotBlank()) {
            publish("已正常识别 · 皮卡鱼:${resultText(lastResult)} · $lastDiag", State.ANALYZING, fen = boardFen, board = board, result = lastResult)
            return
        }

        // 开局库：启用时本地优先；云库仅开局子多时查
        val bookHits = withContext(Dispatchers.IO) {
            try {
                val ctx = appContext ?: return@withContext emptyList()
                if (!BookManager.enabled) return@withContext emptyList()
                val localOk = BookManager.mode == 1 && BookManager.bookName.isNotBlank()
                if (localOk || pieceCount >= 26) {
                    BookManager.query(ctx, board)
                } else {
                    emptyList()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "book query failed", t)
                emptyList()
            }
        }
        if (bookHits.isNotEmpty()) {
            val best = bookHits.first()
            val bookHint = iccsToQuad(best.move)
            lastHintMoves = listOfNotNull(bookHint)
            lastResult = EngineResult(bestmove = best.move, fen = boardFen)
            publish(
                "已正常识别 · 开局库:${best.chinese(board)} ${best.score}分 [${best.source}] · ${lastRecognizedSummary}",
                State.ANALYZING,
                fen = boardFen,
                board = board,
                result = lastResult,
            )
            if (autoMoveOn && isRunning) {
                val rect = boardRect ?: return
                publish("开局库自动走子…", State.AUTO_PLAYING, fen = boardFen, board = board, result = lastResult)
                val played = autoPlay(best.move, rect)
                if (played) {
                    noteOwnMove(board, best.move)
                    Thread.sleep(500)
                    publish("已走 ${best.move}", State.AUTO_PLAYING, fen = boardFen, board = board, result = lastResult)
                }
            }
            return
        }
        BookManager.clearHit()

        // 0.2.97: 引擎未就绪时只展示识别结果，不阻塞识别链路
        val engineForAnalysis = eng ?: run {
            publish("已识别（引擎未就绪，暂不分析）", State.ERROR, fen = boardFen, board = board)
            return
        }
        publish("皮卡鱼分析中…", State.ANALYZING, fen = boardFen, board = board)
        // 分析：固定短算，忽略深度/时间设置；仅出子(useEngineLimits)才用设置
        val result = engineForAnalysis.analyze(
            fen = boardFen,
            movetimeMs = if (useEngineLimits) thinkMs else 800,
            depth = if (useEngineLimits) searchDepth else 0,
            multiPv = 3,
            infinite = false,
            history = emptyList(),
            onInfo = { partial ->
                if (partial.bestmove.isNotBlank() && isRunning) {
                    lastResult = partial
                    lastHintMoves = pvToHints(partial, board)
                    publish(
                        "已正常识别 · 皮卡鱼:${resultText(partial)} · $lastDiag",
                        State.ANALYZING,
                        fen = boardFen,
                        board = board,
                        result = partial,
                    )
                }
            },
        )
        if (result.bestmove.isBlank()) {
            publish("已正常识别 · 引擎无着法（局面可能非法）", State.ERROR, fen = boardFen, board = board)
            return
        }
        lastResult = result
        lastHintMoves = pvToHints(result, board)
        publish("已正常识别 · 皮卡鱼:${resultText(result)} · $lastDiag", State.ANALYZING, fen = boardFen, board = board, result = result)

        if (autoMoveOn && isRunning) {
            val rect = boardRect ?: return
            publish("自动走子…", State.AUTO_PLAYING, fen = boardFen, board = board, result = result)
            val played = autoPlay(result.bestmove, rect)
            if (played) {
                noteOwnMove(board, result.bestmove)
                Thread.sleep(500)
                publish("已走 ${result.bestmove}", State.AUTO_PLAYING, fen = boardFen, board = board, result = result)
            } else {
                publish("自动走子失败（检查无障碍）", State.ERROR, fen = boardFen, board = board, result = result)
            }
        }
    }

    private sealed class RecognizeResult {
        /** avgConf = -1 表示未知（模板路） */
        data class Ok(
            val board: Position,
            val source: String,
            val avgConf: Float = -1f,
        ) : RecognizeResult()

        data class Fail(val message: String) : RecognizeResult()
        data class NeedRect(val message: String) : RecognizeResult()
    }

    /**
     * 识别失败时清掉旧着法，避免悬浮窗一直显示上一步的「象四进六」。
     * 注意保留 lastBoard：它是连续性校验的参照，一帧失败不该把参照丢掉。
     */
    fun clearStaleResult() {
        lastResult = EngineResult()
        lastFen = ""
        lastRecognizedOk = false
        lastHintMoves = emptyList()
        BookManager.clearHit()
    }

    /** 新开局时彻底重置连续性参照（与 clearStaleResult 不同，这个连 lastBoard 一起清） */
    fun resetReference() {
        lastBoard = null
        lastAutoFen = ""
        lastAutoPreFen = ""
        resetVotes()
        clearStaleResult()
    }

    private fun iccsToQuad(iccs: String): Quad? {
        val m = Regex("([a-i])([0-9])([a-i])([0-9])").matchEntire(iccs.trim().lowercase()) ?: return null
        val fromFile = Position.FILE_NAMES.indexOf(m.groupValues[1])
        val toFile = Position.FILE_NAMES.indexOf(m.groupValues[3])
        val fromRank = 9 - m.groupValues[2].toInt()
        val toRank = 9 - m.groupValues[4].toInt()
        if (fromFile !in 0..8 || toFile !in 0..8) return null
        return Quad(fromRank, fromFile, toRank, toFile)
    }

    private fun pvToHints(result: EngineResult, board: Position?): List<Quad> {
        if (board == null || result.pv.isEmpty()) return emptyList()
        val sim = board.copy()
        val out = mutableListOf<Quad>()
        for (m in result.pv.take(2)) {
            val q = iccsToQuad(m) ?: break
            out += q
            try { sim.applyIccs(m) } catch (_: Throwable) { break }
        }
        return out
    }

    /** Pro 路径：YOLO 检测 → 优先棋盘框(classId=14) → 格点 → 帅位翻转 */
    private fun recognizeByYolo(frame: android.graphics.Bitmap): RecognizeResult {
        val dets = YoloDetector.detectPieces(frame)
            ?: return RecognizeResult.Fail("YOLO 检测失败：${YoloDetector.lastError.ifBlank { "无结果" }}")
        if (dets.isEmpty()) {
            return RecognizeResult.Fail("YOLO 0 子，请确认画面是棋盘")
        }
        // YOLO 棋盘框外扩（离线真图实测准确）→ 细线网格 → 子心拟合。
        // 0.2.102 真机反馈识别错误而离线同图正确，差异就在定位路径：
        // 网格定位在真机上可能给出偏移的框，故降为兜底。
        val found = YoloDetector.findBoardRect(dets)
            ?: runCatching { com.xqassist.vision.LineGridLocator.locate(frame) }.getOrNull()
            ?: YoloDetector.outerFromPieces(dets)
            ?: return RecognizeResult.Fail("YOLO 无法定位棋盘(n=${dets.size})")
        // 棋盘框平滑锁定：与已有框接近时沿用旧框，格点归属不随每帧检测抖动；
        // 偏移明显（换了画面/棋盘位置）才更新并落盘，避免每帧写存储
        val existing = boardRect
        val outer = if (existing != null && rectClose(existing, found)) {
            existing
        } else {
            boardRect = found
            appContext?.let { savePrefs(it) }
            found
        }
        val gridResult = YoloDetector.toGridResult(dets, outer)
        val oriented = YoloDetector.orient(gridResult.grid)
        screenFlipped = oriented !== gridResult.grid
        return RecognizeResult.Ok(
            board = YoloDetector.gridToPosition(oriented),
            source = "YOLO",
            avgConf = gridResult.avgConf,
        )
    }

    /** 回退：先找子再归格 + 宫位规则 */
    private fun recognizeByTemplate(frame: android.graphics.Bitmap, rd: com.xqassist.vision.ChessboardReader?): RecognizeResult {
        var rect = boardRect
        if (rect == null) {
            // 0.2.99: 优先"细线+等距"网格定位（对木纹/彩色皮肤更稳），失败再退回木色块包围盒
            rect = try {
                com.xqassist.vision.LineGridLocator.locate(frame)
            } catch (t: Throwable) {
                Log.w(TAG, "LineGridLocator failed", t)
                null
            }
            if (rect == null) rect = try {
                BoardAutoDetector.detect(frame)
            } catch (t: Throwable) {
                Log.w(TAG, "BoardAutoDetector failed", t)
                null
            }
            if (rect == null) {
                return RecognizeResult.NeedRect("未找到棋盘，请回助手校准")
            }
            boardRect = rect
            appContext?.let { savePrefs(it) }
        }
        // 优先：墨迹找子 → 归格 → 宫位规则
        appContext?.let { TemplateBankLoader.ensure(it) }
        val pieceFirst = try {
            PieceFirstReader.read(frame, rect)
        } catch (t: Throwable) {
            Log.w(TAG, "pieceFirst failed", t)
            null
        }
        if (pieceFirst != null) {
            val (pos, summary) = pieceFirst
            lastDetectNote = summary
            return RecognizeResult.Ok(orientBoard(pos), source = "模板")
        }
        val reader = rd ?: return RecognizeResult.Fail("识别器未就绪")
        val board = try {
            reader.readBoard(frame, rect)
        } catch (t: Throwable) {
            Log.w(TAG, "readBoard failed", t)
            return RecognizeResult.Fail("识别失败：画面异常或棋盘范围不对")
        }
        return RecognizeResult.Ok(orientBoard(board), source = "模板")
    }

    /** 红帅在上半区 → 黑方视角，整盘 180° 旋转，使 FEN 始终红方在底 */
    private fun orientBoard(board: Position): Position {
        var redKingRank = -1
        for (r in 0 until 10) {
            for (f in 0 until 9) {
                if (board.pieceAt(r, f) == "wk") redKingRank = r
            }
        }
        screenFlipped = redKingRank in 0..4
        if (!screenFlipped) return board
        val flipped = board.copy()
        for (r in 0 until 10) {
            for (f in 0 until 9) {
                flipped.setPiece(r, f, board.pieceAt(9 - r, 8 - f))
            }
        }
        return flipped
    }

    private fun boardFenWithSide(board: Position): String {
        val parts = board.toFen().trim().split(Regex("\\s+")).toMutableList()
        while (parts.size < 2) parts.add("w")
        parts[1] = sideToMove
        return parts.joinToString(" ")
    }

    /** 两个棋盘框是否接近（中心偏移 < 框宽 3% 且尺寸差 < 5%） */
    private fun rectClose(a: BoardRect, b: BoardRect): Boolean {
        val aw = (a.right - a.left).coerceAtLeast(1)
        val ah = (a.bottom - a.top).coerceAtLeast(1)
        val bw = b.right - b.left
        val bh = b.bottom - b.top
        val centerDx = kotlin.math.abs((a.left + a.right) / 2 - (b.left + b.right) / 2)
        val centerDy = kotlin.math.abs((a.top + a.bottom) / 2 - (b.top + b.bottom) / 2)
        return centerDx < aw * 0.03f && centerDy < ah * 0.03f &&
            kotlin.math.abs(aw - bw) < aw * 0.05f &&
            kotlin.math.abs(ah - bh) < ah * 0.05f
    }

    private fun countPieces(board: Position): Int {
        var n = 0
        for (r in 0 until 10) for (f in 0 until 9) if (board.pieceAt(r, f) != null) n++
        return n
    }

    private fun hasKing(board: Position, side: String): Boolean {
        for (r in 0 until 10) for (f in 0 until 9) {
            val p = board.pieceAt(r, f) ?: continue
            if (p == side + "k") return true
        }
        return false
    }

    private fun resultText(result: EngineResult): String {
        val score = when {
            result.mateIn != null -> "杀${result.mateIn}"
            result.scoreCp != null -> "${result.scoreCp}分"
            else -> "-"
        }
        return "深度${result.depth} $score"
    }

    private fun summarizeBoard(board: Position, elapsedMs: Long): String {
        var pieces = 0
        for (r in 0 until 10) for (f in 0 until 9) if (board.pieceAt(r, f) != null) pieces++
        val side = if (sideToMove == "w") "红方" else "黑方"
        return "${side}行棋 · ${pieces}子 · ${elapsedMs}ms"
    }

    /** Pro 坐标方案点子：width=w/10, height=h/11，黑方镜像，短按间隔 tapGapMs */
    private fun autoPlay(iccs: String, rect: BoardRect): Boolean {
        if (!LiveLinkService.isConnected) return false
        val match = Regex("([a-i])([0-9])([a-i])([0-9])").matchEntire(iccs.trim().lowercase()) ?: return false
        val fromFile = Position.FILE_NAMES.indexOf(match.groupValues[1])
        val toFile = Position.FILE_NAMES.indexOf(match.groupValues[3])
        if (fromFile < 0 || toFile < 0) return false
        var fromRank = 9 - match.groupValues[2].toInt()
        var toRank = 9 - match.groupValues[4].toInt()
        var fromCol = fromFile
        var toCol = toFile
        // 屏幕是黑方视角时，所有着法都要 180° 镜像到实际画面
        if (sideToMove == "b" || screenFlipped) {
            fromRank = 9 - fromRank; fromCol = 8 - fromCol
            toRank = 9 - toRank; toCol = 8 - toCol
        }
        val (fx, fy) = proScreen(rect, fromCol, fromRank)
        val (tx, ty) = proScreen(rect, toCol, toRank)
        if (!LiveLinkService.tapAtSync(fx, fy)) return false
        Thread.sleep(tapGapMs.coerceIn(80, 2000).toLong())
        return LiveLinkService.tapAtSync(tx, ty)
    }

    private fun proScreen(rect: BoardRect, file: Int, rank: Int): Pair<Int, Int> {
        val w = ((rect.right - rect.left) / 10).coerceAtLeast(1)
        val h = ((rect.bottom - rect.top) / 11).coerceAtLeast(1)
        val cx = (rect.left + rect.right) / 2
        val x = cx - ((4 - file) * w)
        val y = if (rank <= 4) rect.top + h + rank * h else rect.bottom - h - ((9 - rank) * h)
        return x to y
    }

    private fun publish(
        message: String,
        state: State = State.IDLE,
        fen: String = lastFen,
        board: Position? = lastBoard,
        result: EngineResult = lastResult,
    ) {
        lastMessage = message
        try {
            OverlayService.overlayDisplay?.updateConnect(
                autoOn = autoMoveOn,
                delayMs = tapGapMs,
                sideLabel = if (sideToMove == "w") "红方" else "黑方",
                running = isRunning,
                message = message,
            )
        } catch (_: Throwable) {
        }
        onSnapshot?.invoke(state, message, fen, result)
    }

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun loadPrefs(context: Context) {
        val p = prefs(context)
        val left = p.getInt(KEY_LEFT, Int.MIN_VALUE)
        val top = p.getInt(KEY_TOP, Int.MIN_VALUE)
        val right = p.getInt(KEY_RIGHT, Int.MIN_VALUE)
        val bottom = p.getInt(KEY_BOTTOM, Int.MIN_VALUE)
        // 0.2.100: <=0.2.99 存的 rect 是"交叉点范围"，与 w/10·h/11 外框约定差一格，直接作废重找
        val rectVer = p.getInt(KEY_RECT_VER, 0)
        if (rectVer >= RECT_VER &&
            left != Int.MIN_VALUE && top != Int.MIN_VALUE &&
            right != Int.MIN_VALUE && bottom != Int.MIN_VALUE
        ) {
            boardRect = BoardRect(left, top, right, bottom)
        } else {
            boardRect = null
        }
        sideToMove = p.getString(KEY_SIDE, "w") ?: "w"
        intervalMs = p.getInt(KEY_INTERVAL, 2000)
        autoMoveOn = p.getBoolean(KEY_AUTO, false)
    }

    private fun savePrefs(context: Context) {
        val rect = boardRect
        prefs(context).edit().apply {
            if (rect != null) {
                putInt(KEY_LEFT, rect.left)
                putInt(KEY_TOP, rect.top)
                putInt(KEY_RIGHT, rect.right)
                putInt(KEY_BOTTOM, rect.bottom)
            } else {
                remove(KEY_LEFT)
                remove(KEY_TOP)
                remove(KEY_RIGHT)
                remove(KEY_BOTTOM)
            }
            putInt(KEY_RECT_VER, RECT_VER)
            putString(KEY_SIDE, sideToMove)
            putInt(KEY_INTERVAL, intervalMs)
            putBoolean(KEY_AUTO, autoMoveOn)
            apply()
        }
    }
}
