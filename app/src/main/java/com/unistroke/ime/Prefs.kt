package com.unistroke.ime

import android.content.Context
import android.content.SharedPreferences

/** アプリ全体で共有する設定。キー名を 1 箇所に集約する。 */
object Prefs {

    const val NAME = "unistroke"

    const val KEY_HANDEDNESS = "handedness"
    const val KEY_LAST_INPUT_MODE = "last_input_mode"
    const val KEY_TRAINING_PROMPTED = "training_prompted"

    /** ネット変換のオプトイン状態。 */
    const val KEY_NET_CONVERT = "net_convert"

    /** 一度でも可否を尋ねたか（初回プロンプトを 1 回だけ出すため）。 */
    const val KEY_NET_CONVERT_ASKED = "net_convert_asked"

    /** 変換エンジンの選択（[ENGINE_AUTO] / [ENGINE_ONDEVICE]）。 */
    const val KEY_CONVERT_ENGINE = "convert_engine"

    /** 音声入力（手書きゾーンの長押しで開始）を使うか。 */
    const val KEY_VOICE_INPUT = "voice_input"

    /** 音声認識エンジンの選択（[VOICE_ONDEVICE] / [VOICE_AUTO]）。 */
    const val KEY_VOICE_ENGINE = "voice_engine"

    /** ボイスコマンド（「確定」「取り消し」などを操作として実行する）。 */
    const val KEY_VOICE_COMMANDS = "voice_commands"

    /** 書き癖の自動学習（訂正からの暗黙学習。トレーニングで登録した字形は対象外）。 */
    const val KEY_AUTO_LEARNING = "auto_learning"

    /** 連続音声入力（1 回の長押しで、やめると言うまで聞き続ける）。 */
    const val KEY_VOICE_CONTINUOUS = "voice_continuous"

    /** 速書きの調査用ログ（既定オフ）。 */
    const val KEY_DEBUG_STROKES = "debug_strokes"

    /** 隠しコマンドで「開発者向け」の節を出したか（Play 版のみ意味を持つ）。 */
    const val KEY_DEVELOPER_SHOWN = "developer_shown"

    /** 入っている拡張辞書の版。0 / 未設定なら拡張辞書なし。 */
    const val KEY_DICT_VERSION = "dict_version"

    /** 拡張辞書の更新を自動で確認するか（既定オフ）。 */
    const val KEY_DICT_AUTO_UPDATE = "dict_auto_update"

    /** 最後に更新を確認した時刻。頻繁な問い合わせを抑えるために持つ。 */
    const val KEY_DICT_LAST_CHECK = "dict_last_check"

    /** 拡張辞書の取得をセットアップで一度案内したか。 */
    const val KEY_DICT_PROMPTED = "dict_prompted"

    /** アプリ本体の更新を自動で確認するか（既定オン）。 */
    const val KEY_APP_AUTO_UPDATE = "app_auto_update"

    /** 最後にアプリの更新を確認した時刻。 */
    const val KEY_APP_LAST_CHECK = "app_last_check"

    /**
     * 大画面でパネルを寄せた側（[SIDE_LEFT] / [SIDE_RIGHT]）。v1.5.3 までの形式。
     * 今は [KEY_PANEL_X] で覚える。[KEY_PANEL_X] が無いときの移行元としてだけ読む。
     */
    const val KEY_PANEL_SIDE = "panel_side"

    /** 大画面でのパネル左右位置（0 = 左端 / 1 = 右端）。未設定なら利き手側。 */
    const val KEY_PANEL_X = "panel_x"

    /** 大画面でのパネル上下位置（0 = 最上 / 1 = 最下）。 */
    const val KEY_PANEL_Y = "panel_y"

    /** 大画面でパネルを畳み、つまみだけを画面の下に残しているか（次にタップするまで保つ）。 */
    const val KEY_PANEL_MINIMIZED = "panel_minimized"

    /** プレミアムを購入済みか。書くのは PremiumGate（Google Play の答え）だけ。 */
    const val KEY_PREMIUM_PURCHASED = "premium_purchased"

    /** 試用が始まった時刻（ms）。0 = まだ始まっていない。 */
    const val KEY_TRIAL_START = "trial_start"

    /** これまでに見た最も遅い時刻（ms）。時計を巻き戻して試用を延ばせないようにする。 */
    const val KEY_TRIAL_LAST_SEEN = "trial_last_seen"

    /** 表示と入力の言語（[LANG_AUTO] / [LANG_JA] / [LANG_EN]）。 */
    const val KEY_LANGUAGE = "language"

    /** 英語版: 文頭を自動で大文字にするか（既定オン）。 */
    const val KEY_EN_AUTO_CAP = "en_auto_cap"

    /** 英語版: 単語の予測（候補バー）を使うか（既定オン）。 */
    const val KEY_EN_PREDICT = "en_predict"

