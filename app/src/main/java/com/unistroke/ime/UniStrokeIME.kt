package com.unistroke.ime

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.inputmethodservice.InputMethodService
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.UnderlineSpan
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.View
import android.inputmethodservice.InputMethodService.Insets
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection

/**
 * 一筆書きストローク入力の InputMethodService。
 *
 * シフト状態（Caps / Punctuation / Extended）、入力モード（abc / かな / カナ）、
 * ローマ字合成と漢字変換の状態は、すべてここに集約する。
 *
 * 言語の設定（[AppLanguage]）が英語のときは「英語版」として動く。
 * かな入力は持たず常に abc で、書いている単語を合成領域に置いて
 * 候補バーへ英単語の予測を出す（[EnglishPredictor]）。英語版に固有の分岐は
 * 各ハンドラの入口で [english] を見て分けてあり、日本語版の経路には触れない。
 */
class UniStrokeIME : InputMethodService(), UniStrokeView.Listener {

    private enum class Shift { OFF, ONCE, LOCK }

    private enum class InputMode { LATIN, HIRAGANA, KATAKANA }

    /**
     * かなモード中の「一時アルファベット入力」。
     *
     * 上スワイプ（下 -> 上の縦線）で NONE -> UPPER -> LOWER -> NONE と回る。
     * UPPER / LOWER のときは次の 1 文字だけを Latin として直接確定し、
     * 確定したら自動で NONE（= かな入力）へ戻る。
     */
    private enum class TempLatin { NONE, UPPER, LOWER }

    private var shift = Shift.OFF

    private var tempLatin = TempLatin.NONE

    /** 既定はかな。実際の初期値は onStartInputView で入力欄に応じて決める。 */
    private var inputMode = InputMode.HIRAGANA

    private val prefs: SharedPreferences by lazy { Prefs.of(this) }

    // ---------------------------------------------------------------- 英語版

    /** 英語版として動いているか（設定の言語。入力欄を開くたびに引き直す）。 */
    private var english = false

    /**
     * 英語版で書いている途中の単語（打った綴りそのまま）。
     * 合成領域（下線付き）に出しておき、空白・記号・候補のタップで確定する。
     */
    private val enWord = StringBuilder()

    /**
     * この入力欄で単語の予測（合成 + 候補バー）を使うか。
     * パスワード・メール・URL・数値の欄や、アプリが候補を断っている欄では使わず、
     * 書いた文字を 1 文字ずつそのまま確定する。
     */
    private var enPredictHere = false

    /** 英語版の定型文（[TextShortcuts]）。設定が変わったら読み直す。 */
    private var enShortcuts: List<TextShortcuts.Shortcut> = emptyList()

    /** 設定で文頭の自動大文字がオンか。 */
    private var enAutoCap = true

    /**
     * 候補の確定で自動的に入れた空白が、カーソルの直前に残っているか。
     *
     * 立っているあいだに「.」「,」などを書いたら空白の前へ詰め（word. ）、
     * スペースを書いたら二重にしない。それ以外の操作が挟まったら落とす。
     */
    private var autoSpaced = false

    /** いまのシフト（次の 1 文字を大文字）が文頭の自動大文字で立ったものか。 */
    private var shiftAuto = false

    /**
     * 自動で立った大文字をシフトストロークで取り消したか。
     * 次に文字を入れるか確定するまで、自動では立て直さない。
     */
    private var autoCapSuppressed = false

    /** 英語辞書はここで初めて開く（日本語版では一度も触らない）。 */
    private val enPredictor: EnglishPredictor by lazy { EnglishPredictor.get(this) }

    /**
     * 表示用の文字列を引く Context（言語を差し替えたもの）。
     * サービス自身の Context は差し替えないので、文字列だけここから引く。
     */
    private var l10n: Context? = null

    private fun str(id: Int): String {
        val context = l10n ?: AppLanguage.wrap(this).also { l10n = it }
        return context.getString(id)
    }

