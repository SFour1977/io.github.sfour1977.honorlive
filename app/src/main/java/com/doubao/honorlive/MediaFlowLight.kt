package com.doubao.honorlive

import android.content.Context
import android.graphics.BlendMode
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.media.audiofx.Visualizer
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.View
import de.robv.android.xposed.XposedHelpers
import java.lang.reflect.InvocationHandler
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.HashSet
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * v1.7.2-test17：原生 HnFlowingLightEffect 修复黑底，并按用户要求改用歌曲封面主色着色。
 *
 * 根因：test12 在 setParams(type=1) 之后额外调用了 setLightColors(0, 0)。
 * Color.valueOf(0) 是透明黑（alpha=0），configLightColors 后 uColors 的 alpha 通道为 0，
 * 而中间层 RGB 仍按 0.8/0.373 灰度写入，形成“RGB 非零、alpha 为 0”的非法预乘颜色；
 * 着色器 overlayPreMultiply 再把 0 当底色反预乘，最终输出 RGB=0、alpha>0 的黑色波浪。
 *
 * 原生锁屏媒体卡（FloatingLightHelper.startFlowingLight source=6）从不调用 setLightColors，
 * 只通过 setParams({type:1}) 使用默认白色（-1,-1）；透明壁纸模式下为
 * setBlendMode(SRC_OVER) + applyLayerMode(OVERLAY)。这里完全按原生顺序复刻，不再覆写颜色。
 */
internal class MusicFlowLightLayer(context: Context) : View(context) {
    private val light = MusicCapsuleFlowLight(context, this)

