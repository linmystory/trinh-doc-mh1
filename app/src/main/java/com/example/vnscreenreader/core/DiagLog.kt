package com.example.vnscreenreader.core

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/** Định dạng một dòng nhật ký. Thuần hàm. KHÔNG bao giờ nhận nội dung chữ trên màn hình, chỉ siêu dữ liệu (lớp, vùng, hành động). */
object DiagFormat {
    private const val MAX_LINE = 400
    private const val MAX_MESSAGE = 120
    private const val MAX_FRAMES = 4

    fun line(timeMs: Long, tag: String, msg: String): String {
        val time = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.ROOT).format(Date(timeMs))
        val clean = msg.replace('\n', ' ').replace('\r', ' ')
        val body = if (clean.length > MAX_LINE) clean.take(MAX_LINE) + "…" else clean
        return "$time $tag $body"
    }

    /**
     * Mô tả một lỗi trên MỘT dòng: tên lớp, thông điệp (cắt [MAX_MESSAGE] ký tự), vài khung ngăn xếp đầu dạng `Lớp.hàm(tệp:dòng)` và tên lớp của nguyên nhân.
     * Để nhật ký chẩn đoán tự cho biết lỗi nào làm phiên đọc chết lúc máy còn khóa, không cần ai mở màn hình "Nhật ký lỗi". Chỉ có tên kỹ thuật và thông điệp
     * của chính lỗi, không có nội dung màn hình.
     */
    fun exception(error: Throwable): String {
        val out = StringBuilder(error.javaClass.name)
        val message = error.message?.replace('\n', ' ')?.replace('\r', ' ')?.trim()
        if (!message.isNullOrEmpty()) out.append(": ").append(message.take(MAX_MESSAGE))
        val frames = error.stackTrace.take(MAX_FRAMES)
        if (frames.isNotEmpty()) out.append(" @ ").append(frames.joinToString(" < ") { frame(it) })
        val cause = error.cause
        if (cause != null && cause !== error) out.append(" | cause ").append(cause.javaClass.name)
        return out.toString()
    }

    private fun frame(f: StackTraceElement): String =
        "${f.className.substringAfterLast('.')}.${f.methodName}(${f.fileName ?: "?"}:${f.lineNumber})"

    /**
     * Giữ tối đa [maxChars] ký tự CUỐI của [text] và bỏ dòng bị cắt dở ở đầu (chỉ khi phía sau còn dòng đầy đủ).
     * Dùng khi chép nhật ký qua clipboard vì clipboard đi qua Binder nên có giới hạn dung lượng.
     */
    fun tail(text: String, maxChars: Int): String {
        if (text.length <= maxChars) return text
        val kept = text.takeLast(maxChars.coerceAtLeast(0))
        val start = text.length - kept.length
        if (start > 0 && text[start - 1] == '\n') return kept // điểm cắt trùng ranh giới dòng: không có dòng nào bị cụt
        val firstBreak = kept.indexOf('\n')
        return if (firstBreak in 0 until kept.length - 1) kept.substring(firstBreak + 1) else kept
    }
}

/**
 * Tệp nhật ký có giới hạn dung lượng: vượt [maxBytes] thì giữ nửa cuối (cắt ở ranh giới dòng). Chỉ ghi nối thêm nên
 * rẻ; an toàn đa luồng nhờ khóa. Độ phức tạp ghi O(1) phân bổ; cắt O(maxBytes) hiếm khi xảy ra.
 */
class DiagFile(private val file: File, private val maxBytes: Long = 256_000L) {

    @Synchronized
    fun append(line: String) {
        file.parentFile?.mkdirs()
        file.appendText(line + "\n", Charsets.UTF_8)
        if (file.length() > maxBytes) trim()
    }

    /** Ghi nối nhiều dòng bằng MỘT lần ghi tệp (dùng khi đổ các dòng đã dồn trong bộ nhớ sang tệp). */
    @Synchronized
    fun appendAll(lines: List<String>) {
        if (lines.isEmpty()) return
        file.parentFile?.mkdirs()
        file.appendText(lines.joinToString(separator = "\n", postfix = "\n"), Charsets.UTF_8)
        if (file.length() > maxBytes) trim()
    }

    @Synchronized
    fun readAll(): String = if (file.exists()) file.readText(Charsets.UTF_8) else ""

    @Synchronized
    fun lineCount(): Int = if (file.exists()) file.useLines { it.count() } else 0

    @Synchronized
    fun clear() {
        if (file.exists()) file.delete()
    }

    /** Giữ nửa cuối theo BYTE (tệp UTF-8: tiếng Việt nhiều byte mỗi ký tự), cắt ở ranh giới dòng. */
    private fun trim() {
        val bytes = file.readBytes()
        val cut = bytes.size - (maxBytes / 2).toInt()
        if (cut <= 0) return
        var i = cut
        while (i < bytes.size && bytes[i] != NEWLINE) i++ // 0x0A không bao giờ nằm giữa một ký tự UTF-8 nhiều byte
        file.writeBytes(if (i >= bytes.size) ByteArray(0) else bytes.copyOfRange(i + 1, bytes.size))
    }

    private companion object {
        const val NEWLINE: Byte = 0x0A
    }
}

