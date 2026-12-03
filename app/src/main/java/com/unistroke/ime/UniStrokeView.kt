package com.unistroke.ime

import android.os.Build
import android.view.WindowInsets
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Region
import android.graphics.Typeface
import android.os.SystemClock
import android.util.AttributeSet
import android.util.Log
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * ストローク入力エリア。
 *
 * レイアウト
 *   - 最上段: ツールバー（モード表示 / 記号シフト / 文節インジケータ）
 *   - 左端:   縦ボタン列（モードトグル / ◀ / ▶ / 選択 / ?）
 *             英語版ではモードトグルの場所が「単語削除」になる（[english]）
 *   - その右: 変換候補バー（変換中のみ）＋ 手書きゾーン（左 2/3 英字・右 1/3 数字）
 *   - [?] でジェスチャー見本オーバーレイ（テンプレートから直接描画）
 */
class UniStrokeView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    /** 認識結果・UI 操作の通知先。 */
    interface Listener {
        /**
         * 認識されたシンボル（1 文字 or StrokeTemplates のコマンド定数 or TAP / UNRECOGNIZED）。
         * @param stroke 認識に使った生のポイント列（癖の学習に使う）
         * @param zone   書かれたゾーン
         */
        fun onSymbol(symbol: String, stroke: List<Pt>, zone: Zone)

        /** モードトグル（abc ⇄ かな）。日本語版の左上のボタン。 */
        fun onModeToggle()

        /**
         * 単語削除。英語版の左上のボタン（かな入力が無いので、トグルの場所を使う）。
         * 押した時点で 1 回、押し続けるとゆっくり繰り返す。
         */
        fun onDeleteWord() = Unit

        /** カーソル移動。[forward] = true で右。 */
        fun onCursorMove(forward: Boolean)

        /** 全選択。 */
        fun onSelectAll()

        /**
         * 全選択ボタンの長押し。直前に確定した文字列だけを選択する。
         * 直前の確定が残っていなければ実装側で全選択へ落とす。
         */
        fun onSelectLastCommit()

        /** 候補バーの [index] 番目の候補が選ばれた。 */
        fun onCandidateSelected(index: Int)

        /** 候補バー端の 《 / 》（文節送り）。 */
        fun onSegmentStep(forward: Boolean)

        /** [?] の長押し。設定画面を開く。 */
        fun onOpenSettings()

        /**
         * 手書きゾーンの長押し。音声入力を始める。
         *
         * 長押しが成立した時点で書きかけのストロークは捨てられているので、
         * 実装側は「何も書かれなかった」ものとして扱ってよい。
         */
        fun onVoiceStart() = Unit

        /**
         * 音声入力の ✕、または案内表示のタップ。
         *
         * 話し終わりは認識器が自動で判定して確定するので、途中で止める操作は
         * 「やめる（聞き取った内容を捨てる）」だけ。誤タップで話を切らないよう、
         * 録音中のゾーンのタップは何も起こさない。
         */
        fun onVoiceCancel() = Unit

        /**
         * 大画面でパネルをドラッグして置き直した（指を離して位置が確定した）。
         * 次に開いたときも同じ場所へ出せるよう、実装側で覚えておく。
         *
         * @param xRatio 左右位置。0 = 左端 / 1 = 右端
         * @param yRatio 上下位置。0 = いちばん上 / 1 = いちばん下
         */
        fun onPanelMoved(xRatio: Float, yRatio: Float) = Unit

        /**
         * 大画面でつまみをタップして、パネルを畳んだ／戻した。
         * 次にタップするまで（キーボードを閉じても、画面が変わっても）同じ状態で出せるよう、
         * 実装側で覚えておく。
         */
        fun onPanelMinimizedChanged(minimized: Boolean) = Unit

        /**
         * これから書かれる 1 ストロークについて、文脈から期待される文字の集合。
         * かなモードのローマ字文脈（子音 pending -> 母音 など）で使う。
         * 空集合ならバイアスをかけない。認識の直前に毎回問い合わせる。
         */
        fun expectedSymbols(): Set<String> = emptySet()
    }

    var listener: Listener? = null

    /** 現在の入力モード表示（abc / Abc / ABC / かな / カナ）。トグルボタンにも出す。 */
    var modeLabel: String = MODE_LOWER
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    /**
     * 英語版か。IME が設定の言語から与える。
     *
     * 左上のボタンが単語削除になり、パネル上の文言（全選択・音声入力の案内・
     * ジェスチャー見本の見出しなど）が英語になる。ストロークの認識は変わらない。
     */
    var english: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                // 見本の見出しは言語ごとに作り直す
                sampleSections = null
                if (overlayVisible) sampleSections = buildSamples()
                invalidate()
            }
        }

    /** 言語に合わせた文言を選ぶ。 */
    private fun t(ja: String, en: String): String = if (english) en else ja

    /**
     * 描画エリア右上に小さく出す状態インジケータ。
     * シフト（⇧ / ⇧⇧）・記号シフト（• / ＼）・変換中の文節番号をまとめて IME 側が組み立てる。
     */
    var statusLabel: String = ""
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    /**
     * 画面が展開状態（Fold の内側など）か。
     * このときパネルは 1 画面ぶんの幅のまま端へ寄り、つまみで自由に動かせる。
     */
    var expandedScreen: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
                invalidate()
            }
        }

    /**
     * 展開時にパネルを畳み、つまみだけを画面の下に残しているか。
     * つまみのシングルタップで切り替える（ドラッグはこれまでどおり移動）。
     * 全画面の動画や資料を見るあいだ、入力欄を出したままパネルを退かせるため。
     * 畳んでいるあいだはつまみ以外に触れても背後のアプリへ素通しする。
     * 次にタップするまで保つ（IME が設定から与える）。1 画面のときは効かない。
     */
    var panelMinimized: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                // requestLayout で touchableRegion の再計算も確実に走らせる
                requestLayout()
                invalidate()
            }
        }

    /** 左利きレイアウト（ボタン列とゾーンを左右反転）。 */
    var leftHanded: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    /**
     * 展開時のパネル左右位置。0 = 左端 / 1 = 右端（既定は利き手側。IME が設定から与える）。
     * ドラッグで動かすとこの値も変わる。
     */
    var panelXRatio: Float = 1f
        set(value) {
            val v = value.coerceIn(0f, 1f)
            if (field != v) {
                field = v
                invalidate()
            }
        }

    /** 展開時のパネル上下位置。0 = いちばん上 / 1 = いちばん下（既定）。 */
    var panelYRatio: Float = 1f
        set(value) {
            val v = value.coerceIn(0f, 1f)
            if (field != v) {
                field = v
                invalidate()
            }
        }

    private val layout = PanelLayout()

    // -------------------------------------------------------------- 音声入力

    /**
     * 音声入力の表示状態。実体（マイク・認識）は IME 側が握っていて、
     * ビューは「いまどの状態か」を見せることと、止める操作を拾うことだけを担う。
     */
    enum class VoiceState {
        /** 使っていない。 */
        OFF,

        /** 録音中。 */
        LISTENING,

        /** 話し終わって認識結果を待っている。 */
        WORKING,

        /** 案内・エラーの表示（タップで閉じる）。 */
        NOTICE,
    }

    private var voiceState = VoiceState.OFF
    private var voiceMessage = ""
    private var voiceLevel = 0f

    /** バナー右上の ✕。押した場所の判定に使う。 */
    private val voiceCancelRect = RectF()

    /** 押し始めが ✕ の上だったか（ボタンと同じく、押し始めた場所で決める）。 */
    private var voiceCancelHit = false

    /** バナーを出しているあいだは手書きを受け付けない。 */
    private val voiceActive: Boolean get() = voiceState != VoiceState.OFF

    /**
     * 音声入力が使えるか（設定でオン、かつこの入力欄で許される）。IME が与える。
     * false のあいだは長押ししても何も起きず、ゾーンの案内も出さない。
     */
    var voiceAvailable: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    /**
     * 試用期間が終わって未購入のとき、手書きゾーンの背景にプレミアムの案内を出す。IME が与える。
     *
     * 描くだけで、レイアウトもタッチの扱いも変えない（案内の上からそのまま書ける）。
     * 候補バーなどの寸法を動かすとストロークを壊すので、案内は必ず背景の透かしで出す。
     */
    var premiumNotice: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    /**
     * いまのセッションが連続入力か。IME が開始時に与える。
     * バナー下段の案内を「音声終了と言えば終わる」に変えるためだけに使う。
     */
    var voiceContinuous: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    /** 音声入力の表示を切り替える。[VoiceState.OFF] で消える。 */
    fun showVoice(state: VoiceState, message: String) {
        if (voiceState == state && voiceMessage == message) return
        voiceState = state
        voiceMessage = message
        if (state != VoiceState.LISTENING) voiceLevel = 0f
        if (state != VoiceState.OFF) {
            // バナーへ切り替わる瞬間に書きかけが残っていると、
            // 指を離したときにストロークとして流れてしまう
            cancelLongPresses()
            clearStroke()
            // バナーは手書きゾーンを覆う。一覧と重ねない
            closeCandidateList()
        }
        invalidate()
    }

    /** 入力レベル（dB）。バナーのメーターを動かして「拾えている」ことを見せる。 */
    fun setVoiceLevel(rms: Float) {
        if (voiceState != VoiceState.LISTENING) return
        val norm = ((rms - RMS_MIN_DB) / (RMS_MAX_DB - RMS_MIN_DB)).coerceIn(0f, 1f)
        // 跳ねすぎると読み取れないので、前の値へ寄せて均す
        val next = voiceLevel * 0.6f + norm * 0.4f
        if (abs(next - voiceLevel) < 0.02f) return
        voiceLevel = next
        invalidate()
    }

    /** 認識に使うテンプレートセット。 */
    var symbolMode: SymbolMode = SymbolMode.NORMAL
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    // ------------------------------------------------------------ candidates

    private var candidates: List<String> = emptyList()

    /** 候補バーに描く文字（[candidates] と同じ並び）。英語版では定型文の長い文章や改行を詰める。 */
    private var candidateLabels: List<String> = emptyList()

    /**
     * [candidateLabels] の文字幅。候補を差し替えたときに 1 回だけ測る。
     * バーの配置は描画のたび（＝手書き中は毎フレーム）に計算するので、
     * 候補が数十件あってもそこで文字幅を測り直さない。
     */
    private var candidateTextWidths = FloatArray(0)
    private var candidateIndex: Int = 0
    private var candidateScroll = 0f
    private val candidateRects = ArrayList<RectF>()

    /** 文節送り 《 》 を出すか（明示変換モードのみ true）。 */
    private var segmentNav = false

    /**
     * 候補の一覧（▼ で開く）。候補バーに収まりきらない候補を、手書きゾーンの上に
     * 折り返して全部並べる。ビューの高さは変えない（変えると [onSizeChanged] が走り、
     * 浮動時はパネルの位置までずれる）ので、開いているあいだは手書きを受け付けない。
     */
    private var candidateListOpen = false
    private var candidateListScroll = 0f
    private var candidateListHeight = 0f

    /** 一覧の各候補の矩形。x はパネル座標、y は一覧の先頭を 0 とした座標（スクロール前）。 */
    private val candidateListRects = ArrayList<RectF>()

    /** 一覧で押している候補（押下の見た目用）。-1 で無し。 */
    private var candidateListPressed = -1

    /** 候補がバーの幅に収まっていないか（収まっているなら ▼ は出さない）。 */
    private var candidateOverflow = false

    /** 候補バー・一覧を触り始めた位置と、そこからスクロール扱いになるほど動いたか。 */
    private var candidateTouchX = 0f
    private var candidateTouchY = 0f
    private var candidateDragged = false

    val isCandidateListOpen: Boolean get() = candidateListOpen

    /** 速書きデバッグログを logcat へ出すか（設定の隠しフラグ）。 */
    var debugStrokes: Boolean = false

    /**
     * 候補が端末内辞書だけで作られたことを示すチップを、候補バーの右端に出すか。
     * 通信していない（できなかった）ことがひと目で分かるようにするためのもので、
     * 候補の並びや操作には一切影響しない。文節編集モード中は 》 と場所が競合するので
     * 代わりに右上のインジケータへ出す（[statusLabel]）。
     */
    var onDeviceChip: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    /**
     * 候補バーの内容を差し替える。
     * @param selected ハイライトする添字。-1 でハイライトなし（自動候補）。
     * @param withSegmentNav 両端に文節送りボタンを出すか。
     */
    fun setCandidates(items: List<String>, selected: Int, withSegmentNav: Boolean) {
        // 手書きの最中にバーが出たり消えたりするとビューの高さが変わり、
        // onSizeChanged が書きかけのストロークを捨ててしまう（浮動時は座標もずれる）。
        // 連続で書くと前の文字の変換候補が非同期で届くのがちょうど次の筆跡の途中なので、
        // ストロークが終わるまで更新を保留する。
        if (tracking) {
            pendingCandidates = PendingCandidates(items, selected, withSegmentNav)
            return
        }
        pendingCandidates = null
        val wasVisible = candidates.isNotEmpty()
        // 一覧を開いたまま中身が替わったら、押そうとしていた候補が別物になる。
        // 候補が無くなったときは閉じ、替わっただけなら先頭へ戻して見せ直す。
        if (items.isEmpty()) {
            candidateListOpen = false
        } else if (items != candidates) {
            candidateListScroll = 0f
        }
        candidateListPressed = -1
        candidates = items
        // 詰めるのは英語版だけ（日本語の変換候補は長い文でも全部見えないと選べない）
        candidateLabels = if (english) items.map { candidateLabel(it) } else items
        candidateTextWidths =
            FloatArray(candidateLabels.size) { candidateTextPaint.measureText(candidateLabels[it]) }
        candidateIndex = selected
        segmentNav = withSegmentNav
        candidateScroll = 0f
        ensureCandidateVisible()
        // バーの有無で入力ビュー全体の高さと touchableRegion が変わる
        if (wasVisible != items.isNotEmpty()) requestLayout()
        invalidate()
    }

    /** 手書き中に届いた候補バー更新の控え。ストローク確定後に適用する。 */
    private class PendingCandidates(
        val items: List<String>,
        val selected: Int,
        val withSegmentNav: Boolean,
    )

    private var pendingCandidates: PendingCandidates? = null

    private fun flushPendingCandidates() {
        val p = pendingCandidates ?: return
        pendingCandidates = null
        setCandidates(p.items, p.selected, p.withSegmentNav)
    }

    fun setCandidateSelection(index: Int) {
        candidateIndex = index
        ensureCandidateVisible()
        invalidate()
    }

    fun clearCandidates() {
        // setCandidates と同じ理由で、手書き中はバーの消去（= 高さ変更）も保留する
        if (tracking) {
            pendingCandidates = PendingCandidates(emptyList(), 0, false)
            return
        }
        pendingCandidates = null
        if (candidates.isEmpty()) return
        candidates = emptyList()
        candidateIndex = 0
        candidateScroll = 0f
        segmentNav = false
        candidateListOpen = false
        candidateListScroll = 0f
        candidateListPressed = -1
        requestLayout()
        invalidate()
    }

    // ------------------------------------------------------------- 寸法/塗り

    private val density = resources.displayMetrics.density
    private fun dp(value: Float) = value * density

    private val columnWidth = dp(64f)
    private val candidateHeight = dp(42f)
    private val segArrowWidth = dp(30f)

    /** 候補バー右端の ▼（一覧を開く）の幅。親指で押せる幅を取る。 */
    private val candidateToggleWidth = dp(40f)

    /** 一覧の 1 行の高さ。候補バーより少しだけ高くして、行を押し分けやすくする。 */
    private val candidateListRowHeight = dp(44f)
    /**
     * 記号シフト中の最小ストロークサイズ。
     * 「細く下ろして戻す」ような小さい記号があるので低いままにする。
     */
    private val minSymbolStrokeSize = dp(14f)

    /**
     * 英字・数字ゾーン（通常モード）の最小ストロークサイズ。
     *
     * 実機で 17.4dp の偶発接触が o として入力されたため引き上げた。
     * ハーネス実測（雑書き）では、意図した文字の大きさが 40dp 以上なら
     * 20dp で棄却されるものは 0%、30dp でも 3.3% に留まる。
     * 実機ログの意図的な文字は 52〜113dp だったので実害は無い。
     */
    private val minLetterStrokeSize = dp(20f)

    /** いまのモードで採用する最小サイズ。 */
    private val minStrokeSize: Float
        get() = if (symbolMode == SymbolMode.NORMAL) minLetterStrokeSize else minSymbolStrokeSize
    private val tapMaxSize = dp(10f)
    private val moveTolerance = dp(1.2f)
    private val scrollSlop = dp(8f)

    private val recognizers = HashMap<Any, StrokeRecognizer>()

    /** 個人テンプレートの供給元（セット名 -> テンプレート）。IME が差し込む。 */
    var personalTemplates: ((String) -> List<StrokeTemplate>)? = null
        set(value) {
            field = value
            recognizers.clear()
        }

    /** 学習で個人テンプレートが増減したら呼ぶ。認識器を作り直す。 */
    fun refreshPersonalTemplates() {
        recognizers.clear()
        invalidate()
    }

    /**
     * IME にタッチを届けるべき領域を [region] へ書き込む。
     * ここに含まれない部分のタッチは背後のアプリへそのまま抜ける。
     * （[UniStrokeIME.onComputeInsets] から呼ばれる）
     *
     * パネル本体（縦ボタン列＋手書きゾーン）と、候補バー表示中はその矩形を union する。
     * 候補バーはパネルより幅が広い場合があるので、外接矩形ではなく 2 矩形の和で持つ。
     * 浮動時はつまみも足し、パネルの現在位置ぶん下へずらす。
     */
    fun fillTouchableRegion(region: Region) {
        if (width == 0 || height == 0) return
        // 最新のジオメトリで計算する（候補バーの出入り・移動の直後でも取りこぼさない）
        relayout()
        val dy = panelTop
        region.setEmpty()
        if (floating && panelMinimized) {
            // 畳んでいるあいだは、つまみだけがタッチを取る
            if (!gripRect.isEmpty) {
                addTouchRect(
                    region,
                    gripHitRect.left, gripHitRect.top + dy,
                    gripHitRect.right, gripHitRect.bottom + dy,
                )
            }
            return
        }
        addTouchRect(
            region,
            layout.touchPanelLeft, layout.touchPanelTop + dy,
            layout.touchPanelRight, layout.touchPanelBottom + dy,
        )
        if (layout.hasBar) {
            addTouchRect(
                region,
                layout.touchBarLeft, layout.touchBarTop + dy,
                layout.touchBarRight, layout.touchBarBottom + dy,
            )
        }
        if (floating && !gripRect.isEmpty) {
            addTouchRect(
                region,
                gripHitRect.left, gripHitRect.top + dy,
                gripHitRect.right, gripHitRect.bottom + dy,
            )
        }
    }

    private fun addTouchRect(region: Region, left: Float, top: Float, right: Float, bottom: Float) {
        region.op(
            floor(left).toInt(),
            floor(top).toInt(),
            ceil(right).toInt(),
            ceil(bottom).toInt(),
            Region.Op.UNION,
        )
    }

    /** 見本オーバーレイでマークする、個人テンプレートを持つ文字。 */
    var learnedSymbols: Set<String> = emptySet()
        set(value) {
            field = value
            invalidate()
        }

    private fun setNameFor(zone: Zone, mode: SymbolMode): String? = when {
        mode != SymbolMode.NORMAL -> null
        zone == Zone.NUMBER -> PersonalTemplateStore.SET_NUMBER
        else -> PersonalTemplateStore.SET_ALPHA
    }

    fun recognizerFor(zone: Zone, mode: SymbolMode): StrokeRecognizer {
        val key: Any = if (mode == SymbolMode.NORMAL) zone else mode
        return recognizers.getOrPut(key) {
            val setName = setNameFor(zone, mode)
            val personal = if (setName == null) emptyList()
            else personalTemplates?.invoke(setName).orEmpty()
            StrokeRecognizer(StrokeTemplates.templatesFor(zone, mode), personal)
        }
    }

    /**
     * キーボードの配色（[PadTheme]）。下の Paint が初期化時に読むので、それより前に置く。
     * テーマを替えたら IME がビューを作り直す（色をあとから塗り替える仕組みは持たない）。
     */
    private val palette = PadTheme.palette(context)

    /** 見本オーバーレイの地。テーマのステータス帯の色を少しだけ透かす。 */
    private val overlayBg = (palette.status and 0x00FFFFFF) or (246 shl 24)

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = palette.color(R.color.pad_divider)
        strokeWidth = dp(1.2f)
        pathEffect = DashPathEffect(floatArrayOf(dp(6f), dp(7f)), 0f)
    }

    private val solidLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = palette.color(R.color.pad_divider)
        strokeWidth = dp(1f)
    }

    /** 浮動パネルのつまみに引く横線。掴めることが分かればいいので細く。 */
    private val gripPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = palette.color(R.color.pad_divider)
        strokeWidth = dp(1.6f)
        strokeCap = Paint.Cap.ROUND
    }

    /**
     * 畳んだつまみの縁取り。テーマではなく昼／夜で色が決まる（res の grip_edge）。
     * ダークモードでは白、ライトモードでは黒に近い色。
     */
    private val gripBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = palette.color(R.color.grip_edge)
        strokeWidth = dp(2f)
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = palette.color(R.color.pad_ink)
        strokeWidth = dp(5f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val fadePaint = Paint(strokePaint)

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.color(R.color.pad_text)
        textSize = dp(13f)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
    }

    private val buttonPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.color(R.color.pad_text)
        textSize = dp(15f)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    /** ボタンに描く絵（英語版の単語削除）の線。色は描くときに [buttonPaint] へ合わせる。 */
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.7f)
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val iconPath = Path()

    /** 「端末内」チップの文字。候補より一段小さく、目立ちすぎないようにする。 */
    private val chipTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.color(R.color.pad_text)
        textSize = dp(11f)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    }

    private val candidateTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.color(R.color.pad_text)
        textSize = dp(17f)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    }

    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.color(R.color.pad_hint)
        textSize = dp(26f)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    /** 音声入力バナーの見出し（「聞いています…」など）。 */
    private val voiceTitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.color(R.color.pad_text)
        textSize = dp(16f)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    /** バナーの補足行と、ゾーンに出す「長押しで音声入力」の案内。 */
    private val voiceHintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.color(R.color.pad_hint)
        textSize = dp(11f)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    }

    // 見本オーバーレイ用
    private val samplePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = palette.color(R.color.pad_ink)
        strokeWidth = dp(2.4f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val sampleDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = palette.color(R.color.pad_ink)
    }
    /** 見本セルの正解ラベルの基準サイズ。長い名前はここから縮めて収める。 */
    private val sampleLabelTextSize = dp(16f)

    private val sampleLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.color(R.color.pad_text)
        textSize = sampleLabelTextSize
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    }
    private val sampleTitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.color(R.color.pad_hint)
        textSize = dp(12f)
        textAlign = Paint.Align.LEFT
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
    }

    /** ジェスチャー見本の隅に出すビルド印（古い APK が残っていないかの確認用）。 */
    private val buildStampPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = palette.color(R.color.pad_hint)
        textSize = dp(9f)
        textAlign = Paint.Align.RIGHT
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
    }

    private val buildStamp: String = BuildInfo.shortLabel(context)

    // ------------------------------------------------------------------ state

    private val activePath = Path()
    private val fadingPath = Path()
    private val points = ArrayList<Pt>(256)
    private val samplePath = Path()

    private var tracking = false
    private var zone = Zone.ALPHA
    private var downTime = 0L
    private var downX = 0f
    private var downY = 0f

    private enum class UiTarget {
        NONE, BTN_MODE, BTN_LEFT, BTN_RIGHT, BTN_SELECT, BTN_HELP,
        CANDIDATES, SEG_PREV, SEG_NEXT, OVERLAY, DRAG, VOICE,

        /** 候補バー右端の ▼ / ▲（候補の一覧を開閉する）。 */
        CAND_TOGGLE,

        /** 開いている候補の一覧（縦スクロールと、タップでの選択）。 */
        CAND_LIST,

        /** 畳んだパネルのつまみ（タップで戻す。動かせない）。 */
        GRIP,
    }

    private var uiTarget = UiTarget.NONE
    private var pressed: UiTarget = UiTarget.NONE

    private var strokeAlpha = 1f

    /** 縦ボタン列。上から モードトグル / ◀ / ▶ / 選択 / ? */
    private val buttonRects = Array(BUTTON_COUNT) { RectF() }

    /** [?] 長押しで設定画面。押している間に発火したら通常タップは無効化する。 */
    private var helpLongPressFired = false

    /** 全選択ボタンの長押しが発火したか（発火したら離しても全選択しない）。 */
    private var selectLongPressFired = false

    private val helpLongPressRunnable = Runnable {
        helpLongPressFired = true
        setPressedTarget(UiTarget.NONE)
        listener?.onOpenSettings()
    }

    private val selectLongPressRunnable = Runnable {
        selectLongPressFired = true
        setPressedTarget(UiTarget.NONE)
        listener?.onSelectLastCommit()
    }

    /**
     * 手書きゾーンの長押しで音声入力を始める。
     *
     * 発火した時点で書きかけのストロークは捨てる（[clearStroke] が [tracking] を落とすので、
     * 指を離しても認識は走らない）。判定は [VOICE_LONG_PRESS_MS] ＞ [TAP_MAX_MS] なので、
     * 「タップ = Punctuation Shift」を取りこぼすことはない。
     */
    private val voiceLongPressRunnable = Runnable {
        clearStroke()
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        listener?.onVoiceStart()
    }

    private val repeatRunnable = object : Runnable {
        override fun run() {
            when (pressed) {
                UiTarget.BTN_LEFT -> listener?.onCursorMove(false)
                UiTarget.BTN_RIGHT -> listener?.onCursorMove(true)
                // 単語削除は 1 回で大きく消えるので、カーソルよりずっとゆっくり繰り返す
                UiTarget.BTN_MODE -> if (english) {
                    listener?.onDeleteWord()
                    postDelayed(this, WORD_REPEAT_INTERVAL_MS)
                    return
                } else {
                    return
                }
                else -> return
            }
            postDelayed(this, REPEAT_INTERVAL_MS)
        }
    }

    private val strokeFade = ValueAnimator.ofFloat(1f, 0f).apply {
        duration = STROKE_FADE_MS
        addUpdateListener {
            strokeAlpha = it.animatedValue as Float
            invalidate()
        }
    }

    // ------------------------------------------------------------- ジオメトリ

    /**
     * 候補バーは描画エリアの「外」・上側に積む独立したバー。
     * 出現時は IME 全体の高さが上に伸びるだけで、
     * 描画ゾーンと縦ボタン列の高さ・レイアウトは常に一定に保たれる。
     */
    private val candidateBarVisible: Boolean get() = candidates.isNotEmpty()
    private val candidateTop: Float get() = 0f
    private val candidateBottom: Float get() = candidateHeight

    private val contentTop: Float get() = if (candidateBarVisible) candidateHeight else 0f

    private val zoneTop: Float get() = contentTop + dp(4f)

    private val barInset: Float get() = if (segmentNav) segArrowWidth else dp(4f)

    // -------------------------------------------------------------- 浮動パネル

    /**
     * つまみでパネルを動かせる状態か。展開レイアウトのときだけ。
     *
     * 1 画面のスマホでは IME は従来どおり画面下へドッキングし、
     * ビューの高さもパネルの高さのまま（＝この機能は一切効かない）。
     */
    private val floating: Boolean get() = expandedScreen

    /** つまみの高さ。パネルの外側（上）に出るので書き込みエリアは削らない。 */
    private val gripHeight: Float get() = if (floating) dp(GRIP_H_DP) else 0f

    /** パネル本体（候補バー込み）の高さ。浮動時はビューの高さと一致しない。 */
    private val panelHeight: Float
        get() = bodyHeight + if (candidateBarVisible) candidateHeight else 0f

    /**
     * 候補バーを除いたパネル本体の高さ。
     *
     * ドッキング時は、下端の帯を [navInset] から [bottomReserve] へ広げたぶんだけ詰める。
     * ビュー全体の高さ（= パネル上端の画面上の位置）は変えずに、下だけを明け渡す。
     * 浮動時はパネルを詰めない（下端の帯はパネルが重なったときに隠す。[syncImeNavBar]）。
     */
    private val bodyHeight: Float
        get() {
            val full = dp(HEIGHT_DP)
            if (floating) return full
            return max(min(full, dp(MIN_HEIGHT_DP)), full - (bottomReserve - navInset))
        }

    /**
     * パネル上端が動ける範囲（0 のときは動かせない）。浮動時だけ意味を持つ。
     * 下端の帯は避けず、画面の下端まで下ろせる。
     */
    private val panelYRange: Float
        get() = max(0f, height - panelHeight - gripHeight)

    /**
     * 画面下端のナビゲーションバー（ジェスチャーバー、IME 切替ボタンの帯）の高さ。
     *
     * Android 15 以降は IME のウィンドウも画面の下端まで広がり、システムは余白を
     * 取ってくれない。何もしないとパネル最下段のボタンがバーと重なって押せなくなる。
     * そこで、ドッキング時はビューをこのぶんだけ下へ伸ばしてパネルをバーの上に載せる。
     * 浮動時はパネルを動かせるので避けない。**パネルの中の座標は一切変わらない**
     * （パネル上端が原点のまま）ので、ストロークの扱いには影響しない。
     */
    private var navInset = 0

    /**
     * パネルの下に空けておく帯の高さ。[navInset] 以上。
     *
     * ジェスチャーナビゲーションでは、ナビゲーションバーの余白（24dp）より上まで
     * システムの当たり判定が伸びている。IME の窓の下端に載る「キーボードを閉じる」
     * 「IME 切替」ボタンの帯（48dp）がそれで、captionBar のインセットとして届く。
     * [navInset] だけを避けていると、最下段の「?」の下半分がこの帯に食われて
     * 押すとキーボードが閉じてしまう。帯の高さまるごとをパネルの外へ出す。
     */
    private var bottomReserve = 0

    /**
     * 下端の帯の高さを、帯を隠しているときも含めて覚えておく値。
     * 浮動時に「パネルが帯にかかっているか」を判定するのに使う。
     * 見えている高さで判定すると、帯を隠した途端に判定が変わって出し入れを繰り返す。
     */
    private var bottomStrip = 0

    override fun onApplyWindowInsets(insets: WindowInsets): WindowInsets {
        val nav: Int
        val reserve: Int
        val strip: Int
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bars = WindowInsets.Type.systemBars() or WindowInsets.Type.tappableElement()
            nav = insets.getInsets(WindowInsets.Type.navigationBars()).bottom
            reserve = insets.getInsets(bars).bottom
            strip = insets.getInsetsIgnoringVisibility(bars).bottom
        } else {
            @Suppress("DEPRECATION")
            nav = insets.systemWindowInsetBottom
            reserve = nav
            strip = nav
        }
        val newReserve = max(nav, reserve)
        bottomStrip = max(newReserve, strip)
        if (nav != navInset || newReserve != bottomReserve) {
            navInset = nav
            bottomReserve = newReserve
            requestLayout()
            invalidate()
        }
        return super.onApplyWindowInsets(insets)
    }

    /**
     * 下端のシステムの帯（「キーボードを閉じる」「IME 切替」ボタン）を隠しているか。
     * null = まだ一度も指示していない（ウィンドウに付いた直後は必ず指示し直す）。
     */
    private var imeNavBarHidden: Boolean? = null

    /**
     * 浮動時、パネルが下端の帯にかかっているあいだだけ帯を隠す。
     *
     * 帯のボタンはパネルより手前に描かれてタッチも取るので、重ねたままだと
     * パネル最下段の一部が書けない・押すとキーボードが閉じる。パネルを上へ動かせば
     * 帯は戻る。ドッキング時は常に出す（パネルは帯の上に載るので重ならない）。
     *
     * 帯は IME の窓が出している captionBar で、IME 自身が隠せる。
     * 隠せない古い版では何も起きないだけ。ドラッグ中は切り替えず、置いた位置で決める。
     */
    private fun syncImeNavBar() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (dragging || !isAttachedToWindow) return
        // 畳んだつまみは下端（またはホームバーのすぐ上）に置くので、帯とは必ず重なる
        val bottom = if (panelMinimized) panelTop else panelTop + panelHeight
        val hide = floating && bottomStrip > 0 && bottom > height - bottomStrip + 0.5f
        if (hide == imeNavBarHidden) return
        imeNavBarHidden = hide
        // 描画の途中でウィンドウの状態を変えないよう、次のループで指示する
        post {
            val controller = windowInsetsController ?: return@post
            if (hide) controller.hide(WindowInsets.Type.captionBar())
            else controller.show(WindowInsets.Type.captionBar())
        }
    }

    /** 浮動時のパネル幅。1 画面のスマホと同じ書き心地になる幅で頭打ちにする。 */
    private val panelWidth: Float
        get() = if (floating) min(width.toFloat(), dp(PANEL_MAX_WIDTH_DP)) else width.toFloat()

    /**
     * ビュー座標でのパネル上端。描画とタッチ判定はここを原点にした
     * 「パネル座標」で行うので、パネルが動いても中の計算は一切変わらない。
     */
    private val panelTop: Float
        get() = when {
            !floating -> 0f
            dragging -> dragTop
            // つまみ（パネル上辺の外側）が、画面の下端に張り付く位置
            panelMinimized -> height - minimizedLift
            else -> gripHeight + panelYRange * panelYRatio
        }

    /** パネル左端。ドラッグ中は指に追従する。null = 展開していない（全幅）。 */
    private val panelLeftPx: Float?
        get() = when {
            !floating -> null
            dragging -> dragLeft
            else -> panelXRange * panelXRatio
        }

    /**
     * 畳んだつまみを下端から持ち上げる量。
     *
     * 画面下端の中央にはシステムのホームバー（白い横線。大画面では約 220dp）があり、
     * IME より手前のウィンドウに描かれるので、IME 側からは隠せない。つまみが中央付近に
     * あると重なって見えにくいので、そのときだけナビゲーションバーの高さぶん持ち上げ、
     * ホームバーのすぐ上に置く。左右に寄せているときは下端に張り付けたまま。
     */
    private val minimizedLift: Float
        get() {
            val left = panelLeftPx ?: return 0f
            val w = min(dp(GRIP_W_DP), panelWidth)
            val cx = left + panelWidth / 2f
            val half = dp(HOME_BAR_HALF_DP)
            val overlaps = cx + w / 2f > width / 2f - half && cx - w / 2f < width / 2f + half
            return if (overlaps) navInset.toFloat() else 0f
        }

    /** パネル左端が動ける範囲（0 のときは動かせない）。 */
    private val panelXRange: Float
        get() = max(0f, width - panelWidth)

    /**
     * つまみを掴んだ指が、まだ動いていない（このまま離せばタップ扱い）。
     * タップならパネルを畳む／戻す。少しでも動かせば移動になる。
     */
    private var gripTap = false
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    /** ドラッグ中（指で移動中、または離した後の吸い付きアニメ中）。 */
    private var dragging = false
    private var dragLeft = 0f
    private var dragTop = 0f
    private var dragStartX = 0f
    private var dragStartY = 0f
    private var dragBaseLeft = 0f
    private var dragBaseTop = 0f

    /** つまみの矩形（パネル座標。上端 0 の外側に出るので y は負）。 */
    private val gripRect = RectF()

    /**
     * つまみの当たり判定。見た目（[gripRect]）より左右と上へ広げて、
     * 細いバーでもタップ・ドラッグしやすくする。下はパネル（候補バーやボタン列）
     * なので広げない。畳んでいるときは下が画面の端なので、もともと広げる余地が無い。
     */
    private val gripHitRect = RectF()

    /** 指を離した後、端へ吸い付くまでのアニメ。 */
    private var moveAnim: ValueAnimator? = null

    private fun relayout() {
        layout.update(
            viewWidth = width.toFloat(),
            panelHeight = panelHeight,
            candidateHeight = candidateHeight,
            candidateVisible = candidateBarVisible,
            columnWidth = columnWidth,
            panelMaxWidth = dp(PANEL_MAX_WIDTH_DP),
            expanded = expandedScreen,
            leftHanded = leftHanded,
            floatLeft = panelLeftPx,
        )
        layoutGrip()
        syncImeNavBar()
    }

    /** つまみはパネル上辺の中央、パネルの外側に置く。 */
    private fun layoutGrip() {
        if (!floating) {
            gripRect.setEmpty()
            gripHitRect.setEmpty()
            return
        }
        val w = min(dp(GRIP_W_DP), layout.panelRight - layout.panelLeft)
        val cx = (layout.panelLeft + layout.panelRight) / 2f
        gripRect.set(cx - w / 2f, -gripHeight, cx + w / 2f, 0f)
        gripHitRect.set(
            gripRect.left - dp(GRIP_HIT_SIDE_DP),
            gripRect.top - dp(GRIP_HIT_TOP_DP),
            gripRect.right + dp(GRIP_HIT_SIDE_DP),
            gripRect.bottom,
        )
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        // 入力窓の高さは固定。候補バーが出たぶんだけ上へ伸ばす。
        val panelH = panelHeight
        // 浮動時だけはビュー（= IME ウィンドウ）を画面いっぱいに広げ、
        // その中でパネルを動かす。パネル以外は透明でタッチも通すので、
        // 見た目・操作感は「背後のアプリの上に小さなパネルが浮いている」まま。
        val h = if (floating) {
            max(panelH + gripHeight, availableHeight(heightMeasureSpec))
        } else {
            // システムの帯のぶんだけ下へ伸ばす（パネルは帯の上に載る）
            panelH + bottomReserve
        }
        setMeasuredDimension(width, h.toInt())
    }

    /** 浮動時に使ってよいビュー高さ。親が上限を言ってこない場合は画面の高さ。 */
    private fun availableHeight(spec: Int): Float {
        val size = MeasureSpec.getSize(spec).toFloat()
        val screen = resources.displayMetrics.heightPixels.toFloat()
        return when (MeasureSpec.getMode(spec)) {
            MeasureSpec.EXACTLY -> size
            MeasureSpec.AT_MOST -> if (size > 0f) min(size, screen) else screen
            else -> screen
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        relayout()
        layoutButtons()
        clearStroke()
    }

    private fun layoutButtons() {
        val pad = dp(2.5f)
        for (i in 0 until BUTTON_COUNT) {
            buttonRects[i].set(
                layout.columnLeft + pad,
                layout.buttonTop(i, BUTTON_COUNT) + pad,
                layout.columnRight - pad,
                layout.buttonBottom(i, BUTTON_COUNT) - pad,
            )
        }
    }

    // ------------------------------------------------------------------ draw

    override fun onDraw(canvas: Canvas) {
        relayout()
        layoutButtons()

        // ドッキング時、パネルの下（システムの帯）はパネルと同じ色で埋めておく
        if (!floating && bottomReserve > 0) {
            fillPaint.color = palette.color(R.color.pad_bezel)
            canvas.drawRect(0f, panelHeight, width.toFloat(), height.toFloat(), fillPaint)
        }

        // 以降はパネル座標（パネル上端 = 0）で描く。浮動していてもいなくても同じ絵。
        val save = canvas.save()
        canvas.translate(0f, panelTop)
        if (floating && panelMinimized) {
            // 畳んでいるあいだは、つまみだけを画面の下に残す
            drawGrip(canvas)
        } else {
            drawPanel(canvas, width.toFloat(), panelHeight)
        }
        canvas.restoreToCount(save)
    }

    private fun drawPanel(canvas: Canvas, w: Float, h: Float) {
        // 展開時はパネル以外を塗らない。背後のアプリがそのまま透けて見える。
        fillPaint.color = palette.color(R.color.pad_bezel)
        if (layout.hasInactiveArea) {
            canvas.drawRect(layout.panelLeft, contentTop, layout.panelRight, h, fillPaint)
            if (candidateBarVisible) {
                canvas.drawRect(layout.barLeft, 0f, layout.barRight, contentTop, fillPaint)
            }
        } else {
            canvas.drawRect(0f, 0f, w, h, fillPaint)
        }

        // つまみは見本オーバーレイ中も出す（位置を直せなくなると困る）
        drawGrip(canvas)

        drawButtonColumn(canvas, h)

        if (overlayVisible) {
            drawOverlay(canvas, w, h)
            return
        }

        if (candidateBarVisible) drawCandidateBar(canvas, w)

        // 候補の一覧は手書きゾーンをまるごと覆う（開いているあいだは書けない）
        if (candidateListOpen) {
            drawCandidateList(canvas, h)
            return
        }

        val top = zoneTop
        val bottom = h - dp(4f)
        val zoneH = bottom - top

        fillPaint.color = palette.color(R.color.pad_zone_alpha)
        canvas.drawRect(layout.alphaLeft, top, layout.alphaRight, bottom, fillPaint)
        fillPaint.color = palette.color(R.color.pad_zone_number)
        canvas.drawRect(layout.numberLeft, top, layout.numberRight, bottom, fillPaint)

        val dx = layout.dividerX
        canvas.drawLine(dx, top + dp(8f), dx, bottom - dp(8f), dividerPaint)

        // 透かし文字はゾーンの高さに追従させる
        hintPaint.textSize = min(dp(34f), zoneH * 0.20f)

        val hintY = (top + bottom) / 2f - (hintPaint.descent() + hintPaint.ascent()) / 2f
        canvas.drawText(zoneHint(), (layout.alphaLeft + layout.alphaRight) / 2f, hintY, hintPaint)
        canvas.drawText("123", (layout.numberLeft + layout.numberRight) / 2f, hintY, hintPaint)

        // 長押しで音声入力できることは、透かし文字の下に小さく出しておく
        // （隠しジェスチャーにすると誰も気付かない）。使えないときは出さない。
        if (voiceAvailable && !voiceActive) {
            voiceHintPaint.textSize = min(dp(11f), zoneH * 0.07f)
            canvas.drawText(
                t(VOICE_ZONE_HINT, VOICE_ZONE_HINT_EN),
                (layout.alphaLeft + layout.alphaRight) / 2f,
                hintY + hintPaint.textSize * 0.85f,
                voiceHintPaint,
            )
        }

        // 試用が終わって未購入のあいだは、同じ場所にプレミアムの案内を出す
        // （このとき音声入力は閉じているので、上の案内とは重ならない）。
        if (premiumNotice && !voiceActive) {
            val centerX = (layout.alphaLeft + layout.alphaRight) / 2f
            val maxW = (layout.alphaRight - layout.alphaLeft) * 0.94f
            var size = min(dp(11f), zoneH * 0.07f)
            voiceHintPaint.textSize = size
            val lines = if (english) PREMIUM_NOTICE_LINES_EN else PREMIUM_NOTICE_LINES
            // 狭い端末でもゾーンからはみ出さないように、長い方の行に合わせて縮める
            val widest = lines.maxOf { voiceHintPaint.measureText(it) }
            if (widest > maxW) {
                size *= maxW / widest
                voiceHintPaint.textSize = size
            }
            var y = hintY + hintPaint.textSize * 0.85f
            for (line in lines) {
                canvas.drawText(line, centerX, y, voiceHintPaint)
                y += size * 1.45f
            }
        }

        if (voiceActive) {
            // 音声入力中の表示は手書きゾーンを覆う。録音中も句読点などを書けるので、
            // 記号シフトの状態（•）と軌跡はその上に描く。状態は ✕ の左隣へ寄せる。
            drawVoiceBanner(canvas, top, bottom)
            if (!voiceCancelRect.isEmpty) {
                drawStatusIndicator(canvas, voiceCancelRect.left, top + dp(13f))
            }
        } else {
            drawStatusIndicator(canvas, layout.zoneRight, top)
        }

        if (!fadingPath.isEmpty && strokeAlpha > 0f) {
            fadePaint.alpha = (strokeAlpha * 255f).toInt()
            canvas.drawPath(fadingPath, fadePaint)
        }
        if (!activePath.isEmpty) {
            canvas.drawPath(activePath, strokePaint)
        }
    }

    /**
     * 音声入力のバナー。手書きゾーンを覆い、いま何をしているかを出す。
     *
     * 録音中は枠を光らせて音量メーターを振らせる。「マイクが開きっぱなしなのか
     * 分からない」状態を作らないための表示なので、状態ごとに必ず見た目を変える。
     */
    private fun drawVoiceBanner(canvas: Canvas, zoneTopY: Float, zoneBottomY: Float) {
        val rect = RectF(
            layout.zoneLeft + dp(10f), zoneTopY + dp(10f),
            layout.zoneRight - dp(10f), zoneBottomY - dp(10f),
        )
        val radius = dp(12f)
        fillPaint.color = palette.color(R.color.pad_status)
        canvas.drawRoundRect(rect, radius, radius, fillPaint)
        solidLinePaint.color = palette.color(
            if (voiceState == VoiceState.LISTENING) R.color.pad_ink else R.color.pad_divider,
        )
        canvas.drawRoundRect(rect, radius, radius, solidLinePaint)
        // 他の線と共用の Paint なので色を戻しておく
        solidLinePaint.color = palette.color(R.color.pad_divider)

        val stopping = voiceState == VoiceState.LISTENING || voiceState == VoiceState.WORKING
        if (stopping) {
            val size = dp(30f)
            val pad = dp(7f)
            voiceCancelRect.set(
                rect.right - pad - size, rect.top + pad,
                rect.right - pad, rect.top + pad + size,
            )
            fillPaint.color = palette.color(R.color.pad_zone_alpha)
            canvas.drawRoundRect(voiceCancelRect, dp(6f), dp(6f), fillPaint)
            labelPaint.textSize = dp(15f)
            canvas.drawText(
                LABEL_VOICE_CANCEL,
                voiceCancelRect.centerX(),
                voiceCancelRect.centerY() - (labelPaint.descent() + labelPaint.ascent()) / 2f,
                labelPaint,
            )
        } else {
            voiceCancelRect.setEmpty()
        }

        voiceTitlePaint.textSize = if (voiceState == VoiceState.NOTICE) dp(13f) else dp(16f)
        val lines = wrapText(voiceMessage, voiceTitlePaint, rect.width() - dp(72f), MAX_VOICE_LINES)
        val lineH = voiceTitlePaint.descent() - voiceTitlePaint.ascent()
        val meterH = if (voiceState == VoiceState.LISTENING) dp(20f) else 0f
        val footer = when {
            voiceState == VoiceState.NOTICE -> t(VOICE_FOOTER_NOTICE, VOICE_FOOTER_NOTICE_EN)
            voiceState == VoiceState.WORKING -> t(VOICE_FOOTER_WORKING, VOICE_FOOTER_WORKING_EN)
            voiceContinuous -> t(VOICE_FOOTER_CONTINUOUS, VOICE_FOOTER_CONTINUOUS_EN)
            else -> t(VOICE_FOOTER_LISTENING, VOICE_FOOTER_LISTENING_EN)
        }
        // 録音中は手書きできるものを 2 行目に案内する（隠し機能にしない）
        val footer2 = if (stopping) t(VOICE_FOOTER_WRITE, VOICE_FOOTER_WRITE_EN) else ""
        voiceHintPaint.textSize = dp(11f)
        val footerLineH = voiceHintPaint.descent() - voiceHintPaint.ascent()
        val footerH = if (footer2.isEmpty()) footerLineH else footerLineH * 2f
        val gap = dp(10f)

        var y = rect.centerY() - (lines.size * lineH + meterH + gap + footerH) / 2f
        for (line in lines) {
            canvas.drawText(line, rect.centerX(), y - voiceTitlePaint.ascent(), voiceTitlePaint)
            y += lineH
        }
        if (meterH > 0f) {
            drawVoiceMeter(canvas, rect.centerX(), y + meterH / 2f, rect.width() - dp(48f))
            y += meterH
        }
        y += gap
        canvas.drawText(footer, rect.centerX(), y - voiceHintPaint.ascent(), voiceHintPaint)
        if (footer2.isNotEmpty()) {
            y += footerLineH
            canvas.drawText(footer2, rect.centerX(), y - voiceHintPaint.ascent(), voiceHintPaint)
        }
    }

    /** 音量メーター。拾えていることが分かればいいので、細い横棒 1 本で出す。 */
    private fun drawVoiceMeter(canvas: Canvas, cx: Float, cy: Float, maxWidth: Float) {
        val w = min(dp(170f), maxWidth)
        val h = dp(6f)
        val track = RectF(cx - w / 2f, cy - h / 2f, cx + w / 2f, cy + h / 2f)
        fillPaint.color = palette.color(R.color.pad_zone_alpha)
        canvas.drawRoundRect(track, h / 2f, h / 2f, fillPaint)
        val lit = w * voiceLevel.coerceIn(0f, 1f)
        if (lit > h) {
            fillPaint.color = palette.color(R.color.pad_ink)
            canvas.drawRoundRect(
                RectF(track.left, track.top, track.left + lit, track.bottom),
                h / 2f, h / 2f, fillPaint,
            )
        }
    }

    /**
     * 日本語には単語の区切りが無いので、文字単位で折り返す。
     * 空白のある文（英語）は、行に収まる最後の空白まで戻って単語の途中で切らない。
     * [maxLines] に収まらない分は末尾を「…」に畳む。
     */
    private fun wrapText(text: String, paint: Paint, maxWidth: Float, maxLines: Int): List<String> {
        if (text.isEmpty() || maxWidth <= 0f) return emptyList()
        val lines = ArrayList<String>(maxLines)
        var start = 0
        while (start < text.length && lines.size < maxLines) {
            var count = paint.breakText(text, start, text.length, true, maxWidth, null)
                .coerceAtLeast(1)
            if (start + count < text.length) {
                val space = text.lastIndexOf(' ', start + count)
                if (space > start) count = space - start + 1
            }
            lines += text.substring(start, start + count).trimEnd()
            start += count
        }
        if (start < text.length) {
            lines[lines.size - 1] = lines.last().dropLast(1) + "…"
        }
        return lines
    }

    /**
     * 浮動パネルのつまみ。ここをドラッグするとパネルごと動かせる。
     * パネルの上辺から生えたタブに見えるよう、下側の角だけ角丸を潰す。
     */
    private fun drawGrip(canvas: Canvas) {
        if (!floating || gripRect.isEmpty) return
        val r = dp(9f)
        if (panelMinimized) {
            drawMinimizedGrip(canvas, r)
            return
        }
        fillPaint.color = palette.color(R.color.pad_status)
        canvas.drawRoundRect(gripRect, r, r, fillPaint)
        canvas.drawRect(gripRect.left, gripRect.bottom - r, gripRect.right, gripRect.bottom, fillPaint)

        gripPaint.color = palette.color(if (dragging) R.color.pad_ink else R.color.pad_divider)
        val half = gripRect.width() * 0.16f
        val cx = gripRect.centerX()
        val cy = gripRect.centerY()
        for (i in -1..1) {
            val y = cy + i * dp(4.5f)
            canvas.drawLine(cx - half, y, cx + half, y, gripPaint)
        }
    }

    /**
     * 畳んだときのつまみ。パネルから離れて、背後のアプリの上に 1 本だけ浮く。
     * パネル上辺のつまみと同じ暗い色だと、暗い背景（ダークモードや全画面の動画）に
     * 溶けて見失う。地はパネルの書き込み面の色（ダークモードの既定なら青）にして、
     * 縁取りで輪郭を出す（ダークモードは白、ライトモードは黒に近い色）。
     * 白一色にしないのは、画面下端にあるシステムのホームバー（白い横線）と紛れないため。
     * 四隅とも丸い 1 本のバーとして描く。
     */
    private fun drawMinimizedGrip(canvas: Canvas, r: Float) {
        fillPaint.color = palette.color(R.color.pad_zone_alpha)
        canvas.drawRoundRect(gripRect, r, r, fillPaint)
        val inset = gripBorderPaint.strokeWidth / 2f
        canvas.drawRoundRect(
            gripRect.left + inset, gripRect.top + inset,
            gripRect.right - inset, gripRect.bottom - inset,
            r - inset, r - inset, gripBorderPaint,
        )
        gripPaint.color = palette.color(R.color.pad_text)
        val half = gripRect.width() * 0.16f
        val cx = gripRect.centerX()
        val cy = gripRect.centerY()
        for (i in -1..1) {
            val y = cy + i * dp(4.5f)
            canvas.drawLine(cx - half, y, cx + half, y, gripPaint)
        }
    }

    private fun zoneHint(): String = when (symbolMode) {
        SymbolMode.PUNCTUATION -> "•?!"
        SymbolMode.EXTENDED -> "€°×"
        SymbolMode.NORMAL -> when (modeLabel) {
            MODE_HIRAGANA -> "かな"
            MODE_KATAKANA -> "カナ"
            // CapsLock 中だけは透かしも大文字にする（英語版は左上にモード表示が無いため）
            MODE_CAPS -> "ABC"
            else -> "abc"
        }
    }

    /** 描画エリア右上の状態インジケータ（⇧ / • / ＼ / 文節番号）。 */
    private fun drawStatusIndicator(canvas: Canvas, rightEdge: Float, zoneTopY: Float) {
        if (statusLabel.isEmpty()) return
        labelPaint.textSize = dp(13f)
        val tw = labelPaint.measureText(statusLabel)
        val padH = dp(7f)
        val padV = dp(3f)
        val h = labelPaint.descent() - labelPaint.ascent() + padV * 2
        val right = rightEdge - dp(8f)
        val topY = zoneTopY + dp(5f)
        val chip = RectF(right - tw - padH * 2, topY, right, topY + h)
        fillPaint.color = palette.color(R.color.pad_status)
        canvas.drawRoundRect(chip, dp(4f), dp(4f), fillPaint)
        labelPaint.textAlign = Paint.Align.CENTER
        canvas.drawText(
            statusLabel,
            chip.centerX(),
            chip.centerY() - (labelPaint.descent() + labelPaint.ascent()) / 2f,
            labelPaint,
        )
    }

    private fun buttonLabel(i: Int): String = when (i) {
        0 -> modeLabel
        1 -> LABEL_LEFT
        2 -> LABEL_RIGHT
        3 -> t(LABEL_SELECT, LABEL_SELECT_EN)
        else -> LABEL_HELP
    }

    private fun buttonTarget(i: Int): UiTarget = when (i) {
        0 -> UiTarget.BTN_MODE
        1 -> UiTarget.BTN_LEFT
        2 -> UiTarget.BTN_RIGHT
        3 -> UiTarget.BTN_SELECT
        else -> UiTarget.BTN_HELP
    }

    private fun drawButtonColumn(canvas: Canvas, h: Float) {
        fillPaint.color = palette.color(R.color.pad_status)
        canvas.drawRect(layout.columnLeft, contentTop, layout.columnRight, h, fillPaint)

        for (i in 0 until BUTTON_COUNT) {
            val r = buttonRects[i]
            val target = buttonTarget(i)
            // ? ボタンはオーバーレイ表示中もアクティブ表示にする
            val active = pressed == target || (i == BUTTON_COUNT - 1 && overlayVisible)
            fillPaint.color = palette.color(
                if (active) R.color.pad_divider else R.color.pad_zone_alpha,
            )
            canvas.drawRoundRect(r, dp(6f), dp(6f), fillPaint)

            // 英語版の左上は単語削除。文字ではなく絵で描く（drawWordDelete）
            if (i == 0 && english) {
                drawWordDelete(canvas, r)
                continue
            }

            val text = buttonLabel(i)
            // 64dp 幅に収まるよう、長いラベル（全選択）だけ少し小さくする
            buttonPaint.textSize = if (text.length >= 3) dp(14f) else dp(17f)
            val baseline = r.centerY() - (buttonPaint.descent() + buttonPaint.ascent()) / 2f
            canvas.drawText(text, r.centerX(), baseline, buttonPaint)
        }

        val edge = if (leftHanded) layout.columnLeft else layout.columnRight
        canvas.drawLine(edge, contentTop, edge, h, solidLinePaint)
    }

    /**
     * 単語削除ボタンの絵。左向きの削除キー（⌫ の形）と、その下に小さく「word」。
     *
     * ⌫ の文字は端末のフォントによっては出ないので、形を自前で描く。
     */
    private fun drawWordDelete(canvas: Canvas, r: RectF) {
        val h = min(r.height() * 0.34f, dp(15f))
        val w = h * 1.7f
        val cx = r.centerX()
        val cy = r.centerY() - dp(6f)
        val left = cx - w / 2f
        val right = cx + w / 2f
        val notch = h * 0.55f
        iconPath.reset()
        iconPath.moveTo(left, cy)
        iconPath.lineTo(left + notch, cy - h / 2f)
        iconPath.lineTo(right, cy - h / 2f)
        iconPath.lineTo(right, cy + h / 2f)
        iconPath.lineTo(left + notch, cy + h / 2f)
        iconPath.close()
        iconPaint.color = buttonPaint.color
        canvas.drawPath(iconPath, iconPaint)
        // 中の ×
        val xr = h * 0.2f
        val xc = left + notch + (right - left - notch) / 2f - h * 0.05f
        canvas.drawLine(xc - xr, cy - xr, xc + xr, cy + xr, iconPaint)
        canvas.drawLine(xc - xr, cy + xr, xc + xr, cy - xr, iconPaint)

        buttonPaint.textSize = dp(11f)
        canvas.drawText(
            LABEL_WORD_DELETE,
            cx,
            cy + h / 2f + dp(5f) - buttonPaint.ascent(),
            buttonPaint,
        )
    }

    private fun drawCandidateBar(canvas: Canvas, w: Float) {
        val top = candidateTop
        val bottom = candidateBottom
        fillPaint.color = palette.color(R.color.pad_zone_number)
        canvas.drawRect(layout.barLeft, top, layout.barRight, bottom, fillPaint)

        layoutCandidates(w)

        val baseline = (top + bottom) / 2f -
            (candidateTextPaint.descent() + candidateTextPaint.ascent()) / 2f

        val left = layout.barLeft + barInset
        val right = candidatesRight()
        canvas.save()
        canvas.clipRect(left, top, right, bottom)
        for (i in candidateRects.indices) {
            val r = candidateRects[i]
            if (r.right < left || r.left > right) continue
            if (i == candidateIndex) {
                fillPaint.color = palette.color(R.color.pad_zone_alpha)
                canvas.drawRoundRect(
                    RectF(r.left + dp(2f), top + dp(4f), r.right - dp(2f), bottom - dp(4f)),
                    dp(5f), dp(5f), fillPaint,
                )
            }
            canvas.drawText(candidateLabels[i], r.centerX(), baseline, candidateTextPaint)
        }
        canvas.restore()

        if (segmentNav) {
            fillPaint.color = palette.color(
                if (pressed == UiTarget.SEG_PREV) R.color.pad_divider else R.color.pad_status,
            )
            canvas.drawRect(layout.barLeft, top, layout.barLeft + segArrowWidth, bottom, fillPaint)
            fillPaint.color = palette.color(
                if (pressed == UiTarget.SEG_NEXT) R.color.pad_divider else R.color.pad_status,
            )
            canvas.drawRect(layout.barRight - segArrowWidth, top, layout.barRight, bottom, fillPaint)
            canvas.drawText(LABEL_SEG_PREV, layout.barLeft + segArrowWidth / 2f, baseline, candidateTextPaint)
            canvas.drawText(LABEL_SEG_NEXT, layout.barRight - segArrowWidth / 2f, baseline, candidateTextPaint)
        }

        drawOnDeviceChip(canvas, top, bottom)
        drawCandidateToggle(canvas, top, bottom)

        canvas.drawLine(layout.barLeft, bottom, layout.barRight, bottom, solidLinePaint)
    }

    /**
     * ▼ を出すか。候補がバーに収まっているなら一覧は要らないので出さない。
     * 開いているあいだは、閉じる手段（▲）として必ず出す。
     */
    private val candidateToggleShown: Boolean
        get() = candidateBarVisible && !overlayVisible && (candidateOverflow || candidateListOpen)

    /** ▼ の左端。文節送りの 》 があるときは、その左隣に置く。 */
    private val candidateToggleLeft: Float
        get() = layout.barRight - (if (segmentNav) segArrowWidth else 0f) - candidateToggleWidth

    /** 候補を並べられる範囲の右端（▼ とチップのぶんを除く）。 */
    private fun candidatesRight(): Float =
        (if (candidateToggleShown) candidateToggleLeft else layout.barRight - barInset) - chipWidth()

    /** ▼（開いているあいだは ▲）。字形はフォントに頼らず三角形を直接描く。 */
    private fun drawCandidateToggle(canvas: Canvas, top: Float, bottom: Float) {
        if (!candidateToggleShown) return
        val left = candidateToggleLeft
        val right = left + candidateToggleWidth
        fillPaint.color = palette.color(
            if (pressed == UiTarget.CAND_TOGGLE || candidateListOpen) R.color.pad_divider
            else R.color.pad_status,
        )
        canvas.drawRect(left, top, right, bottom, fillPaint)

        val cx = (left + right) / 2f
        val cy = (top + bottom) / 2f
        val halfW = dp(7f)
        val halfH = dp(4f)
        // 開いているときは上向き（押すと閉じる）
        val dir = if (candidateListOpen) -1f else 1f
        iconPath.reset()
        iconPath.moveTo(cx - halfW, cy - halfH * dir)
        iconPath.lineTo(cx + halfW, cy - halfH * dir)
        iconPath.lineTo(cx, cy + halfH * dir)
        iconPath.close()
        fillPaint.color = candidateTextPaint.color
        canvas.drawPath(iconPath, fillPaint)
    }

    /** チップが占める幅（出していないときは 0）。 */
    private fun chipWidth(): Float {
        if (!onDeviceChip || segmentNav) return 0f
        return chipTextPaint.measureText(t(LABEL_ON_DEVICE, LABEL_ON_DEVICE_EN)) + dp(14f)
    }

    private fun drawOnDeviceChip(canvas: Canvas, top: Float, bottom: Float) {
        val cw = chipWidth()
        if (cw <= 0f) return
        val right = candidatesRight() + cw - dp(2f)
        val rect = RectF(right - cw + dp(4f), top + dp(7f), right, bottom - dp(7f))
        fillPaint.color = palette.color(R.color.pad_status)
        canvas.drawRoundRect(rect, dp(4f), dp(4f), fillPaint)
        val baseline = rect.centerY() -
            (chipTextPaint.descent() + chipTextPaint.ascent()) / 2f
        canvas.drawText(
            t(LABEL_ON_DEVICE, LABEL_ON_DEVICE_EN), rect.centerX(), baseline, chipTextPaint,
        )
    }

    private fun layoutCandidates(w: Float) {
        candidateRects.clear()
        val left = layout.barLeft + barInset
        var x = left + dp(4f) - candidateScroll
        val top = candidateTop
        val bottom = candidateBottom
        for (i in candidateLabels.indices) {
            val cw = max(dp(48f), candidateTextWidths[i] + dp(24f))
            candidateRects.add(RectF(x, top, x + cw, bottom))
            x += cw
        }
        val contentEnd = x + candidateScroll
        // ▼ を出す前の幅に収まるかで決める（▼ の有無で判定が行き来しないように）
        candidateOverflow =
            contentEnd + dp(4f) > layout.barRight - barInset - chipWidth()
        val maxScroll = max(0f, contentEnd - candidatesRight() + dp(4f))
        if (candidateScroll > maxScroll) {
            val delta = candidateScroll - maxScroll
            candidateScroll = maxScroll
            for (r in candidateRects) r.offset(delta, 0f)
        }
    }

    private fun ensureCandidateVisible() {
        if (candidates.isEmpty() || width == 0) return
        layoutCandidates(width.toFloat())
        if (candidateIndex !in candidateRects.indices) return
        val r = candidateRects[candidateIndex]
        val leftEdge = layout.barLeft + barInset + dp(4f)
        val rightEdge = candidatesRight() - dp(4f)
        if (r.left < leftEdge) candidateScroll = max(0f, candidateScroll - (leftEdge - r.left))
        else if (r.right > rightEdge) candidateScroll += (r.right - rightEdge)
    }

    // ---------------------------------------------------------- 候補の一覧

    private fun openCandidateList() {
        if (candidates.isEmpty() || candidateListOpen) return
        // 書きかけは捨てる（一覧の下に残ると、閉じたときに認識へ流れる）
        clearStroke()
        candidateListOpen = true
        candidateListScroll = 0f
        candidateListPressed = -1
        // 変換中は、いま選んでいる候補が見える位置から始める
        layoutCandidateList()
        candidateListRects.getOrNull(candidateIndex)?.let { r ->
            val viewH = panelHeight - contentTop
            if (r.bottom > viewH) candidateListScroll = r.bottom - viewH
        }
        invalidate()
    }

    /** 候補の一覧を閉じる（開いていなければ何もしない）。 */
    fun closeCandidateList() {
        if (!candidateListOpen) return
        candidateListOpen = false
        candidateListScroll = 0f
        candidateListPressed = -1
        invalidate()
    }

    /**
     * 一覧の候補を折り返して並べる。行に余った幅はその行の候補へ均等に配り、
     * 右端を揃える（最後の行だけは配らない。1〜2 個が横いっぱいに伸びると読みにくい）。
     */
    private fun layoutCandidateList() {
        candidateListRects.clear()
        val left = layout.zoneLeft + dp(4f)
        val right = layout.zoneRight - dp(4f)
        val rowH = candidateListRowHeight
        var x = left
        var y = 0f
        var rowStart = 0
        for (i in candidateLabels.indices) {
            val cw = min(right - left, max(dp(56f), candidateTextWidths[i] + dp(24f)))
            if (x > left && x + cw > right) {
                justifyCandidateRow(rowStart, candidateListRects.size, right - x)
                rowStart = candidateListRects.size
                x = left
                y += rowH
            }
            candidateListRects.add(RectF(x, y, x + cw, y + rowH))
            x += cw
        }
        candidateListHeight = if (candidateListRects.isEmpty()) 0f else y + rowH
        candidateListScroll = candidateListScroll.coerceIn(0f, candidateListMaxScroll())
    }

    private fun justifyCandidateRow(from: Int, to: Int, spare: Float) {
        val n = to - from
        if (n <= 0 || spare <= 0f) return
        val add = spare / n
        for (i in from until to) {
            val r = candidateListRects[i]
            r.left += add * (i - from)
            r.right += add * (i - from + 1)
        }
    }

    private fun candidateListMaxScroll(): Float =
        max(0f, candidateListHeight - (panelHeight - contentTop))

    private fun drawCandidateList(canvas: Canvas, h: Float) {
        val left = layout.zoneLeft
        val right = layout.zoneRight
        val top = contentTop
        // 地は候補バーと同じ色。バーがそのまま下へ広がったように見せる
        fillPaint.color = palette.color(R.color.pad_zone_number)
        canvas.drawRect(left, top, right, h, fillPaint)

        layoutCandidateList()

        val viewH = h - top
        val baseSize = candidateTextPaint.textSize
        canvas.save()
        canvas.clipRect(left, top, right, h)
        canvas.translate(0f, top - candidateListScroll)
        for (i in candidateListRects.indices) {
            val r = candidateListRects[i]
            if (r.bottom < candidateListScroll || r.top > candidateListScroll + viewH) continue
            if (i == candidateIndex || i == candidateListPressed) {
                fillPaint.color = palette.color(
                    if (i == candidateListPressed) R.color.pad_divider else R.color.pad_zone_alpha,
                )
                canvas.drawRoundRect(
                    RectF(r.left + dp(2f), r.top + dp(4f), r.right - dp(2f), r.bottom - dp(4f)),
                    dp(5f), dp(5f), fillPaint,
                )
            }
            // 1 行に収まらない長い候補は、まず字を縮め、それでも余るぶんは末尾を詰める
            var label = candidateLabels[i]
            val maxW = r.width() - dp(12f)
            val textW = candidateTextWidths[i]
            if (textW > maxW) {
                candidateTextPaint.textSize = max(dp(12f), baseSize * maxW / textW)
                if (candidateTextPaint.measureText(label) > maxW) {
                    var keep = candidateTextPaint.breakText(
                        label, true, maxW - candidateTextPaint.measureText(ELLIPSIS), null,
                    )
                    // 絵文字などのサロゲートペアを途中で割らない
                    if (keep > 0 && label[keep - 1].isHighSurrogate()) keep--
                    label = label.substring(0, keep) + ELLIPSIS
                }
            }
            val baseline = r.centerY() -
                (candidateTextPaint.descent() + candidateTextPaint.ascent()) / 2f
            canvas.drawText(label, r.centerX(), baseline, candidateTextPaint)
            candidateTextPaint.textSize = baseSize
        }
        // 行の区切り線
        var lineY = candidateListRowHeight
        while (lineY <= candidateListHeight + 0.5f) {
            canvas.drawLine(left, lineY, right, lineY, solidLinePaint)
            lineY += candidateListRowHeight
        }
        canvas.restore()
    }

    /** 一覧の中の位置（パネル座標）にある候補の添字。無ければ -1。 */
    private fun candidateListIndexAt(x: Float, y: Float): Int {
        val ly = y - contentTop + candidateListScroll
        return candidateListRects.indexOfFirst { it.contains(x, ly) }
    }

    // ------------------------------------------------------ 見本オーバーレイ

    private class SampleCell(val label: String, val points: List<Pt>)
    private class SampleSection(val title: String, val cells: List<SampleCell>)

    private var overlayVisible = false
    private var overlayScroll = 0f
    private var overlayContentHeight = 0f
    private var sampleSections: List<SampleSection>? = null

    fun toggleOverlay() {
        overlayVisible = !overlayVisible
        overlayScroll = 0f
        if (overlayVisible) {
            clearStroke()
            // 見本も手書きゾーンを覆うので、候補の一覧は閉じておく
            closeCandidateList()
            if (sampleSections == null) sampleSections = buildSamples()
        }
        invalidate()
    }

    fun hideOverlay() {
        if (!overlayVisible) return
        overlayVisible = false
        invalidate()
    }

    val isOverlayVisible: Boolean get() = overlayVisible

    /** コマンド定数を読める名前に。 */
    private fun sampleLabel(symbol: String): String = when (symbol) {
        StrokeTemplates.SPACE -> "space"
        StrokeTemplates.BACKSPACE -> "b.sp"
        StrokeTemplates.RETURN -> "enter"
        StrokeTemplates.SHIFT -> if (english) "shift" else "shift/A"
        StrokeTemplates.EXT_SHIFT -> "ext ＼"
        // 英語版にカナ切替は無いので、この字形は Extended Shift だけ
        StrokeTemplates.EXT_SHIFT_ALT -> if (english) "ext ／" else "カナ/ext"
        StrokeTemplates.TAB -> "tab"
        else -> symbol
    }

    /** テンプレートそのものから見本セルを作る（字形と見本が常に一致する）。 */
    private fun buildSamples(): List<SampleSection> {
        fun section(title: String, tpls: List<StrokeTemplate>): SampleSection {
            val seen = LinkedHashMap<String, List<Pt>>()
            for (t in tpls) if (!seen.containsKey(t.symbol)) seen[t.symbol] = t.points
            return SampleSection(
                title,
                // K/X などは見本専用の（ループを大きく取った）字形で描く
                seen.map { SampleCell(sampleLabel(it.key), SampleStrokes.forSymbol(it.key, it.value)) },
            )
        }
        return listOf(
            section(t("英字ゾーン", "Letter zone"), StrokeTemplates.letters),
            section(t("共通コマンド", "Commands (both zones)"), StrokeTemplates.commands),
            section(t("数字ゾーン", "Number zone"), StrokeTemplates.digits),
            section(
                t("Punctuation（タップ後）", "Punctuation (after a tap)"),
                StrokeTemplates.punctuation,
            ),
            section(t("Extended（＼ の後）", "Extended (after ＼)"), StrokeTemplates.extended),
        )
    }

    private fun drawOverlay(canvas: Canvas, w: Float, h: Float) {
        val left = layout.zoneLeft
        val top = contentTop
        fillPaint.color = overlayBg
        canvas.drawRect(left, top, layout.zoneRight, h, fillPaint)

        // ビルド印は右下の隅に固定で出す（スクロールしても、見本の組み立てに
        // 失敗しても常に見える）。IME だけ起動している状況でも
        // 「端末に入っているのがどのビルドか」を確認できるようにするためのもの。
        canvas.drawText(buildStamp, layout.zoneRight - dp(6f), h - dp(5f), buildStampPaint)

        val sections = sampleSections ?: return
        // K/X のループが潰れない字形サイズと、正解ラベルの一行ぶんを確保する
        val cellW = dp(62f)
        val cellH = dp(72f)
        val padL = left + dp(6f)
        val cols = max(1, ((layout.zoneRight - padL - dp(6f)) / cellW).toInt())

        canvas.save()
        canvas.clipRect(left, top, layout.zoneRight, h)
        canvas.translate(0f, -overlayScroll)

        var y = top + dp(4f)
        y += dp(13f)
        canvas.drawText(t(HELP_HINT, HELP_HINT_EN), padL, y, sampleTitlePaint)
        y += dp(4f)
        for (sec in sections) {
            y += dp(13f)
            canvas.drawText(sec.title, padL, y, sampleTitlePaint)
            y += dp(5f)
            var i = 0
            while (i < sec.cells.size) {
                val row = min(cols, sec.cells.size - i)
                for (c in 0 until row) {
                    drawSampleCell(sec.cells[i + c], canvas, padL + c * cellW, y, cellW, cellH)
                }
                i += row
                y += cellH
            }
            y += dp(6f)
        }
        overlayContentHeight = y - top
        canvas.restore()
    }

    private fun drawSampleCell(cell: SampleCell, canvas: Canvas, x: Float, y: Float, cw: Float, ch: Float) {
        val glyphH = ch - dp(20f)
        val pad = dp(7f)
        val side = min(cw - pad * 2, glyphH - pad)
        StrokeArt.draw(
            canvas, cell.points,
            x + (cw - side) / 2f, y + pad / 2f, side,
            samplePaint, sampleDotPaint, samplePath, dp(3f), dp(6f),
        )
        // 正解ラベル。1 文字を大きく見せつつ、長い名前（shift/A・カナ/ext 等）は
        // セル幅に収まるまで縮める（前のセルの縮小を引きずらないよう毎回戻す）
        val base = sampleLabelTextSize
        sampleLabelPaint.textSize = base
        val maxW = cw - dp(4f)
        val labelW = sampleLabelPaint.measureText(cell.label)
        if (labelW > maxW) {
            sampleLabelPaint.textSize = max(dp(10f), base * maxW / labelW)
        }
        canvas.drawText(cell.label, x + cw / 2f, y + ch - dp(4f), sampleLabelPaint)
        // 個人テンプレートを持つ文字には印を付ける
        if (cell.label in learnedSymbols) {
            canvas.drawCircle(x + cw - dp(8f), y + dp(7f), dp(2.6f), sampleDotPaint)
        }
    }

    // ----------------------------------------------------------------- touch

    private fun setPressedTarget(target: UiTarget) {
        if (pressed != target) {
            pressed = target
            invalidate()
        }
    }

    private fun cancelLongPresses() {
        removeCallbacks(helpLongPressRunnable)
        removeCallbacks(selectLongPressRunnable)
        removeCallbacks(voiceLongPressRunnable)
    }

    private fun stopRepeat() {
        removeCallbacks(repeatRunnable)
        cancelLongPresses()
    }

    private fun buttonAt(x: Float, y: Float): Int {
        for (i in 0 until BUTTON_COUNT) if (buttonRects[i].contains(x, y)) return i
        return -1
    }

    /**
     * 手書き中の点を 1 つ足す。[moveTolerance] 未満の移動は捨てる。
     * @return 実際に足したか
     */
    private fun addStrokePoint(x: Float, y: Float): Boolean {
        val last = points.lastOrNull() ?: return false
        if (hypot(x - last.x, y - last.y) < moveTolerance) return false
        points += Pt(x, y)
        activePath.lineTo(x, y)
        return true
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // 吸い付きアニメの途中で触られたら、その場で移動を確定させてから処理する
        if (event.actionMasked == MotionEvent.ACTION_DOWN) moveAnim?.end()

        val x = event.x
        // 浮動時はパネルが上下に動く。以降の判定はすべてパネル座標で行うので、
        // ボタン・ゾーン・候補バーの当たり判定はパネルの位置によらず不変。
        val y = event.y - panelTop
        when (event.actionMasked) {
            // 2 本目以降の指。手書き中なら「そこでペンを上げた」ものとして即座に確定する。
            // 速書きで前のストロークを離す前に次を触ってしまっても、
            // 1 本目のストロークが 2 本目の座標で汚れたり丸ごと消えたりしない。
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (tracking) {
                    finishStroke()
                    performClick()
                }
                return true
            }

            MotionEvent.ACTION_DOWN -> {
                downX = x
                downY = y
                downTime = SystemClock.uptimeMillis()
                uiTarget = UiTarget.NONE

                // つまみはパネルの外（上）にあるので、いちばん先に判定する
                if (floating && !gripRect.isEmpty && gripHitRect.contains(x, y)) {
                    if (panelMinimized) {
                        uiTarget = UiTarget.GRIP
                        gripTap = true
                        parent?.requestDisallowInterceptTouchEvent(true)
                    } else {
                        beginDrag(event)
                    }
                    return true
                }
                // 畳んでいるあいだは、つまみのほかに触れるものは無い
                if (floating && panelMinimized) return false

                // 候補バーは入力窓の外・上側なので最初に判定する
                if (candidateBarVisible && y < candidateBottom &&
                    x >= layout.barLeft && x <= layout.barRight
                ) {
                    uiTarget = when {
                        segmentNav && x < layout.barLeft + segArrowWidth -> UiTarget.SEG_PREV
                        segmentNav && x > layout.barRight - segArrowWidth -> UiTarget.SEG_NEXT
                        candidateToggleShown && x >= candidateToggleLeft -> UiTarget.CAND_TOGGLE
                        else -> UiTarget.CANDIDATES
                    }
                    candidateTouchX = x
                    candidateTouchY = y
                    candidateDragged = false
                    setPressedTarget(uiTarget)
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }

                // 縦ボタン列（左利き時は右端）
                if (layout.isInColumn(x)) {
                    val idx = buttonAt(x, y)
                    if (idx < 0) return false
                    uiTarget = buttonTarget(idx)
                    setPressedTarget(uiTarget)
                    parent?.requestDisallowInterceptTouchEvent(true)
                    if (uiTarget == UiTarget.BTN_LEFT || uiTarget == UiTarget.BTN_RIGHT) {
                        listener?.onCursorMove(uiTarget == UiTarget.BTN_RIGHT)
                        postDelayed(repeatRunnable, REPEAT_DELAY_MS)
                    }
                    // 英語版の左上は単語削除。カーソルと同じく押した時点で 1 回効かせる
                    // （見本を出しているあいだは、消さずに見本を閉じるだけにする）
                    if (uiTarget == UiTarget.BTN_MODE && english) {
                        if (overlayVisible) {
                            hideOverlay()
                        } else {
                            listener?.onDeleteWord()
                            postDelayed(repeatRunnable, WORD_REPEAT_DELAY_MS)
                        }
                    }
                    if (uiTarget == UiTarget.BTN_HELP) {
                        helpLongPressFired = false
                        postDelayed(helpLongPressRunnable, LONG_PRESS_MS)
                    }
                    if (uiTarget == UiTarget.BTN_SELECT) {
                        selectLongPressFired = false
                        postDelayed(selectLongPressRunnable, LONG_PRESS_MS)
                    }
                    return true
                }

                // 候補の一覧を開いているあいだは、ゾーンは一覧のもの（手書きは受け付けない）
                if (candidateListOpen) {
                    if (!layout.isInPanel(x, y)) return false
                    uiTarget = UiTarget.CAND_LIST
                    candidateTouchX = x
                    candidateTouchY = y
                    candidateDragged = false
                    candidateListPressed = candidateListIndexAt(x, y)
                    parent?.requestDisallowInterceptTouchEvent(true)
                    invalidate()
                    return true
                }

                // オーバーレイ表示中は手書きを受け付けず、スクロールのみ
                if (overlayVisible) {
                    uiTarget = UiTarget.OVERLAY
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }

                // 展開時のパネル外（非アクティブ領域）では手書きを受け付けない
                if (!layout.isInPanel(x, y)) return false

                // 音声入力の案内・エラー表示はどこを触っても閉じる。録音中は ✕ だけがボタン。
                // 録音中のそれ以外の場所は手書きにそのまま回す（句読点・改行・
                // バックスペースなど、文末に付くものを書ける。どれを通すかは IME 側が決める）。
                if (voiceActive &&
                    (voiceState == VoiceState.NOTICE || voiceCancelRect.contains(x, y))
                ) {
                    uiTarget = UiTarget.VOICE
                    voiceCancelHit = voiceCancelRect.contains(x, y)
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return true
                }

                // 本方式は完全な一筆書きで、離した時点で認識まで済んでいる。
                // したがって前のストロークのフェードが残っていても待つ必要はない。
                // 抑制時間は一切設けず、消えかけの軌跡だけ捨てて即座に書き始める。
                parent?.requestDisallowInterceptTouchEvent(true)
                // Android は既定でタッチイベントを VSync に合わせてまとめて配送する。
                // 速いストロークだと 1 本ぶんが数イベントに畳まれ、点数が一桁まで落ちる。
                // ハーネス実測では点数が 8 を切ると認識率が崩れる（10点97.6% → 5点72.9%）ので、
                // 手書きの間だけタッチセンサのレートで直接配送するよう要求する。
                requestUnbufferedDispatch(event)
                tracking = true
                zone = layout.zoneFor(x)
                points.clear()
                points += Pt(x, y)
                activePath.reset()
                activePath.moveTo(x, y)
                strokeFade.cancel()
                strokeAlpha = 0f
                fadingPath.reset()
                // その場で止まったままなら音声入力へ回す。
                // 書き始めれば MOVE 側で取り下げるので、手書きの邪魔にはならない。
                // （すでに音声入力中なら、長押ししても始め直さない）
                if (voiceAvailable && !voiceActive) {
                    postDelayed(voiceLongPressRunnable, VOICE_LONG_PRESS_MS)
                }
                invalidate()
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                when (uiTarget) {
                    UiTarget.DRAG -> {
                        dragTo(event)
                        return true
                    }
                    UiTarget.GRIP -> {
                        if (hypot(x - downX, y - downY) > touchSlop) gripTap = false
                        return true
                    }
                    UiTarget.OVERLAY -> {
                        val maxScroll = max(
                            0f,
                            overlayContentHeight - (panelHeight - contentTop) + dp(8f),
                        )
                        overlayScroll = (overlayScroll - (y - downY)).coerceIn(0f, maxScroll)
                        downY = y
                        invalidate()
                        return true
                    }
                    UiTarget.CANDIDATES -> {
                        // downX は下で毎回進めるので、「動かしたか」は触り始めの位置から測る
                        if (hypot(x - candidateTouchX, y - candidateTouchY) > scrollSlop) {
                            candidateDragged = true
                        }
                        candidateScroll = max(0f, candidateScroll - (x - downX))
                        downX = x
                        invalidate()
                        return true
                    }
                    UiTarget.CAND_LIST -> {
                        if (!candidateDragged &&
                            hypot(x - candidateTouchX, y - candidateTouchY) > scrollSlop
                        ) {
                            // ここからスクロール。選択は取り下げ、いまの位置を基準に動かす
                            candidateDragged = true
                            candidateListPressed = -1
                            downY = y
                        }
                        if (candidateDragged) {
                            candidateListScroll = (candidateListScroll - (y - downY))
                                .coerceIn(0f, candidateListMaxScroll())
                            downY = y
                        }
                        invalidate()
                        return true
                    }
                    UiTarget.NONE -> {
                        if (!tracking) return true
                        // 少しでも書き始めたら長押し（音声入力）は取り下げる。
                        // 判定はタップと同じ 10dp なので、書くつもりの動きなら必ず抜ける。
                        if (hypot(x - downX, y - downY) > tapMaxSize) {
                            removeCallbacks(voiceLongPressRunnable)
                        }
                        // 速く書くと 1 フレーム分のサンプルが 1 つの MOVE にまとめられる。
                        // 履歴サンプルを取り込まないと軌跡が粗くなり、認識率が落ちる
                        // （= 速書きで「取りこぼした」ように見える）。必ず先に消化する。
                        var added = false
                        val history = event.historySize
                        for (h in 0 until history) {
                            if (addStrokePoint(event.getHistoricalX(h), event.getHistoricalY(h))) {
                                added = true
                            }
                        }
                        if (addStrokePoint(x, y)) added = true
                        if (added) invalidate()
                        return true
                    }
                    else -> return true
                }
            }

            MotionEvent.ACTION_UP -> {
                stopRepeat()
                when (uiTarget) {
                    UiTarget.DRAG -> {
                        dragTo(event)
                        if (gripTap && SystemClock.uptimeMillis() - downTime < GRIP_TAP_MS) {
                            // 動かさずに離した = タップ。位置は変えずに（覚えもせずに）畳む
                            dragging = false
                            panelMinimized = true
                            listener?.onPanelMinimizedChanged(true)
                        } else {
                            settlePanel()
                        }
                        uiTarget = UiTarget.NONE
                        return true
                    }
                    UiTarget.GRIP -> {
                        if (gripTap && gripHitRect.contains(x, y)) {
                            panelMinimized = false
                            listener?.onPanelMinimizedChanged(false)
                        }
                        uiTarget = UiTarget.NONE
                        return true
                    }
                    // 英語版（単語削除）は押下時に発火済みなので UP では何もしない
                    UiTarget.BTN_MODE -> if (english) {
                        performClick()
                    } else if (buttonRects[0].contains(x, y)) {
                        hideOverlay()
                        listener?.onModeToggle()
                        performClick()
                    }
                    // 押下時に 1 回発火済みなので UP では何もしない
                    UiTarget.BTN_LEFT, UiTarget.BTN_RIGHT -> performClick()
                    UiTarget.BTN_SELECT -> {
                        removeCallbacks(selectLongPressRunnable)
                        // 長押しで直前確定を選択済みなら、離しても全選択はしない
                        if (!selectLongPressFired && buttonRects[3].contains(x, y)) {
                            listener?.onSelectAll()
                            performClick()
                        }
                        selectLongPressFired = false
                    }
                    UiTarget.BTN_HELP -> {
                        removeCallbacks(helpLongPressRunnable)
                        // 長押しで設定を開いた場合は見本の開閉をしない
                        if (!helpLongPressFired && buttonRects[4].contains(x, y)) {
                            toggleOverlay()
                            performClick()
                        }
                        helpLongPressFired = false
                    }
                    UiTarget.SEG_PREV -> if (x < layout.barLeft + segArrowWidth) {
                        listener?.onSegmentStep(false); performClick()
                    }
                    UiTarget.SEG_NEXT -> if (x > layout.barRight - segArrowWidth) {
                        listener?.onSegmentStep(true); performClick()
                    }
                    UiTarget.CANDIDATES -> {
                        // スクロールした指を離しただけなら選ばない
                        if (!candidateDragged) {
                            val idx = candidateRects.indexOfFirst { it.contains(x, y) }
                            if (idx >= 0) {
                                listener?.onCandidateSelected(idx)
                                performClick()
                            }
                        }
                    }
                    UiTarget.CAND_TOGGLE -> if (
                        candidateToggleShown && y < candidateBottom &&
                        x >= candidateToggleLeft && x <= candidateToggleLeft + candidateToggleWidth
                    ) {
                        if (candidateListOpen) closeCandidateList() else openCandidateList()
                        performClick()
                    }
                    UiTarget.CAND_LIST -> {
                        val idx = if (candidateDragged) -1 else candidateListIndexAt(x, y)
                        candidateListPressed = -1
                        if (idx >= 0) {
                            // 先に閉じる（選んだ結果で候補が差し替わっても、一覧を引きずらない）
                            closeCandidateList()
                            listener?.onCandidateSelected(idx)
                            performClick()
                        } else {
                            invalidate()
                        }
                    }
                    UiTarget.VOICE -> {
                        when {
                            // 案内・エラーの表示はどこを触っても閉じる
                            voiceState == VoiceState.NOTICE -> listener?.onVoiceCancel()
                            // ✕ はボタンと同じく、押し始めた場所で行き先を決める
                            voiceCancelHit && voiceCancelRect.contains(x, y) ->
                                listener?.onVoiceCancel()
                            // ✕ から指をずらして離したら何もしない
                            else -> Unit
                        }
                        voiceCancelHit = false
                        performClick()
                    }
                    UiTarget.OVERLAY -> Unit
                    UiTarget.NONE -> {
                        if (tracking) {
                            // UP イベントにも履歴サンプルが付くことがある。
                            // 終端の形が変わるので、認識前に必ず取り込む。
                            for (h in 0 until event.historySize) {
                                addStrokePoint(event.getHistoricalX(h), event.getHistoricalY(h))
                            }
                            addStrokePoint(x, y)
                            finishStroke()
                            performClick()
                        }
                    }
                }
                uiTarget = UiTarget.NONE
                setPressedTarget(UiTarget.NONE)
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                stopRepeat()
                voiceCancelHit = false
                // 途中で取り消されても宙ぶらりんにはせず、いまの位置で確定させる
                if (uiTarget == UiTarget.DRAG) settlePanel()
                uiTarget = UiTarget.NONE
                setPressedTarget(UiTarget.NONE)
                candidateListPressed = -1
                clearStroke()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean = super.performClick()

    // ------------------------------------------------------------ パネル移動

    /**
     * つまみを掴んだ。以後の移動量はビュー座標の差分で追う
     * （パネル座標は動かしている当人なので基準に使えない）。
     */
    private fun beginDrag(event: MotionEvent) {
        // dragging を立てる前に、いまの静止位置を控える
        val startTop = panelTop
        val startLeft = layout.panelLeft
        uiTarget = UiTarget.DRAG
        dragging = true
        dragLeft = startLeft
        dragTop = startTop
        dragBaseLeft = startLeft
        dragBaseTop = startTop
        dragStartX = event.x
        dragStartY = event.y
        gripTap = true
        cancelLongPresses()
        clearStroke()
        parent?.requestDisallowInterceptTouchEvent(true)
        invalidate()
    }

    private fun dragTo(event: MotionEvent) {
        if (!dragging) return
        if (hypot(event.x - dragStartX, event.y - dragStartY) > touchSlop) gripTap = false
        dragLeft = (dragBaseLeft + (event.x - dragStartX))
            .coerceIn(0f, max(0f, width - panelWidth))
        dragTop = (dragBaseTop + (event.y - dragStartY))
            .coerceIn(gripHeight, gripHeight + panelYRange)
        // 描画のたびに touchableRegion も計算し直されるので、
        // 「見た目は動いたのにタッチだけ元の場所」にはならない。
        invalidate()
    }

    /**
     * 指を離した位置で、パネルの置き場所を決める。
     *
     * 上下・左右とも、端の近くで離したときだけその端へ吸い付き、真ん中で離せばそこに留まる。
     * 背後のアプリの送信ボタンや URL 欄が隠れるときに、そこだけ避けて置けるようにするため。
     * 横に広い画面（Fold の内側を横にしたときなど）では、中央寄りにも置ける。
     */
    private fun settlePanel() {
        if (!dragging) return
        val xRange = panelXRange
        val xRatio = snapRatio(if (xRange <= 0f) 0f else dragLeft / xRange)
        val yRange = panelYRange
        val yRatio = snapRatio(if (yRange <= 0f) 0f else (dragTop - gripHeight) / yRange)
        animatePanelTo(xRange * xRatio, gripHeight + yRange * yRatio) {
            panelXRatio = xRatio
            panelYRatio = yRatio
            dragging = false
            // 位置が変わったら IME 側にも知らせて覚えてもらう。
            // requestLayout で touchableRegion の再計算も確実に走らせる。
            listener?.onPanelMoved(xRatio, yRatio)
            requestLayout()
            invalidate()
        }
    }

    /** 可動範囲に対する位置（0〜1）を、端の近くなら端へ吸い付かせる。 */
    private fun snapRatio(raw: Float): Float = when {
        raw < SNAP_RATIO -> 0f
        raw > 1f - SNAP_RATIO -> 1f
        else -> raw.coerceIn(0f, 1f)
    }

    private fun animatePanelTo(targetLeft: Float, targetTop: Float, onSettled: () -> Unit) {
        val fromLeft = dragLeft
        val fromTop = dragTop
        if (abs(targetLeft - fromLeft) < 0.5f && abs(targetTop - fromTop) < 0.5f) {
            onSettled()
            return
        }
        moveAnim?.cancel()
        moveAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = MOVE_ANIM_MS
            addUpdateListener {
                val t = it.animatedValue as Float
                dragLeft = fromLeft + (targetLeft - fromLeft) * t
                dragTop = fromTop + (targetTop - fromTop) * t
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    moveAnim = null
                    dragLeft = targetLeft
                    dragTop = targetTop
                    onSettled()
                }
            })
            start()
        }
    }

    private fun finishStroke() {
        tracking = false
        // ストロークとして確定した以上、待機中の長押し（音声入力）は無効。
        // 2 本目の指で確定したときは ACTION_UP を通らないので、ここで必ず落とす。
        removeCallbacks(voiceLongPressRunnable)
        // デバッグログ用に、点を捨てる前に控えておく
        val pointCount = points.size

        var minX = Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        for (p in points) {
            minX = min(minX, p.x); maxX = max(maxX, p.x)
            minY = min(minY, p.y); maxY = max(maxY, p.y)
        }
        val extent = if (points.isEmpty()) 0f else max(maxX - minX, maxY - minY)
        val elapsed = SystemClock.uptimeMillis() - downTime

        // 文脈バイアスは英字ゾーンの通常モードだけ。
        // 数字ゾーン・記号シフト中はローマ字文脈と無関係なのでかけない。
        val expected =
            if (zone == Zone.ALPHA && symbolMode == SymbolMode.NORMAL) {
                listener?.expectedSymbols().orEmpty()
            } else {
                emptySet()
            }

        val symbol: String = if (extent < tapMaxSize && elapsed < TAP_MAX_MS) {
            // タップ = Punctuation Shift（記号モード中は「.」「•」）
            if (debugStrokes) logStroke(null, points, expected, pointCount, elapsed, extent, tap = true)
            StrokeTemplates.TAP
        } else {
            val r = recognizerFor(zone, symbolMode)
                .recognize(points, minStrokeSize, expected, StrokeRecognizer.CONTEXT_BONUS)
            if (debugStrokes) logStroke(r, points, expected, pointCount, elapsed, extent)
            r?.symbol ?: UNRECOGNIZED
        }

        val raw = ArrayList<Pt>(points)
        points.clear()
        fadingPath.set(activePath)
        activePath.reset()
        strokeAlpha = 1f
        strokeFade.cancel()
        strokeFade.start()

        // ストロークが終わったので、保留していた候補バーの更新をここで反映する。
        // このあと listener 側が新しい候補を出せば、そちらがさらに上書きする。
        flushPendingCandidates()

        listener?.onSymbol(symbol, raw, zone)
        invalidate()
    }

    /**
     * 速書きの実機ログ。既定では出さない（設定の隠しフラグで有効化する）。
     * 点数・所要時間・大きさ・スコア・棄却理由を 1 行にまとめる。
     * 実機で速く書いてもらい `adb logcat -s UniStroke` で拾う想定。
     */
    private fun logStroke(
        r: Recognition?,
        points: List<Pt>,
        expected: Set<String>,
        pointCount: Int,
        strokeMs: Long,
        extent: Float,
        tap: Boolean = false,
    ) {
        val reason = when {
            tap -> "tap"
            r != null -> "ok"
            pointCount < StrokeRecognizer.MIN_POINTS -> "too_few_points"
            extent < minStrokeSize -> "too_small"
            else -> "below_threshold"
        }
        // 棄却時は recognize() がスコアを返さないので、ここで採点し直して実際の点数を出す。
        // これをやらないと「なぜ落ちたのか」がログから一切分からない。
        val top = recognizerFor(zone, symbolMode)
            .topCandidates(points, expected, StrokeRecognizer.CONTEXT_BONUS, TOP_N)
        val bestScore = r?.score ?: top.firstOrNull()?.score ?: Float.NaN
        val margin = if (top.size >= 2) top[0].score - top[1].score else Float.NaN
        val topText = top.joinToString(", ", "[", "]") { "%s:%.3f".format(it.symbol, it.score) }

        Log.d(
            LOG_TAG,
            ("stroke pts=%d ms=%d extent=%.0fpx (%.1fdp) zone=%s mode=%s " +
                "sym=%s score=%s margin=%s top%d=%s why=%s%s%s").format(
                pointCount, strokeMs, extent, extent / density, zone, symbolMode,
                r?.symbol ?: "-",
                if (bestScore.isNaN()) "-" else "%.3f".format(bestScore),
                if (margin.isNaN()) "-" else "%.3f".format(margin),
                TOP_N, topText, reason,
                if (pointCount < StrokeRecognizer.SPARSE_POINTS) " [sparse:補間済み]" else "",
                if (expected.isEmpty()) "" else " expected=%d".format(expected.size),
            ),
        )
    }

    private fun clearStroke() {
        tracking = false
        // 書きかけを捨てたときも、保留中の候補バー更新は取り残さない
        flushPendingCandidates()
        // 書きかけが無くなったのだから、待機中の長押しも意味を失う
        removeCallbacks(voiceLongPressRunnable)
        points.clear()
        activePath.reset()
        fadingPath.reset()
        strokeFade.cancel()
        strokeAlpha = 0f
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // 前の入力ビューが帯を隠したままかもしれないので、付いたら必ず指示し直す
        imeNavBarHidden = null
    }

    override fun onDetachedFromWindow() {
        stopRepeat()
        helpLongPressFired = false
        selectLongPressFired = false
        strokeFade.cancel()
        // 移動中に閉じられても、位置は確定させてから畳む
        moveAnim?.end()
        super.onDetachedFromWindow()
    }

    companion object {
        const val MODE_LOWER = "abc"
        const val MODE_SHIFT = "Abc"
        const val MODE_CAPS = "ABC"
        const val MODE_HIRAGANA = "かな"
        const val MODE_KATAKANA = "カナ"

        /** 認識に失敗したことを IME に伝える擬似シンボル。 */
        const val UNRECOGNIZED = "#none"

        private const val BUTTON_COUNT = 5
        private const val LABEL_LEFT = "◀"
        private const val LABEL_RIGHT = "▶"
        private const val LABEL_SELECT = "全選択"
        private const val LABEL_SELECT_EN = "All"

        /** 英語版の左上のボタン（単語削除）の、絵の下に添える文字。 */
        private const val LABEL_WORD_DELETE = "word"
        private const val LABEL_HELP = "?"
        private const val LABEL_SEG_PREV = "《"
        private const val LABEL_SEG_NEXT = "》"

        /** 一覧で、行に収まらない候補の末尾に付ける。 */
        private const val ELLIPSIS = "…"

        /** 候補が端末内辞書だけで作られたことを示すチップの文字。 */
        private const val LABEL_ON_DEVICE = "端末内"
        private const val LABEL_ON_DEVICE_EN = "on-device"
        private const val HELP_HINT = "ジェスチャー見本 — [?] で閉じる／上下スクロール"
        private const val HELP_HINT_EN = "Stroke chart — tap [?] to close / drag to scroll"

        /** 音声入力バナーの ✕ と、状態ごとの操作案内。 */
        private const val LABEL_VOICE_CANCEL = "✕"
        private const val VOICE_ZONE_HINT = "長押しで音声入力"
        private const val VOICE_ZONE_HINT_EN = "Hold for voice input"

        /** 試用終了後の案内（手書きゾーンの背景）。基本の入力は使えることを先に言う。 */
        private val PREMIUM_NOTICE_LINES = listOf(
            "試用期間は終了しました（入力はこのまま使えます）",
            "音声入力・拡張辞書・学習はプレミアム ▶ アプリの設定",
        )
        private const val VOICE_FOOTER_LISTENING = "話し終わると自動で確定 ／ ✕ でやめる"
        private const val VOICE_FOOTER_CONTINUOUS = "話し終わると自動で確定 ／「音声終了」か ✕ で終わる"
        private const val VOICE_FOOTER_WORKING = "✕ でやめる"
        private const val VOICE_FOOTER_WRITE = "句読点・改行・1 文字消しは手書きできます"
        private const val VOICE_FOOTER_WRITE_EN = "You can write . , ! ? return & backspace"
        private const val VOICE_FOOTER_NOTICE = "タップで閉じる"

        private val PREMIUM_NOTICE_LINES_EN = listOf(
            "Your trial has ended (typing still works)",
            "Suggestions, voice input & themes are Premium ▶ app settings",
        )
        private const val VOICE_FOOTER_LISTENING_EN = "Commits when you stop talking / ✕ to cancel"
        private const val VOICE_FOOTER_CONTINUOUS_EN =
            "Commits when you pause / say \"stop listening\" or tap ✕ to finish"
        private const val VOICE_FOOTER_WORKING_EN = "✕ to cancel"
        private const val VOICE_FOOTER_NOTICE_EN = "Tap to dismiss"

        /** バナーに出す本文の最大行数。 */
        private const val MAX_VOICE_LINES = 3

        /** 音量メーターの下限・上限（SpeechRecognizer が返す RMS の実用域）。 */
        private const val RMS_MIN_DB = -2f
        private const val RMS_MAX_DB = 10f

        /** 候補バーに描く長さの上限（文字数）。定型文の文章がバーを占領しないように。 */
        private const val CANDIDATE_LABEL_MAX = 40

        /** 候補の表示用の文字。改行は記号にし、長ければ末尾を「…」で詰める（確定するのは元の文字）。 */
        fun candidateLabel(text: String): String {
            val flat = text.replace("\r\n", "\n").replace('\n', '⏎')
            return if (flat.length <= CANDIDATE_LABEL_MAX) flat
            else flat.take(CANDIDATE_LABEL_MAX - 1) + "…"
        }

        /** 展開時にパネルへ与える最大幅（1 画面のスマホと同じ書き心地にする）。 */
        private const val PANEL_MAX_WIDTH_DP = 420f

        /** 浮動パネルのつまみ。パネルの外側に出るので書き込みエリアは削らない。 */
        private const val GRIP_W_DP = 144f
        private const val GRIP_H_DP = 22f

        /**
         * 画面下端の中央にあるホームバーの幅の半分に、少し余白を足したもの。
         * 畳んだつまみがこの範囲にかかるときだけ持ち上げる（[minimizedLift]）。
         */
        private const val HOME_BAR_HALF_DP = 120f

        /** つまみの当たり判定を見た目より広げる量（左右それぞれ・上）。 */
        private const val GRIP_HIT_SIDE_DP = 20f
        private const val GRIP_HIT_TOP_DP = 14f

        /**
         * 上下・左右それぞれで端へ吸い付く範囲（可動域に対する割合）。
         * これより内側で離せば、その場に留まる（＝自由配置）。
         */
        private const val SNAP_RATIO = 0.12f

        /**
         * つまみのタップとみなす押下時間の上限。これより長く押して離したときは
         * 「掴んだが動かさなかった」として何もしない（不意に畳まないように）。
         */
        private const val GRIP_TAP_MS = 400L

        /** 離してから端へ吸い付くまでの時間。 */
        private const val MOVE_ANIM_MS = 140L

        /**
         * 入力ビュー全体の高さ。上部バーは持たない。
         * 書きやすさ優先で広めに取っている。
         * 縦ボタン列が全高を 5 等分（1 ボタン約 47dp = 押しやすい大きさ）。
         * 描画ゾーンは候補バー無しで約 227dp、候補バー表示中でも約 185dp。
         * 最小ストローク/タップ判定は dp 基準の絶対値（14dp / 10dp）なので高さの影響を受けない。
         *
         * ジェスチャーナビゲーションの端末では、下端のシステムの帯を避けるぶん
         * （48dp − 24dp = 24dp）詰まって約 211dp、1 ボタン約 42dp になる。
         */
        private const val HEIGHT_DP = 235f

        /** システムの帯を避けて詰めるときの下限（1 ボタン 38dp）。これより先は上へ伸ばす。 */
        private const val MIN_HEIGHT_DP = 190f

        /**
         * 認識済みストロークが消えるまでの時間。
         * 次のストロークはこのフェード中でも待たされずに開始できる（抑制時間は無い）。
         */
        /** 速書きデバッグログのタグ（`adb logcat -s UniStroke`）。 */
        private const val LOG_TAG = "UniStroke"

        /** デバッグログに出す候補の件数。 */
        private const val TOP_N = 3

        private const val STROKE_FADE_MS = 220L

        /** これより短い接触はタップ扱い。 */
        private const val TAP_MAX_MS = 600L

        /** [?] の長押し判定。 */
        private const val LONG_PRESS_MS = 500L

        /**
         * 手書きゾーンの長押し（音声入力）の判定。
         *
         * [TAP_MAX_MS] より必ず長くしておくこと。短くすると「ゆっくりしたタップ」が
         * Punctuation Shift ではなく音声入力になり、既存の入力を奪ってしまう。
         */
        private const val VOICE_LONG_PRESS_MS = 700L

        /** カーソルボタンの長押しリピート。 */
        private const val REPEAT_DELAY_MS = 400L
        private const val REPEAT_INTERVAL_MS = 50L

        /**
         * 単語削除ボタンの長押しリピート。
         * 1 回で 1 単語消えるので、止めたいところで止められる速さにしておく。
         */
        private const val WORD_REPEAT_DELAY_MS = 500L
        private const val WORD_REPEAT_INTERVAL_MS = 220L
    }
}