    init {
        // 必须允许 View 走完整 draw 流程，否则 HnFlowingLightEffect 绑定的 aboveForeground 层不会被绘制
        setWillNotDraw(false)
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    // 颜色由原生默认白色 + 透明壁纸 OVERLAY 层混合自适应，保留接口供宿主调用
    fun setSystemColors(backplane: Int, icon: Int, darkFg: Boolean) {}

    fun setAccentColor(color: Int) {
        light.setLightColor(color)
    }

    fun setActive(active: Boolean, playing: Boolean, appUid: Int) {
        light.setActive(active, playing, appUid)
    }

    fun setSuspended(value: Boolean) {
        light.setSuspended(value)
    }

    fun setTargetShown(shown: Boolean) {
        light.setTargetShown(shown)
    }

    fun setScreenActive(active: Boolean) {
        light.setScreenActive(active)
    }

    fun onTargetLayoutChanged() {
        light.onTargetLayoutChanged()
    }

    fun release() {
        light.release()
    }
}

internal class MusicCapsuleFlowLight(
    private val context: Context,
    private val target: View,
) {
    companion object {
        private const val FACTORY_CLASS = "com.hihonor.android.vieweffect.effects.api.HnVisualEffectFactory"
        private const val SHAPE_PROVIDER_CLASS = "com.hihonor.android.vieweffect.effects.api.HnShapeOutlineProvider"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val loggedErrors = HashSet<String>()
    private var lastAttachError = ""
    private var desiredActive = false
    private var desiredPlaying = false
    private var desiredUid = -1
    private var suspended = false
    private var targetShown = true
    // v1.7.2 功耗优化：熄屏/AOD 期间停止 Visualizer 采集与 30fps 渲染，亮屏恢复
    private var screenActive = true
    private var destroyed = false
    private var effect: Any? = null
    private var effectPaused = false
    private var lightColor: Int = android.graphics.Color.WHITE

    private val audio = FlowLightAudioDriver(context, mainHandler) { amp ->
        onAmplitude(amp)
    }

    private fun onAmplitude(amp: FloatArray) {
        val e = effect
        if (!destroyed && desiredActive && desiredPlaying && targetShown && !suspended && e != null) {
            callQuiet(e, "setLightAmplitude", amp)
        }
    }

    /** 跟随歌曲封面主色（由 bindMusicArtwork -> capsule.setAccentColor 传入）；必须强制不透明，透明色会让 AGSL 输出黑底 */
    fun setLightColor(color: Int) {
        if (destroyed) return
        val opaque = (color and 0x00FFFFFF) or 0xFF000000.toInt()
        if (lightColor == opaque) return
        lightColor = opaque
        effect?.let { callQuiet(it, "setLightColors", opaque, opaque) }
    }

    fun setActive(active: Boolean, playing: Boolean, appUid: Int) {
        if (destroyed) return
        val wantPlaying = active && playing
        if (desiredActive == active && desiredPlaying == wantPlaying && desiredUid == appUid) return
        desiredActive = active
        desiredPlaying = wantPlaying
        desiredUid = appUid
        LockIslandHook.diag("flow: layer active=$active playing=$wantPlaying uid=$appUid")
        sync()
    }

    fun setSuspended(value: Boolean) {
        if (destroyed || suspended == value) return
        suspended = value
        LockIslandHook.diag("flow: layer suspended=$value")
        sync()
    }

    fun setTargetShown(shown: Boolean) {
        if (destroyed || targetShown == shown) return
        targetShown = shown
        LockIslandHook.diag("flow: layer shown=$shown")
        sync()
    }

    fun setScreenActive(active: Boolean) {
        if (destroyed || screenActive == active) return
        screenActive = active
        LockIslandHook.diag("flow: screen active=$active")
        sync()
    }

    fun onTargetLayoutChanged() {
        if (!destroyed && desiredActive && effect == null) sync()
    }

    fun release() {
        if (destroyed) return
        destroyed = true
        teardown()
    }

    private fun shouldShow(): Boolean =
        !destroyed && screenActive && desiredActive && !suspended && targetShown &&
            target.isAttachedToWindow && target.width > 0 && target.height > 0

    private fun sync() {
        if (destroyed || !shouldShow()) {
            teardown()
            return
        }
        var e = effect
        if (e == null) {
            e = attachEffect() ?: return
            effect = e
            effectPaused = !desiredPlaying
            if (!desiredPlaying) {
                callQuiet(e, "setLightSpeed", 0.0f)
                callQuiet(e, "pause")
            }
        }
        if (desiredPlaying) {
            if (effectPaused) {
                callQuiet(e, "setLightSpeed", 1.0f)
                callQuiet(e, "resume")
                effectPaused = false
            }
            audio.start(desiredUid)
        } else {
            audio.stop()
            if (!effectPaused) {
                callQuiet(e, "setLightSpeed", 0.0f)
                callQuiet(e, "pause")
                effectPaused = true
                callQuiet(e, "setLightAmplitude", FloatArray(13))
            }
        }
    }

    private fun attachEffect(): Any? {
        try {
            val cl = LockIslandHook.systemUiClassLoader ?: target.javaClass.classLoader
            val factoryCls = XposedHelpers.findClass(FACTORY_CLASS, cl!!)
            val e = XposedHelpers.callStaticMethod(factoryCls, "createFlowingLightEffect")
                ?: return null
            // 按原生锁屏媒体卡（FloatingLightHelper source=6 + 透明壁纸）顺序复刻
            XposedHelpers.callMethod(e, "applyVisualEffect", target, 3)
            callQuiet(e, "setBlendMode", BlendMode.SRC_OVER)
            // 独立透明宿主视图上 applyLayerMode(OVERLAY) 没有玻璃底板可混合，实测整层不可见；只保留 SRC_OVER 绘制
            val layerOk = false
            callQuiet(e, "setAlpha", 1.0f)
            val params = Bundle().apply { putInt("type", 1) }
            callQuiet(e, "setParams", params)
            if (lightColor != android.graphics.Color.WHITE) {
                callQuiet(e, "setLightColors", lightColor, lightColor)
            }
            LockIslandHook.diag("flow: color=#${Integer.toHexString(lightColor)}")
            callQuiet(e, "setShapeProvider", buildShapeProvider(cl))
            XposedHelpers.callMethod(e, "start")
            val drive = Bundle().apply { putInt("hn.visual.frameDriveMode", 0) }
            callQuiet(e, "setEffectParameters", drive)
            callQuiet(e, "setRefreshRate", 30)
            callQuiet(e, "setLightAmplitude", FloatArray(13))
            callQuiet(e, "setLightSpeed", if (desiredPlaying) 1.0f else 0.0f)
            lastAttachError = ""
            LockIslandHook.diag(
                "flow: native attached ${target.width}x${target.height} layerMode=$layerOk playing=$desiredPlaying uid=$desiredUid"
            )
            return e
        } catch (t: Throwable) {
            val msg = "${t.javaClass.simpleName}: ${t.message}"
            if (msg != lastAttachError) {
                lastAttachError = msg
                LockIslandHook.diag("flow: attach failed $msg")
            }
            return null
        }
    }

    private fun buildShapeProvider(cl: ClassLoader): Any {
        val shapeCls = XposedHelpers.findClass(SHAPE_PROVIDER_CLASS, cl)
        return Proxy.newProxyInstance(shapeCls.classLoader, arrayOf(shapeCls), InvocationHandler { proxy, method, args ->
            when (method.name) {
                "toString" -> "HonorLiveCapsuleFlowShape"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === (if (args != null && args.isNotEmpty()) args[0] else null)
                "isUseG2Corners" -> false
                "getOutline" -> {
                    val view = if (args != null && args.isNotEmpty()) args[0] as? View else null
                    val outline = if (args != null && args.size > 1) args[1] else null
                    if (view != null && outline != null && view.width > 0 && view.height > 0) {
                        XposedHelpers.callMethod(
                            outline, "setRoundRect",
                            0, 0, view.width, view.height, view.height / 2.0f
                        )
                    }
                    null
                }
                else -> if (method.returnType == java.lang.Boolean.TYPE) false else null
            }
        })
    }

    private fun callQuiet(target: Any?, method: String, vararg args: Any?): Boolean {
        if (target == null) return false
        return try {
            XposedHelpers.callMethod(target, method, *args)
            true
        } catch (t: Throwable) {
            val key = "$method:${t.javaClass.simpleName}:${t.message}"
            if (loggedErrors.add(key)) LockIslandHook.diag("flow: $key")
            false
        }
    }

    private fun teardown() {
        audio.stop()
        effectPaused = false
        val e = effect ?: return
        effect = null
        try { XposedHelpers.callMethod(e, "stop") } catch (_: Throwable) {}
        try { XposedHelpers.callMethod(e, "unApply") } catch (_: Throwable) {}
        LockIslandHook.diag("flow: detached")
    }
}

/**
 * 独立 FFT 驱动：直接读取媒体播放会话的 Visualizer 数据，按荣耀原生算法做 13 频段平滑与假数据兜底。
 */
internal class FlowLightAudioDriver(
    private val context: Context,
    private val mainHandler: Handler,
    private val onAmplitude: (FloatArray) -> Unit,
) {
    companion object {
        private const val BAND_COUNT = 13
        private const val CAPTURE_RATE_MHZ = 15000
        private const val FRAME_MS = 33L
        private const val MAX_AMPLITUDE = 179.605f // sqrt(2) * 127
        private const val FAKE_MIN = 0.1f * MAX_AMPLITUDE
        private const val FAKE_MAX = 0.85f * MAX_AMPLITUDE
        private const val DECREASE_DELTA_MAX = 0.3f * MAX_AMPLITUDE
        private const val INCREASE_DELTA = 0.2f * MAX_AMPLITUDE
        private const val DECREASE_DELTA = 0.18f * MAX_AMPLITUDE
        private val INCREASE_PROBABILITY = floatArrayOf(
            0.4f, 0.45f, 0.5f, 0.5f, 0.5f, 0.5f, 0.45f, 0.4f, 0.35f, 0.3f, 0.25f, 0.2f, 0.15f
        )
        private val CHANGE_RATIO = floatArrayOf(0.4f, 0.65f, 1.0f)
    }

    private val lock = Any()
    private val target = FloatArray(BAND_COUNT)
    private val current = FloatArray(BAND_COUNT)
    private val temp = FloatArray(BAND_COUNT)
    private val fake = FloatArray(BAND_COUNT)
    private var ratioIndex = 0
    private var refresh = true
    private var fakeFrameCount = 0
    private var callbackInvalid = true

    @Volatile private var running = false
    private var appUid = -1
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var audioManager: AudioManager? = null
    private var visualizer: Visualizer? = null
    private var sessionId = 0
    private var loggedSessionFail = false

    private val playbackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            if (!running) return
            val s = findSession()
            if (s > 0 && s != sessionId) initVisualizer(s)
        }
    }

