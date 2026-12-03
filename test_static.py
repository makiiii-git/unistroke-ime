#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
静的検証（この環境に JDK が無いのでコンパイルの代わりに行う）。

  1. すべての .kt の括弧バランス（文字列・文字リテラル・コメントを除外して数える）
  2. 自作クラス/オブジェクトへの参照 `Type.MEMBER` が実在するか
  3. R.string / R.color / R.layout / R.id と、XML の @string/@color 参照の整合
  4. レイアウト XML が指すカスタム View クラスの実在
  5. XML の well-formed 検証
  6. 入力パイプライン（速書き対応）の実装確認
  9. 英語版（values）と日本語版（values-ja）の文言の突き合わせ
"""

from __future__ import annotations

import os
import re
import sys
import xml.dom.minidom

from unistroke_model import PKG, ROOT

FAILURES = []


def check(cond, msg):
    print(("  ok   " if cond else "  FAIL ") + msg)
    if not cond:
        FAILURES.append(msg)


KT_FILES = sorted(f for f in os.listdir(PKG) if f.endswith(".kt"))
RES = os.path.join(ROOT, "app", "src", "main", "res")


def read(path):
    with open(path, encoding="utf-8") as f:
        return f.read()


SRCS = {f[:-3]: read(os.path.join(PKG, f)) for f in KT_FILES}


# --------------------------------------------------------------- 1. 括弧

def strip_kotlin(src: str) -> str:
    """文字列・文字リテラル・コメントを空白へ潰す。"""
    out = []
    i = 0
    n = len(src)
    while i < n:
        c = src[i]
        if c == '"' and src.startswith('"""', i):
            j = src.find('"""', i + 3)
            j = n if j < 0 else j + 3
            out.append(" " * (j - i))
            i = j
            continue
        if c == '"':
            j = i + 1
            while j < n:
                if src[j] == "\\":
                    j += 2
                    continue
                if src[j] == '"':
                    j += 1
                    break
                j += 1
            out.append(" " * (j - i))
            i = j
            continue
        if c == "'":
            j = i + 1
            while j < n:
                if src[j] == "\\":
                    j += 2
                    continue
                if src[j] == "'":
                    j += 1
                    break
                j += 1
            out.append(" " * (j - i))
            i = j
            continue
        if src.startswith("//", i):
            j = src.find("\n", i)
            j = n if j < 0 else j
            out.append(" " * (j - i))
            i = j
            continue
        if src.startswith("/*", i):
            depth = 0
            j = i
            while j < n:
                if src.startswith("/*", j):
                    depth += 1
                    j += 2
                    continue
                if src.startswith("*/", j):
                    depth -= 1
                    j += 2
                    if depth == 0:
                        break
                    continue
                j += 1
            out.append(" " * (j - i))
            i = j
            continue
        out.append(c)
        i += 1
    return "".join(out)


def balance(name, code):
    pairs = {")": "(", "]": "[", "}": "{"}
    stack = []
    line = 1
    for ch in code:
        if ch == "\n":
            line += 1
        elif ch in "([{":
            stack.append((ch, line))
        elif ch in ")]}":
            if not stack or stack[-1][0] != pairs[ch]:
                return "%s: %d 行目の '%s' が対応しない" % (name, line, ch)
            stack.pop()
    if stack:
        return "%s: %d 行目の '%s' が閉じていない" % (name, stack[-1][1], stack[-1][0])
    return None


# --------------------------------------------- 2. 型メンバの参照整合

DECL_RE = re.compile(
    r"\b(?:object|class|interface|enum\s+class|data\s+class|sealed\s+class)\s+(\w+)")
MEMBER_RE = re.compile(
    r"\b(?:fun|val|var)\s+(?:<[^>]*>\s*)?(\w+)")
ENUM_BODY_RE = re.compile(r"\benum\s+class\s+\w+[^{]*\{([^}]*)\}", re.S)

# import 行は「型のメンバ参照」ではないので参照検査から外す。
# 外さないと android.Manifest.permission.X のようなフレームワークの import が、
# 同名の自作型（DictionaryUpdater.Manifest）への参照と誤認される。
IMPORT_RE = re.compile(r"^\s*import\s+.*$", re.M)


# enum / object / data class が暗黙に持つメンバ
IMPLICIT = {
    "valueOf", "values", "entries", "name", "ordinal", "Companion", "INSTANCE",
    "copy", "equals", "hashCode", "toString", "javaClass", "class",
}