    /** 英語版: 定型文（[TextShortcuts]、JSON の配列）。 */
    const val KEY_TEXT_SHORTCUTS = "text_shortcuts"

    /** キーボードの配色（[PadTheme] の id）。 */
    const val KEY_PAD_THEME = "pad_theme"

    /** クラシックの配色のライト／ダーク（[PadTheme.MODE_AUTO] など）。未設定なら自動。 */
    const val KEY_PAD_COLOR_MODE = "pad_color_mode"

    /** リターンで改行をどう入れるか（[ENTER_NEWLINE] / [ENTER_KEY]）。 */
    const val KEY_ENTER_MODE = "enter_mode"

    const val HAND_RIGHT = "right"
    const val HAND_LEFT = "left"

    const val SIDE_LEFT = "left"
    const val SIDE_RIGHT = "right"

    /** オンライン優先。失敗・タイムアウト時は端末内へ落とす。 */
    const val ENGINE_AUTO = "auto"

    /** 常に端末内辞書だけで変換する。 */
    const val ENGINE_ONDEVICE = "ondevice"

    /** 音声認識は端末内エンジンだけを使う（音声を端末から出さない）。 */
    const val VOICE_ONDEVICE = "ondevice"

    /** 端末内が使えないときは端末の音声認識サービスへ渡す（外部送信の可能性あり）。 */
    const val VOICE_AUTO = "auto"

    /**
     * 改行を文字として入れる（既定。Gboard と同じ）。
     * Discord のように Enter キーで送信するアプリでも、改行だけが入る。
     */
    const val ENTER_NEWLINE = "newline"

    /**
     * 改行を Enter キーの押下として送る（v1.5.1 までの動き）。
     * Enter キーで送信するアプリ（Discord など）では送信になる。
     */
    const val ENTER_KEY = "key"

    /** 端末の言語に合わせる（日本語なら日本語版、それ以外は英語版）。 */
    const val LANG_AUTO = "auto"
    const val LANG_JA = "ja"
    const val LANG_EN = "en"

    fun of(context: Context): SharedPreferences =
        // 画面の組み立て前（attachBaseContext）から言語を読みに来ることがある。
        // その時点で applicationContext が取れない場合は、渡された Context で開く。
        (context.applicationContext ?: context).getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun isLeftHanded(context: Context): Boolean =
        of(context).getString(KEY_HANDEDNESS, HAND_RIGHT) == HAND_LEFT

    fun setLeftHanded(context: Context, left: Boolean) {
        of(context).edit()
            .putString(KEY_HANDEDNESS, if (left) HAND_LEFT else HAND_RIGHT)
            // 利き手を変えたら、大画面のパネルも新しい利き手側へ戻す。
            // 以前ドラッグして置いた側に居座ると、設定を変えたのに効かないように見える。
            .remove(KEY_PANEL_SIDE)
            .remove(KEY_PANEL_X)
            .apply()
    }

    /**
     * 大画面でのパネル左右位置（0 = 左端 / 1 = 右端）。
     * ユーザーがドラッグで決めた位置があればそれを、無ければ利き手側の端を使う。
     * v1.5.3 までの「左か右か」（[KEY_PANEL_SIDE]）しか無ければ、その端へ置く。
     */
    fun panelXRatio(context: Context, leftHanded: Boolean): Float {
        val p = of(context)
        if (p.contains(KEY_PANEL_X)) return p.getFloat(KEY_PANEL_X, 1f).coerceIn(0f, 1f)
        return when (p.getString(KEY_PANEL_SIDE, null)) {
            SIDE_LEFT -> 0f
            SIDE_RIGHT -> 1f
            else -> if (leftHanded) 0f else 1f
        }
    }

    /** 大画面でのパネル上下位置。既定は最下（＝従来と同じ画面下）。 */
    fun panelYRatio(context: Context): Float =
        of(context).getFloat(KEY_PANEL_Y, 1f).coerceIn(0f, 1f)

    /** 大画面でパネルを畳んでいるか。既定は畳まない。 */
    fun isPanelMinimized(context: Context): Boolean =
        of(context).getBoolean(KEY_PANEL_MINIMIZED, false)

    fun setPanelMinimized(context: Context, minimized: Boolean) {
        of(context).edit().putBoolean(KEY_PANEL_MINIMIZED, minimized).apply()
    }

    fun setPanelPosition(context: Context, xRatio: Float, yRatio: Float) {
        of(context).edit()
            .putFloat(KEY_PANEL_X, xRatio.coerceIn(0f, 1f))
            .putFloat(KEY_PANEL_Y, yRatio.coerceIn(0f, 1f))
            .apply()
    }