    private val producer = object : Runnable {
        override fun run() {
            if (!running) return
            produceFrame()
            if (running) handler?.postDelayed(this, FRAME_MS)
        }
    }

    private val retrySession = object : Runnable {
        override fun run() {
            if (!running || sessionId > 0) return
            val s = findSession()
            if (s > 0) initVisualizer(s) else handler?.postDelayed(this, 1000L)
        }
    }

    fun start(uid: Int) {
        if (running && appUid == uid) return
        stop()
        appUid = uid
        running = true
        loggedSessionFail = false
        synchronized(lock) {
            target.fill(0f)
            current.fill(0f)
            temp.fill(0f)
            fake.fill(0f)
            ratioIndex = 0
            refresh = true
            fakeFrameCount = 0
            callbackInvalid = true
        }
        val ht = HandlerThread("HonorLiveFlowAudio").also {
            try { it.start() } catch (_: Throwable) {}
        }
        thread = ht
        val h = Handler(ht.looper)
        handler = h
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        audioManager = am
        try {
            am?.registerAudioPlaybackCallback(playbackCallback, h)
        } catch (t: Throwable) {
            LockIslandHook.diag("flow: playback callback failed ${t.message}")
        }
        h.post {
            if (!running) return@post
            val s = findSession()
            if (s > 0) initVisualizer(s) else h.postDelayed(retrySession, 700L)
            h.post(producer)
        }
        LockIslandHook.diag("flow: audio start uid=$uid")
    }