/**
 * Hàng nhận dòng nhật ký, tách khỏi [Diag] (đối tượng toàn cục) để kiểm thử bằng JVM.
 *
 * Vì sao cần: tiến trình có thể dậy lúc máy vừa khởi động (còn khóa) rất lâu trước khi có ai gắn tệp nhật ký; dòng ghi trước lúc đó mà bị bỏ thì không bao giờ
 * biết giai đoạn khởi động đã xảy ra gì. Nên chưa có tệp thì dòng được GIỮ trong bộ nhớ (tối đa [maxEarly], bỏ dòng cũ nhất) và đổ sang tệp, đúng thứ tự,
 * ngay khi tệp được gắn. Ghi tệp chạy trên [executor] (một luồng) nên không làm chậm nơi gọi.
 */
class DiagChannel(private val executor: Executor, private val maxEarly: Int = DEFAULT_MAX_EARLY) {

    private val lock = Any()
    private var sink: DiagFile? = null // chỉ truy cập khi giữ [lock]
    private val early = ArrayDeque<String>() // chỉ truy cập khi giữ [lock]

    /**
     * Gắn tệp nếu CHƯA có (lần gắn đầu thắng, lần sau bỏ qua và không gọi [factory]). Các dòng đã dồn được xếp vào hàng ghi TRƯỚC mọi dòng đến sau đó
     * (cùng giữ [lock]) nên thứ tự trong tệp giữ nguyên.
     */
    fun attachIfAbsent(factory: () -> DiagFile) {
        synchronized(lock) {
            if (sink != null) return
            val file = factory()
            sink = file
            if (early.isEmpty()) return
            val pending = early.toList()
            early.clear()
            executor.execute { runCatching { file.appendAll(pending) } }
        }
    }

    /** Thêm một dòng: có tệp thì ghi nền; chưa có thì giữ trong bộ nhớ. */
    fun post(line: String) {
        synchronized(lock) {
            val file = sink
            if (file == null) {
                remember(line)
                return
            }
            executor.execute { runCatching { file.append(line) } }
        }
    }

    /**
     * Như [post] nhưng ghi NGAY trên luồng gọi: dành cho khoảnh khắc tiến trình sắp chết (luồng nền không kịp chạy). Chưa có tệp thì chỉ giữ trong bộ nhớ.
     * Không ném lỗi.
     */
    fun postNow(line: String) {
        val file = synchronized(lock) {
            val current = sink
            if (current == null) remember(line)
            current
        } ?: return
        runCatching { file.append(line) }
    }

    /** Tệp đang gắn, hoặc null. */
    fun file(): DiagFile? = synchronized(lock) { sink }

    /** Số dòng đang giữ trong bộ nhớ chờ tệp (cho kiểm thử). */
    fun pendingCount(): Int = synchronized(lock) { early.size }

    private fun remember(line: String) {
        if (maxEarly <= 0) return
        while (early.size >= maxEarly) early.removeFirst()
        early.addLast(line)
    }

    companion object {
        /** Đủ cho cả một lần khởi động (vài chục dòng); bị giới hạn để một tiến trình không bao giờ gắn tệp cũng không phình bộ nhớ. */
        const val DEFAULT_MAX_EARLY = 200
    }
}

/**
 * Nhật ký chẩn đoán tự động (mặc định BẬT, tắt được trong Cài đặt). Ghi trên luồng nền riêng nên không làm chậm
 * thao tác; thông điệp chỉ được tạo khi đang bật. Không có mạng: nhật ký nằm trong bộ nhớ riêng của ứng dụng,
 * người dùng tự sao chép để gửi đi. Dòng ghi trước khi gắn tệp được giữ trong bộ nhớ rồi đổ sang tệp ([DiagChannel]).
 */
object Diag {
    @Volatile var enabled: Boolean = true

    private val channel = DiagChannel(Executors.newSingleThreadExecutor { r -> Thread(r, "diag-log").apply { isDaemon = true } })

    /** Gắn tệp nhật ký (lần đầu thắng). Gọi lại vô hại. */
    fun init(file: File) = channel.attachIfAbsent { DiagFile(file) }

    fun log(tag: String, msg: () -> String) {
        if (!enabled) return
        channel.post(DiagFormat.line(System.currentTimeMillis(), tag, message(msg)))
    }

    /** Như [log] nhưng ghi ngay trên luồng gọi (lỗi sập: luồng nền không kịp chạy trước khi tiến trình chết). */
    fun logNow(tag: String, msg: () -> String) {
        if (!enabled) return
        channel.postNow(DiagFormat.line(System.currentTimeMillis(), tag, message(msg)))
    }

    /** Tạo thông điệp; việc tạo thông điệp hỏng không được làm hỏng nơi ghi nhật ký (đường rê tay, đường lỗi). */
    private fun message(msg: () -> String): String = try {
        msg()
    } catch (e: RuntimeException) {
        "log message failed: ${e.javaClass.simpleName}"
    }

    /**
     * Toàn bộ nhật ký, hoặc [maxChars] ký tự CUỐI (cắt ở ranh giới dòng) khi cần chép qua clipboard: clipboard đi qua
     * Binder nên có giới hạn dung lượng. Lỗi đọc tệp trả chuỗi rỗng, không ném ra giao diện.
     */
    fun text(maxChars: Int = Int.MAX_VALUE): String = try {
        DiagFormat.tail(channel.file()?.readAll().orEmpty(), maxChars)
    } catch (e: java.io.IOException) {
        ""
    } catch (e: RuntimeException) {
        ""
    }

    fun lineCount(): Int = try {
        channel.file()?.lineCount() ?: 0
    } catch (e: java.io.IOException) {
        0
    } catch (e: RuntimeException) {
        0
    }

    fun clear() {
        try {
            channel.file()?.clear()
        } catch (e: RuntimeException) {
            // Xóa không được thì thôi: tệp vẫn bị giới hạn dung lượng nên không phình vô hạn.
        }
    }
}