    /** 設定画面での変更を即座に反映する（入力欄を開き直さなくても効く）。 */
    private val prefsListener =
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when (key) {
                Prefs.KEY_HANDEDNESS -> applyLayoutPrefs()
                Prefs.KEY_NET_CONVERT -> netConvertOptedIn = Prefs.isNetworkConvertEnabled(this)
                Prefs.KEY_CONVERT_ENGINE -> onDeviceOnly = Prefs.isOnDeviceOnly(this)
                Prefs.KEY_DEBUG_STROKES ->
                    inputView?.debugStrokes = Prefs.isDebugStrokes(this)
                Prefs.KEY_VOICE_INPUT, Prefs.KEY_VOICE_ENGINE -> syncVoiceAvailability()
                Prefs.KEY_AUTO_LEARNING -> {
                    autoLearning = Prefs.isAutoLearningEnabled(this)
                    // オフにした瞬間に追いかけていた訂正は、覚えずに捨てる
                    if (!autoLearning) learner.reset()
                    // 自動で覚えた字形を認識に使うかどうかも変わる
                    refreshLearnedTemplates()
                }
                // 設定画面で購入・復元した直後に、入力欄を開き直さなくても鍵が開く
                Prefs.KEY_PREMIUM_PURCHASED -> if (syncEntitlement() && english) {
                    // 英単語の予測の可否も変わる。書きかけの単語は確定してから切り替える
                    flushComposing()
                    applyEnglishPrefs(currentInputEditorInfo)
                }
                Prefs.KEY_LANGUAGE -> onLanguageChanged()
                Prefs.KEY_PAD_THEME, Prefs.KEY_PAD_COLOR_MODE -> recreateInputView()
                Prefs.KEY_TEXT_SHORTCUTS ->
                    enShortcuts = if (enPredictHere) TextShortcuts.load(this) else emptyList()
                Prefs.KEY_EN_AUTO_CAP, Prefs.KEY_EN_PREDICT -> if (english) {
                    // 予測を切り替える前に、書きかけの単語は確定しておく
                    flushComposing()
                    applyEnglishPrefs(currentInputEditorInfo)
                    updateAutoShift()
                }
            }
        }
    private var symbolMode = SymbolMode.NORMAL

    private var inputView: UniStrokeView? = null

    /** 未確定ローマ字（例: "k"）。 */
    private val romaji = StringBuilder()

    /** かなに確定済みだが、まだアプリへコミットしていない文字列。 */
    private val kana = StringBuilder()

    /**
     * いまアプリ側に合成領域（下線付きの未確定表示）を出しているか。
     *
     * [clearComposing] が選択範囲を巻き込んで消さないようにするために持つ。
     * setComposingText は合成領域が無いと選択範囲の置換として働くので、
     * 「出していないのに空文字で消しに行く」ことがあってはいけない。
     */
    private var composingShown = false

    /**
     * [composingShown] が「どの InputConnection に対しての話か」。
     *
     * 入力欄が切り替わると currentInputConnection は別インスタンスになる。
     * 記録した接続と違うものが返ってきたときに合成領域を出しているつもりで
     * setComposingText("") を投げると、**新しい入力欄の選択範囲を消す**。
     * そのため「所有者が一致するときだけ出している」と見なし、
     * 一致しないときは記録を捨てて何も送らない（安全側に倒す）。
     */
    private var composingOwner: InputConnection? = null

    // --------------------------------------------------- 自動アルファベット化

    /**
     * いまの単語で打たれた生のローマ字（ストロークそのままの ASCII）。
     *
     * かなへ変換したあとでも元の綴りへ巻き戻せるように、単語単位で持っておく。
     * 単語の区切り（スペース・変換確定・リターン・モード切替など）でクリアする。
     */
    private val wordRaw = StringBuilder()

    /**
     * この単語を英字として扱っているか（[RomajiConverter.looksNonJapanese] が真になった）。
     *
     * 日本語のローマ字として明らかに無理のある綴り（"str" など）を打ったときだけ立つ。
     * 立っている間はかな変換をやめ、[wordRaw] をそのまま未確定として見せる。
     * 候補バーには「かな解釈」も残すので、誤判定でも 1 タップで戻れる。
     */
    private var autoLatin = false

    // ------------------------------------------------------------ 確定アンドゥ

    /**
     * 直前にアプリへ確定した内容。バックスペース 1 回で確定前へ戻すために覚えておく。
     *
     * [surface] が実際にコミットした文字列、[reading] が戻すときの読み（ひらがな）。
     * 「直前」は厳密に「確定のあと何も入力していない」こと ―― ストローク・カーソル移動・
     * 全選択・モード切替・入力欄の変更のいずれかが挟まったら [clearUndo] で捨てる。
     */
    private class CommitUndo(val surface: String, val reading: String)

    private var lastCommit: CommitUndo? = null

    /**
     * こちらが選択した範囲（長押しの直前確定選択）。
     * 全選択ボタンの 2 回目タップで「消してよい選択か」を判定するのに使う。
     */
    private var ownSelection: Pair<Int, Int>? = null

    /** 確定を記録する。[reading] が空なら戻す先が無いので覚えない。 */
    private fun noteCommit(surface: String, reading: String) {
        lastCommit = if (surface.isEmpty() || reading.isEmpty()) {
            null
        } else {
            CommitUndo(surface, reading)
        }
    }

    /**
     * 確定アンドゥと「こちらが選択した範囲」を無効にする。
     * 無効化の条件は両者で同じ（確定・選択の直後でなくなったら捨てる）。
     */
    private fun clearUndo() {
        lastCommit = null
        ownSelection = null
    }

    /**
     * 直前の確定を取り消して、確定前のひらがな合成状態へ戻す。
     * 戻せたら true。
     *
     * 確定した文字列をアプリから削除し、元の読みを composing として復元する。
     * 文節ごとに確定した場合は、直前に確定した文節ぶんだけが戻る
     * （残りの未確定文節には触らない）。
     */
    private fun undoLastCommit(ic: InputConnection): Boolean {
        val undo = lastCommit ?: return false
        clearUndo()
        // 変換中や合成中に呼ばれることは無い（呼び出し側で弾いている）が、
        // 念のため合成を閉じてから削除する。
        clearComposing(ic)
        // **消す前に、カーソル直前が本当にその文字列か確かめる。**
        //
        // 記録とアプリ側の実体が 1 文字でもずれていると、
        // deleteSurroundingText(surface.length) は「余分な文字 + surface の後ろ側」を
        // 消し、そのあと reading を合成として挿し直すので、
        // surface の先頭が残って **1 回につき 1 文字ずつ増える**。
        // これが「一文字ずつ文字が増えていく」の壊れ方そのもの。
        // 同じ lastCommit を使う [selectLastCommit] は元からこの確認をしている。
        val before = ic.getTextBeforeCursor(undo.surface.length, 0)
        if (before?.toString() != undo.surface) return false
        if (!ic.deleteSurroundingText(undo.surface.length, 0)) return false
        if (english) {
            // 候補で確定した単語を、打っていた綴りの合成へ戻す
            enWord.setLength(0)
            enWord.append(undo.reading)
            updateComposing()
            scheduleLiveSuggest()
            updateAutoShift()
            return true
        }
        kana.setLength(0)
        kana.append(undo.reading)
        romaji.setLength(0)
        endWord()
        updateComposing()
        scheduleLiveSuggest()
        syncView()
        return true
    }

    // ------------------------------------------------------------- 漢字変換

    private val converter = GoogleConvertClient()

    /**
     * 圏外・通信失敗・オフライン設定のときに肩代わりする端末内変換。
     * 辞書 assets を開けない端末では null になり、その場合は従来どおり
     * 履歴と内蔵フレーズ辞書だけで動く。
     */
    private var onDevice: OnDeviceConverter? = null

    /**
     * プレミアム機能（音声入力・拡張辞書・書き癖の学習・英単語の予測と定型文・テーマ）を使ってよいか。
     *
     * 購入済みか試用中なら true。入力欄を開くたびに [syncEntitlement] で引き直す。
     * ここで見るのは設定に残っている結果だけで、Google Play へは問い合わせない
     * （問い合わせはアプリの画面側の仕事。入力中に通信しない方針は変わらない）。
     * **基本の入力はこのフラグに関係なく常に動く。**
     */
    private var premiumUnlocked = true

    /** いま候補バーに出ている変換候補が端末内辞書由来か（「端末内」チップの出し分け）。 */
    private var candidatesFromOnDevice = false

    private var segments: List<GoogleConvertClient.Segment> = emptyList()
    private var choices: IntArray = IntArray(0)
    private var activeSegment = 0

    // ------------------------------------------------- ネット変換のオプトイン

    /**
     * 通信の可否は 2 段で判定する。両方が真のときだけ外へ出す。
     *
     *  1. [netConvertOptedIn]   … ユーザーが設定で明示的に有効化したか（既定 false）
     *  2. [netConvertAllowedHere] … いま開いている入力欄で送ってよいか
     *
     * 2 を分けているのは、オプトイン済みでもパスワード欄などでは送らないため。
     * かなモードへ手動で切り替えられても通らないハードな禁止として効かせる。
     */
    private var netConvertOptedIn = false
    private var netConvertAllowedHere = false

    /** この入力欄で入力履歴を学習してよいか（シークレットタブ等では false）。 */
    private var learningAllowedHere = true

    /** 設定で「端末内のみ」が選ばれているか。 */
    private var onDeviceOnly = false

    /**
     * 実際に通信してよいか。
     * オプトイン・入力欄・エンジン設定の 3 つがすべて許して初めて外へ出す。
     */
    private val networkConvertOk: Boolean
        get() = netConvertOptedIn && netConvertAllowedHere && !onDeviceOnly

    /** スペースで入る「文節編集モード」かどうか。 */
    private val converting: Boolean get() = segments.isNotEmpty()

    // ------------------------------------------------------- 自動変換候補

    private val handler = Handler(Looper.getMainLooper())

    /** 自動候補の元になった読み。合成内容が変わったら無効。 */
    private var liveReading: String = ""

    /** 自動候補の元データ（スペースを押したときに再リクエストせず流用する）。 */
    private var liveSegments: List<GoogleConvertClient.Segment> = emptyList()

    /** 候補バーに出す全文候補。タップで全文確定。 */
    private var liveCandidates: List<PredictionEngine.Candidate> = emptyList()

    /** Google Suggest の結果（読みごと）。 */
    private var suggestReading: String = ""
    private var suggestResults: List<String> = emptyList()

    private lateinit var prediction: PredictionEngine

    private val liveSuggestRunnable = Runnable { requestLiveSuggest() }

    // --------------------------------------------------------- 書き癖の学習

    private lateinit var personalStore: PersonalTemplateStore
    private lateinit var learner: StrokeLearner

    /**
     * 書き癖の自動学習を使うか（[Prefs.isAutoLearningEnabled]）。
     * オフのあいだは新しく覚えず、自動で覚えた字形も認識に使わない
     * （トレーニングで登録した字形は使い続ける）。
     */
    private var autoLearning = true

    // ------------------------------------------------------------- 音声入力

    private lateinit var voice: VoiceInput

    /**
     * この入力欄で音声入力してよいか。
     *
     * パスワード欄では端末内認識であっても許さない（声に出させること自体が危ない）。
     * さらに、音声を端末外へ出す経路（[VoiceInput.Ready.SERVICE]）は
     * ネット変換とまったく同じ基準（[netConvertAllowedHere]）でも止める。
     */
    private var voiceAllowedHere = true

    /** 録音〜結果待ちの最中か（案内バナーだけ出ている状態は含まない）。 */
    private var voiceActive = false

    /** いまのセッションが端末内認識か（表示を実態に合わせるために持つ）。 */
    private var voiceOnDevice = false

    /** 何らかのバナー（録音中・認識中・案内）を出しているか。 */
    private var voiceBannerShown = false

    /**
     * このセッションが連続入力か（開始時の設定で決め、途中では変えない）。
     *
     * 連続入力では 1 回の長押しで、「音声終了」と言うか ✕ を押すまで聞き続ける。
     * ハンズフリーで使うための挙動なので、**始めるとき以外はマイクを開けない**という
     * 原則（長押しが唯一の入口）は変えていない。
     */
    private var voiceContinuous = false

    /** 連続入力で「何も話されなかった」が続いた回数。続いたら自動で終わる。 */
    private var voiceSilentRounds = 0

    /** 音声で最後に確定した文字列（「取り消し」で消す対象）。 */
    private var lastVoiceCommit: String? = null

    /** 聞き取った発話の前に置く文字（英語版の空白。[voiceLeadHere]）。 */
    private var voiceLead = ""

    /** 聞き取り途中の文字列（未確定表示に出しているもの）。発話の区切りごとに空へ戻す。 */
    private var voicePartial = ""

    /** 発話が終わり、認識結果を待っているところか。 */
    private var voiceAwaitingResult = false

    /**
     * 発話の途中で手書きされた、結果のうしろへ付ける文字（[onVoiceStroke]）。
     * 改行ストロークは '\n' で持つ。認識結果が確定したあとに続けて入れる。
     */
    private val voiceTail = StringBuilder()

    /** 案内バナーを一定時間で閉じるためのタイマー。 */
    private val voiceNoticeRunnable = Runnable { hideVoiceBanner() }

    /** 連続入力で次の発話を聞き始めるためのタイマー。 */
    private val voiceRestartRunnable = Runnable { restartVoiceListening() }

    // ------------------------------------------------------------ lifecycle

    override fun onCreate() {
        super.onCreate()
        // プロセス内で共有する唯一のインスタンスを使う（トレーニング画面と同じ実体）
        personalStore = PersonalTemplateStore.get(this)
        autoLearning = Prefs.isAutoLearningEnabled(this)
        prediction = PredictionEngine.get(this)
        english = AppLanguage.isEnglish(this)
        // 辞書を開く前に決めておく（拡張辞書を使うかどうかがこれで変わる）
        premiumUnlocked = Entitlement.isUnlocked(this)
        // 辞書はメモリマップするだけなのでここで開いてよい（展開もパースもしない）
        onDevice = OnDeviceConverter.get(this)
        // 実体（認識器・マイク）は長押しで始めるまで作らない。
        // 設定の変更通知（KEY_VOICE_*）から触るので、購読より先に用意しておく。
        voice = VoiceInput(this)
        prefs.registerOnSharedPreferenceChangeListener(prefsListener)
        learner = StrokeLearner(personalStore).apply {
            guardProvider = { setName ->
                // 衝突ガードは標準テンプレートのみで判定する
                val zone = if (setName == PersonalTemplateStore.SET_NUMBER) Zone.NUMBER else Zone.ALPHA
                StrokeRecognizer(StrokeTemplates.templatesFor(zone, SymbolMode.NORMAL))
            }
            onPromoted = { refreshLearnedTemplates() }
        }
    }

    override fun onCreateInputView(): View {
        val view = UniStrokeView(this)
        view.listener = this
        personalStore.reloadIfChanged()
        view.personalTemplates = { setName -> personalStore.templatesFor(setName, autoLearning) }
        view.learnedSymbols = personalStore.learnedSymbols(autoLearning)
        view.debugStrokes = Prefs.isDebugStrokes(this)
        view.premiumNotice = !premiumUnlocked
        view.english = english
        inputView = view
        applyLayoutPrefs()
        makeWindowTransparent()
        syncVoiceAvailability()
        syncView()
        return view
    }

    /**
     * 入力欄が変わった（= InputConnection が別インスタンスになった）。
     *
     * onStartInputView より先に必ず呼ばれる。ここで合成領域と確定の記録を
     * 落としておかないと、前の欄の状態のまま新しい欄を触ってテキストを壊す。
     * 新旧どちらの接続にも触らない（記録を捨てるだけ）。
     */
    override fun onStartInput(info: EditorInfo?, restarting: Boolean) {
        super.onStartInput(info, restarting)
        // 入力欄が変わったら録音も打ち切る（前の欄のつもりで喋った内容を持ち越さない）
        endVoice()
        noteComposingGone()
        clearUndo()
    }

    /** 接続が外れた。触れない接続なので記録だけ落とす。 */
    override fun onUnbindInput() {
        endVoice()
        noteComposingGone()
        clearUndo()
        super.onUnbindInput()
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        // 言語は設定画面で変えられる。入力欄を開くたびに引き直す。
        syncLanguage()
        // 入力欄の種類に応じて開始モードを決める。
        // かなに向かない欄（パスワード・メール・URL・数値など）は英字で開く。
        // 英語版はかな入力を持たないので常に英字。
        inputMode = if (english || isLatinOnlyField(info)) InputMode.LATIN else savedMode()
        applyEnglishPrefs(info)
        // 通信と学習の可否は入力欄ごとに引き直す（前の欄の判定を持ち越さない）。
        // 入力欄が変わったら前の欄の確定は取り消せない
        clearUndo()
        netConvertOptedIn = Prefs.isNetworkConvertEnabled(this)
        onDeviceOnly = Prefs.isOnDeviceOnly(this)
        netConvertAllowedHere = !isNoNetworkField(info)
        learningAllowedHere = !noPersonalizedLearning(info)
        voiceAllowedHere = !isPasswordField(info)
        // 試用期間はこのあいだに切れているかもしれない。音声の可否より先に引き直す。
        syncEntitlement()
        syncVoiceAvailability()
        // 別プロセスで書き換わっていた場合に備えて読み直す（同一プロセスならシングルトンで既に最新）。
        personalStore.reloadIfChanged()
        prediction.reloadIfChanged()
        if (english) enPredictor.reloadIfChanged()
        inputView?.debugStrokes = Prefs.isDebugStrokes(this)
        // 認識器のキャッシュは必ず作り直す。データが同じ実体でも、
        // UniStrokeView 側は古いテンプレートで組んだ認識器を握ったままなので、
        // reloadIfChanged() の戻り値で条件分岐してはいけない。
        refreshLearnedTemplates()
        // 大画面で畳んだパネルは、URL 欄・検索欄を新しく触ったときだけ自動で戻す。
        // 同じ欄の入力し直し（restarting）では戻さない。1 画面のときは畳んだ状態に触らない。
        if (!restarting && isExpandedScreen() && isUrlOrSearchField(info) &&
            Prefs.isPanelMinimized(this)
        ) {
            Prefs.setPanelMinimized(this, false)
        }
        applyLayoutPrefs()
        makeWindowTransparent()
        resetAll()
        // 文頭で開いた欄なら、最初の 1 文字を大文字にする
        updateAutoShift()
    }

    // ------------------------------------------------------- 英語版の切り替え

    /**
     * 言語（日本語版 / 英語版）を引き直してビューへ渡す。変わっていたら true。
     * 文字列を引く Context も言語ごとに作り直すので、ここで捨てておく。
     */
    private fun syncLanguage(): Boolean {
        val now = AppLanguage.isEnglish(this)
        l10n = null
        inputView?.english = now
        if (now == english) return false
        english = now
        return true
    }

    /** 設定画面で言語が切り替えられた。 */
    private fun onLanguageChanged() {
        // 書きかけは、切り替える前の言語のまま確定しておく（かなの合成と英単語の合成は別物）
        finishConversionIfAny()
        flushComposing()
        if (!syncLanguage()) return
        val info = currentInputEditorInfo
        inputMode = if (english || isLatinOnlyField(info)) InputMode.LATIN else savedMode()
        applyEnglishPrefs(info)
        resetAll()
        updateAutoShift()
    }

    /**
     * 英語版の設定と、この入力欄で単語の予測を使ってよいかを引き直す。
     *
     * 英単語の予測（と、その候補に出る定型文）はプレミアム。試用が終わって未購入なら
     * 書いた文字を 1 文字ずつそのまま確定する（予測をオフにしたときと同じ）。
     * 日本語版の予測変換は基本の入力なので、ここに関係なく動く。
     */
    private fun applyEnglishPrefs(info: EditorInfo?) {
        enAutoCap = Prefs.isEnglishAutoCap(this)
        enPredictHere = english && premiumUnlocked &&
            Prefs.isEnglishPrediction(this) && allowsPrediction(info)
        enShortcuts = if (enPredictHere) TextShortcuts.load(this) else emptyList()
    }

    /**
     * 単語の予測を出してよい入力欄か。
     *
     * 英単語が入るとは限らない欄（パスワード・メール・URL・数値など）と、
     * アプリが候補を断っている欄（[InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS]）、
     * 素性の分からない欄では出さない。そこでは書いた文字をそのまま確定する。
     */
    private fun allowsPrediction(info: EditorInfo?): Boolean {
        val type = info?.inputType ?: return false
        if (type == InputType.TYPE_NULL) return false
        if (isLatinOnlyField(info)) return false
        return (type and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS) == 0
    }

    /**
     * 英語版の文頭の自動大文字。カーソル位置を見て、シフト（次の 1 文字を大文字）を
     * 立てたり下ろしたりする。確定・カーソル移動・入力欄の切り替えのたびに呼ぶ。
     *
     * 手で立てたシフトと CapsLock には触らない。大文字にするかどうかの判断は
     * 入力欄の指定に従う（[cursorWantsCaps]）。
     */
    private fun updateAutoShift() {
        if (!english) return
        if (shift == Shift.LOCK) return
        if (shift == Shift.ONCE && !shiftAuto) return
        val want = enAutoCap && !autoCapSuppressed && cursorWantsCaps()
        if (want == (shift == Shift.ONCE)) return
        shift = if (want) Shift.ONCE else Shift.OFF
        shiftAuto = want
        syncView()
    }

    /**
     * いまのカーソル位置で、次の 1 文字を大文字にすべきか。
     *
     * 入力欄が「文頭を大文字に」などを指定しているときだけ真になる
     * （ユーザー名やメールアドレスの欄で勝手に大文字にしない）。
     * 単語の途中では、すべて大文字を求める欄を除いて偽。
     */
    private fun cursorWantsCaps(): Boolean {
        val type = currentInputEditorInfo?.inputType ?: return false
        if ((type and InputType.TYPE_MASK_CLASS) != InputType.TYPE_CLASS_TEXT) return false
        if ((type and InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS) != 0) return true
        if (enWord.isNotEmpty()) return false
        val ic = currentInputConnection ?: return false
        return runCatching { ic.getCursorCapsMode(type) }.getOrDefault(0) != 0
    }

    /**
     * カーソルが動いた。英語版でだけ使う。
     *
     *   合成が無い … 文頭の自動大文字を引き直す
     *   合成中     … カーソルが合成中の単語の末尾から離れたら（＝アプリ側で別の場所を
     *                タップされたら）、その単語はそこで確定したものとして手放す。
     *                持ち続けると、次の 1 文字で離れた場所の単語を書き換えてしまう。
     */
    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int,
    ) {
        super.onUpdateSelection(
            oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd,
        )
        if (!english) return
        if (enWord.isEmpty()) {
            updateAutoShift()
            return
        }
        if (candidatesEnd >= 0 && (newSelStart != candidatesEnd || newSelEnd != candidatesEnd)) {
            abandonEnglishWord()
        }
    }

    /** 合成中の英単語を、いまある場所にそのまま確定させて手放す。 */
    private fun abandonEnglishWord() {
        enWord.setLength(0)
        handler.removeCallbacks(liveSuggestRunnable)
        clearLiveSuggest()
        currentInputConnection?.let { if (composingShownOn(it)) it.finishComposingText() }
        noteComposingGone()
        clearUndo()
        autoSpaced = false
        learner.onOther(System.currentTimeMillis())
        updateAutoShift()
    }

    /**
     * 利き手と画面の展開状態、そして大画面でのパネル位置をビューへ渡す。
     * 展開判定は smallestScreenWidthDp。Fold の内側画面（sw600dp 以上）では効き、
     * 通常のスマホは横向きにしても sw が変わらないので効かない。
     */
    private fun applyLayoutPrefs() {
        val view = inputView ?: return
        val leftHanded = Prefs.isLeftHanded(this)
        view.leftHanded = leftHanded
        view.expandedScreen = isExpandedScreen()
        view.panelXRatio = Prefs.panelXRatio(this, leftHanded)
        view.panelYRatio = Prefs.panelYRatio(this)
        view.panelMinimized = Prefs.isPanelMinimized(this)
    }

    /** 大画面でパネルをドラッグして置き直した。次に開くときも同じ場所へ出す。 */
    override fun onPanelMoved(xRatio: Float, yRatio: Float) {
        Prefs.setPanelPosition(this, xRatio, yRatio)
    }

    /** 展開レイアウト（Fold の内側画面など、sw600dp 以上）か。 */
    private fun isExpandedScreen(): Boolean =
        resources.configuration.smallestScreenWidthDp >= EXPANDED_MIN_SW_DP

    /**
     * URL 欄・検索欄か。大画面で畳んだパネルを、こうした欄を触ったときだけ自動で戻すのに使う。
     * URL 欄は inputType が URI の欄、検索欄はリターンが「検索」「移動」になる欄
     * （ブラウザのアドレスバーや、アプリ・ウェブページの検索ボックス）。
     */
    private fun isUrlOrSearchField(info: EditorInfo?): Boolean {
        if (info == null) return false
        val type = info.inputType
        if ((type and InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_TEXT &&
            (type and InputType.TYPE_MASK_VARIATION) == InputType.TYPE_TEXT_VARIATION_URI
        ) {
            return true
        }
        if ((info.imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0) return false
        return when (info.imeOptions and EditorInfo.IME_MASK_ACTION) {
            EditorInfo.IME_ACTION_SEARCH, EditorInfo.IME_ACTION_GO -> true
            else -> false
        }
    }

    /** 大画面でパネルを畳んだ／戻した。次にタップするまで、閉じても画面が変わっても保つ。 */
    override fun onPanelMinimizedChanged(minimized: Boolean) {
        Prefs.setPanelMinimized(this, minimized)
    }

    /**
     * かな入力に向かない入力欄か。
     * 一般的な IME と同じく、パスワード / メールアドレス / URL / 数値 / 電話 / 日時は英数で開く。
     */
    private fun isLatinOnlyField(info: EditorInfo?): Boolean {
        val type = info?.inputType ?: return false
        return when (type and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_NUMBER,
            InputType.TYPE_CLASS_PHONE,
            InputType.TYPE_CLASS_DATETIME,
            -> true

            InputType.TYPE_CLASS_TEXT -> when (type and InputType.TYPE_MASK_VARIATION) {
                InputType.TYPE_TEXT_VARIATION_PASSWORD,
                InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
                InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
                InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
                InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS,
                InputType.TYPE_TEXT_VARIATION_URI,
                InputType.TYPE_TEXT_VARIATION_FILTER,
                -> true

                else -> false
            }

            else -> false
        }
    }

    /**
     * この入力欄の内容を外部へ送ってはいけないか。
     *
     * [isLatinOnlyField] が「かなで開かない欄」という UI の都合なのに対し、
     * こちらはユーザーが手動でかなへ切り替えても通信を許さないハードな禁止。
     * 素性が分からない欄は送らない側に倒す。
     */
    private fun isNoNetworkField(info: EditorInfo?): Boolean {
        if (info == null) return true
        if (info.inputType == InputType.TYPE_NULL) return true
        if (noPersonalizedLearning(info)) return true
        return isLatinOnlyField(info)
    }

    /**
     * アプリ側が「学習するな」と指定しているか。
     * ブラウザのシークレットタブなどが立てる（API 26+）。
     */
    private fun noPersonalizedLearning(info: EditorInfo?): Boolean =
        ((info?.imeOptions ?: 0) and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING) != 0

    /**
     * パスワード欄か。
     *
     * 音声入力はここでは一切使わせない。端末内認識で外へ出ないとしても、
     * 「パスワードを声に出す」こと自体が周囲に対して危ないため、
     * エンジンの種類によらないハードな禁止として効かせる。
     */
    private fun isPasswordField(info: EditorInfo?): Boolean {
        val type = info?.inputType ?: return false
        val variation = type and InputType.TYPE_MASK_VARIATION
        return when (type and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_TEXT ->
                variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                    variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD

            InputType.TYPE_CLASS_NUMBER ->
                variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD

            else -> false
        }
    }

    /**
     * 入力履歴に積む。学習が禁止された欄では何もしない。
     * 日付候補（「きょう」-> 2026/10/06 など）を含む確定も覚えない。
     * 覚えると翌日に古い日付が予測として出てしまう。
     */
    private fun recordHistory(reading: String, surface: String, now: Long) {
        if (!learningAllowedHere) return
        if (DateCandidates.containsGenerated(surface, now)) return
        prediction.record(reading, surface, now)
    }

    /** 前回使っていたモード。記録が無ければ「かな」。 */
    private fun savedMode(): InputMode {
        val name = prefs.getString(Prefs.KEY_LAST_INPUT_MODE, null) ?: return InputMode.HIRAGANA
        return runCatching { InputMode.valueOf(name) }.getOrDefault(InputMode.HIRAGANA)
    }

    /**
     * ユーザーが明示的に切り替えたモードだけを記憶する。
     * 入力欄の都合で英字にした場合は記録しない（普通の欄へ戻ったらかなに戻したいため）。
     */
    private fun persistMode() {
        prefs.edit().putString(Prefs.KEY_LAST_INPUT_MODE, inputMode.name).apply()
    }

    /** 個人テンプレートを認識器へ反映し直す。 */
    private fun refreshLearnedTemplates() {
        inputView?.refreshPersonalTemplates()
        inputView?.learnedSymbols = personalStore.learnedSymbols(autoLearning)
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        // 入力ビューを畳むときにマイクを掴んだままにしない
        endVoice()
        flushComposing()
        super.onFinishInputView(finishingInput)
    }

    override fun onFinishInput() {
        super.onFinishInput()
        resetAll()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 端末の言語が変わったかもしれない（言語の設定が「端末に合わせる」のとき）
        if (AppLanguage.isEnglish(this) != english) onLanguageChanged() else l10n = null
        // 折りたたみ / 展開の切り替えでパネル配置が変わる
        applyLayoutPrefs()
    }

    override fun onDestroy() {
        runCatching { prefs.unregisterOnSharedPreferenceChangeListener(prefsListener) }
        // ここで save() してはいけない。IME が持っている内容が古い場合、
        // トレーニング画面などが書いた新しい内容を巻き戻してしまう。
        // 変更時に都度 save() 済みなので何もしない。
        handler.removeCallbacks(liveSuggestRunnable)
        handler.removeCallbacks(voiceNoticeRunnable)
        handler.removeCallbacks(voiceRestartRunnable)
        voice.release()
        converter.shutdown()
        // 端末内エンジンはプロセスで 1 つを共有している（OnDeviceConverter.get）。
        // ここで止めると、同じプロセスで IME が作り直されたとき（キーボードを切り替えて
        // 戻したときなど）に止まったエンジンを受け取り、最初の変換で
        // RejectedExecutionException で落ちる。自分の依頼の結果を捨てるだけにする。
        onDevice?.cancel()
        super.onDestroy()
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    /**
     * 展開レイアウトのときは「フローティング IME」として振る舞う。
     *
     * - contentTopInsets / visibleTopInsets をビュー高さにして、背後のアプリを縮めない
     * - touchableRegion をパネル（＋候補バー＋つまみ）だけに限定して、
     *   パネル外のタッチを背後のアプリへ素通しする
     *
     * 展開時のビューは画面いっぱいの高さを持つ（その中でパネルが動く）ので、
     * ここで渡す高さもそのまま画面の高さになる。塗るのもタッチを取るのも
     * パネルの矩形だけなので、残りは背後のアプリがそのまま見えて操作もできる。
     *
     * 1 画面（通常のスマホ・Fold の外側）では既定のドッキング動作のままにする。
     */
    override fun onComputeInsets(outInsets: Insets) {
        super.onComputeInsets(outInsets)
        val view = inputView ?: return
        if (!view.expandedScreen || view.height <= 0) return

        val h = view.height
        // 背後のアプリは全画面のまま。IME はその上にかぶさるだけ。
        outInsets.contentTopInsets = h
        outInsets.visibleTopInsets = h
        outInsets.touchableInsets = Insets.TOUCHABLE_INSETS_REGION
        view.fillTouchableRegion(outInsets.touchableRegion)
    }

    /**
     * IME ウィンドウ自体の背景を透明にする。
     * アプリのテーマが windowBackground に不透明色を指定しているため、
     * これを消さないとパネル外を透過させられない。
     */
    private fun makeWindowTransparent() {
        val w = window?.window ?: return
        w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        w.findViewById<View>(android.R.id.inputArea)?.let { area ->
            area.setBackgroundColor(Color.TRANSPARENT)
            (area.parent as? View)?.setBackgroundColor(Color.TRANSPARENT)
        }
    }

    private fun resetAll() {
        if (::learner.isInitialized) learner.onOther(System.currentTimeMillis())
        endVoice()
        handler.removeCallbacks(liveSuggestRunnable)
        cancelConversion(restoreKana = false)
        clearLiveSuggest()
        inputView?.hideOverlay()
        romaji.setLength(0)
        kana.setLength(0)
        enWord.setLength(0)
        autoSpaced = false
        shiftAuto = false
        autoCapSuppressed = false
        endWord()
        clearUndo()
        shift = Shift.OFF
        tempLatin = TempLatin.NONE
        symbolMode = SymbolMode.NORMAL
        currentInputConnection?.let { clearComposing(it) }
        syncView()
    }

    // ------------------------------------------------------- symbol dispatch

    override fun onSymbol(symbol: String, stroke: List<Pt>, zone: Zone) {
        val ic = currentInputConnection ?: return
        // 音声入力中の手書きは、文末に付くもの（句読点・改行・バックスペースなど）だけを
        // 受け付ける。音声入力は止めない。
        if (voiceActive) {
            onVoiceStroke(ic, symbol, zone)
            return
        }
        stopVoiceForOtherInput()
        // 確定アンドゥが効くのは「確定の直後のバックスペース」だけ。
        // 他のストロークが 1 つでも挟まったら、以降は普通のバックスペースに戻す。
        if (symbol != StrokeTemplates.BACKSPACE) clearUndo()
        lastStroke = stroke
        lastZone = zone

        if (symbol == UniStrokeView.UNRECOGNIZED) {
            // 認識できなかった。記号シフト中なら 1 ストロークで解除する。
            if (symbolMode != SymbolMode.NORMAL) {
                symbolMode = SymbolMode.NORMAL
                syncView()
            }
            return
        }

        if (symbol == StrokeTemplates.TAP) {
            when (symbolMode) {
                SymbolMode.NORMAL -> {
                    symbolMode = SymbolMode.PUNCTUATION
                }
                SymbolMode.PUNCTUATION -> {
                    symbolMode = SymbolMode.NORMAL
                    emitSymbol(ic, ".")
                }
                SymbolMode.EXTENDED -> {
                    symbolMode = SymbolMode.NORMAL
                    emitSymbol(ic, "•")
                }
            }
            syncView()
            return
        }

        if (symbolMode != SymbolMode.NORMAL) {
            val mode = symbolMode
            symbolMode = SymbolMode.NORMAL
            when (symbol) {
                // 記号シフト中の右->左横線はモード解除だけ（チャート通り）
                StrokeTemplates.BACKSPACE -> Unit
                StrokeTemplates.TAB -> {
                    flushComposing()
                    commitFinal(ic, "\t")
                }
                else -> emitSymbol(ic, symbol)
            }
            syncView()
            return
        }

        when (symbol) {
            StrokeTemplates.SHIFT -> { learner.onOther(System.currentTimeMillis()); onShiftStroke() }
            // 「＼」は常に Extended Shift
            StrokeTemplates.EXT_SHIFT -> enterExtended()
            // 「／」（右上スワイプ）は abc なら Extended、かななら ひらがな ⇄ カタカナ。
            // かなモードでは右上スワイプ = カナ切替を優先し、Extended へは「＼」だけで入る。
            StrokeTemplates.EXT_SHIFT_ALT ->
                if (inputMode == InputMode.LATIN) {
                    enterExtended()
                } else {
                    learner.onOther(System.currentTimeMillis())
                    onKanaScriptToggle()
                }
            StrokeTemplates.SPACE -> { learner.onOther(System.currentTimeMillis()); onSpace(ic) }
            StrokeTemplates.BACKSPACE -> onBackspace(ic)
            StrokeTemplates.RETURN -> { learner.onOther(System.currentTimeMillis()); onReturn(ic) }
            StrokeTemplates.TAB -> {
                flushComposing()
                commitFinal(ic, "\t")
            }
            else -> onCharacter(ic, symbol)
        }
    }

    /** 直近ストロークの生データ（訂正学習に使う）。 */
    private var lastStroke: List<Pt> = emptyList()
    private var lastZone: Zone = Zone.ALPHA

    /** 文字が 1 つ入力された。訂正シーケンスの追跡に流す。 */
    private fun noteCharacterTyped(symbol: String) {
        if (symbolMode != SymbolMode.NORMAL) return
        if (lastStroke.size < 2) return
        // 新しい書き癖を覚えるのはプレミアム。覚え済みのものは引き続き認識に使う。
        // 自動学習をオフにしているあいだは訂正を追いかけない
        if (!autoLearning) return
        if (!premiumUnlocked) return
        learner.onCharacter(
            StrokeLearner.Input(symbol, lastStroke, learnerSetName()),
            System.currentTimeMillis(),
        )
    }

    private fun learnerSetName(): String =
        if (lastZone == Zone.NUMBER) PersonalTemplateStore.SET_NUMBER
        else PersonalTemplateStore.SET_ALPHA

    /** 記号（punctuation / extended）をアプリへ送る。 */
    private fun emitSymbol(ic: InputConnection, symbol: String) {
        learner.onOther(System.currentTimeMillis())
        if (english) {
            emitEnglishSymbol(ic, symbol)
            return
        }
        // どちらの入力窓で書いたかで全角/半角を切り分ける。
        //   数字窓: 数字と同じ扱い。半角のまま確定し、変換にも関わらせない。
        //   かな窓: 全角にする。
        // 自動英字化中の単語は ASCII として扱っているので、記号も半角のままにする。
        val kanaMode = inputMode != InputMode.LATIN && !autoLatin && lastZone != Zone.NUMBER
        val text = if (kanaMode) toZenkakuSymbol(symbol) else symbol
        // かなモードの全角記号は「読みの一部」。確定させず合成へ足す。
        // 「ー」は読みそのもの（こーひー -> コーヒー）だし、
        // 「、」「。」「？」「！」も付けたまま変換できるのが普通の日本語 IME の動き。
        if (kanaMode && isKanaComposingSymbol(text)) {
            appendSymbolToComposing(text)
            return
        }
        finishConversionIfAny()
        flushComposing()
        commitFinal(ic, text)
    }

    /**
     * 英語版の記号。
     *
     *   アポストロフィ … 単語の途中なら綴りの一部として合成に残す（don't）
     *   . , ! ? : ;    … 候補の確定で入れた空白が直前にあれば、その前へ詰める。
     *                    「word 」に「.」で「word. 」（空白は記号のうしろへ回る）
     *   それ以外       … 書きかけの単語を確定してから、そのまま入れる
     */
    private fun emitEnglishSymbol(ic: InputConnection, symbol: String) {
        if (symbol == EnglishText.APOSTROPHE && enWord.isNotEmpty()) {
            enWord.append(symbol)
            updateComposing()
            scheduleLiveSuggest()
            return
        }
        val tight = autoSpaced && symbol.length == 1 &&
            EnglishText.TIGHT_PUNCTUATION.indexOf(symbol[0]) >= 0
        autoSpaced = false
        flushComposing()
        // 消す前に、直前が本当に空白か確かめる（記録とアプリ側の実体がずれていたら触らない）
        if (tight && ic.getTextBeforeCursor(1, 0)?.toString() == " ") {
            ic.deleteSurroundingText(1, 0)
            commitFinal(ic, "$symbol ")
            autoSpaced = true
            return
        }
        commitFinal(ic, symbol)
    }

    /**
     * かな窓で書いた記号の全角形。
     *
     * 日本語の記号として別字になるもの（。、ー？！〜）は専用の対応で、
     * それ以外の ASCII 記号は機械的に全角形（U+FF01〜）へ写す。
     * 全角形を持たない記号（Extended の ° × ÷ など）はそのまま。
     */
    private fun toZenkakuSymbol(symbol: String): String = when (symbol) {
        "." -> "。"
        "," -> "、"
        "-" -> "ー"
        "?" -> "？"
        "!" -> "！"
        // 波ダッシュ U+301C。全角チルダ U+FF5E ではない
        // （[KANA_COMPOSING_SYMBOLS] に入っているのが U+301C なので合わせる）
        "~" -> "〜"
        else ->
            if (symbol.length == 1 && symbol[0].code in 0x21..0x7E) {
                (symbol[0].code + 0xFEE0).toChar().toString()
            } else {
                symbol
            }
    }

    /**
     * 全角記号を合成へ足す。
     *
     * 変換中（文節編集モード）だったらそこは確定してから、
     * 新しい合成の 1 文字目として記号を置く。
     * 未確定のローマ字（"k" など）は先にかなへ落としてから足す。
     */
    private fun appendSymbolToComposing(text: String) {
        finishConversionIfAny()
        mergePendingRomaji()
        kana.append(text)
        // 生の綴りにも積む。バックスペースでの巻き戻しと自動英字化の判定を揃えるため。
        wordRaw.append(text)
        updateComposing()
        scheduleLiveSuggest()
    }

    /**
     * かなモードで合成に足してよい全角の日本語記号か。
     *
     * かな窓で書いた記号は [toZenkakuSymbol] で全角になるので、
     * ここに並んだものは読みの一部として合成に残る（こーひー、〜？！ など）。
     * ここに無い全角記号（＠＃＄ など）と半角記号は従来どおり確定して挿入する。
     */
    private fun isKanaComposingSymbol(text: String): Boolean =
        text.length == 1 && KANA_COMPOSING_SYMBOLS.indexOf(text[0]) >= 0

    // -------------------------------------------------------------- 文字入力

    private fun onCharacter(ic: InputConnection, symbol: String) {
        finishConversionIfAny()

        if (inputMode == InputMode.LATIN) {
            if (english) {
                if (enPredictHere && symbol.length == 1 && symbol[0].isLetter()) {
                    onEnglishLetter(symbol)
                    return
                }
                // 数字などは単語の一部にしない。書きかけの単語を確定してから入れる。
                flushComposing()
                autoSpaced = false
                autoCapSuppressed = false
            }
            val text = if (shift == Shift.OFF) symbol else symbol.uppercase()
            // シフトは確定より先に下ろす（英語版では確定のたびに自動大文字を引き直すので、
            // あとから下ろすと立て直したシフトまで消してしまう）
            if (shift == Shift.ONCE) {
                shift = Shift.OFF
                shiftAuto = false
                syncView()
            }
            commitFinal(ic, text)
            noteCharacterTyped(symbol)
            return
        }

        // かなモード中の一時アルファベット入力（上スワイプ 1 回 = 大文字 / 2 回 = 小文字）。
        // 小文字は 1 文字入れたら自動でかな入力へ戻る。
        // 大文字は「英単語の書き始め」とみなす特例で、この単語が終わるまで
        // アルファベットのまま続ける（固有名詞・商品名の頭文字を想定）。
        if (tempLatin != TempLatin.NONE) {
            val upper = tempLatin == TempLatin.UPPER
            tempLatin = TempLatin.NONE
            flushComposing()
            val text = if (upper) symbol.uppercase() else symbol.lowercase()
            if (upper) {
                wordRaw.append(text)
                autoLatin = true
                updateComposing()
                noteCharacterTyped(symbol)
                scheduleLiveSuggest()
                syncView()
                return
            }
            commitFinal(ic, text)
            noteCharacterTyped(symbol)
            syncView()
            return
        }

        // かな / カナ: 数字ゾーンの数字はそのまま確定
        if (symbol.length == 1 && symbol[0].isDigit()) {
            flushComposing()
            commitFinal(ic, symbol)
            noteCharacterTyped(symbol)
            return
        }

        // 生の綴りは常に残す（自動英字化の判定と、かな解釈への巻き戻しに使う）
        wordRaw.append(symbol)

        if (autoLatin) {
            // すでに英字と判定済みの単語。かな変換はせず、打った綴りをそのまま見せる。
            updateComposing()
            noteCharacterTyped(symbol)
            scheduleLiveSuggest()
            return
        }

        romaji.append(symbol)
        val katakana = inputMode == InputMode.KATAKANA
        val r = RomajiConverter.convert(romaji.toString(), katakana)
        kana.append(r.kana)
        romaji.setLength(0)
        romaji.append(r.pending)
        // 「nn + 母音」は「ん + な行」と「ん + あ行」のどちらにも読める。辞書で自然なほうを選ぶ
        chooseNnInterpretation()

        // 日本語のローマ字として無理がある綴りになったら、この単語だけ英字へ倒す。
        // ひらがなモードのみ（カタカナ入力は意図的な選択なので触らない）。
        if (inputMode == InputMode.HIRAGANA &&
            RomajiConverter.looksNonJapanese(wordRaw.toString())
        ) {
            autoLatin = true
            kana.setLength(0)
            romaji.setLength(0)
            syncView()
        }

        updateComposing()
        noteCharacterTyped(symbol)
        scheduleLiveSuggest()
    }

    /**
     * 英語版で英字が 1 つ書かれた。確定せず、書いている単語として合成に足す。
     * 綴りが変わるたびに候補バーの予測を作り直す。
     */
    private fun onEnglishLetter(symbol: String) {
        val text = if (shift == Shift.OFF) symbol else symbol.uppercase()
        autoSpaced = false
        autoCapSuppressed = false
        enWord.append(text)
        if (shift == Shift.ONCE) {
            shift = Shift.OFF
            shiftAuto = false
            syncView()
        }
        updateComposing()
        noteCharacterTyped(symbol)
        scheduleLiveSuggest()
        // すべて大文字を求める欄では、単語の途中でも立て直す
        updateAutoShift()
    }

    /**
     * 書いている英単語を確定する。[suffix] は続けて入れる文字（空白など）。
     * 打った綴りのまま確定するだけで、勝手に別の語へ直すことはしない。
     */
    private fun commitEnglishWord(ic: InputConnection, suffix: String) {
        val word = enWord.toString()
        enWord.setLength(0)
        handler.removeCallbacks(liveSuggestRunnable)
        clearLiveSuggest()
        recordEnglish(word)
        commitFinal(ic, word + suffix)
    }

    /** 候補バーの英単語をタップした。単語と空白を確定する。 */
    private fun commitEnglishCandidate(ic: InputConnection, word: String) {
        val typed = enWord.toString()
        enWord.setLength(0)
        handler.removeCallbacks(liveSuggestRunnable)
        liveCandidates = emptyList()
        // 候補のタップはストロークではないので、訂正の追跡はここで切る
        learner.onOther(System.currentTimeMillis())
        recordEnglish(word)
        // 戻す先は打っていた綴り。直後のバックスペース 1 回で確定前へ戻せる。
        commitFinal(ic, "$word ", typed)
        autoSpaced = true
        syncCandidateBar()
    }

    /** 確定した英単語を履歴に積む。学習が禁止された欄では何もしない。 */
    private fun recordEnglish(word: String) {
        if (!learningAllowedHere) return
        enPredictor.record(word, System.currentTimeMillis())
    }

    /**
     * 英語版の候補バーを、いまの綴りから作り直す。端末内で即答できるので待たない。
     * 綴りが定型文と一致したら、その文章を予測より先に並べる。
     */
    private fun rebuildEnglishCandidates() {
        val typed = enWord.toString()
        val words = if (typed.isEmpty() || !enPredictHere) {
            emptyList()
        } else {
            val phrases = TextShortcuts.matching(enShortcuts, typed)
            (phrases + enPredictor.predict(typed, System.currentTimeMillis())).distinct()
        }
        liveCandidates = words.map {
            PredictionEngine.Candidate(typed, it, PredictionEngine.Source.DICTIONARY)
        }
        candidatesFromOnDevice = false
        syncCandidateBar()
    }

    /**
     * 左上のボタン（英語版）。カーソルの手前の単語をまとめて消す。
     *
     * 一筆書きのバックスペースは 1 ストロークで 1 文字なので、単語を消すには
     * 文字数ぶん書く必要がある。語を空白で区切る英語では、単語ごと消せると速い。
     * 書きかけの単語があればそれを、選択範囲があればそれを先に消す。
     */
    override fun onDeleteWord() {
        if (!english) return
        val ic = currentInputConnection ?: return
        stopVoiceForOtherInput()
        learner.onOther(System.currentTimeMillis())
        clearUndo()
        autoSpaced = false
        autoCapSuppressed = false
        if (enWord.isNotEmpty()) {
            enWord.setLength(0)
            updateComposing()
            scheduleLiveSuggest()
            updateAutoShift()
            return
        }
        if (!ic.getSelectedText(0).isNullOrEmpty()) {
            commitFinal(ic, "")
            return
        }
        val before = ic.getTextBeforeCursor(WORD_DELETE_LOOKBACK, 0) ?: return
        val length = EnglishText.wordDeleteLength(before)
        if (length > 0) ic.deleteSurroundingText(length, 0)
        updateAutoShift()
    }

    private fun enterExtended() {
        symbolMode = SymbolMode.EXTENDED
        syncView()
    }

    /**
     * 上スワイプ（下 -> 上の縦線）。
     *
     * abc モードでは従来どおり Caps シフトの 3 段階トグル。
     * かなモードでは「一時アルファベット入力」の切替
     * （1 回 = 次の 1 文字を大文字 / 2 回 = 小文字 / 3 回 = 解除）。
     * 大文字で書き始めた場合は英単語の開始とみなし、
     * その単語が終わるまでアルファベット入力を続ける（onCharacter 参照）。
     */
    private fun onShiftStroke() {
        if (inputMode == InputMode.LATIN) {
            if (shiftAuto && shift == Shift.ONCE) {
                // 文頭で自動的に立った大文字を取り消す（小文字で書き始めたいとき）
                shift = Shift.OFF
                autoCapSuppressed = true
            } else {
                shift = when (shift) {
                    Shift.OFF -> Shift.ONCE
                    Shift.ONCE -> Shift.LOCK
                    Shift.LOCK -> Shift.OFF
                }
            }
            shiftAuto = false
            syncView()
            return
        }
        tempLatin = when (tempLatin) {
            TempLatin.NONE -> TempLatin.UPPER
            TempLatin.UPPER -> TempLatin.LOWER
            TempLatin.LOWER -> TempLatin.NONE
        }
        syncView()
    }

    /**
     * 右上スワイプ（左下 -> 右上の「／」）。かなモードでの ひらがな ⇄ カタカナ。
     * 音節の途中なので未確定ローマ字（"k" など）は捨てずに持ち越す。
     */
    private fun onKanaScriptToggle() {
        tempLatin = TempLatin.NONE
        finishConversionIfAny()
        val carry = romaji.toString()
        romaji.setLength(0)
        flushComposing()
        inputMode = if (inputMode == InputMode.KATAKANA) InputMode.HIRAGANA else InputMode.KATAKANA
        persistMode()
        romaji.append(carry)
        updateComposing()
        syncView()
    }

    private fun onSpace(ic: InputConnection) {
        if (english) {
            if (enWord.isNotEmpty()) {
                commitEnglishWord(ic, " ")
                return
            }
            // 候補の確定で入れた空白がすでにある。二重にしない。
            if (autoSpaced) {
                autoSpaced = false
                return
            }
            commitFinal(ic, " ")
            return
        }
        if (converting) {
            cycleCandidate()
            return
        }
        // 確定かなが無い（未確定子音だけ）状態では変換要求を投げない。
        // 表示上かなになっている未確定分（"nn" -> 「ん」）は「かながある」とみなす。
        if (inputMode == InputMode.HIRAGANA && readingForConversion().isNotEmpty()) {
            // ひらがな合成中のスペースは「変換」
            mergePendingRomaji()
            updateComposing()
            requestConversion()
            return
        }
        flushComposing()
        commitFinal(ic, " ")
    }

    private fun onBackspace(ic: InputConnection) {
        autoSpaced = false
        autoCapSuppressed = false
        if (converting) {
            cancelConversion(restoreKana = true)
            return
        }
        // 確定直後の 1 回目は「確定を取り消して確定前へ戻す」。
        // 意図しない文節で確定してしまったとき、消してから打ち直さずに直せる。
        // 2 回目以降は復元された composing の末尾から 1 文字ずつ消える（従来動作）。
        if (composingLength() == 0 && lastCommit != null) {
            if (undoLastCommit(ic)) {
                learner.onOther(System.currentTimeMillis())
                return
            }
        }
        if (autoLatin) {
            // 自動英字化中は生の綴りを 1 文字だけ戻す。
            // 戻した結果もう「日本語として無理」でなくなったら、かな解釈へ復帰する。
            // 大文字で書き始めた英単語は誤判定ではなく明示的な選択なので、
            // 綴りが残っている限りかなへは戻さない。
            if (wordRaw.isNotEmpty()) wordRaw.setLength(wordRaw.length - 1)
            learner.onUndoLastCharacter(System.currentTimeMillis())
            if (wordRaw.isEmpty() ||
                (!isCapsLatinWord() && !RomajiConverter.looksNonJapanese(wordRaw.toString()))
            ) {
                revertAutoLatin()
            } else {
                updateComposing()
                scheduleLiveSuggest()
            }
            return
        }
        if (romaji.isNotEmpty()) {
            // ローマ字 1 文字 = 直前のストローク 1 つぶん。訂正として追跡できる。
            // 生の綴り（wordRaw）が今の合成（kana + romaji）と対応しているなら、
            // 1 文字戻した綴り全体を変換し直す。回復処理で英字のまま kana 側へ
            // 落ちた子音（"kt" -> 「k」+ 保留 "t"）も、戻せば再び変換対象へ復帰する。
            val synced = rawMatchesComposing()
            romaji.setLength(romaji.length - 1)
            if (wordRaw.isNotEmpty()) wordRaw.setLength(wordRaw.length - 1)
            if (synced) rederiveComposingFromRaw()
            learner.onUndoLastCharacter(System.currentTimeMillis())
            updateComposing()
            scheduleLiveSuggest()
            return
        }
        if (kana.isNotEmpty()) {
            // かな 1 文字は複数ストロークに対応しうるので、どのストロークの訂正か特定できない
            // （学習には流さない）。ただし生の綴りは捨てず、消したあとの表示を再現する
            // 綴りまで巻き戻して合成を組み直す。
            // これが無いと、回復処理で英字のまま kana 側へ落ちた子音（"sta" -> 「sた」の s）が
            // 「た」を消したあとも英字として居座り、続けて "ya" と打ち直しても
            // 「しゃ」にならず「sや」になる（3 文字目を書いてから気づいた訂正が全部これ）。
            val target = kana.substring(0, kana.length - 1)
            if (!rewindRawTo(target)) {
                kana.setLength(kana.length - 1)
                endWord()
            }
            learner.onOther(System.currentTimeMillis())
            updateComposing()
            scheduleLiveSuggest()
            return
        }
        if (enWord.isNotEmpty()) {
            // 英語版: 書いている単語の末尾 1 文字 = 直前のストローク 1 つぶん
            enWord.setLength(enWord.length - 1)
            learner.onUndoLastCharacter(System.currentTimeMillis())
            updateComposing()
            scheduleLiveSuggest()
            updateAutoShift()
            return
        }
        val selected = ic.getSelectedText(0)
        if (!selected.isNullOrEmpty()) {
            commitFinal(ic, "")
            learner.onOther(System.currentTimeMillis())
        } else {
            ic.deleteSurroundingText(1, 0)
            updateAutoShift()
            // 英字モードは 1 コミット = 1 ストロークなので訂正として追跡できる
            if (inputMode == InputMode.LATIN) {
                learner.onUndoLastCharacter(System.currentTimeMillis())
            } else {
                learner.onOther(System.currentTimeMillis())
            }
        }
    }

    /**
     * リターンストローク。一般的な IME の Enter と同じ二段構えにする。
     *
     *   合成中・変換中 -> **確定だけ**（改行は送らない）
     *   合成が空       -> 改行（または入力欄が要求するアクション）
     *
     * 確定と改行を同時に行うと、変換を確定したいだけなのに行が変わってしまう。
     * 「1 回目で確定、2 回目で改行」が期待される動作。
     */
    private fun onReturn(ic: InputConnection) {
        autoSpaced = false
        if (english) {
            // 英語版の合成は「いま書いている単語」でしかない。
            // 確定と改行（送信・検索）を 1 回で済ませる（一般的な英語キーボードと同じ）。
            flushComposing()
            sendEnter(ic)
            return
        }
        if (converting) {
            // 変換中のリターンは「全文節を現在の選択で確定」
            finishConversionIfAny()
            return
        }
        if (composingLength() > 0) {
            // 合成中は確定のみ。改行したければもう一度リターンを書く。
            flushComposing()
            return
        }
        // 合成が空なので、ここは純粋な改行。合成領域だけ閉じてから送る。
        flushComposing()
        sendEnter(ic)
    }

    /**
     * 改行を送る。
     *
     * 入力欄が「検索」「送信」などのアクションを要求している場合は、
     * 生の Enter ではなくそのアクションを実行する（検索欄で改行だけ入って
     * 検索が走らない、という状態を避ける）。
     * [EditorInfo.IME_FLAG_NO_ENTER_ACTION] が立っている欄は改行が正解なので従う。
     *
     * 改行そのものは **文字 "\n" として確定する**（Gboard / AOSP LatinIME と同じ）。
     * KEYCODE_ENTER のキーイベントで送ると、アプリ側の「Enter キーが押された」
     * ハンドラ（React Native の onKeyPress など）が反応して、枠組みが入れる改行と
     * 同時に送信まで走る。Discord の投稿欄（MULTI_LINE + NO_ENTER_ACTION）で
     * 「改行したいのに送信される」のはこれ。文字として入れればテキスト変更しか起きない。
     *
     * キーイベントで送るのは次の 2 つ。
     *   - 文字列を受け取れない欄（[InputType.TYPE_NULL]）
     *   - 設定で「Enter キーとして送る」を選んでいるとき（[Prefs.ENTER_KEY]。
     *     Discord などで Enter を送信に使いたい人向け。v1.5.1 までの動き）
     */
    private fun sendEnter(ic: InputConnection) {
        // エディタアクション・キーイベントは commitFinal を通らない文書の変更なので、
        // ここで確定アンドゥを無効にする（記録とアプリ側の実体をずらさない）。
        clearUndo()
        val info = currentInputEditorInfo
        val options = info?.imeOptions ?: 0
        val action = options and EditorInfo.IME_MASK_ACTION
        val noEnterAction = (options and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
        if (!noEnterAction &&
            action != EditorInfo.IME_ACTION_NONE &&
            action != EditorInfo.IME_ACTION_UNSPECIFIED
        ) {
            ic.performEditorAction(action)
            return
        }
        if (info?.inputType == InputType.TYPE_NULL || Prefs.isEnterAsKey(this)) {
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
            return
        }
        // 読みを渡さない確定なので記録は捨てられる（改行はバックスペースで普通に消せる）
        commitFinal(ic, "\n")
    }

    // ------------------------------------------------------------- composing

    /**
     * 変換・予測に使う読み。
     *
     * 確定済みのかな（[kana]）に加えて、**表示上すでにかなになっている未確定分**
     * （"nn" -> 「ん」）も含める。これを含めないと、画面に「しゃけん」と出ているのに
     * 「しゃけ」を変換してしまい、確定後に「ん」だけが取り残される。
     */
    private fun readingForConversion(): String =
        kana.toString() +
            RomajiConverter.settledPending(romaji.toString(), inputMode == InputMode.KATAKANA)

    private fun composingLength(): Int = when {
        english -> enWord.length
        autoLatin -> wordRaw.length
        else -> kana.length + romaji.length
    }

    /**
     * 大文字で書き始めた英単語か（上スワイプ 1 回の大文字で開始した特例モード）。
     *
     * かなモードで大文字が入る経路は tempLatin の大文字だけなので、
     * 生の綴りの先頭を見れば自動英字化（[RomajiConverter.looksNonJapanese] 由来）と
     * 区別できる。こちらは明示的な選択なので、かな解釈への復帰・かな候補は出さない。
     */
    private fun isCapsLatinWord(): Boolean =
        autoLatin && wordRaw.firstOrNull()?.isUpperCase() == true

    /**
     * 生の綴り（[wordRaw]）が今の合成（[kana] + [romaji]）に対応しているか。
     * 確定アンドゥや候補確定のあとなど、対応が崩れていたら false。
     */
    private fun rawMatchesComposing(): Boolean {
        if (wordRaw.isEmpty()) return false
        val r = RomajiConverter.convert(wordRaw.toString(), inputMode == InputMode.KATAKANA, nnSplit)
        return r.kana == kana.toString() && r.pending == romaji.toString()
    }

    /** 生の綴りから [kana] / [romaji] を組み直す。 */
    private fun rederiveComposingFromRaw() {
        val raw = wordRaw.toString()
        val r = RomajiConverter.convert(raw, inputMode == InputMode.KATAKANA, nnSplit)
        kana.setLength(0)
        kana.append(r.kana)
        romaji.setLength(0)
        romaji.append(r.pending)
        // 綴りが縮んで消えた分かれ道の選択は捨てる（同じ位置にまた来たら選び直す）
        val forks = RomajiConverter.ambiguousNnCount(raw)
        while (nnSplit.size > forks) nnSplit.removeAt(nnSplit.size - 1)
    }

    /** [raw] を合成したときの見え方（かな + 未確定ローマ字の表示）。 */
    private fun shownFor(raw: String): String {
        val katakana = inputMode == InputMode.KATAKANA
        val r = RomajiConverter.convert(raw, katakana, nnSplit)
        return r.kana + RomajiConverter.preview(r.pending, katakana)
    }

    /**
     * いまの単語の「nn + 母音」それぞれを、「ん + な行」（false）と「ん + あ行」（true）の
     * どちらで読んでいるか。[RomajiConverter.chooseNnSplits] が辞書で決める。
     * 単語の区切り（[endWord]）で捨てる。
     */
    private val nnSplit = ArrayList<Boolean>()

    /**
     * 文字を書くたびに「nn + 母音」の読みを辞書で選び直し、変われば合成を組み直す。
     *   "minna" -> みんな / "menneki" -> めんえき / "konnichiha" -> こんにちは
     * 書いている途中で表示が入れ替わることがある（"menne" は「めんね」、"ki" まで来て「めんえき」）。
     * バックスペースでは選び直さない（消したら読みが変わる、という動きにしない）。
     * 辞書が無い・綴りと合成の対応が崩れているときは何もしない（従来どおりな行）。
     */
    private fun chooseNnInterpretation() {
        val raw = wordRaw.toString()
        if (RomajiConverter.ambiguousNnCount(raw) == 0) return
        val engine = onDevice ?: return
        if (!rawMatchesComposing()) return
        val chosen = RomajiConverter.chooseNnSplits(raw) { engine.pathCost(it) }
        if (chosen == nnSplit) return
        nnSplit.clear()
        nnSplit.addAll(chosen)
        rederiveComposingFromRaw()
    }

    /**
     * 生の綴りを「表示が [target] になる綴り」まで巻き戻し、合成を組み直す。
     * 巻き戻せたら true（[wordRaw] / [kana] / [romaji] は更新済み）。
     * 生の綴りが今の合成と対応していないときは何もせず false。
     *
     * まず、表示がちょうど [target] になる最長の接頭辞を探す。
     *   "sta"（「sた」）から「た」を消す -> "s" = 保留 "s"（続けて "ya" で「しゃ」）
     *   "kanna"（「かんな」）から「な」を消す -> "kann" = 表示「かん」
     *     （次に "i" と打てば「かんに」。"kanni" と打ったのと同じ）
     *
     * 「ちゃ」のようにストローク単位で消せないかなを消したときは、どの接頭辞も
     * [target] にならない。そのときは表示が [target] の先頭に収まる最長の接頭辞に
     * 残りのかなをそのまま足した綴りにする。[RomajiConverter.convert] はかなを素通し
     * するので、この綴りからも同じ表示が組み直せる
     * （"stya"（「sちゃ」）-> "s" + 「ち」 -> さらに消すと "s" = 保留 "s"）。
     */
    private fun rewindRawTo(target: String): Boolean {
        if (!rawMatchesComposing()) return false
        var fallback: String? = null
        for (len in wordRaw.length - 1 downTo 0) {
            val raw = wordRaw.substring(0, len)
            val shown = shownFor(raw)
            if (shown == target) {
                wordRaw.setLength(len)
                rederiveComposingFromRaw()
                return true
            }
            if (fallback == null && target.startsWith(shown)) {
                fallback = raw + target.substring(shown.length)
            }
        }
        val raw = fallback ?: return false
        if (shownFor(raw) != target) return false
        wordRaw.setLength(0)
        wordRaw.append(raw)
        rederiveComposingFromRaw()
        return true
    }

    /**
     * 単語の区切り。生ローマ字の履歴と自動英字化の状態を捨てる。
     * 次の単語の判定が前の単語に引きずられないようにするためのもの。
     */
    private fun endWord() {
        wordRaw.setLength(0)
        nnSplit.clear()
        autoLatin = false
    }

    /**
     * 自動英字化を解除して、いまの単語をかな解釈へ戻す。
     * 生ローマ字は保ったままなので、続けて打てばまた判定が走る。
     */
    private fun revertAutoLatin() {
        if (!autoLatin) return
        autoLatin = false
        rederiveComposingFromRaw()
        updateComposing()
        syncView()
        scheduleLiveSuggest()
    }

    /** 未確定ローマ字を強制的にかなへ落とし込む。 */
    private fun mergePendingRomaji() {
        if (romaji.isEmpty()) return
        kana.append(RomajiConverter.flush(romaji.toString(), inputMode == InputMode.KATAKANA))
        romaji.setLength(0)
    }

    /**
     * 合成領域を空にして合成を終える。
     *
     * finishComposingText() は合成領域の中身を **確定してしまう** ので、
     * 単体で呼ぶと未確定だった子音（"k" など）がアプリ側に残ってしまう。
     * 必ず setComposingText("") で中身を消してから終了すること。
     */
    private fun clearComposing(ic: InputConnection) {
        // 合成領域を出していないなら InputConnection には一切触らない。
        //
        //   setComposingText("") … 合成領域が無いと「選択範囲の置換」として働くので、
        //                          アプリ側で選択中のテキストを消してしまう
        //   finishComposingText() … 合成領域があるとその中身を**確定してしまう**
        //
        // 後者が [composingShown] の取りこぼしと組み合わさると、
        // 合成中の文字列が確定側へ漏れ、次の setComposingText が新規挿入になって
        // 「バックスペースのたびに 1 文字ずつ増える」という壊れ方をする。
        if (!composingShownOn(ic)) {
            // 出していない、または別の入力欄に対して出した記録。
            // この接続には一切触らず、記録だけ落とす。
            noteComposingGone()
            return
        }
        // 選択範囲があるなら合成領域は存在しないはず（Android では両立しない）。
        // ここで setComposingText("") を送ると選択中のテキストを消してしまうので、
        // 「記録の方がずれている」と判断して何も送らない。
        val selected = runCatching { ic.getSelectedText(0) }.getOrNull()
        if (!selected.isNullOrEmpty()) {
            noteComposingGone()
            return
        }
        ic.setComposingText("", 1)
        noteComposingGone()
        ic.finishComposingText()
    }

    /** [ic] に対して合成領域を出している、と記録しているか。 */
    private fun composingShownOn(ic: InputConnection): Boolean =
        composingShown && composingOwner === ic

    /**
     * 合成領域がもう無い（コミットされた・接続が変わった）ことを記録する。
     * InputConnection には触らないので、いつ呼んでも破壊的にならない。
     */
    private fun noteComposingGone() {
        composingShown = false
        composingOwner = null
    }

    /**
     * 合成領域を [text] にする。**合成領域を書き換えるのは必ずこの経路を通すこと。**
     *
     * [composingShown] は「いま合成領域を出しているか」を表す唯一の記録で、
     * これがずれると [clearComposing] が合成中の文字列を確定させてしまう。
     * 直接 setComposingText を呼ぶと更新漏れが起きるので、書き手を 1 つに絞っている。
     */
    private fun showComposing(ic: InputConnection, text: CharSequence) {
        if (text.isEmpty()) {
            clearComposing(ic)
            return
        }
        ic.setComposingText(text, 1)
        composingShown = true
        composingOwner = ic
    }

    private fun updateComposing() {
        val ic = currentInputConnection ?: return
        if (english) {
            showComposing(ic, enWord.toString())
            return
        }
        // 自動英字化中は打った ASCII をそのまま見せる（かなには一切触らない）
        val text = if (autoLatin) {
            wordRaw.toString()
        } else {
            kana.toString() +
                RomajiConverter.preview(romaji.toString(), inputMode == InputMode.KATAKANA)
        }
        showComposing(ic, text)
    }

    /**
     * アプリへ文字列を確定する **唯一の経路**。ic.commitText を直接呼んではいけない。
     *
     * ここに一本化しているのは、確定のたびに「直前の確定」（[lastCommit]）を
     * 必ず書き直すため。[undoReading] を渡した確定だけがバックスペース 1 回で
     * 戻せる対象になり、渡さなかった確定は直前の記録を **捨てる**。
     *
     * これが無いと、たとえば
     *   flushComposing()  … 「こんにちは」を確定して lastCommit=(こんにちは, こんにちは)
     *   commitText("、")   … 呼び出し側が記号をもう 1 文字確定（記録は更新されない）
     * の並びで記録とアプリ側の実体が 1 文字ずれ、次のバックスペースで
     * [undoLastCommit] が消しすぎ + 読みの挿し直しをして文字が増える。
     *
     * 合成領域はコミットで消費されるので、記録も同時に落とす。
     */
    private fun commitFinal(ic: InputConnection, text: CharSequence, undoReading: String? = null) {
        ic.commitText(text, 1)
        noteComposingGone()
        if (undoReading.isNullOrEmpty()) {
            clearUndo()
        } else {
            noteCommit(text.toString(), undoReading)
        }
        if (english) {
            // 確定で文脈が変わった（文末の「. 」のあとなど）。自動大文字を引き直す。
            autoCapSuppressed = false
            updateAutoShift()
        }
    }

    /** 合成中の文字列をそのまま確定する。 */
    private fun flushComposing() {
        val ic = currentInputConnection ?: return
        handler.removeCallbacks(liveSuggestRunnable)
        clearLiveSuggest()
        if (english) {
            // 英語版: 書いている単語を、打った綴りのまま確定する（空白は足さない）
            if (enWord.isEmpty()) clearComposing(ic) else commitEnglishWord(ic, "")
            return
        }
        if (composingLength() == 0) {
            clearComposing(ic)
            endWord()
            return
        }
        if (autoLatin) {
            // 自動英字化中の確定は、打った綴りをそのまま出す（履歴には積まない）
            val raw = wordRaw.toString()
            endWord()
            kana.setLength(0)
            romaji.setLength(0)
            // 生の綴りをそのまま出した確定は戻す先（読み）が無いので undo にしない
            commitFinal(ic, raw)
            syncView()
            return
        }
        mergePendingRomaji()
        val text = kana.toString()
        kana.setLength(0)
        if (inputMode == InputMode.HIRAGANA) {
            recordHistory(text, text, System.currentTimeMillis())
        }
        endWord()
        // ひらがなをそのまま確定した場合、戻す先は同じ文字列
        commitFinal(ic, text, text)
    }

    // --------------------------------------------------------------- 漢字変換

    /**
     * 合成内容が変わったときに呼ぶ。
     * 古い候補は即座に消し（読みとズレた候補をタップさせないため）、
     * 最後の変化から [LIVE_SUGGEST_DELAY_MS] 後に 1 回だけリクエストする。
     */
    private fun scheduleLiveSuggest() {
        handler.removeCallbacks(liveSuggestRunnable)
        if (english) {
            rebuildEnglishCandidates()
            return
        }
        clearLiveSuggest()
        // 自動候補はひらがなモードのみ。文節編集中は出さない。
        if (inputMode != InputMode.HIRAGANA || converting) return
        // 自動英字化中は「綴り」と「かな解釈」の 2 件だけ。通信も端末内変換も要らない。
        if (autoLatin) {
            rebuildCandidates()
            return
        }
        // かなが 1 文字でも確定していれば即リクエストする（短い読みでも抑制しない）。
        // 末尾に未確定子音（"か" + "k" など）が残っていても、確定済みの "か" だけで投げる。
        if (readingForConversion().isEmpty()) return
        // 履歴・内蔵辞書はオフラインで即答できるので、待たずに出す
        rebuildCandidates()
        handler.postDelayed(liveSuggestRunnable, LIVE_SUGGEST_DELAY_MS)
    }

    private fun clearLiveSuggest() {
        candidatesFromOnDevice = false
        if (liveCandidates.isEmpty() && liveSegments.isEmpty() && suggestResults.isEmpty()) return
        liveReading = ""
        liveSegments = emptyList()
        liveCandidates = emptyList()
        suggestReading = ""
        suggestResults = emptyList()
        syncCandidateBar()
    }

    /**
     * 確定済みかな部分（[kana]）だけで変換をかける。
     * 末尾の未確定ローマ字は読みに含めない。
     */
    private fun requestLiveSuggest() {
        val reading = readingForConversion()
        if (reading.isEmpty()) return
        // オプトインしていない、送ってはいけない欄、「端末内のみ」設定 ―― どれでも通信しない。
        // その場合は端末内変換がそのまま変換候補を作る。
        if (!networkConvertOk) {
            requestOnDeviceSuggest(reading)
            return
        }
        converter.convert(reading) { result ->
            if (converting) return@convert
            if (readingForConversion() != reading) return@convert
            if (result == null) {
                // 通信の失敗・タイムアウトはここへ来る。黙って端末内へ落とす。
                requestOnDeviceSuggest(reading)
                return@convert
            }
            liveReading = reading
            liveSegments = result
            candidatesFromOnDevice = false
            rebuildCandidates()
        }
        converter.suggest(reading) { result ->
            if (result == null || converting) return@suggest
            if (readingForConversion() != reading) return@suggest
            suggestReading = reading
            suggestResults = result
            rebuildCandidates()
        }
    }

    /**
     * 端末内辞書だけで自動変換候補を作る。
     * 変換自体は別スレッドで走り、結果はメインスレッドへ返ってくる。
     */
    private fun requestOnDeviceSuggest(reading: String) {
        val engine = onDevice ?: return
        engine.convert(reading) { result ->
            if (result == null || result.isEmpty() || converting) return@convert
            if (readingForConversion() != reading) return@convert
            liveReading = reading
            liveSegments = result
            candidatesFromOnDevice = true
            rebuildCandidates()
        }
    }

    /**
     * 候補バーの中身を組み立て直す。
     *
     * 並び順は
     *   [履歴予測] -> [フレーズ辞書予測] -> [句なら変換の最良経路] -> [端末内辞書予測]
     *   -> [変換候補] -> [Suggest 予測] -> [端末内辞書予測の続き]
     *   -> [ひらがな/カタカナ] -> [打った綴りの英字]
     * すべて「読み全体を置き換える文字列」なので、どれをタップしても全文確定できる。
     * 履歴・フレーズ辞書・端末内辞書は同期で即答するので、1 文字書いた時点で
     * 候補バーが埋まる。変換候補と Suggest は非同期で、届いたぶんだけ足す。
     * 予測と変換はモードとして切り替えるのではなく 1 本のリストに混ぜる。読みが
     * 単語のうちは予測（完全一致の語を含む）が主役で、句になって前方一致が尽きると
     * 変換だけが残る。
     */
    private fun rebuildCandidates() {
        // 自動英字化中は「打った綴り」と「かな解釈」の 2 つだけ出す。
        // かな解釈をタップすると、確定せずにかな入力へ戻る（誤判定の逃げ道）。
        if (autoLatin) {
            val raw = wordRaw.toString()
            if (raw.isEmpty()) {
                if (liveCandidates.isNotEmpty()) {
                    liveCandidates = emptyList()
                    syncCandidateBar()
                }
                return
            }
            // 大文字始まりの英単語にかな解釈は無意味（"Pあlm" のような候補になる）
            val kanaRead = if (isCapsLatinWord()) "" else RomajiConverter.flush(raw)
            val cands = ArrayList<PredictionEngine.Candidate>(2)
            cands.add(PredictionEngine.Candidate(raw, raw, PredictionEngine.Source.RAW))
            if (kanaRead.isNotEmpty() && kanaRead != raw) {
                cands.add(PredictionEngine.Candidate(raw, kanaRead, PredictionEngine.Source.RAW))
            }
            liveCandidates = cands
            candidatesFromOnDevice = false
            syncCandidateBar()
            return
        }

        val reading = readingForConversion()
        if (reading.isEmpty() || converting || inputMode != InputMode.HIRAGANA) {
            if (liveCandidates.isNotEmpty()) {
                liveCandidates = emptyList()
                syncCandidateBar()
            }
            return
        }

        val out = ArrayList<PredictionEngine.Candidate>()
        val seen = HashSet<String>()
        fun add(c: PredictionEngine.Candidate) {
            if (out.size >= MAX_LIVE_CANDIDATES) return
            if (c.surface.isEmpty()) return
            if (seen.add(c.surface)) out.add(c)
        }

        // 1) 履歴 + 2) 内蔵辞書（オフラインで即時）
        val now = System.currentTimeMillis()
        val local = prediction.predictLocal(reading, now)
        // 1') 日付（「きょう」-> 2026/10/06, 2026年10月6日 …）。読みが完全に一致したときだけ。
        //     先頭の予測（ふつうは「今日」）は動かさず、その直後に差す。
        val dates = DateCandidates.forReading(reading, now)
        if (local.isNotEmpty()) add(local[0])
        for (d in dates) add(PredictionEngine.Candidate(reading, d, PredictionEngine.Source.DATE))
        for (i in 1 until local.size) add(local[i])

        val segs = if (liveReading == reading) liveSegments else emptyList()
        fun full(index: Int, alt: String): String = buildString {
            for (i in segs.indices) append(if (i == index) alt else segs[i].candidates[0])
        }

        // 2') 読みが 2 文節以上に切れた ＝ 単語ではなく句。「きょうは」に前方一致の補完
        //     （「脅迫」）を先に出しても仕方がないので、変換の最良経路（「今日は」）を
        //     予測より前に置く。1 文節なら同じ語が予測の側にコスト順で入っているので、
        //     予測を先にして変換は重複として吸収させる。これで、読みが伸びて語から句へ
        //     変わるにつれ、候補バーの先頭が予測から変換へ自然に移る。
        if (segs.size > 1) {
            add(PredictionEngine.Candidate(reading, full(-1, ""), PredictionEngine.Source.CONVERSION))
        }

        // 2'') 端末内辞書の前方一致予測。1 文字目から出す。
        //      読みと同じ長さの語（完全一致）も含むので、変換の往復を待たずに
        //      「かいしゃ」->「会社」が並ぶ。ネット変換を使うときも、通信を待つあいだ
        //      こちらが先に出て、変換結果と Suggest はあとから足される。
        //      辞書は 1 回だけ引く（走査が処理の大半で、取る件数を増やしても重さはほぼ同じ）。
        //      ここへ並べるのは上位 ON_DEVICE_PREDICTIONS 件までで、残りは変換候補と
        //      Suggest のあとへ回す。候補バーの先頭側の並びは件数を増やす前と変わらない。
        val predicted = onDevice?.predict(reading, ON_DEVICE_PREDICTIONS_ALL).orEmpty()
        for (i in 0 until minOf(ON_DEVICE_PREDICTIONS, predicted.size)) add(predicted[i])

        // 3) 変換候補（transliterate / 端末内変換の結果）
        if (segs.isNotEmpty()) {
            add(PredictionEngine.Candidate(reading, full(-1, ""), PredictionEngine.Source.CONVERSION))
            for (c in segs[0].candidates) {
                add(PredictionEngine.Candidate(reading, full(0, c), PredictionEngine.Source.CONVERSION))
            }
            if (segs.size > 1) {
                for (c in segs[1].candidates) {
                    add(PredictionEngine.Candidate(reading, full(1, c), PredictionEngine.Source.CONVERSION))
                }
            }
        }

        // 4) Google Suggest（ノイズを含むので下位）
        if (suggestReading == reading) {
            for (c in suggestResults) {
                add(PredictionEngine.Candidate(readingOf(c, reading), c, PredictionEngine.Source.SUGGEST))
            }
        }

        // 4') 端末内辞書予測の続き。候補の一覧（▼）を開いたときに下のほうへ並ぶぶん。
        for (i in ON_DEVICE_PREDICTIONS until predicted.size) add(predicted[i])

        // 5) 素のひらがな / カタカナ、6) 打った綴りの英字（kaisha / Kaisha / KAISHA）。
        //    予測が上限まで埋まっていても必ず選べるように、この 2 つは上限の外に置く。
        fun addRaw(surface: String) {
            if (surface.isNotEmpty() && seen.add(surface)) {
                out.add(PredictionEngine.Candidate(reading, surface, PredictionEngine.Source.RAW))
            }
        }
        addRaw(reading)
        addRaw(RomajiConverter.toKatakana(reading))
        // 生の綴りが今の合成と対応しているときだけ（確定アンドゥのあとなどは崩れている）
        if (rawMatchesComposing()) {
            for (latin in LatinCandidates.forRaw(wordRaw.toString())) addRaw(latin)
        }

        liveCandidates = out
        syncCandidateBar()
    }

    /** Suggest 結果がかな主体ならそれ自体を読みとして扱う。 */
    private fun readingOf(surface: String, fallback: String): String =
        if (surface.all { it in 'ぁ'..'ゖ' || it == 'ー' }) surface else fallback

    /** 自動候補をタップしたときの全文確定。 */
    private fun commitLiveCandidate(candidate: PredictionEngine.Candidate) {
        val ic = currentInputConnection ?: return
        if (english) {
            commitEnglishCandidate(ic, candidate.surface)
            return
        }
        // 自動英字化を誤判定だったと訂正するタップ。確定せずにかな入力へ戻す。
        if (autoLatin && candidate.surface != wordRaw.toString()) {
            revertAutoLatin()
            return
        }
        if (autoLatin) {
            handler.removeCallbacks(liveSuggestRunnable)
            val raw = wordRaw.toString()
            endWord()
            liveCandidates = emptyList()
            liveSegments = emptyList()
            liveReading = ""
            kana.setLength(0)
            romaji.setLength(0)
            commitFinal(ic, raw)
            updateComposing()
            syncCandidateBar()
            syncView()
            return
        }
        val text = candidate.surface
        handler.removeCallbacks(liveSuggestRunnable)
        // 予測を採用したら、その読み全体を履歴に積む（次からもっと早く出る）。
        // 打った綴りの英字は、綴りがすべてかなになっているときだけ覚える
        // （"kaik" を選んだとき、読み「かい」の候補として覚えてしまわないように）。
        val spelling = candidate.source == PredictionEngine.Source.RAW &&
            LatinCandidates.isSpelling(text)
        if (!spelling || romaji.isEmpty()) {
            recordHistory(candidate.reading, text, System.currentTimeMillis())
        }
        liveReading = ""
        liveSegments = emptyList()
        liveCandidates = emptyList()
        suggestReading = ""
        suggestResults = emptyList()
        kana.setLength(0)
        // 候補を選んだ時点でその語は完結しているので、未確定ローマ字は**捨てる**。
        //
        //   "nn"（すでに「ん」として見えている分）… 読みに含めて確定済み -> 捨ててよい
        //   "k" / "ky"（まだかなになっていない子音）… 候補には入っていない
        //
        // 後者を合成として持ち越すと、確定した語のうしろに "k" が residue として残る。
        // latin として commit もしない（ユーザーは候補を選んだのであって k は打ち終えていない）。
        romaji.setLength(0)
        endWord()
        // 合成領域（かな + 未確定ローマ字）を候補で置き換える
        commitFinal(ic, text, candidate.reading)
        // 未確定は捨てたので、合成領域は空になる
        updateComposing()
        syncCandidateBar()
    }

    private fun requestConversion() {
        val reading = readingForConversion()
        if (reading.isEmpty()) return
        // 保留中の自動候補リクエストが明示変換を打ち消さないように止める
        handler.removeCallbacks(liveSuggestRunnable)
        // 自動候補で同じ読みの結果を持っていれば、通信せずそのまま文節編集モードへ
        if (liveSegments.isNotEmpty() && liveReading == reading) {
            val segs = liveSegments
            clearLiveSuggest()
            startConversion(segs)
            return
        }
        val wasOnDevice = candidatesFromOnDevice
        clearLiveSuggest()
        candidatesFromOnDevice = wasOnDevice
        if (!networkConvertOk) {
            startLocalConversion(reading)
            return
        }
        converter.convert(reading) { result ->
            // 応答が返るまでに合成内容が変わっていたら破棄する
            if (converting || readingForConversion() != reading) return@convert
            if (result == null) {
                // 通信の失敗・タイムアウト。端末内変換で文節編集モードへ入る。
                startLocalConversion(reading)
                return@convert
            }
            candidatesFromOnDevice = false
            startConversion(result)
        }
    }

    /**
     * ネット変換を使えない（使わない）ときのスペース変換。
     *
     * 端末内変換が使えるならそれで文節に切る（《 》での文節移動もそのまま効く）。
     * 辞書を開けない端末では従来どおり、履歴・内蔵辞書・ひらがな・カタカナを
     * 「1 文節ぶんの候補」として組んで文節編集モードへ入る。
     */
    private fun startLocalConversion(reading: String) {
        val engine = onDevice
        if (engine != null) {
            candidatesFromOnDevice = true
            engine.convert(reading) { result ->
                if (converting || readingForConversion() != reading) return@convert
                if (result.isNullOrEmpty()) {
                    startFallbackConversion(reading)
                } else {
                    startConversion(result)
                }
            }
            return
        }
        startFallbackConversion(reading)
    }

    /** 端末内辞書も無いときの最後の受け皿。 */
    private fun startFallbackConversion(reading: String) {
        val cands = ArrayList<String>()
        for (c in prediction.predictLocal(reading, System.currentTimeMillis())) {
            if (c.surface.isNotEmpty() && c.surface !in cands) cands.add(c.surface)
        }
        // 素のひらがな・カタカナは必ず選べるようにする
        if (reading !in cands) cands.add(reading)
        val katakana = RomajiConverter.toKatakana(reading)
        if (katakana !in cands) cands.add(katakana)
        startConversion(listOf(GoogleConvertClient.Segment(reading, cands)))
    }

    private fun startConversion(result: List<GoogleConvertClient.Segment>) {
        // 「きょう」の文節には日付候補（2026/10/06 など）を先頭候補の直後へ差す
        segments = DateCandidates.insertInto(result)
        // 1 文節のままなら、打った綴りの英字も末尾で選べるようにする
        val raw = wordRaw.toString()
        segments = LatinCandidates.insertInto(segments, raw, RomajiConverter.flush(raw))
        choices = IntArray(result.size)
        activeSegment = 0
        updateConversionComposing()
        syncCandidateBar()
    }

    private fun currentConversionText(): CharSequence {
        val sb = SpannableStringBuilder()
        for (i in segments.indices) {
            val start = sb.length
            sb.append(segments[i].candidates[choices[i]])
            sb.setSpan(UnderlineSpan(), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            if (i == activeSegment) {
                sb.setSpan(
                    BackgroundColorSpan(HIGHLIGHT),
                    start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        }
        return sb
    }

    private fun updateConversionComposing() {
        val ic = currentInputConnection ?: return
        showComposing(ic, currentConversionText())
    }

    private fun syncCandidateBar() {
        val view = inputView ?: return
        view.onDeviceChip = candidatesFromOnDevice
        if (converting) {
            // 文節編集モード: その文節の候補 + 文節送り
            view.setCandidates(
                segments[activeSegment].candidates,
                choices[activeSegment],
                withSegmentNav = true,
            )
            view.statusLabel = buildStatusLabel()
            return
        }
        if (liveCandidates.isNotEmpty()) {
            // 自動候補: 全文候補のみ。選択ハイライトも文節送りも出さない。
            view.setCandidates(liveCandidates.map { it.surface }, selected = -1, withSegmentNav = false)
            view.statusLabel = buildStatusLabel()
            return
        }
        view.clearCandidates()
        view.statusLabel = buildStatusLabel()
    }

    private fun cycleCandidate() {
        if (!converting) return
        val cands = segments[activeSegment].candidates
        choices[activeSegment] = (choices[activeSegment] + 1) % cands.size
        updateConversionComposing()
        inputView?.setCandidateSelection(choices[activeSegment])
    }

    /** 変換中なら現在の選択で確定する。 */
    private fun finishConversionIfAny() {
        if (!converting) return
        val text = StringBuilder()
        val reading = StringBuilder()
        for (i in segments.indices) {
            text.append(segments[i].candidates[choices[i]])
            reading.append(segments[i].reading)
        }
        val now = System.currentTimeMillis()
        // 全文と、文節が複数あれば各文節も覚える
        recordHistory(reading.toString(), text.toString(), now)
        if (segments.size > 1) {
            for (i in segments.indices) {
                recordHistory(segments[i].reading, segments[i].candidates[choices[i]], now)
            }
        }
        segments = emptyList()
        choices = IntArray(0)
        activeSegment = 0
        kana.setLength(0)
        romaji.setLength(0)
        endWord()
        val ic = currentInputConnection
        if (ic != null) {
            // 戻す先は全文節の読みを繋いだひらがな
            commitFinal(ic, text.toString(), reading.toString())
        } else {
            // 接続が無いのでアプリ側には何も入っていない。
            // ここで確定を記録すると、次に繋がった入力欄で「存在しない確定」を
            // 取り消そうとしてテキストを壊す。記録は持たない。
            noteComposingGone()
            clearUndo()
        }
        syncCandidateBar()
    }

    /**
     * 変換をやめる。[restoreKana] が true ならひらがな合成状態に戻す
     * （false は入力先が変わったときなどの単純破棄）。
     */
    private fun cancelConversion(restoreKana: Boolean) {
        converter.cancel()
        onDevice?.cancel()
        if (segments.isEmpty()) {
            if (!restoreKana) syncCandidateBar()
            return
        }
        segments = emptyList()
        choices = IntArray(0)
        activeSegment = 0
        syncCandidateBar()
        if (restoreKana) {
            updateComposing()
            // ひらがな合成に戻ったので自動候補を出し直す
            scheduleLiveSuggest()
        }
    }

    // ------------------------------------------------------------ view 連携

    /** abc ⇄ かな のトグル（カタカナへはかなモード中のシフトストロークで）。 */
    override fun onModeToggle() {
        // 英語版にかな入力は無い（左上のボタンは単語削除になっている）
        if (english) return
        stopVoiceForOtherInput()
        learner.onOther(System.currentTimeMillis())
        finishConversionIfAny()
        clearUndo()
        flushComposing()
        handler.removeCallbacks(liveSuggestRunnable)
        clearLiveSuggest()
        inputMode = if (inputMode == InputMode.LATIN) InputMode.HIRAGANA else InputMode.LATIN
        persistMode()
        shift = Shift.OFF
        tempLatin = TempLatin.NONE
        symbolMode = SymbolMode.NORMAL
        syncView()
    }

    override fun onCursorMove(forward: Boolean) {
        stopVoiceForOtherInput()
        moveCursor(forward)
    }

    /**
     * カーソルを 1 つ動かす。
     * ボイスコマンドからも呼ぶので、音声入力を止める処理は呼び出し側に置く。
     */
    private fun moveCursor(forward: Boolean) {
        // 合成中はカーソル移動と競合するので、先に確定してから動かす
        finishConversionIfAny()
        clearUndo()
        autoSpaced = false
        flushComposing()
        sendDownUpKeyEvents(
            if (forward) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT,
        )
    }

    /**
     * 全選択ボタンの長押し。直前に確定した文字列だけを選択する。
     *
     * 確定アンドゥ用に持っている「最後の確定」をそのまま使う。
     * 確定のあとにカーソル移動や別の入力が挟まっていれば無効になっているので、
     * そのときは素直に全選択へ落とす。
     */
    override fun onSelectLastCommit() {
        val ic = currentInputConnection ?: return
        stopVoiceForOtherInput()
        finishConversionIfAny()
        autoSpaced = false
        // 長押しの前にすでに選択が残っていれば、そこで消す（タップと同じ扱い）
        if (deleteOwnSelection(ic)) {
            clearUndo()
            return
        }
        val undo = lastCommit
        if (undo != null && composingLength() == 0 && selectLastCommit(ic, undo.surface)) {
            // selectLastCommit が ownSelection を立てているので、ここでは捨てない
            lastCommit = null
            return
        }
        clearUndo()
        ic.performContextMenuAction(android.R.id.selectAll)
    }

    /**
     * カーソルの直前 [length] 文字を選択する。選択できたら true。
     *
     * 選択したままストロークを書くと、InputConnection の既定動作で
     * 選択範囲が置き換わる（＝書き直しになる）。
     */
    private fun selectLastCommit(ic: InputConnection, text: String): Boolean {
        if (text.isEmpty()) return false
        val extracted = ic.getExtractedText(ExtractedTextRequest(), 0) ?: return false
        val cursor = extracted.startOffset + extracted.selectionEnd
        val start = cursor - text.length
        if (start < 0 || extracted.selectionStart != extracted.selectionEnd) return false
        // 直前が本当にその文字列か確かめてから選択する（別アプリが書き換えている場合の保険）
        val before = ic.getTextBeforeCursor(text.length, 0)
        if (before?.toString() != text) return false
        if (!ic.setSelection(start, cursor)) return false
        // 続けてタップされたらこの範囲を消してよい
        ownSelection = start to cursor
        return true
    }

    /**
     * 全選択ボタンのタップ。
     *
     * 1 回目は全選択、**すでに選択されている状態なら 2 回目で削除**する。
     * 消す対象は「テキスト全体が選択されている」か「長押しでこちらが選択した範囲」
     * のどちらかに限る。ユーザーがアプリ側で自分で選んだ範囲まで消してしまうと、
     * 全選択のつもりが消去になって取り返しがつかないため。
     */
    override fun onSelectAll() {
        stopVoiceForOtherInput()
        selectAllOrDelete()
    }

    /**
     * 全選択（すでに選択されていれば削除）。
     * ボイスコマンドからも呼ぶので、音声入力を止める処理は呼び出し側に置く。
     */
    private fun selectAllOrDelete() {
        val ic = currentInputConnection ?: return
        finishConversionIfAny()
        autoSpaced = false
        flushComposing()
        // 選択の判定は clearUndo より先に行う（clearUndo が ownSelection を捨てるため）
        val deleted = deleteOwnSelection(ic)
        clearUndo()
        if (deleted) return
        ic.performContextMenuAction(android.R.id.selectAll)
    }

    /**
     * 選択範囲がこちらの意図したもの（全体 or 長押しで選んだ範囲）なら削除して true。
     * それ以外（選択が無い・ユーザーが自分で選んだ範囲）なら何もせず false。
     */
    private fun deleteOwnSelection(ic: InputConnection): Boolean {
        val extracted = ic.getExtractedText(ExtractedTextRequest(), 0) ?: return false
        val start = extracted.selectionStart
        val end = extracted.selectionEnd
        if (end <= start) return false
        val length = extracted.text?.length ?: return false
        val whole = start == 0 && end >= length
        val mine = ownSelection?.let { it.first == start && it.second == end } == true
        if (!whole && !mine) return false
        ownSelection = null
        // 選択範囲を空文字で置き換える = 削除
        commitFinal(ic, "")
        return true
    }

    override fun onCandidateSelected(index: Int) {
        stopVoiceForOtherInput()
        if (!converting) {
            // 自動候補は全文確定
            if (index in liveCandidates.indices) commitLiveCandidate(liveCandidates[index])
            return
        }
        if (index !in segments[activeSegment].candidates.indices) return
        choices[activeSegment] = index
        if (activeSegment < segments.size - 1) {
            activeSegment++
            updateConversionComposing()
            syncCandidateBar()
        } else {
            finishConversionIfAny()
        }
    }

    override fun onOpenSettings() {
        // 設定画面へ移るあいだ録音を続けない
        stopVoiceForOtherInput()
        // IME サービスからの起動なので NEW_TASK が必須
        startActivity(
            Intent(this, SettingsActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        )
    }

    override fun onSegmentStep(forward: Boolean) {
        stopVoiceForOtherInput()
        if (!converting) return
        val next = activeSegment + if (forward) 1 else -1
        if (next !in segments.indices) return
        activeSegment = next
        updateConversionComposing()
        syncCandidateBar()
    }

    // ------------------------------------------------------------- 音声入力

    /**
     * 手書きゾーンに「長押しで音声入力」を出すか（＝長押しを受け付けるか）。
     *
     * 設定・入力欄・端末の対応状況の 3 つが揃ったときだけ出す。
     * 使えない端末で案内だけ出しても、長押ししたユーザーを空振りさせるだけなので出さない。
     */
    private fun syncVoiceAvailability() {
        inputView?.voiceAvailable = premiumUnlocked &&
            Prefs.isVoiceInputEnabled(this) && voiceAllowedHere && voiceUsableOnThisDevice()
        // 試用が終わって未購入なら、手書きゾーンの背景にプレミアムの案内を出す
        inputView?.premiumNotice = !premiumUnlocked
    }

    /**
     * プレミアムの鍵を引き直す（試用切れ・購入・払い戻しの反映）。
     *
     * 開閉が切り替わったら辞書を開き直す。拡張辞書を使うかどうかは
     * [OnDeviceDictionary.open] が鍵を見て決めるので、開き直すだけで入れ替わる。
     * 切り替わったら true（英単語の予測の可否は呼び出し側で引き直す）。
     */
    private fun syncEntitlement(): Boolean {
        val unlocked = Entitlement.isUnlocked(this)
        if (unlocked == premiumUnlocked) return false
        premiumUnlocked = unlocked
        OnDeviceConverter.reset()
        onDevice = OnDeviceConverter.get(this)
        syncVoiceAvailability()
        // テーマもプレミアム。Classic 以外を選んでいたら、描き直すためにビューを作り直す
        if (PadTheme.selected(this) != PadTheme.CLASSIC) recreateInputView()
        return true
    }

    /**
     * 入力ビューを作り直す（テーマの切り替え）。色は Paint を作るときに読むので、
     * 塗り替えるより作り直すほうが確実。書きかけの単語や合成中の文字は IME 側にあるので失われない。
     */
    private fun recreateInputView() {
        if (inputView == null) return
        setInputView(onCreateInputView())
        syncCandidateBar()
    }

    /** この端末・この設定で音声認識を始められるか（マイクの許可はここでは見ない）。 */
    private fun voiceUsableOnThisDevice(): Boolean =
        voice.onDeviceAvailable() ||
            (!Prefs.isVoiceOnDeviceOnly(this) && voice.serviceAvailable())

    /** 手書きゾーンの長押し。 */
    override fun onVoiceStart() {
        if (voiceActive) return
        if (currentInputConnection == null) return
        if (!premiumUnlocked) return
        if (!Prefs.isVoiceInputEnabled(this)) return
        if (!voiceAllowedHere) {
            showVoiceNotice(str(R.string.voice_blocked_field))
            return
        }
        when (voice.check()) {
            VoiceInput.Ready.ON_DEVICE -> beginVoice(onDevice = true)

            VoiceInput.Ready.SERVICE ->
                // 音声を端末外へ出す経路は、ネット変換とまったく同じ基準で欄ごとに止める
                if (netConvertAllowedHere) {
                    beginVoice(onDevice = false)
                } else {
                    showVoiceNotice(str(R.string.voice_blocked_field_service))
                }

            VoiceInput.Ready.NEED_PERMISSION -> {
                showVoiceNotice(str(R.string.voice_need_permission))
                requestMicPermission()
            }

            VoiceInput.Ready.NO_ON_DEVICE -> showVoiceNotice(str(R.string.voice_no_ondevice))
            VoiceInput.Ready.NO_SERVICE -> showVoiceNotice(str(R.string.voice_no_service))
        }
    }

    /**
     * 録音を始める。書きかけは先に確定させてから始めるので、
     * 音声で入った文字列がローマ字合成の途中に割り込むことはない。
     */
    private fun beginVoice(onDevice: Boolean) {
        learner.onOther(System.currentTimeMillis())
        if (converting) finishConversionIfAny() else flushComposing()
        handler.removeCallbacks(liveSuggestRunnable)
        clearLiveSuggest()
        clearUndo()
        inputView?.hideOverlay()
        symbolMode = SymbolMode.NORMAL
        tempLatin = TempLatin.NONE
        syncView()

        voiceActive = true
        voiceOnDevice = onDevice
        voiceContinuous = Prefs.isVoiceContinuous(this)
        voiceSilentRounds = 0
        lastVoiceCommit = null
        autoSpaced = false
        resetVoiceUtterance()
        voiceLead = voiceLeadHere()
        inputView?.voiceContinuous = voiceContinuous
        showVoiceBanner(UniStrokeView.VoiceState.LISTENING, listeningMessage())
        voice.start(voiceCallback)
    }

    /** いま録音中であることの表示。どのエンジンで聞いているかを必ず出す。 */
    private fun listeningMessage(): String = str(
        when {
            voiceOnDevice && voiceContinuous -> R.string.voice_listening_ondevice_continuous
            voiceOnDevice -> R.string.voice_listening_ondevice
            voiceContinuous -> R.string.voice_listening_service_continuous
            else -> R.string.voice_listening_service
        },
    )

    private val voiceCallback = object : VoiceInput.Callback {

        override fun onVoiceReady() = Unit

        /** 端末内で始めたが端末のサービスへ切り替わった。表示も実態に合わせる。 */
        override fun onVoiceEngineChanged(onDevice: Boolean) {
            if (!voiceActive) return
            voiceOnDevice = onDevice
            showVoiceBanner(UniStrokeView.VoiceState.LISTENING, listeningMessage())
        }

        override fun onVoiceLevel(rms: Float) {
            inputView?.setVoiceLevel(rms)
        }

        override fun onVoicePartial(text: String) {
            if (!voiceActive) return
            // 聞き取り途中は未確定表示（下線付き）で見せるだけ。確定は onVoiceResult のみ。
            voicePartial = text
            currentInputConnection?.let { showVoicePreview(it) }
        }

        override fun onVoiceWorking() {
            if (!voiceActive) return
            voiceAwaitingResult = true
            showVoiceBanner(
                UniStrokeView.VoiceState.WORKING,
                str(R.string.voice_working),
            )
        }

        override fun onVoiceResult(text: String) {
            // 発話の途中で手書きされた分。結果（またはコマンド）の前後関係は
            // 「書いた時点で見えていた文のうしろ」なので、結果を入れた直後に続ける。
            val tail = takeVoiceTail()
            val ic = currentInputConnection
            if (ic == null) {
                // 入力欄がもう無い。合成領域の記録だけ落として捨てる。
                voiceActive = false
                noteComposingGone()
                hideVoiceBanner()
                return
            }
            voiceSilentRounds = 0

            // 発話まるごとがコマンドなら、文字にせず操作として実行する
            val command = if (Prefs.isVoiceCommandsEnabled(this@UniStrokeIME)) {
                VoiceCommands.match(text, english)
            } else {
                null
            }
            if (command != null) {
                // 聞き取り途中に出していた未確定表示（コマンドの読み）は残さない
                clearComposing(ic)
                inputView?.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                // 手書きした分は捨てない。コマンド（送信・終了など）より先に入れる。
                applyVoiceText(ic, tail)
                if (runVoiceCommand(command, ic)) return
                continueOrFinishVoice()
                return
            }

            // 音声認識の結果は既に変換済みの文字列で、対応する読みが無い。
            // 確定アンドゥ（バックスペース 1 回で戻す）には載せられないので載せない。
            // 英語版では、前の語とくっつかないように空白を先に置く（[voiceLead]）
            val spoken = voiceLead + text
            commitFinal(ic, spoken)
            lastVoiceCommit = spoken
            applyVoiceText(ic, tail)
            endWord()
            syncView()
            continueOrFinishVoice()
        }

        override fun onVoiceFailed(message: String, silent: Boolean) {
            val hadPartial = voiceActive
            // 聞き取れなくても、手書きした分は利用者が自分で書いたものなので入れる
            val tail = takeVoiceTail()
            if (hadPartial) {
                currentInputConnection?.let {
                    clearComposing(it)
                    applyVoiceText(it, tail)
                }
            }
            // 連続入力で「まだ何も話していない」だけなら、黙って聞き直す。
            // ただし続くようならマイクを開けたままにせず自動で終わる。
            if (hadPartial && voiceContinuous && silent &&
                ++voiceSilentRounds < MAX_VOICE_SILENT_ROUNDS
            ) {
                continueOrFinishVoice()
                return
            }
            voiceActive = false
            if (hadPartial && voiceContinuous && silent) {
                // 黙ったまま終わったので、エラーではなく「終わりました」と伝える
                showVoiceNotice(str(R.string.voice_finished))
            } else {
                showVoiceNotice(message)
            }
        }
    }

    /**
     * ボイスコマンドを実行する。
     *
     * @return 音声入力そのものを終えたら true（呼び出し側はそこで打ち切る）
     */
    private fun runVoiceCommand(command: VoiceCommands.Command, ic: InputConnection): Boolean {
        when (command) {
            VoiceCommands.Command.ENTER -> onReturn(ic)
            VoiceCommands.Command.SPACE -> onSpace(ic)
            VoiceCommands.Command.CONVERT -> requestConversion()
            VoiceCommands.Command.COMMIT -> {
                finishConversionIfAny()
                flushComposing()
            }

            VoiceCommands.Command.BACKSPACE -> {
                onBackspace(ic)
                // 1 文字消したので、まるごと取り消す対象としては当てにできない
                lastVoiceCommit = null
            }

            VoiceCommands.Command.DELETE_PHRASE -> deleteVoicePhrase(ic)
            VoiceCommands.Command.UNDO -> undoVoiceCommit(ic)
            VoiceCommands.Command.SELECT_ALL -> selectAllOrDelete()
            VoiceCommands.Command.CURSOR_LEFT -> moveCursor(false)
            VoiceCommands.Command.CURSOR_RIGHT -> moveCursor(true)
            VoiceCommands.Command.STOP -> {
                // それまでに入れた内容は残したまま終わる
                endVoice()
                showVoiceNotice(str(R.string.voice_finished))
                return true
            }
        }
        return false
    }

    // ------------------------------------------------- 音声入力中の手書き

    /**
     * 音声入力中に書かれたストローク。音声入力は止めずに、文末に付くものだけを受け付ける。
     *
     *   記号（タップ = Punctuation Shift / ＼ = Extended Shift のあとの 1 ストローク）
     *   スペース・改行・バックスペース
     *
     * 英字・数字・シフトは受け付けない（無視する）。録音中に手が触れて出た
     * ストロークで文字が紛れ込んだり、話の途中で音声入力が切れたりしないようにするため。
     *
     * 発話の途中（聞き取り途中の文字列が出ている／結果待ち）に書いたものは、
     * 文のうしろに付くよう [voiceTail] に溜めて、認識結果のあとに入れる。
     * 発話の合間に書いたものはその場で入れる。
     */
    private fun onVoiceStroke(ic: InputConnection, symbol: String, zone: Zone) {
        lastZone = zone
        // 手を動かしているあいだは「黙ったまま」と数えない（連続入力の自動終了）
        voiceSilentRounds = 0

        if (symbol == UniStrokeView.UNRECOGNIZED) {
            if (symbolMode != SymbolMode.NORMAL) {
                symbolMode = SymbolMode.NORMAL
                syncView()
            }
            return
        }

        if (symbol == StrokeTemplates.TAP) {
            when (symbolMode) {
                SymbolMode.NORMAL -> symbolMode = SymbolMode.PUNCTUATION
                SymbolMode.PUNCTUATION -> {
                    symbolMode = SymbolMode.NORMAL
                    voiceWrite(ic, voiceSymbolText(".", zone))
                }
                SymbolMode.EXTENDED -> {
                    symbolMode = SymbolMode.NORMAL
                    voiceWrite(ic, voiceSymbolText("•", zone))
                }
            }
            syncView()
            return
        }

        if (symbolMode != SymbolMode.NORMAL) {
            symbolMode = SymbolMode.NORMAL
            when (symbol) {
                // 記号シフト中の右->左横線はモード解除だけ（通常の入力と同じ）
                StrokeTemplates.BACKSPACE, StrokeTemplates.TAB -> Unit
                else -> voiceWrite(ic, voiceSymbolText(symbol, zone))
            }
            syncView()
            return
        }

        when (symbol) {
            StrokeTemplates.EXT_SHIFT -> enterExtended()
            // 「／」はかなモードではカナ切替。音声入力中は意味が無いので abc のときだけ通す
            StrokeTemplates.EXT_SHIFT_ALT -> if (inputMode == InputMode.LATIN) enterExtended()
            StrokeTemplates.SPACE -> voiceWrite(ic, " ")
            StrokeTemplates.RETURN -> voiceWrite(ic, "\n")
            StrokeTemplates.BACKSPACE -> voiceBackspace(ic)
            else -> Unit
        }
    }

    /**
     * 音声入力中に書いた記号の字形。日本語版は全角（、。！？）。
     * 通常の入力と同じく、数字窓で書いたものは半角のままにする。
     */
    private fun voiceSymbolText(symbol: String, zone: Zone): String =
        if (!english && zone != Zone.NUMBER) toZenkakuSymbol(symbol) else symbol

    /** いま発話の途中か（聞き取り途中の文字列が出ている、または結果待ち）。 */
    private fun voiceUtteranceOpen(): Boolean = voicePartial.isNotEmpty() || voiceAwaitingResult

    /** 手書きの文字（改行は '\n'）を入れる。発話の途中なら結果のうしろへ回す。 */
    private fun voiceWrite(ic: InputConnection, text: String) {
        if (voiceUtteranceOpen()) {
            voiceTail.append(text)
            showVoicePreview(ic)
            return
        }
        applyVoiceText(ic, text)
        // カーソル直前が変わったので、次の発話の前に置く空白を決め直す
        voiceLead = voiceLeadHere()
    }

    /**
     * 音声入力中のバックスペース。
     *
     * 溜めてある手書き分があればその末尾を、無ければ確定済みの 1 文字を消す。
     * 聞き取り途中の文字列は認識器のもので、こちらから 1 文字だけ削ることはできない
     * （次の途中結果で元に戻る）ので触らない。
     */
    private fun voiceBackspace(ic: InputConnection) {
        if (voiceTail.isNotEmpty()) {
            voiceTail.setLength(voiceTail.length - 1)
            showVoicePreview(ic)
            return
        }
        if (voiceUtteranceOpen()) return
        onBackspace(ic)
        // 「取り消し」で消す対象も 1 文字縮める（ずれていれば undoVoiceCommit が何もしない）
        lastVoiceCommit = lastVoiceCommit?.dropLast(1)?.takeIf { it.isNotEmpty() }
        voiceLead = voiceLeadHere()
    }

    /**
     * 手書きの文字をアプリへ入れる。'\n' は改行ストロークとして実行する
     * （検索欄などでは「検索」「送信」になる）。合成領域が空のときに呼ぶこと。
     */
    private fun applyVoiceText(ic: InputConnection, text: String) {
        if (text.isEmpty()) return
        val run = StringBuilder()
        fun commitRun() {
            if (run.isEmpty()) return
            val s = run.toString()
            run.setLength(0)
            commitFinal(ic, s)
            // 文に付けた句読点も「取り消し」でまとめて消えるようにする
            lastVoiceCommit = lastVoiceCommit?.plus(s)
        }
        for (ch in text) {
            if (ch != '\n') {
                run.append(ch)
                continue
            }
            commitRun()
            onReturn(ic)
            // 改行（送信）をまたいでは取り消せない
            lastVoiceCommit = null
        }
        commitRun()
    }

    /** 聞き取り途中の文字列と、そのうしろに付ける手書き分を未確定表示で見せる。 */
    private fun showVoicePreview(ic: InputConnection) {
        val tail = voiceTail.toString().replace("\n", VOICE_TAIL_RETURN_MARK)
        val body = voicePartial + tail
        showComposing(ic, if (body.isEmpty()) "" else voiceLead + body)
    }

    /** 溜めてある手書き分を取り出し、発話の区切りとして状態を戻す。 */
    private fun takeVoiceTail(): String {
        val tail = voiceTail.toString()
        resetVoiceUtterance()
        return tail
    }

    private fun resetVoiceUtterance() {
        voicePartial = ""
        voiceAwaitingResult = false
        voiceTail.setLength(0)
    }

    /**
     * ボイスコマンド「削除」。カーソルの直前の文節を消す
     * （長さは [VoiceCommands.phraseDeleteLength] が決める）。
     *
     * 1 文字ずつの [onBackspace] は通さない。あちらは確定直後だと
     * 「確定を取り消して読みへ戻す」動きになり、話しながら消したいときの期待と違う。
     * 合成中・変換中（手書きのかなが残っている）や選択中は、まずそれを消すだけにする。
     */
    private fun deleteVoicePhrase(ic: InputConnection) {
        clearUndo()
        autoSpaced = false
        autoCapSuppressed = false
        if (converting || composingLength() > 0) {
            onBackspace(ic)
            lastVoiceCommit = null
            return
        }
        if (!ic.getSelectedText(0).isNullOrEmpty()) {
            commitFinal(ic, "")
            lastVoiceCommit = null
            voiceLead = voiceLeadHere()
            return
        }
        val before = ic.getTextBeforeCursor(PHRASE_DELETE_LOOKBACK, 0) ?: return
        val length = VoiceCommands.phraseDeleteLength(before)
        if (length <= 0) return
        ic.deleteSurroundingText(length, 0)
        // 「取り消し」で消す対象も同じだけ縮める（ずれていれば undoVoiceCommit が何もしない）
        lastVoiceCommit = lastVoiceCommit?.dropLast(length)?.takeIf { it.isNotEmpty() }
        voiceLead = voiceLeadHere()
        updateAutoShift()
    }

    /**
     * 直前に音声で入れた文字列をまるごと消す。
     *
     * 消すのは「いまカーソルの直前がその文字列そのものだった」ときだけ。
     * ずれていたら何もしない（[undoLastCommit] と同じく、消しすぎを防ぐため）。
     */
    private fun undoVoiceCommit(ic: InputConnection): Boolean {
        val text = lastVoiceCommit ?: return false
        lastVoiceCommit = null
        if (text.isEmpty()) return false
        val before = ic.getTextBeforeCursor(text.length, 0)
        if (before?.toString() != text) return false
        return ic.deleteSurroundingText(text.length, 0)
    }

    /** 連続入力なら次の発話を聞きに行き、そうでなければセッションを終える。 */
    private fun continueOrFinishVoice() {
        if (!voiceActive) return
        if (!voiceContinuous) {
            voiceActive = false
            hideVoiceBanner()
            return
        }
        showVoiceBanner(UniStrokeView.VoiceState.LISTENING, listeningMessage())
        handler.removeCallbacks(voiceRestartRunnable)
        handler.postDelayed(voiceRestartRunnable, VOICE_RESTART_MS)
    }

    /** 連続入力で次の発話を聞き始める。入力欄が無くなっていたら終わる。 */
    private fun restartVoiceListening() {
        if (!voiceActive) return
        if (currentInputConnection == null) {
            endVoice()
            return
        }
        resetVoiceUtterance()
        voiceLead = voiceLeadHere()
        voice.start(voiceCallback)
    }

    /**
     * これから聞き取る発話の前に置く文字（英語版の空白）。
     *
     * 英語は語を空白で区切るので、文の途中から話し始めたときは空白を 1 つ先に置く。
     * 聞き取り途中の未確定表示を出す前（＝カーソル直前が確定済みの文字のあいだ）に決める。
     */
    private fun voiceLeadHere(): String {
        if (!english) return ""
        val before = currentInputConnection?.getTextBeforeCursor(1, 0)
        return if (EnglishText.needsSpaceBefore(before?.lastOrNull())) " " else ""
    }

    /**
     * バナーの ✕（案内表示ならタップ）。聞き取った内容は捨てる。
     *
     * 話し終わりの判定は認識器に任せてあるので、確定のための操作は無い。
     * 黙ったところで [VoiceInput.Callback.onVoiceResult] が来て自動で確定する。
     */
    override fun onVoiceCancel() = endVoice()

    /**
     * 音声入力を打ち切る。マイクを手放し、聞き取り途中の未確定表示も消す。
     * 何も動いていないときは何もしない（通常の合成領域に触れてはいけない）。
     */
    private fun endVoice() {
        handler.removeCallbacks(voiceRestartRunnable)
        if (!voiceActive && !voice.isListening && !voiceBannerShown) return
        val hadPartial = voiceActive
        voiceActive = false
        voiceContinuous = false
        voiceSilentRounds = 0
        lastVoiceCommit = null
        // 途中でやめたら、その発話に付けるつもりで書いた分も一緒に捨てる
        resetVoiceUtterance()
        voice.cancel()
        // 未確定表示を出しているのは音声のときだけ確実に分かる。
        // それ以外（ローマ字合成中）の合成領域には絶対に触らない。
        if (hadPartial) currentInputConnection?.let { clearComposing(it) }
        hideVoiceBanner()
    }

    /** 手書きやボタン操作が入ったら音声入力は打ち切る（マイクを掴んだままにしない）。 */
    private fun stopVoiceForOtherInput() {
        endVoice()
    }

    private fun showVoiceBanner(state: UniStrokeView.VoiceState, message: String) {
        handler.removeCallbacks(voiceNoticeRunnable)
        voiceBannerShown = true
        inputView?.showVoice(state, message)
    }

    /** 案内・エラーの表示。一定時間で自動的に閉じる（タップでも閉じる）。 */
    private fun showVoiceNotice(message: String) {
        voiceActive = false
        voiceBannerShown = true
        inputView?.showVoice(UniStrokeView.VoiceState.NOTICE, message)
        handler.removeCallbacks(voiceNoticeRunnable)
        handler.postDelayed(voiceNoticeRunnable, VOICE_NOTICE_MS)
    }

    private fun hideVoiceBanner() {
        handler.removeCallbacks(voiceNoticeRunnable)
        voiceBannerShown = false
        inputView?.showVoice(UniStrokeView.VoiceState.OFF, "")
    }

    /**
     * マイクの許可を求める。
     *
     * IME サービスは自分で権限ダイアログを出せないので、透明な Activity を
     * 一瞬だけ経由する。許可されても勝手に録音は始めない（もう一度長押ししてもらう）。
     */
    private fun requestMicPermission() {
        startActivity(
            Intent(this, VoicePermissionActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        )
    }

    // ----------------------------------------------------------------- label

    private fun modeLabel(): String = when (inputMode) {
        InputMode.HIRAGANA -> UniStrokeView.MODE_HIRAGANA
        InputMode.KATAKANA -> UniStrokeView.MODE_KATAKANA
        InputMode.LATIN -> when (shift) {
            Shift.OFF -> UniStrokeView.MODE_LOWER
            Shift.ONCE -> UniStrokeView.MODE_SHIFT
            Shift.LOCK -> UniStrokeView.MODE_CAPS
        }
    }

    private fun syncView() {
        val view = inputView ?: return
        view.modeLabel = modeLabel()
        view.symbolMode = symbolMode
        view.statusLabel = buildStatusLabel()
    }

    /**
     * かなモードで、いま書かれようとしている 1 ストロークに期待される文字。
     * ローマ字の続きとしてありえる文字だけをごく僅かに優遇する（[StrokeRecognizer.CONTEXT_BONUS]）。
     *
     * 認識の直前に毎回問い合わせられるので、状態の同期漏れが起きない。
     */
    override fun expectedSymbols(): Set<String> {
        if (inputMode == InputMode.LATIN) return emptySet()
        // 一時アルファベット入力中は次に来る文字が任意なので偏らせない
        if (tempLatin != TempLatin.NONE) return emptySet()
        if (symbolMode != SymbolMode.NORMAL || converting) return emptySet()
        return RomajiConverter.expectedNext(romaji.toString())
    }

    /** 描画エリア右上に出す状態インジケータ。 */
    private fun buildStatusLabel(): String = buildString {
        if (inputMode == InputMode.LATIN) {
            when (shift) {
                Shift.ONCE -> append("⇧")
                Shift.LOCK -> append("⇧⇧")
                Shift.OFF -> Unit
            }
        } else {
            when (tempLatin) {
                TempLatin.UPPER -> append(TEMP_LATIN_UPPER)
                TempLatin.LOWER -> append(TEMP_LATIN_LOWER)
                TempLatin.NONE -> Unit
            }
        }
        when (symbolMode) {
            SymbolMode.PUNCTUATION -> { if (isNotEmpty()) append(' '); append("•") }
            SymbolMode.EXTENDED -> { if (isNotEmpty()) append(' '); append("＼") }
            SymbolMode.NORMAL -> Unit
        }
        if (autoLatin) {
            if (isNotEmpty()) append(' ')
            append(AUTO_LATIN_CHIP)
        }
        if (converting) {
            if (isNotEmpty()) append(' ')
            append("${activeSegment + 1}/${segments.size}")
            // 文節編集モードでは候補バーの両端が 《 》 で埋まるので、
            // 「端末内」はチップではなくこちらへ出す。
            if (candidatesFromOnDevice) append(" 端末内")
        }
    }

    private companion object {
        val HIGHLIGHT: Int = Color.argb(90, 125, 247, 160)

        /** 一時アルファベット入力の状態チップ。 */
        const val TEMP_LATIN_UPPER = "A"
        const val TEMP_LATIN_LOWER = "a"

        /** これ以上の smallestScreenWidthDp を「展開状態」とみなす。 */
        const val EXPANDED_MIN_SW_DP = 600

        /**
         * 自動変換候補のデバウンス。体感が即時になるよう短くしてある。
         * リクエスト数は GoogleConvertClient 側の LRU キャッシュと世代番号で抑える。
         */
        const val LIVE_SUGGEST_DELAY_MS = 120L

        /**
         * 自動候補の最大数。候補バーは横スクロール、▼ の一覧は縦スクロールで全部見られる。
         * 20 件だったのは横スクロールだけで見る前提の数で、処理の重さによる上限ではない。
         * 素のひらがな・カタカナと打った綴りの英字は、この数の外に必ず足す。
         */
        const val MAX_LIVE_CANDIDATES = 60

        /**
         * 端末内辞書から取る前方一致予測の件数。
         * 履歴とフレーズ辞書のあとに並ぶ。完全一致の語も含むので、短い読みでは
         * ここが変換候補の代わりにもなる。
         */
        const val ON_DEVICE_PREDICTIONS = 10

        /**
         * 端末内辞書から 1 回に取る前方一致予測の総数。上位 [ON_DEVICE_PREDICTIONS] 件は
         * 従来の位置に、残りは変換候補と Suggest のあと（一覧の下のほう）に並ぶ。
         * 辞書の走査量は件数によらないので、増やしても 1 文字ごとの応答は変わらない。
         */
        const val ON_DEVICE_PREDICTIONS_ALL = 40

        /** 自動アルファベット化中の状態チップ。 */
        const val AUTO_LATIN_CHIP = "abc自動"

        /** 単語削除でカーソルの手前を見る長さ（これより長い語は無い）。 */
        const val WORD_DELETE_LOOKBACK = 64

        /** ボイスコマンド「削除」でカーソルの手前を見る長さ（これより長い文節は無い）。 */
        const val PHRASE_DELETE_LOOKBACK = 64

        /** 音声入力の案内・エラー表示を自動で閉じるまでの時間。 */
        const val VOICE_NOTICE_MS = 4_000L

        /**
         * 連続入力で次の発話を聞き始めるまでの間。
         * 認識器を作り直すので、詰めすぎると取りこぼす。
         */
        const val VOICE_RESTART_MS = 250L

        /**
         * 連続入力で「何も話されなかった」が続いたら自動で終える回数。
         * ハンズフリーでも、黙っているあいだにマイクが開き続けることはない。
         */
        const val MAX_VOICE_SILENT_ROUNDS = 2

        /** 発話の途中に書いた改行の、未確定表示での見せ方（確定時に本物の改行になる）。 */
        const val VOICE_TAIL_RETURN_MARK = "⏎"

        /**
         * かなモードで合成へ足す全角の日本語記号。
         * 読点・句点・長音は読みの一部として変換にかけられる必要がある。
         */
        const val KANA_COMPOSING_SYMBOLS = "ー、。・「」『』（）？！〜…：；"
    }
}