    fun stop() {
        if (!running && thread == null) return
        val wasRunning = running
        running = false
        val h = handler
        handler = null
        try { h?.removeCallbacksAndMessages(null) } catch (_: Throwable) {}
        val am = audioManager
        audioManager = null
        try { am?.unregisterAudioPlaybackCallback(playbackCallback) } catch (_: Throwable) {}
        releaseVisualizer()
        val t = thread
        thread = null
        try { t?.quitSafely() } catch (_: Throwable) {}
        if (wasRunning) LockIslandHook.diag("flow: audio stop")
    }

    private fun findSession(): Int {
        val am = audioManager ?: return 0
        val configs = try {
            am.activePlaybackConfigurations
        } catch (_: Throwable) {
            null
        } ?: return 0
        var fallback = 0
        for (cfg in configs) {
            if (cfg == null) continue
            try {
                val attrs = cfg.audioAttributes ?: continue
                if (attrs.usage != AudioAttributes.USAGE_MEDIA) continue
                val session = configInt(cfg, "getAudioSessionId", "mAudioSessionId")
                if (session <= 0) continue
                if (appUid <= 0) {
                    if (fallback == 0) fallback = session
                    continue
                }
                val uid = configInt(cfg, "getClientUid", "mClientUid")
                if (uid == appUid) return session
                if (fallback == 0) fallback = session
            } catch (_: Throwable) {}
        }
        return fallback
    }

    private fun configInt(cfg: Any, methodName: String, fieldName: String): Int {
        try {
            val v = XposedHelpers.callMethod(cfg, methodName)
            if (v is Int) return v
        } catch (_: Throwable) {}
        try {
            val f = XposedHelpers.findField(cfg.javaClass, fieldName)
            f.isAccessible = true
            val v = f.get(cfg)
            if (v is Int) return v
        } catch (_: Throwable) {}
        return -1
    }