    /**
     * ネット変換（外部サーバへ読みを送る漢字変換）が有効か。
     *
     * 既定は false。ユーザーが明示的に有効化するまで、この IME は一切通信しない。
     * 変換・予測は履歴と内蔵辞書だけで動く。
     */
    fun isNetworkConvertEnabled(context: Context): Boolean =
        // ネット変換を提供しない配布（Google Play 版）では、保存値が何であれ無効
        NetConvertGate.SUPPORTED && of(context).getBoolean(KEY_NET_CONVERT, false)

    /** 可否を記録する。尋ねた事実も同時に立てるので、初回プロンプトは二度出ない。 */
    fun setNetworkConvertEnabled(context: Context, enabled: Boolean) {
        of(context).edit()
            .putBoolean(KEY_NET_CONVERT, enabled)
            .putBoolean(KEY_NET_CONVERT_ASKED, true)
            .apply()
    }

    fun wasNetworkConvertAsked(context: Context): Boolean =
        // 提供しない配布では尋ねること自体が無い（＝尋ね済みとして扱う）
        !NetConvertGate.SUPPORTED || of(context).getBoolean(KEY_NET_CONVERT_ASKED, false)

    /**
     * 拡張辞書の更新を自動で確認するか。既定は false。
     *
     * 有効でも定期的な通信は起こさない。アプリを開いたときに、前回から十分
     * 時間が経っていれば便乗して確認するだけ（[DictionaryUpdater.shouldAutoCheck]）。
     */
    fun isDictAutoUpdate(context: Context): Boolean =
        of(context).getBoolean(KEY_DICT_AUTO_UPDATE, false)

