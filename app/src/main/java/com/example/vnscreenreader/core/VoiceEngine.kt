package com.example.vnscreenreader.core

import android.content.Context
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import com.example.vnscreenreader.CrashLogger
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * MỘT công cụ đọc (một kết nối TextToSpeech). [SpeechEngine] ghép một hoặc hai [VoiceEngine] tùy chế độ.
 *
 * Bọc TextToSpeech: giọng tiếng Việt, luồng âm thanh dành cho hỗ trợ tiếp cận, ngắt lời tức thì
 * và hàng đợi thông minh. An toàn khi gọi từ nhiều luồng.
 *
 * Khác biệt so với bản cũ:
 * - Văn bản dài được chia nhỏ (TTS từ chối > 4000 ký tự, trước đây người dùng không nghe thấy gì).
 * - Khởi tạo thất bại (hay gặp ngay sau khi khởi động máy) được thử lại với backoff, không câm vĩnh viễn.
 * - `onInit` luôn được xử lý trên luồng chính SAU khi constructor của TextToSpeech trả về: khi lỗi,
 *   TextToSpeech có thể gọi `onInit` đồng bộ ngay trong constructor lúc biến `tts` còn null.
 * - Mọi chuyển trạng thái (ready/pending/closed) nằm dưới một khóa duy nhất → hết race condition
 *   giữa luồng chính (onInit) và luồng nền (speak).
 */