    private fun initVisualizer(session: Int) {
        if (!running) return
        releaseVisualizer()
        try {
            val v = Visualizer(session)
            synchronized(lock) {
                visualizer = v
                sessionId = session
                callbackInvalid = true
            }
            try { v.enabled = false } catch (_: Throwable) {}
            val range = Visualizer.getCaptureSizeRange()
            val size = 512.coerceIn(range[0], range[1])
            try { v.captureSize = size } catch (_: Throwable) {}
            v.setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                override fun onWaveFormDataCapture(visualizer: Visualizer?, waveform: ByteArray?, samplingRate: Int) {}
                override fun onFftDataCapture(visualizer: Visualizer?, fft: ByteArray?, samplingRate: Int) {
                    if (!running || fft == null) return
                    handleFft(fft)
                }
            }, CAPTURE_RATE_MHZ, false, true)
            v.enabled = true
            LockIslandHook.diag("flow: visualizer ready session=$session size=$size")
        } catch (t: Throwable) {
            synchronized(lock) { callbackInvalid = true }
            if (!loggedSessionFail) {
                loggedSessionFail = true
                LockIslandHook.diag("flow: visualizer init failed session=$session ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    private fun releaseVisualizer() {
        val v: Visualizer?
        synchronized(lock) {
            v = visualizer
            visualizer = null
            sessionId = 0
            callbackInvalid = true
        }
        if (v != null) {
            try { v.enabled = false } catch (_: Throwable) {}
            try { v.release() } catch (_: Throwable) {}
        }
    }

    private fun handleFft(bytes: ByteArray) {
        val length = bytes.size / 2
        if (length <= 0) return
        val arr = FloatArray(BAND_COUNT)
        var sum = 0f
        for (i in 0 until BAND_COUNT) {
            val start = (Math.pow(i / 13.0, 2.0) * length).toInt()
            val endRaw = if (i == BAND_COUNT - 1) length
            else (Math.pow((i + 1) / 13.0, 2.0) * length).toInt()
            val end = if (endRaw <= start) start + 1 else endRaw
            var peak = 0f
            var idx = start
            while (idx < end && idx * 2 + 1 < bytes.size) {
                val re = bytes[idx * 2].toFloat()
                val im = bytes[idx * 2 + 1].toFloat()
                peak = max(peak, kotlin.math.hypot(re, im))
                idx++
            }
            if (i == BAND_COUNT - 1) peak = min(peak * 2f, MAX_AMPLITUDE)
            else if (i == BAND_COUNT - 2) peak = min(peak * 1.5f, MAX_AMPLITUDE)
            arr[i] = peak
            sum += peak
        }
        synchronized(lock) {
            if (!running) return
            callbackInvalid = false
            System.arraycopy(arr, 0, temp, 0, BAND_COUNT)
            updateTargetLocked(sum == 0f)
        }
    }

    private fun updateTargetLocked(useFake: Boolean) {
        if (useFake) {
            for (i in 0 until BAND_COUNT) {
                var f = fake[i]
                if (f == FAKE_MIN) {
                    f += INCREASE_DELTA
                } else if (f == FAKE_MAX) {
                    f -= DECREASE_DELTA_MAX
                } else {
                    val delta = if (Math.random() > INCREASE_PROBABILITY[i]) -DECREASE_DELTA else INCREASE_DELTA
                    f += delta
                }
                f = f.coerceIn(FAKE_MIN, FAKE_MAX)
                fake[i] = f
                temp[i] = f
            }
        }
        for (i in 0 until BAND_COUNT) {
            val newValue = temp[i]
            val old = target[i]
            target[i] = old + (newValue - old) * (if (newValue >= old) 0.7f else 0.35f)
        }
        refresh = true
    }

    private fun produceFrame() {
        val out = FloatArray(BAND_COUNT)
        synchronized(lock) {
            if (!running) return
            if (callbackInvalid) {
                fakeFrameCount++
                if (fakeFrameCount >= 2) {
                    fakeFrameCount = 0
                    updateTargetLocked(true)
                }
            } else {
                fakeFrameCount = 0
            }
            if (refresh) {
                ratioIndex = 0
                refresh = false
            } else {
                ratioIndex++
            }
            ratioIndex = min(ratioIndex, CHANGE_RATIO.size - 1)
            val ratio = CHANGE_RATIO[ratioIndex]
            for (i in 0 until BAND_COUNT) {
                val f = current[i]
                val next = f + (target[i] - f) * ratio
                current[i] = next
                out[i] = (next / 100f).coerceIn(0f, 1f)
            }
        }
        mainHandler.post {
            if (running) onAmplitude(out)
        }
    }
}