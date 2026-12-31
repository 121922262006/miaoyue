package com.dsh.comic.novel

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/**
 * 系统 TTS 引擎的薄封装（R58 / D-05）：只负责「初始化引擎 / 申请音频焦点 / 念一段 / 停」，
 * 朗读进度与续读逻辑都在 [NovelReaderActivity] + [NovelTts]。
 *
 * - 优先简体中文（`Locale.CHINA`），引擎不支持时退回系统默认语言；
 * - 引擎缺失 / 初始化失败 → [Listener.onTtsUnavailable]（Activity 给明确提示，不崩）；
 * - 未就绪时调用 [speak] 先暂存，就绪后自动补念（避免首点丢失）；
 * - 音频焦点：朗读期间申请 `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK`，失焦回调 [Listener.onAudioFocusLost]；
 * - 所有回调统一切回主线程。
 */
class NovelTtsController(context: Context, private val listener: Listener) {

    interface Listener {
        fun onTtsReady()
        fun onTtsUnavailable()
        fun onSegmentStart(index: Int)
        fun onSegmentDone(index: Int)
        fun onTtsError(index: Int, message: String?)
        fun onAudioFocusLost()
    }

    private class Pending(val text: String, val index: Int, val speedPercent: Int)

    private val app: Context = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private var engine: TextToSpeech? = null
    private var pending: Pending? = null
    private var released = false

    /** 引擎可用（初始化成功且设好语言） */
    var ready: Boolean = false
        private set

    /** 引擎缺失 / 初始化失败（终态，不再重试） */
    var failed: Boolean = false
        private set

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            main.post { if (!released) listener.onAudioFocusLost() }
        }
    }
    private var focusRequest: AudioFocusRequest? = null

    private fun am(): AudioManager? = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    init {
        try {
            engine = TextToSpeech(app) { status -> onInit(status) }
        } catch (t: Throwable) {
            failed = true
            main.post { if (!released) listener.onTtsUnavailable() }
        }
    }

    private fun onInit(status: Int) {
        if (released) return
        if (status != TextToSpeech.SUCCESS) {
            failed = true
            listener.onTtsUnavailable()
            return
        }
        val e = engine ?: return
        val zh = runCatching { e.setLanguage(Locale.CHINA) }.getOrDefault(TextToSpeech.LANG_NOT_SUPPORTED)
        if (zh == TextToSpeech.LANG_MISSING_DATA || zh == TextToSpeech.LANG_NOT_SUPPORTED) {
            // 没有中文语音包：退回系统默认语言，至少能把文字念出来（不阻断朗读）
            runCatching { e.setLanguage(Locale.getDefault()) }
        }
        e.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                val idx = parseIndex(utteranceId) ?: return
                main.post { if (!released) listener.onSegmentStart(idx) }
            }

            override fun onDone(utteranceId: String?) {
                val idx = parseIndex(utteranceId) ?: return
                main.post { if (!released) listener.onSegmentDone(idx) }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                val idx = parseIndex(utteranceId) ?: -1
                main.post { if (!released) listener.onTtsError(idx, null) }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                val idx = parseIndex(utteranceId) ?: -1
                main.post { if (!released) listener.onTtsError(idx, "code=$errorCode") }
            }
        })
        ready = true
        listener.onTtsReady()
        pending?.let { p ->
            pending = null
            speak(p.text, p.index, p.speedPercent)
        }
    }

    private fun parseIndex(utteranceId: String?): Int? {
        if (utteranceId == null || !utteranceId.startsWith(PREFIX)) return null
        return utteranceId.substring(PREFIX.length).toIntOrNull()
    }

    /** 取音频焦点（朗读时压低其他音频）。返回 false 表示系统拒绝（仍可继续，但通常意味着通话中等）。 */
    private fun takeFocus(): Boolean {
        val a = am() ?: return true
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    )
                    .setAcceptsDelayedFocusGain(false)
                    .setOnAudioFocusChangeListener(focusListener)
                    .build()
                focusRequest = req
                a.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            } else {
                @Suppress("DEPRECATION")
                a.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK) ==
                    AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
        } catch (t: Throwable) {
            true
        }
    }

    private fun dropFocus() {
        val a = am() ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                focusRequest?.let { a.abandonAudioFocusRequest(it) }
                focusRequest = null
            } else {
                @Suppress("DEPRECATION")
                a.abandonAudioFocus(focusListener)
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * 朗读一段。引擎未就绪先暂存（就绪后补念）；引擎失败 / 已释放返回 false。
     * [speedPercent] 为 50–200 的百分比（100 = 1.0x）。
     */
    fun speak(text: String, index: Int, speedPercent: Int): Boolean {
        if (released) return false
        if (failed) {
            listener.onTtsUnavailable()
            return false
        }
        val speed = NovelTts.normalizeSpeed(speedPercent)
        if (!ready) {
            pending = Pending(text, index, speed)
            return true
        }
        val e = engine ?: return false
        return try {
            e.setSpeechRate(speed / 100f)
            if (!takeFocus()) {
                listener.onTtsError(index, "focus")
                return false
            }
            val r = e.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), PREFIX + index)
            if (r != TextToSpeech.SUCCESS) {
                listener.onTtsError(index, "speak=$r")
                false
            } else true
        } catch (t: Throwable) {
            listener.onTtsError(index, t.message)
            false
        }
    }

    /** 停止当前朗读（保留引擎，可再 speak）。 */
    fun stop() {
        pending = null
        runCatching { engine?.stop() }
        dropFocus()
    }

    /** 页面销毁时释放引擎。 */
    fun shutdown() {
        if (released) return
        released = true
        pending = null
        ready = false
        runCatching { engine?.stop() }
        runCatching { engine?.shutdown() }
        engine = null
        dropFocus()
        main.removeCallbacksAndMessages(null)
    }

    private companion object {
        const val PREFIX = "seg_"
    }
}