    fun setDictAutoUpdate(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_DICT_AUTO_UPDATE, enabled).apply()
    }

    /**
     * アプリ本体の更新確認。**既定はオン**。
     *
     * 入力中（IME サービス）からは絶対に走らせない。アプリの画面を開いたときだけ、
     * 1 日 1 回を上限に GitHub のリリース情報を見に行く。
     * 送るのは「最新版は何か」という問い合わせだけで、入力内容は含まれない。
     */
    fun isAppAutoUpdate(context: Context): Boolean =
        of(context).getBoolean(KEY_APP_AUTO_UPDATE, true)

    fun setAppAutoUpdate(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_APP_AUTO_UPDATE, enabled).apply()
    }

    /**
     * 変換エンジンの選択。既定は [ENGINE_AUTO]（オンライン優先・失敗したら端末内）。
     *
     * ネット変換自体がオフなら、この値に関わらず端末内だけで動く。
     * つまり通信するのは「ネット変換オン」かつ「エンジンが自動」のときだけ。
     */
    fun convertEngine(context: Context): String =
        of(context).getString(KEY_CONVERT_ENGINE, ENGINE_AUTO) ?: ENGINE_AUTO

    fun setConvertEngine(context: Context, engine: String) {
        of(context).edit().putString(KEY_CONVERT_ENGINE, engine).apply()
    }

    fun isOnDeviceOnly(context: Context): Boolean =
        convertEngine(context) == ENGINE_ONDEVICE

    /**
     * 音声入力を使うか。既定はオン。
     *
     * オンでも、実際に録音が始まるのは手書きゾーンを長押ししたときだけ。
     * マイクの許可も、初めて長押しした時点で初めて尋ねる。
     * オフにすると長押しが無効になり、ゾーンの案内表示も消える。
     */
    fun isVoiceInputEnabled(context: Context): Boolean =
        of(context).getBoolean(KEY_VOICE_INPUT, true)

    fun setVoiceInputEnabled(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_VOICE_INPUT, enabled).apply()
    }

    /**
     * 音声認識エンジン。既定は [VOICE_ONDEVICE]（端末内のみ）。
     *
     * 端末内認識は Android 13 以降でしか使えない。それより前の端末や
     * 端末内認識を持たない端末では、既定のままだと音声入力は動かない
     * （黙って外部へ送る側へ倒さないため）。
     */
    fun voiceEngine(context: Context): String =
        of(context).getString(KEY_VOICE_ENGINE, VOICE_ONDEVICE) ?: VOICE_ONDEVICE

    fun setVoiceEngine(context: Context, engine: String) {
        of(context).edit().putString(KEY_VOICE_ENGINE, engine).apply()
    }

    fun isVoiceOnDeviceOnly(context: Context): Boolean =
        voiceEngine(context) == VOICE_ONDEVICE

    /**
     * ボイスコマンドを使うか。既定はオン。
     *
     * オフにすると「確定」「取り消し」などもそのまま文字として入力される。
     */
    fun isVoiceCommandsEnabled(context: Context): Boolean =
        of(context).getBoolean(KEY_VOICE_COMMANDS, true)

    fun setVoiceCommandsEnabled(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_VOICE_COMMANDS, enabled).apply()
    }

    /**
     * 書き癖の自動学習を使うか。既定はオン。
     *
     * 自動学習は「誤認識 -> バックスペース -> 書き直し」から書き方を覚えるが、
     * 覚えた字形のせいでかえって誤認識が増えることがある。そのときの逃げ道。
     * オフのあいだは新しく覚えず、**自動で覚えた字形も認識に使わない**
     * （データは消さないので、オンに戻せば元どおり）。
     * 「書き方トレーニング」で登録した字形はオフでも使い続ける。
     */
    fun isAutoLearningEnabled(context: Context): Boolean =
        of(context).getBoolean(KEY_AUTO_LEARNING, true)

    fun setAutoLearningEnabled(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_AUTO_LEARNING, enabled).apply()
    }

    /**
     * 連続音声入力を使うか。既定はオン（ハンズフリー向け）。
     *
     * オンのときは 1 回の長押しで、「音声終了」と言うか ✕ を押すまで聞き続ける。
     * ただし何も話されない状態が続けば自動で終わるので、マイクが開きっぱなしにはならない。
     * オフにすると 1 回喋って確定したらそこで終わる。
     */
    fun isVoiceContinuous(context: Context): Boolean =
        of(context).getBoolean(KEY_VOICE_CONTINUOUS, true)

    fun setVoiceContinuous(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_VOICE_CONTINUOUS, enabled).apply()
    }

    /**
     * ストロークのデバッグログを出すか（既定オフ）。
     * 点数・所要時間・スコア・棄却理由を logcat（タグ UniStroke）へ出す。
     * 速書きの認識不良を実機で調べるための開発者向けスイッチ。
     */
    fun isDebugStrokes(context: Context): Boolean =
        of(context).getBoolean(KEY_DEBUG_STROKES, false)

    fun setDebugStrokes(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_DEBUG_STROKES, enabled).apply()
    }

    /**
     * 設定画面に「開発者向け」の節を出すか。
     * 既定で隠す配布（Play 版）では、隠しコマンドで出したあと true になる。
     * 隠さない配布（GitHub 版）では常に true。
     */
    fun isDeveloperShown(context: Context): Boolean =
        !DeveloperGate.HIDDEN_BY_DEFAULT || of(context).getBoolean(KEY_DEVELOPER_SHOWN, false)

    fun setDeveloperShown(context: Context, shown: Boolean) {
        of(context).edit().putBoolean(KEY_DEVELOPER_SHOWN, shown).apply()
    }

    /**
     * 言語の設定。既定は [LANG_AUTO]（端末の言語に合わせる）。
     *
     * 画面の表示だけでなく、IME の動きもこれで決まる（[AppLanguage]）。
     * 英語版ではかな入力を持たず、候補バーは英単語の予測になる。
     */
    fun language(context: Context): String =
        of(context).getString(KEY_LANGUAGE, LANG_AUTO) ?: LANG_AUTO

    fun setLanguage(context: Context, language: String) {
        of(context).edit().putString(KEY_LANGUAGE, language).apply()
    }

    /**
     * 英語版で文頭を自動的に大文字にするか。既定はオン。
     *
     * 大文字にするかどうかは入力欄の指定（文頭を大文字にしてほしい欄か）に従うので、
     * オンでもユーザー名やメールアドレスの欄で勝手に大文字になることはない。
     */
    fun isEnglishAutoCap(context: Context): Boolean =
        of(context).getBoolean(KEY_EN_AUTO_CAP, true)

    fun setEnglishAutoCap(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_EN_AUTO_CAP, enabled).apply()
    }

    /**
     * 英語版で単語の予測を使うか。既定はオン。
     *
     * オフにすると書いた文字はそのまま 1 文字ずつ確定され、候補バーは出ない。
     */
    fun isEnglishPrediction(context: Context): Boolean =
        of(context).getBoolean(KEY_EN_PREDICT, true)

    fun setEnglishPrediction(context: Context, enabled: Boolean) {
        of(context).edit().putBoolean(KEY_EN_PREDICT, enabled).apply()
    }

    /**
     * リターンで改行をどう入れるか。既定は [ENTER_NEWLINE]（文字として入れる）。
     *
     * 効くのは改行を受け付ける欄だけ。「検索」「送信」などを求める欄では、
     * どちらを選んでも欄の指定どおりのアクションを実行する。
     */
    fun enterMode(context: Context): String =
        when (of(context).getString(KEY_ENTER_MODE, ENTER_NEWLINE)) {
            ENTER_KEY -> ENTER_KEY
            else -> ENTER_NEWLINE
        }

    fun isEnterAsKey(context: Context): Boolean = enterMode(context) == ENTER_KEY

    fun setEnterMode(context: Context, mode: String) {
        of(context).edit().putString(KEY_ENTER_MODE, mode).apply()
    }
}
