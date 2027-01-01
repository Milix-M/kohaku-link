package jp.kohaku.roomlink

import android.Manifest
import android.app.Dialog
import android.text.InputFilter
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.*
import jp.nuits.echomuse.customwake.*
import kotlinx.coroutines.*

/** Enrollment and tests are local UI actions. No service command can enter recording. */
internal class FamilyWakeDialog(
    private val a: Main,
    private val loop: VoiceLoop,
    private val speech: SpeechEngine,
    private val voice: Int,
    private val spoken: Boolean,
    private val cues: Boolean
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var engine: WakeEngine
    private lateinit var dialog: Dialog
    private val title = label("声の登録", 17)
    private val body = LinearLayout(a).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
    }
    private val scroll = ScrollView(a).apply {
        isFillViewport = true
        addView(body)
    }

    fun show(d: Dialog, box: LinearLayout, onClose: () -> Unit) {
        dialog = d
        loop.familySetup(true)
        box.setPadding(dp(18), dp(10), dp(18), dp(14))
        box.addView(LinearLayout(a).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(NativeUi.IconView(a, "wave", NativeUi.ACCENT_MINT), dp(25), dp(25))
            title.gravity = Gravity.START or Gravity.CENTER_VERTICAL
            addView(title, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(10) })
            addView(NativeUi.closeButton(a) { d.dismiss() }.apply { contentDescription = "閉じる" })
        })
        box.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        d.setCanceledOnTouchOutside(false)
        d.setOnDismissListener {
            scope.cancel()
            loop.familySetup(false)
            onClose()
        }
        d.show()
        runStep("声の登録") {
            engine = withContext(Dispatchers.IO) { FamilyWake.engine(a) }
            home()
        }
    }

    private fun dp(n: Int) = NativeUi.dp(a, n)
    private fun label(value: String, size: Int = 15, color: Int = NativeUi.TEXT_MAIN) =
        TextView(a).apply {
            text = value
            textSize = size.toFloat()
            typeface = if (size >= 16) NativeUi.uiBoldFont(a) else NativeUi.uiFont(a)
            gravity = Gravity.CENTER
            setTextColor(color)
        }

    private fun page(heading: String) {
        title.text = heading
        body.removeAllViews()
        scroll.scrollTo(0, 0)
    }

    private fun add(view: View, gap: Int = 8) {
        body.addView(view, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(gap) })
    }

    private fun row(vararg views: View) {
        add(LinearLayout(a).apply {
            gravity = Gravity.CENTER
            views.forEachIndexed { index, view ->
                addView(view, LinearLayout.LayoutParams(0, -2, 1f).apply {
                    if (index != 0) leftMargin = dp(8)
                })
            }
        })
    }

    private fun button(name: String, primary: Boolean = false, click: () -> Unit) =
        NativeUi.pillButton(a, name, primary).apply {
            minHeight = dp(40)
            setOnClickListener { click() }
        }

    private fun runStep(name: String, work: suspend () -> Unit) {
        page(name)
        add(label("準備中…"))
        scope.launch {
            try {
                work()
            } catch (e: CancellationException) {
                if (e !is TimeoutCancellationException) throw e
                failure("マイクから音声が届きませんでした")
            } catch (_: LinkageError) {
                failure("音声モデルを読み込めませんでした")
            } catch (e: Exception) {
                failure(when {
                    WakeService.muted(a) -> "マイクがオフです"
                    e is UtteranceNotDetectedException -> "呼びかけを一度だけ、はっきり話してください"
                    e is java.io.IOException -> "登録データを読み書きできませんでした"
                    else -> "処理を完了できませんでした"
                })
            }
        }
    }

    private fun failure(message: String) {
        page("声の登録")
        add(label(message))
        if (::engine.isInitialized) add(button("戻る") { home() })
    }

    private fun save(next: WakeLibrary) = runStep("保存中") {
        withContext(Dispatchers.IO) { engine.updateLibrary { next } }
        home()
    }

    private fun confirm(question: String, action: () -> Unit) {
        page("登録の確認")
        add(label(question, 18))
        row(button("キャンセル") { home() }, button("削除する") { action() })
    }

    private fun home() {
        page("声の登録")
        val lib = engine.state.value.library
        if (lib == null) {
            add(label("登録データを読み込めないため、呼びかけを停止しています"))
            add(button("登録をリセット") {
                confirm("声の登録をすべて削除しますか？") {
                    runStep("リセット中") {
                        withContext(Dispatchers.IO) { engine.resetUnreadableLibrary() }
                        home()
                    }
                }
            })
            return
        }
        val profile = lib.profiles.singleOrNull()
        if (profile == null) {
            add(label("標準の呼びかけ", 18))
            add(label("ねぇ、こはく　／　Hey Muse　／　Hey ＋ キャラクター名", 14, NativeUi.TEXT_SUB))
            add(button("好きな呼び方を登録", true) { nameSpeaker() }, 20)
            return
        }
        val active = lib.active != null
        row(button("標準の呼びかけ", !active) { save(lib.select(null)) },
            button(profile.name, active) { save(lib.select(profile.number)) })
        row(button("反応テスト・感度調整") {
            useMic { test(lib, null) }
        }, button("誤反応する言葉を追加") {
            page("誤反応する言葉")
            add(label("誤反応した言葉を4秒間で話してください", 18))
            row(button("戻る") { home() }, button("録音を開始", true) {
                useMic {
                    val clip = FamilyWake.record(a, engine) { negative("誤反応した言葉を話してください", "4秒間") }
                    train(FamilyWake.addFalseTrigger(lib, clip))
                }
            })
        })
        row(button("家族の声を追加") { nameSpeaker(lib) },
            button("登録した人　${profile.speakers.size}人") { members(lib) })
        row(button("呼び方を作り直す") { nameSpeaker() }, button("すべて削除") {
            confirm("呼び方と家族の声、部屋の音をすべて削除しますか？") { save(WakeLibrary()) }
        })
    }

    private fun members(lib: WakeLibrary) {
        page("登録した人")
        val profile = lib.profiles.single()
        for (person in profile.speakers) {
            val alias = profile.memberLabel(person) { "家族 $it" }
            row(label(alias), button("名前を変更") {
                page("名前を変更")
                val field = input("名前", alias)
                row(button("戻る") { members(lib) }, button("保存", true) {
                    val name = validated(field) ?: return@button
                    save(lib.renameMember(profile.number, person.number, name))
                })
            }, button("削除") {
                val only = profile.speakers.size == 1
                confirm(if (only) "最後の1人です。呼び方と登録データも削除しますか？"
                    else "「$alias」の声を削除して学習し直しますか？") {
                    val reduced = FamilyWake.removeSpeaker(lib, person.number)
                    if (only) save(reduced)
                    else runStep("学習中") {
                        train(reduced, testFirst = false, selected = lib.activeNumber)
                    }
                }
            })
        }
        add(button("戻る") { home() })
    }

    private fun input(hint: String, initial: String) = NativeUi.editField(a, hint, initial).also {
        it.filters = arrayOf(InputFilter.LengthFilter(24))
        add(it)
    }

    private fun validated(field: EditText): String? {
        val name = runCatching { field.text.toString().checkedWakeLabel() }.getOrNull()
        if (name.isNullOrBlank()) {
            field.error = "名前を入力してください"
            return null
        }
        a.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(field.windowToken, 0)
        return name
    }

    private fun nameSpeaker(lib: WakeLibrary? = null) {
        page(if (lib == null) "呼び方と名前" else "家族の声を追加")
        val profile = lib?.profiles?.single()
        val phrase = if (profile == null) input("呼び方", "ねぇ、こはく") else null
        if (profile != null) add(label(profile.name, 20))
        val alias = input("話す人の名前", "家族 ${profile?.nextMember ?: 1}")
        add(label("録音は保存せず、声の特徴をこの端末だけに登録します", 13, NativeUi.TEXT_SUB))
        row(button("戻る") { home() }, button("録音を開始", true) {
            val name = profile?.name ?: validated(checkNotNull(phrase)) ?: return@button
            val speaker = validated(alias) ?: return@button
            val start = lib ?: WakeLibrary().addModel(name)
            useMic { enroll(start, SpeakerDraft(alias = speaker)) }
        })
    }

    private fun useMic(work: suspend () -> Unit) {
        if (!a.has(Manifest.permission.RECORD_AUDIO)) {
            dialog.dismiss()
            a.requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 4)
        } else if (WakeService.muted(a)) failure("マイクがオフです")
        else runStep("声の登録", work)
    }

    // The microphone loop drains during guidance. The engine opens a fresh capture window only
    // after playback and its acoustic tail, then independently discards the first 220 ms.
    private suspend fun guide(line: String) {
        if (!spoken) return
        val finished = CompletableDeferred<Unit>()
        speech.speak(listOf(line), voice, { _, _ -> }) { _, _ -> finished.complete(Unit) }
        try {
            withTimeout(18000) { finished.await() }
        } finally {
            if (!finished.isCompleted) speech.stop()
        }
        delay(450)
    }

    private suspend fun countdown(prompt: String, seconds: Int) {
        page("準備")
        add(label(prompt, 22))
        guide(prompt)
        val value = label("", 38, NativeUi.ACCENT_MINT).apply { typeface = NativeUi.numFont(a) }
        add(value)
        for (i in seconds downTo 1) {
            value.text = i.toString()
            delay(1000)
        }
    }

    private suspend fun <T> take(prompt: String, step: String, durationMs: Long, record: suspend (() -> Unit) -> T): T {
        page(step)
        val status = label("準備中…", 16, NativeUi.TEXT_SUB)
        add(status)
        add(label(prompt, 25))
        val bar = ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        add(bar, 18)
        if (cues) {
            val done = CompletableDeferred<Unit>()
            speech.playCue("ready") { done.complete(Unit) }
            withTimeout(3000) { done.await() }
            delay(100)
        }
        return coroutineScope {
            var ticker: Job? = null
            try {
                record {
                    ticker = launch(Dispatchers.Main) {
                        status.text = "録音中"
                        status.setTextColor(NativeUi.ACCENT_MINT)
                        for (n in 1..100) {
                            delay(durationMs / 100)
                            bar.progress = n
                        }
                    }
                }
            } finally {
                ticker?.cancel()
            }
        }
    }

    private suspend fun negative(prompt: String, step: String) =
        take(prompt, step, 4000) { begin -> engine.recordNegativeClip(onStart = begin) }

    private suspend fun enroll(initial: WakeLibrary, speaker: SpeakerDraft) {
        val profile = initial.profiles.single()
        var lib = initial
        var draft = speaker
        FamilyWake.record(a, engine) {
            if (lib.householdSounds.size < MIN_HOUSEHOLD_SOUNDS) {
                countdown("部屋の音を録ります。静かにしてください", 3)
                repeat(MIN_HOUSEHOLD_SOUNDS) { i ->
                    val clip = negative("静かにしてください", "部屋の音　${i + 1} / $MIN_HOUSEHOLD_SOUNDS")
                    lib = lib.appendHouseholdSounds(listOf(clip))
                }
            }
            countdown(if (cues) "近くで、合図のあとに一度ずつ呼びかけてください"
                else "近くで、録音中に一度ずつ呼びかけてください", 3)
            for (step in GuidedEnrollment.buildPlan(draft)) {
                when (step) {
                    is GuidedStep.Countdown -> countdown(
                        if (step.kind == CountdownKind.MOVE_FAR) "二歩ほど離れて、同じように呼びかけてください"
                        else "次は呼びかけ以外の話を、四秒ずつ二回お願いします", step.seconds)
                    is GuidedStep.RecordTalk -> draft = draft.appendTalkClip(
                        negative("普段の言葉で4秒間話してください", "いつもの会話　${step.index} / ${step.total}"))
                    else -> {
                        val phase = when (step) {
                            is GuidedStep.RecordNear -> "近くから　${step.index} / ${step.total}"
                            is GuidedStep.RecordFar -> "離れて　${step.index} / ${step.total}"
                        }
                        var attempts = 0
                        while (true) {
                            try {
                                val utterance = take("「${profile.name}」", phase, 3600) { begin ->
                                    engine.recordUtterance(onStart = begin)
                                }
                                draft = draft.appendUtterance(utterance)
                                break
                            } catch (e: UtteranceNotDetectedException) {
                                if (++attempts > GuidedEnrollment.MAX_AUTO_RETRIES_PER_STEP) throw e
                                countdown("もう一度、1回だけ呼びかけてください", 2)
                            }
                        }
                    }
                }
            }
        }
        train(FamilyWake.addSpeaker(lib, draft))
    }

    private suspend fun train(draft: WakeLibrary, testFirst: Boolean = true, selected: Int? = null) {
        page("声の学習")
        if (testFirst) guide("録音が終わりました。声を学習するね。")
        val value = label("0%", 36, NativeUi.ACCENT_MINT).apply { typeface = NativeUi.numFont(a) }
        add(value)
        val bar = ProgressBar(a, null, android.R.attr.progressBarStyleHorizontal)
        add(bar)
        val candidate = FamilyWake.train(a, draft) { n ->
            scope.launch { value.text = "$n%"; bar.progress = n }
        }
        val profile = draft.profiles.single()
        val cutoff = WakeSensitivity.thresholdForLevel(candidate.evaluation.recommendedThreshold, profile.sensitivityLevel)
        val trained = draft.applyCandidate(candidate, cutoff, profile.sensitivityLevel)
        if (testFirst) test(trained, candidate.evaluation.qualityWarning)
        else save(trained.select(selected))
    }

    private suspend fun test(trained: WakeLibrary, warning: QualityWarning?) {
        val profile = trained.profiles.single()
        page("反応テスト　／　${profile.name}")
        val result = label("準備中…", 20, NativeUi.ACCENT_MINT)
        add(result)
        guide("反応テストです。呼びかけてみてください。")
        if (warning != null) add(label(if (warning == QualityWarning.LOW_SPEAKER_HIT)
            "声を拾いにくい場合は感度を上げてください" else "誤反応しやすい場合は感度を下げてください",
            13, NativeUi.TEXT_SUB))
        var level = profile.sensitivityLevel
        val decision = CompletableDeferred<Boolean>()
        val controls = (1..5).map { n ->
            NativeUi.pillButton(a, n.toString()).apply {
                minHeight = dp(40)
                typeface = NativeUi.numFont(a)
            }
        }
        fun update() {
            controls.forEachIndexed { i, v -> v.alpha = if (i + 1 == level) 1f else .48f }
            result.text = "呼びかけてください"
            engine.updateLiveTestThreshold(profile.withSensitivityLevel(level).threshold)
        }
        controls.forEachIndexed { i, v -> v.setOnClickListener { level = i + 1; update() } }
        row(label("慎重", 13), *controls.toTypedArray(), label("高感度", 13))
        val accept = button("保存して使う", true) { decision.complete(true) }
        accept.isEnabled = false
        row(button("保存せず戻る") { decision.complete(false) }, accept)
        val approved = FamilyWake.record(a, engine) {
            engine.startLiveTest(checkNotNull(profile.model), profile.threshold)
            update()
            coroutineScope {
                val events = launch {
                    engine.liveTestHit.collect { hit ->
                        if (hit != null) result.text = "検知しました　${hit.count} 回"
                    }
                }
                accept.isEnabled = true
                try { decision.await() } finally { events.cancel() }
            }
        }
        if (approved) save(trained.update(profile.number) { it.withSensitivityLevel(level) }.select(profile.number))
        else home()
    }
}