def declared_types():
    """型名 -> それを宣言しているファイルの一覧。

    入れ子の型は別のクラスの中で同じ名前を使える（AppUpdater.Failure と
    DictionaryUpdater.Failure など）。1 つに決め打ちすると、
    先に見つかったほうだけを正として他方を「存在しない」と誤判定するので、
    宣言しているファイルを全部覚えておく。
    """
    out = {}
    for name, src in SRCS.items():
        code = strip_kotlin(src)
        for m in DECL_RE.finditer(code):
            out.setdefault(m.group(1), []).append(name)
    return out


def members_of_file(name):
    code = strip_kotlin(SRCS[name])
    out = set(MEMBER_RE.findall(code))
    out |= set(DECL_RE.findall(code))
    for body in ENUM_BODY_RE.findall(code):
        for entry in re.findall(r"\b([A-Z][A-Z0-9_]*)\b", body):
            out.add(entry)
    # data class / コンストラクタ引数
    for m in re.finditer(r"\b(?:data\s+class|class)\s+\w+\s*\(([^)]*)\)", code, re.S):
        for p in re.findall(r"\b(?:val|var)\s+(\w+)", m.group(1)):
            out.add(p)
    return out


def main():
    print("=== 1. Kotlin の括弧バランス ===")
    for name in sorted(SRCS):
        err = balance(name + ".kt", strip_kotlin(SRCS[name]))
        check(err is None, err or "%s.kt の括弧が閉じている" % name)

    print("\n=== 2. 自作型へのメンバ参照 ===")
    types = declared_types()
    cache = {}
    bad = []
    refs = 0
    for name, src in SRCS.items():
        code = IMPORT_RE.sub("", strip_kotlin(src))
        for m in re.finditer(r"\b([A-Z]\w+)\.(\w+)", code):
            tname, member = m.group(1), m.group(2)
            owners = types.get(tname)
            if not owners:
                continue  # Android / stdlib の型
            if member in IMPLICIT:
                continue
            # 同じ名前の入れ子型が複数あるときは、参照元のファイル自身の宣言を優先する。
            # それが無ければ、宣言しているどれかに在れば解決とみなす。
            candidates = [name] if name in owners else owners
            refs += 1
            if not any(member in cache.setdefault(o, members_of_file(o)) for o in candidates):
                bad.append("%s.kt: %s.%s が %s に無い"
                           % (name, tname, member, " / ".join(c + ".kt" for c in candidates)))
    check(not bad, "自作型への参照 %d 件がすべて解決する%s"
          % (refs, "" if not bad else " -> " + "; ".join(sorted(set(bad))[:6])))

    print("\n=== 3. リソース参照 ===")
    strings = set(re.findall(r'<string name="([^"]+)"', read(os.path.join(RES, "values", "strings.xml"))))
    colors = set(re.findall(r'<color name="([^"]+)"', read(os.path.join(RES, "values", "colors.xml"))))
    styles = set(re.findall(r'<style name="([^"]+)"', read(os.path.join(RES, "values", "themes.xml"))))
    layouts = {f[:-4] for f in os.listdir(os.path.join(RES, "layout"))}
    drawables = {f[:-4] for f in os.listdir(os.path.join(RES, "drawable"))}
    ids = set()
    for f in os.listdir(os.path.join(RES, "layout")):
        ids |= set(re.findall(r'android:id="@\+id/([^"]+)"', read(os.path.join(RES, "layout", f))))

    missing = []
    for name, src in SRCS.items():
        # android.R.* はフレームワーク側のリソースなので除外する
        code = strip_kotlin(src).replace("android.R.", "ANDROID_R_")
        for kind, pool in (("string", strings), ("color", colors), ("layout", layouts),
                           ("style", styles), ("id", ids)):
            for m in re.findall(r"\bR\.%s\.(\w+)" % kind, code):
                if m not in pool:
                    missing.append("%s.kt: R.%s.%s" % (name, kind, m))
    check(not missing, "Kotlin からのリソース参照がすべて実在する%s"
          % ("" if not missing else " -> " + ", ".join(missing[:8])))

    xml_missing = []
    xml_files = []
    for sub in ("layout", "values", "values-ja", "xml", "drawable"):
        d = os.path.join(RES, sub)
        xml_files += [os.path.join(d, f) for f in os.listdir(d) if f.endswith(".xml")]
    xml_files.append(os.path.join(ROOT, "app", "src", "main", "AndroidManifest.xml"))
    for path in xml_files:
        body = read(path)
        for kind, pool in (("string", strings), ("color", colors), ("style", styles),
                           ("drawable", drawables), ("layout", layouts)):
            for m in re.findall(r'"@%s/([\w.]+)"' % kind, body):
                if m not in pool:
                    xml_missing.append("%s: @%s/%s" % (os.path.basename(path), kind, m))
    check(not xml_missing, "XML からのリソース参照がすべて実在する%s"
          % ("" if not xml_missing else " -> " + ", ".join(xml_missing[:8])))

    print("\n=== 4. レイアウトが指すカスタム View ===")
    custom = set()
    for f in os.listdir(os.path.join(RES, "layout")):
        custom |= set(re.findall(r"<com\.unistroke\.ime\.(\w+)", read(os.path.join(RES, "layout", f))))
    for c in sorted(custom):
        check(c in types, "%s クラスが存在する（%s.kt）" % (c, types.get(c)))

    print("\n=== 5. XML の well-formed ===")
    for path in xml_files:
        try:
            xml.dom.minidom.parse(path)
            ok = True
        except Exception as e:  # noqa: BLE001
            ok = False
            print("       %s: %s" % (path, e))
        check(ok, "%s が well-formed" % os.path.relpath(path, ROOT))

    print("\n=== 6. 入力パイプライン（速書き対応） ===")
    v = SRCS["UniStrokeView"]
    check("getHistoricalX" in v and "getHistoricalY" in v,
          "MOVE の履歴サンプルを取り込んでいる（速書きで軌跡が粗くならない）")
    check(v.count("event.historySize") >= 2,
          "MOVE と UP の両方で履歴サンプルを消化している")
    check("ACTION_POINTER_DOWN" in v,
          "2 本目の指で現在のストロークを即確定している")
    check("STROKE_GUARD_MS" not in v, "ペンダウンの抑制時間（STROKE_GUARD_MS）が撤廃されている")
    check("lastUpTime" not in v, "抑制時間用の状態が残っていない")
    up = v[v.find("MotionEvent.ACTION_UP ->"):]
    up = up[:up.find("MotionEvent.ACTION_CANCEL")]
    check("finishStroke()" in up, "ペンアップで即座に認識している（遅延なし）")
    check("postDelayed" not in up, "ペンアップから認識までに遅延を挟んでいない")
    fs = v[v.find("private fun finishStroke()"):]
    fs = fs[:fs.find("private fun clearStroke()")]
    check("listener?.onSymbol(" in fs, "認識結果を同期的に通知している（処理順序が保証される）")
    check(fs.find("strokeFade.start()") < fs.find("listener?.onSymbol("),
          "フェード開始より前に軌跡を退避している（次のストロークと干渉しない）")

    print("\n=== 7. 見本のパラメトリック生成器 ===")
    s = SRCS["SampleStrokes"]
    check("fun loopGlyph(" in s, "SampleStrokes がパラメトリック生成器を持つ")
    check(re.search(r"val cx = -r \* SQ", s) and re.search(r"val cy = -r \* SQ", s),
          "円の中心が T1 の左上（= 進行方向 135° の右手側 -> 時計回り）")
    check("45f + 270f * i / steps" in s, "円弧は位置角 45° から 270° ぶん（時計回り）")
    check("SAMPLE_LOOP_R" in s and "SAMPLE_ARM" in s and "SAMPLE_ARC_STEPS" in s,
          "見本のパラメータが定数として外に出ている")
    check('"k" to K' in s and '"x" to X' in s and '"+" to K' in s,
          "K / X / + の見本が同じ生成器（loopGlyph）から来る")
    check('"b" to B' in s, "B にも見本専用ストロークがある（始点と終点を重ねない）")
    check("mirrored = true" in s, "X は K の鏡像として生成している")
    check("loopGlyph" in s and "listOf(" not in s.split("fun loopGlyph")[0].split("OVERRIDES")[0],
          "見本の座標をハードコードしていない")
    t = SRCS["StrokeTemplates"]
    check("SampleStrokes.loopGlyph" in t or "同じ式" in t,
          "認識テンプレート側に生成元の式が明記されている")

    print("\n=== 8. 音声入力 ===")
    manifest = read(os.path.join(ROOT, "app", "src", "main", "AndroidManifest.xml"))
    check("android.permission.RECORD_AUDIO" in manifest, "マイク権限を宣言している")
    check("android.speech.RecognitionService" in manifest,
          "音声認識サービスへの queries がある（Android 11 以降で必要）")
    check(".VoicePermissionActivity" in manifest, "権限要求用の Activity を宣言している")

    tap_ms = int(re.search(r"TAP_MAX_MS = (\d+)L", v).group(1))
    voice_ms = int(re.search(r"VOICE_LONG_PRESS_MS = (\d+)L", v).group(1))
    check(voice_ms > tap_ms,
          "長押し判定 %dms がタップ上限 %dms より長い（Punctuation Shift を奪わない）"
          % (voice_ms, tap_ms))
    check(re.search(r"if \(voiceAvailable && !voiceActive\) \{\s*"
                    r"postDelayed\(voiceLongPressRunnable", v) is not None,
          "音声入力が使えるときだけ長押しを受け付ける（録音中は始め直さない）")
    check("voiceState == VoiceState.NOTICE || voiceCancelRect.contains(x, y)" in v,
          "録音中は ✕ 以外の場所を手書きに回す（句読点・改行・バックスペース）")
    ime = SRCS["UniStrokeIME"]
    check("getBoolean(KEY_AUTO_LEARNING, true)" in SRCS["Prefs"],
          "書き癖の自動学習は既定でオン")
    check("if (!autoLearning) return" in ime
          and "personalStore.templatesFor(setName, autoLearning)" in ime,
          "自動学習オフでは新しく覚えず、自動で覚えた字形も認識に使わない")
    check("includeImplicit || e.source == SOURCE_TRAINING" in SRCS["PersonalTemplateStore"],
          "自動学習オフでもトレーニングで登録した字形は使う")
    on_symbol = ime[ime.find("override fun onSymbol("):]
    check(0 <= on_symbol.find("onVoiceStroke(ic, symbol, zone)")
          < on_symbol.find("stopVoiceForOtherInput()"),
          "音声入力中のストロークは音声入力を止めずに処理する")
    voice_stroke = ime[ime.find("private fun onVoiceStroke("):
                       ime.find("private fun voiceSymbolText(")]
    check("onCharacter(" not in voice_stroke and "endVoice()" not in voice_stroke,
          "音声入力中は英字・数字を入れず、音声入力も切らない")
    check("voiceTail.append(text)" in ime and "applyVoiceText(ic, tail)" in ime,
          "発話の途中に書いたものは認識結果のうしろへ付ける")
    check("removeCallbacks(voiceLongPressRunnable)" in v,
          "書き始めたら長押しを取り下げる（手書きの邪魔をしない）")

    vi = SRCS["VoiceInput"]
    check("createOnDeviceSpeechRecognizer" in vi, "端末内音声認識を使う経路がある")
    check("Build.VERSION_CODES.TIRAMISU" in vi, "端末内認識を API レベルでガードしている")
    check("!Prefs.isVoiceOnDeviceOnly(context)" in vi,
          "「端末内のみ」設定では端末外のサービスへ落とさない")
    check(vi.count("destroy()") >= 2,
          "セッションの終わりに認識器を破棄している（マイクを掴んだままにしない）")
    check("getString(KEY_VOICE_ENGINE, VOICE_ONDEVICE)" in SRCS["Prefs"],
          "音声認識エンジンの既定が端末内のみ")

    ime = SRCS["UniStrokeIME"]
    check("voiceAllowedHere = !isPasswordField(info)" in ime,
          "パスワード欄では音声入力そのものを無効にしている")
    check("MAX_VOICE_SILENT_ROUNDS" in ime,
          "連続入力は無音が続けば自動で終わる（マイクを開けっぱなしにしない）")
    check("Prefs.isVoiceCommandsEnabled" in ime,
          "ボイスコマンドは設定でオフにできる")
    # コマンドは「発話まるごと一致」だけ。部分一致に緩めると普通の発話を奪う。
    vc = SRCS["VoiceCommands"]
    check("TABLE[normalize(text)]" in vc,
          "コマンド判定は発話まるごとの完全一致のみ")
    check("startsWith" not in vc and "contains" not in vc,
          "コマンド判定に部分一致を使っていない")
    check("netConvertAllowedHere" in ime.split("Ready.SERVICE ->")[1][:400],
          "端末外へ音声を出す経路はネット変換と同じ欄制限を通す")
    check("endVoice()" in ime[ime.find("override fun onFinishInputView"):][:300],
          "入力ビューを畳むときに録音を打ち切っている")

    print("\n=== 9. 英語版と日本語版の文言 ===")
    # 既定（values）が英語、values-ja が日本語。片方にしか無い名前があると、
    # 日本語の画面に英語が混じる（またはその逆）ので、名前の集合を揃えておく。
    string_re = re.compile(r'<string name="([^"]+)"[^>]*>(.*?)</string>', re.S)
    en = dict(string_re.findall(read(os.path.join(RES, "values", "strings.xml"))))
    ja = dict(string_re.findall(read(os.path.join(RES, "values-ja", "strings.xml"))))
    only_en = sorted(set(en) - set(ja))
    only_ja = sorted(set(ja) - set(en))
    check(not only_en and not only_ja, "文言の名前 %d 件が 2 つの言語で揃っている%s"
          % (len(en), "" if not (only_en or only_ja)
             else " -> 英語のみ: %s / 日本語のみ: %s" % (only_en[:6], only_ja[:6])))
    # 書式指定子（%1$d など）が食い違うと、片方の言語でだけ実行時に落ちる
    spec_re = re.compile(r"%(?:\d+\$)?[,.\d]*[sdf]")
    mismatched = sorted(
        k for k in en if k in ja and sorted(spec_re.findall(en[k])) != sorted(spec_re.findall(ja[k]))
        and "formatted=\"false\"" not in read(os.path.join(RES, "values", "strings.xml"))
        .split('name="%s"' % k, 1)[1].split(">", 1)[0])
    check(not mismatched, "書式指定子が 2 つの言語で一致している%s"
          % ("" if not mismatched else " -> " + ", ".join(mismatched[:6])))
    # Android の文字列リソースでは、素のアポストロフィはエスケープが要る
    raw_quote = sorted(k for k, v in en.items() if re.search(r"(?<!\\)'", v))
    check(not raw_quote, "英語の文言にエスケープ漏れのアポストロフィが無い%s"
          % ("" if not raw_quote else " -> " + ", ".join(raw_quote[:6])))
    japanese = re.compile(r"[\u3040-\u30ff\u4e00-\u9fff]")
    # 言語の選択肢だけは、どちらの言語で開いても読めるように両方の言語で書いてある
    bilingual = {"language_title", "language_body", "language_auto", "language_ja",
                 "kanji_body"}
    leaked = sorted(k for k, v in en.items() if k not in bilingual and japanese.search(v))
    check(not leaked, "英語の文言に日本語が混じっていない%s"
          % ("" if not leaked else " -> " + ", ".join(leaked[:6])))

    print("\n=== 10. 候補の一覧（候補バーの ▼） ===")
    check("CAND_TOGGLE" in v and "CAND_LIST" in v, "▼ と一覧がタッチの行き先として分かれている")
    sc = v[v.find("fun setCandidates("):]
    sc = sc[:sc.find("private class PendingCandidates")]
    check("candidateListOpen = false" in sc, "候補が無くなったら一覧を閉じる")
    oc = v[v.find("private fun openCandidateList()"):]
    oc = oc[:oc.find("fun closeCandidateList()")]
    check("clearStroke()" in oc, "一覧を開くときに書きかけのストロークを捨てる")
    check("requestLayout()" not in oc,
          "一覧の開閉でビューの高さを変えない（連続記入の劣化を再発させない）")
    down = v[v.find("MotionEvent.ACTION_DOWN ->"):]
    down = down[:down.find("MotionEvent.ACTION_MOVE ->")]
    check(0 < down.find("if (candidateListOpen)") < down.find("tracking = true"),
          "一覧を開いているあいだは手書きを始めない")
    check(down.find("layout.isInColumn(x)") < down.find("if (candidateListOpen)"),
          "一覧を開いていても縦ボタン列は押せる")
    lst = up[up.find("UiTarget.CAND_LIST ->"):]
    lst = lst[:lst.find("UiTarget.VOICE ->")]
    check(0 <= lst.find("closeCandidateList()") < lst.find("listener?.onCandidateSelected("),
          "一覧で選んだら、閉じてから候補を確定する")
    bar = up[up.find("UiTarget.CANDIDATES ->"):]
    bar = bar[:bar.find("UiTarget.CAND_TOGGLE ->")]
    check("if (!candidateDragged)" in bar and "candidateDragged" in lst,
          "スクロールして離しただけでは候補を選ばない（バーも一覧も）")
    check("closeCandidateList()" in v[v.find("fun showVoice("):v.find("fun setVoiceLevel(")],
          "音声入力のバナーを出すときは一覧を閉じる")
    check("closeCandidateList()" in v[v.find("fun toggleOverlay()"):v.find("fun hideOverlay()")],
          "見本を開くときは一覧を閉じる")
    lay = v[v.find("private fun layoutCandidates("):v.find("private fun ensureCandidateVisible()")]
    check("measureText" not in lay and "candidateTextWidths[i]" in lay,
          "候補バーの配置で文字幅を測り直さない（手書き中の毎フレームを軽く保つ）")

    print()
    if FAILURES:
        print("FAILED (%d)" % len(FAILURES))
        for f in FAILURES:
            print("  - " + f)
        return 1
    print("test_static: ALL PASS")
    return 0


if __name__ == "__main__":
    sys.exit(main())