class VoiceEngine(
    context: Context,
    initialRate: Float,
    initialPitch: Float,
    initialEnginePackage: String = "",
    /** Ngôn ngữ công cụ này đọc; mặc định là ngôn ngữ ứng dụng. Gọi lại mỗi lần áp ngôn ngữ nên đổi được lúc chạy. */
    private val localeProvider: () -> Locale = { context.applicationContext.resources.configuration.locales[0] },
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())

    // Các trường dưới đây chỉ được đọc/ghi khi giữ [lock].
    private val lock = Any()
    private var tts: TextToSpeech? = null
    private var ready = false
    private var closed = false
    private var generation = 0 // tăng mỗi lần tạo engine mới / đóng; callback của thế hệ cũ bị bỏ qua
    private var failures = 0
    private var rate = initialRate
    private var pitch = initialPitch
    private var pendingText: String? = null
    private var pendingFinished: (() -> Unit)? = null
    private var enginePackage = initialEnginePackage // engine ĐANG dùng (có thể là mặc định do tự rơi về)
    private var requestedPackage = initialEnginePackage // engine người dùng CHỌN; đổi cài đặt mới đổi cái này
    private var announceFallback = false

    // Đang đọc bằng engine tạm vì máy chưa mở khóa và engine đã chọn chưa gắn được ([TtsUnlockPolicy]); [onUserUnlocked] nối lại engine đã chọn.
    private var standIn = false

    /** Câu gần nhất ở dạng GỐC (chưa lập kế hoạch) để "đọc lại" lập lại đúng các khoảng lặng. */
    @Volatile private var lastText: String? = null

    /**
     * Lập kế hoạch đọc từ chữ gốc: đổi emoji thành tên và xen khoảng lặng giữa các mục. Đặt một lần khi khởi tạo
     * phiên; mặc định đọc nguyên văn.
     */
    @Volatile var planner: (String) -> List<SpeechPart> = { SpeechPlan.single(it) }

    // Đếm theo CÂU (một lần speak gồm nhiều đoạn và khoảng lặng), không theo từng đoạn phát.
    private val pending = SpeechPendingTracker()

    /** Hàm gọi khi cả câu xong (theo mã câu). Câu bị ngắt/hủy thì KHÔNG gọi (người gọi tự theo dõi việc ngắt). */
    private val finishedCallbacks = java.util.concurrent.ConcurrentHashMap<String, () -> Unit>()

    private fun completeUtterance(utteranceId: String?) {
        // Chạy trên luồng binder của TTS: một ngoại lệ ở đây sẽ làm sập cả tiến trình, nên bắt hết lỗi thường.
        try {
            val message = utteranceId?.let { pending.complete(it) } ?: return
            finishedCallbacks.remove(message)?.invoke()
        } catch (e: RuntimeException) {
            Log.w(TAG, "Lỗi khi xử lý kết thúc câu đọc", e)
            CrashLogger.recordNonFatal("kết thúc câu đọc", e)
        }
    }

    /** true khi còn câu đang đọc hoặc đang chờ phát (dùng để chọn luồng âm khi chỉnh âm lượng). */
    val isSpeaking: Boolean get() = pending.pendingMessages() > 0

    /**
     * Dừng rồi đóng một engine mà không bao giờ ném lỗi (đóng một dịch vụ đã chết/chưa gắn có thể ném IllegalArgumentException) và KHÔNG chờ:
     * việc chạy ở luồng nền ([AsyncCloser]) vì `stop()`/`shutdown()` chờ tiến trình engine trả lời, lúc máy vừa khởi động có thể chặn luồng chính
     * hàng chục giây (đúng lúc người dùng vừa nhập xong mã mở khóa). Nơi gọi đã gỡ engine khỏi [tts] và vô hiệu thế hệ của nó ([generation]) trước,
     * nên không ai dùng lại nó trong lúc nó đang được đóng.
     */
    private fun shutdownQuietly(engine: TextToSpeech?) {
        if (engine == null) return
        closer.close("đóng TextToSpeech") {
            try {
                engine.stop()
            } catch (e: RuntimeException) {
                Log.w(TAG, "Dừng engine lỗi", e)
            }
            try {
                engine.shutdown()
            } catch (e: RuntimeException) {
                Log.w(TAG, "Đóng engine lỗi", e)
            }
        }
    }

    /** Gọi (luồng chính) một lần khi engine đã chọn không dùng được và phải rơi về engine mặc định của hệ thống. */
    @Volatile var onFallback: (() -> Unit)? = null

    // Phục hồi khi engine chết giữa chừng (xem SpeechRecoveryPolicy).
    private val recovery = SpeechRecoveryPolicy()

    /** true khi engine không có giọng cho ngôn ngữ ứng dụng (người dùng nghe bằng giọng khác ngôn ngữ). */
    @Volatile
    var voiceMissing: Boolean = false
        private set

    /** Gọi trên luồng chính mỗi khi kiểm tra lại giọng: (thiếu giọng hay không, ngôn ngữ đã kiểm tra). */
    @Volatile
    var onVoiceStatus: ((missing: Boolean, locale: Locale) -> Unit)? = null

    // Tăng mỗi khi stop(): một lần speak() đang chia nhỏ văn bản dài sẽ dừng xếp hàng các đoạn còn lại.
    private val stopEpoch = AtomicInteger()

    private val progressListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) = Unit

        override fun onDone(utteranceId: String?) {
            completeUtterance(utteranceId)
            recovery.reset() // đọc xong bình thường: engine đã khỏe
        }

        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) {
            completeUtterance(utteranceId)
        }

        override fun onError(utteranceId: String?, errorCode: Int) {
            completeUtterance(utteranceId)
            if (errorCode == TextToSpeech.ERROR_SERVICE) recover("onError ERROR_SERVICE", null, null)
        }

        override fun onStop(utteranceId: String?, interrupted: Boolean) {
            completeUtterance(utteranceId)
        }
    }

    init {
        connect()
    }

    /** Tạo (hoặc tạo lại) engine TextToSpeech. Luôn chạy trên luồng chính. */
    private fun connect() {
        val gen = synchronized(lock) {
            if (closed) return
            ++generation
        }
        // Callback của TextToSpeech có thể chạy đồng bộ khi lỗi → luôn chuyển qua handler để `tts` đã được gán.
        val listener = TextToSpeech.OnInitListener { status -> mainHandler.post { onInitResult(gen, status) } }
        val pkg = synchronized(lock) { enginePackage }
        Diag.log("TTS") { "connect gen=$gen engine=${pkg.ifEmpty { "default" }} unlocked=${DeviceStorage.isUnlocked(appContext)}" }
        val engine = if (pkg.isEmpty()) TextToSpeech(appContext, listener) else TextToSpeech(appContext, listener, pkg)
        val (stale, replaced) = synchronized(lock) {
            if (closed || gen != generation) {
                true to null
            } else {
                // Hai lần connect() chồng nhau (ví dụ lần thử lại đã hẹn giờ trùng lần nối lại khi mở khóa): engine của lần trước bị thay
                // thì phải đóng, không để rò kết nối; engine mới chưa khởi tạo xong nên chưa sẵn sàng.
                val previous = tts
                tts = engine
                if (previous != null) ready = false
                false to previous
            }
        }
        if (stale) shutdownQuietly(engine)
        if (replaced != null && replaced !== engine) shutdownQuietly(replaced)
    }

    private fun onInitResult(gen: Int, status: Int) {
        val engine = synchronized(lock) {
            if (closed || gen != generation) return
            tts ?: return
        }
        if (status != TextToSpeech.SUCCESS) {
            onInitFailed(engine, status)
            return
        }
        configure(engine)
        val standInNow = standInNow(engine)
        Diag.log("TTS") { "ready gen=$gen standIn=$standInNow unlocked=${DeviceStorage.isUnlocked(appContext)}" }
        val queued = synchronized(lock) {
            if (closed || gen != generation) return
            ready = true
            failures = 0
            standIn = standIn || standInNow // dấu "đã rơi về engine tạm lúc khóa" được giữ cho tới lần nối lại đúng engine
            val fellBack = announceFallback
            announceFallback = false
            Triple(pendingText, pendingFinished, fellBack).also { pendingText = null; pendingFinished = null }
        }
        // Báo một lần khi phải dùng engine mặc định thay cho engine đã chọn; người dùng không nhìn được màn hình cài đặt.
        if (queued.third) {
            try {
                onFallback?.invoke()
            } catch (e: RuntimeException) {
                Log.w(TAG, "Lỗi khi báo rơi về engine mặc định", e)
            }
        } else {
            val waiting = queued.first
            if (waiting != null) speak(waiting, interrupt = true, onFinished = queued.second)
        }
    }

    private fun onInitFailed(engine: TextToSpeech, status: Int) {
        Log.e(TAG, "Không khởi tạo được TextToSpeech, status=$status")
        // Máy chưa mở khóa mà engine người dùng chọn chưa gắn được (engine bên thứ ba thường không chạy trước khi mở khóa): người dùng cần nghe
        // trình đọc ngay ở màn hình nhập mã nên rơi NGAY về engine mặc định, im lặng; [onUserUnlocked] nối lại engine đã chọn.
        val unlocked = DeviceStorage.isUnlocked(appContext)
        Diag.log("TTS") { "init failed status=$status unlocked=$unlocked engine=${synchronized(lock) { enginePackage }.ifEmpty { "default" }}" }
        val standInAtOnce = synchronized(lock) {
            if (closed) return
            if (TtsUnlockPolicy.fallBackAtOnce(unlocked, enginePackage)) {
                tts = null
                failures = 0
                enginePackage = ""
                standIn = true
                true
            } else {
                false
            }
        }
        if (standInAtOnce) {
            shutdownQuietly(engine)
            Log.w(TAG, "Máy chưa mở khóa, engine đã chọn chưa gắn được: dùng tạm engine mặc định")
            mainHandler.post { connect() }
            return
        }
        val retryDelayMs = synchronized(lock) {
            tts = null
            failures++
            SpeechRetryPolicy.delayMs(failures)
        }
        shutdownQuietly(engine)
        if (retryDelayMs != null) {
            mainHandler.postDelayed({ connect() }, retryDelayMs)
            return
        }
        // Hết lượt thử: engine người dùng chọn (đã gỡ/hỏng) → tự rơi về engine mặc định của hệ thống, không câm vĩnh viễn.
        // Engine mặc định cũng hỏng thì cứ vài chục giây thử lại (hiếm và rẻ), thay vì bỏ cuộc.
        val fellBack = synchronized(lock) {
            if (closed) return
            failures = 0
            if (enginePackage.isNotEmpty()) {
                enginePackage = ""
                announceFallback = true
                true
            } else {
                false
            }
        }
        Log.e(TAG, "Hết ${SpeechRetryPolicy.MAX_RETRIES} lần thử khởi tạo TextToSpeech; " + if (fellBack) "dùng engine mặc định" else "thử lại sau")
        mainHandler.postDelayed({ connect() }, if (fellBack) 0L else LONG_RETRY_MS)
    }

    private fun configure(engine: TextToSpeech) {
        engine.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
        )
        applyLanguage(engine)
        engine.setOnUtteranceProgressListener(progressListener)
        val (currentRate, currentPitch) = synchronized(lock) { rate to pitch }
        engine.setSpeechRate(currentRate)
        engine.setPitch(currentPitch)
    }

    /** Đọc theo ngôn ngữ hiện hành của ứng dụng (đổi trong Cài đặt hệ thống → Ngôn ngữ ứng dụng). */
    private fun applyLanguage(engine: TextToSpeech) {
        // Lấy theo cấu hình tài nguyên của ứng dụng (đã áp dụng "ngôn ngữ theo ứng dụng"), không theo Locale.getDefault().
        // CÙNG nguồn với chữ giao diện ([com.example.vnscreenreader.i18n.ResourceTexts.language]): giọng và chữ không lệch nhau.
        val locale: Locale = localeProvider()
        val result = engine.setLanguage(locale)
        val missing = result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED
        if (missing) {
            // Không có giọng cho ngôn ngữ này: giữ giọng hiện có của engine (không im lặng), ghi log, và báo ra ngoài
            // để dịch vụ nhắc người dùng cài dữ liệu giọng (nếu không họ nghe sai ngôn ngữ mà không biết lý do).
            Log.w(TAG, "No TTS voice for $locale (result=$result); keeping the engine's current voice.")
        }
        voiceMissing = missing
        try {
            onVoiceStatus?.invoke(missing, locale)
        } catch (e: RuntimeException) {
            Log.w(TAG, "Lỗi khi báo trạng thái giọng", e)
        }
    }

    /** Gọi khi người dùng đổi ngôn ngữ ứng dụng lúc dịch vụ đang chạy. */
    fun updateLanguage() {
        val engine = synchronized(lock) { if (closed || !ready) null else tts } ?: return
        applyLanguage(engine)
    }

    /**
     * interrupt = true: ngắt câu đang đọc ngay lập tức. false: xếp hàng (tự flush nếu hàng đợi quá dài).
     * Chưa sẵn sàng: giữ lại câu mới nhất và đọc ngay khi engine khởi tạo xong.
     *
     * [onFinished] được gọi (từ luồng của TTS) khi cả câu đọc xong. Không được gọi nếu câu bị ngắt hoặc bị hủy.
     * @return true nếu câu đã được nhận (sẽ có [onFinished] khi xong); false nếu không có gì để đọc (rỗng, bị bỏ vì hàng
     *   đầy, đã đóng hoặc engine từ chối): khi đó [onFinished] KHÔNG được gọi và người gọi phải tự đi tiếp.
     */
    fun speak(rawText: String, interrupt: Boolean = true, onFinished: (() -> Unit)? = null): Boolean {
        if (rawText.isBlank()) return false
        // NFC: chữ tiếng Việt viết dạng rời ("a" + dấu) được gộp lại để mọi engine đọc giống nhau.
        val text = Graphemes.nfc(rawText)
        val parts = SpeechPlan.chunk(planner(text), TextToSpeech.getMaxSpeechInputLength())
        if (parts.isEmpty()) return false
        lastText = text
        val engine = synchronized(lock) {
            if (closed) return false
            if (!ready) {
                pendingText = text
                pendingFinished = onFinished
                return true
            }
            tts
        } ?: return false

        val epoch = stopEpoch.get()
        val messageId = UUID.randomUUID().toString()
        // Chính sách hàng đợi chỉ quyết định MỘT lần cho cả câu; các đoạn sau luôn nối tiếp để không tự flush chính mình.
        val mode = SpeechQueuePolicy.modeFor(interrupt, pending.pendingMessages())
        if (mode == SpeechQueuePolicy.Mode.DROP) return false
        val flush = mode == SpeechQueuePolicy.Mode.FLUSH
        // Ngắt: các câu cũ bị hủy nên hàm "xong" của chúng bị bỏ (đặt trước khi đăng ký hàm của câu mới).
        if (flush) finishedCallbacks.clear()
        if (onFinished != null) finishedCallbacks[messageId] = onFinished
        val currentRate = synchronized(lock) { rate }
        for ((index, part) in parts.withIndex()) {
            if (stopEpoch.get() != epoch) {
                finishedCallbacks.remove(messageId)
                return false // stop() được gọi giữa chừng: bỏ các phần còn lại
            }
            if (!enqueue(engine, part, flush && index == 0, messageId, currentRate, text, onFinished)) {
                finishedCallbacks.remove(messageId)
                return false
            }
        }
        return true
    }

    /** @return false nếu engine từ chối (đã yêu cầu phục hồi): không xếp tiếp các đoạn còn lại của câu. */
    private fun enqueue(
        engine: TextToSpeech,
        part: SpeechPart,
        flush: Boolean,
        messageId: String,
        speechRate: Float,
        text: String,
        onFinished: (() -> Unit)?,
    ): Boolean {
        val queueMode = if (flush) {
            pending.clear()
            TextToSpeech.QUEUE_FLUSH
        } else {
            TextToSpeech.QUEUE_ADD
        }
        val id = UUID.randomUUID().toString()
        pending.register(messageId, id)
        val result = when (part) {
            is SpeechPart.Say -> engine.speak(part.text, queueMode, null, id)
            is SpeechPart.Pause ->
                engine.playSilentUtterance(SpeechPlan.scaledPause(part.millis, speechRate).toLong(), queueMode, id)
        }
        if (result != TextToSpeech.ERROR) return true
        pending.complete(id)
        Log.w(TAG, "TextToSpeech trả về ERROR khi xếp hàng một đoạn")
        // Engine chết (tiến trình TTS bị tắt hoặc đang cập nhật) trả ERROR cho mọi lệnh: tạo lại engine và đọc lại câu
        // vừa lỡ. Đoạn im lặng không tính, vì lỗi ở đó không chứng minh engine hỏng.
        if (part is SpeechPart.Say && part.text.isNotBlank()) {
            recover("speak trả về ERROR", text, onFinished)
            return false
        }
        return true
    }

    /**
     * Tạo lại engine khi nó chết giữa chừng, nếu [SpeechRecoveryPolicy] cho phép. [failedText] (nếu có) được đọc lại
     * ngay khi engine mới sẵn sàng. Chạy được từ luồng bất kỳ; việc tạo TextToSpeech luôn diễn ra trên luồng chính.
     */
    private fun recover(reason: String, failedText: String?, failedFinished: (() -> Unit)?) {
        val old = synchronized(lock) {
            if (closed || !ready || !recovery.tryAcquire(SystemClock.elapsedRealtime())) return
            ready = false
            failures = 0
            generation++ // vô hiệu callback của engine cũ
            pendingText = failedText
            pendingFinished = failedFinished
            tts.also { tts = null }
        }
        Log.w(TAG, "Phục hồi TextToSpeech: $reason")
        pending.clear()
        finishedCallbacks.clear()
        shutdownQuietly(old)
        mainHandler.post { connect() }
    }

    /**
     * Đổi engine TTS (gói rỗng = mặc định hệ thống) và kết nối lại ngay, không cần khởi động lại dịch vụ.
     * Chạy được từ luồng bất kỳ; việc tạo TextToSpeech luôn diễn ra trên luồng chính.
     */
    fun changeEngine(newPackage: String) {
        val old = synchronized(lock) {
            if (closed || newPackage == requestedPackage) return
            requestedPackage = newPackage
            enginePackage = newPackage
            announceFallback = false
            standIn = false // engine đã chọn đổi: kết nối mới tự xác định lại có phải engine tạm không
            ready = false
            failures = 0
            generation++ // vô hiệu callback của engine cũ
            pendingText = null
            pendingFinished = null
            tts.also { tts = null }
        }
        pending.clear()
        finishedCallbacks.clear()
        shutdownQuietly(old)
        mainHandler.post { connect() }
    }

    /**
     * Máy chưa mở khóa và engine người dùng muốn (gói đã chọn, hoặc engine mặc định của hệ thống) không nằm trong các engine gắn được lúc này?
     * Danh sách engine lấy bằng đúng truy vấn mà TextToSpeech dùng ([TtsEngines.list]), nên trước khi mở khóa chỉ có engine `directBootAware`.
     * Lỗi bất ngờ thì coi như không phải engine tạm (không nối lại thừa). Chạy trên luồng chính.
     */
    private fun standInNow(engine: TextToSpeech): Boolean = try {
        TtsUnlockPolicy.standInUntilUnlock(
            userUnlocked = DeviceStorage.isUnlocked(appContext),
            wanted = { synchronized(lock) { requestedPackage }.ifEmpty { engine.defaultEngine.orEmpty() } },
            available = { TtsEngines.list(appContext).map { it.packageName } },
        )
    } catch (e: RuntimeException) {
        Log.w(TAG, "Không xác định được engine tạm", e)
        false
    }

    /**
     * Máy vừa mở khóa (gọi trên luồng chính). Đang đọc bằng engine tạm, hoặc engine chưa sẵn sàng (đang chờ lần thử lại), thì nối lại ĐÚNG engine
     * người dùng chọn ngay; câu mới nhất đang chờ vẫn được đọc khi nối xong. Đang đọc đúng engine thì để yên, chỉ kiểm tra lại giọng của ngôn ngữ
     * (dữ liệu giọng có thể vừa mở ra; lúc khóa ta không báo "thiếu giọng").
     */
    fun onUserUnlocked() {
        val (reconnect, old) = synchronized(lock) {
            if (closed) return
            if (!TtsUnlockPolicy.reconnectAfterUnlock(standIn, ready)) {
                false to null
            } else {
                enginePackage = requestedPackage
                standIn = false
                announceFallback = false
                ready = false
                failures = 0
                generation++ // vô hiệu callback của engine cũ
                true to tts.also { tts = null }
            }
        }
        if (!reconnect) {
            updateLanguage()
            return
        }
        Log.i(TAG, "Máy đã mở khóa: nối lại engine đã chọn")
        mainHandler.removeCallbacksAndMessages(null) // bỏ lần thử lại đã hẹn giờ: sắp nối lại ngay
        pending.clear()
        finishedCallbacks.clear()
        shutdownQuietly(old)
        mainHandler.post { connect() }
    }

    /**
     * Hệ thống báo máy khởi động xong nhưng còn khóa (gọi trên luồng chính). Engine TTS khai báo `directBootAware` giờ đã chạy được: engine nào lúc dịch vụ vừa
     * lên đã chưa gắn được và đang nằm trong khoảng hẹn giờ thử lại thì thử NGAY, không chờ hết hẹn giờ ([TtsUnlockPolicy.retryAtLockedBootCompleted]).
     * Số lần hỏng đã đếm giữ nguyên: đây chỉ là thử sớm hơn lần đã hẹn, không phải làm lại từ đầu. Engine đang kết nối hoặc đã sẵn sàng thì để yên.
     */
    fun onLockedBootCompleted() {
        val retry = synchronized(lock) {
            !closed && TtsUnlockPolicy.retryAtLockedBootCompleted(ready = ready, connecting = tts != null)
        }
        if (!retry) return
        Log.i(TAG, "Máy khởi động xong (còn khóa): thử nối lại engine ngay")
        // Không có engine nào đang chờ phản hồi nên không có callback khởi tạo nào đáng giữ: chỉ còn lần connect() đã hẹn giờ, bỏ nó và nối ngay một lần.
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.post { connect() }
    }

    /** Đọc lại câu gần nhất (để nghe lại điều vừa bỏ lỡ). @return false nếu chưa đọc gì. */
    fun repeatLast(): Boolean {
        val text = lastText ?: return false
        speak(text, interrupt = true)
        return true
    }

    /** Gói công cụ TTS đang dùng (rỗng = mặc định hệ thống). */
    fun currentPackage(): String = synchronized(lock) { requestedPackage }

    fun updateVoice(newRate: Float, newPitch: Float) {
        val engine = synchronized(lock) {
            rate = newRate
            pitch = newPitch
            if (ready) tts else null
        }
        engine?.setSpeechRate(newRate)
        engine?.setPitch(newPitch)
    }

    fun stop() {
        stopEpoch.incrementAndGet()
        pending.clear()
        finishedCallbacks.clear()
        val engine = synchronized(lock) {
            pendingText = null // câu đang chờ engine khởi tạo đã cũ, không đọc nữa
            pendingFinished = null
            tts
        }
        try {
            engine?.stop()
        } catch (e: RuntimeException) {
            Log.w(TAG, "Dừng engine lỗi", e)
        }
    }

    fun shutdown() {
        val engine = synchronized(lock) {
            if (closed) return
            closed = true
            ready = false
            generation++
            pendingText = null
            pendingFinished = null
            tts.also { tts = null }
        }
        mainHandler.removeCallbacksAndMessages(null)
        pending.clear()
        finishedCallbacks.clear()
        shutdownQuietly(engine)
    }

    private companion object {
        const val TAG = "SpeechEngine"
        const val LONG_RETRY_MS = 60_000L

        /** Chung cho mọi [VoiceEngine] trong tiến trình: việc đóng TextToSpeech chạy nền, xem [shutdownQuietly]. */
        val closer = AsyncCloser(AsyncCloser.daemonPool("vn-tts-closer")) { label, e -> Log.w(TAG, "Lỗi khi $label", e) }
    }
}
