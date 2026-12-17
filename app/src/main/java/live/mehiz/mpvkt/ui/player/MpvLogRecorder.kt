package live.mehiz.mpvkt.ui.player

import android.content.Context
import `is`.xyz.mpv.MPVLib
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 把 libmpv 的日志回调（包含 libplacebo、解码器、渲染器输出）写入 filesDir/mpv.log，
 * 让 App 内的 “Dump logs” 也能带上 mpv 日志，不依赖 adb、logcat 或用户在 mpv.conf 里配置 log-file。
 *
 * 每次进入播放器会重建文件（只保留最近一次播放会话）；退出播放器后文件保留，
 * 因此可以复现问题后退出播放，再回到高级设置导出日志。
 */
object MpvLogRecorder : MPVLib.LogObserver {
  const val LOG_FILE_NAME = "mpv.log"

  // 详细日志长时间开启时限制文件体积：超过上限后丢弃旧内容重新记录，保留最近的日志。
  private const val MAX_LOG_BYTES = 4 * 1024 * 1024
  private const val FLUSH_EVERY_LINES = 32
  private const val LOG_LEVEL_WARN = 30
  private const val TRUNCATED_NOTICE = "----- 日志超过大小上限，已重新记录 -----\n"

  private val lock = Any()
  private val timestampFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

  private var logFile: File? = null
  private var writer: BufferedWriter? = null
  private var bytesWritten = 0
  private var linesSinceFlush = 0

  /** 开始一次新的播放会话日志，清空上一次会话留下的内容。 */
  fun start(context: Context) {
    synchronized(lock) {
      closeLocked()
      val file = File(context.filesDir, LOG_FILE_NAME)
      logFile = file
      openLocked(file, withTruncatedNotice = false)
    }
  }

  fun stop() {
    synchronized(lock) {
      closeLocked()
      logFile = null
    }
  }

  /** 刷新缓冲，保证播放仍在进行时导出的日志也是完整的。 */
  fun flush() {
    synchronized(lock) {
      runCatching { writer?.flush() }
      linesSinceFlush = 0
    }
  }

  override fun logMessage(prefix: String, level: Int, text: String) {
    synchronized(lock) {
      val line = "${timestampFormat.format(Date())} [${levelName(level)}] [$prefix] ${text.trimEnd('\n')}\n"
      val lineBytes = line.toByteArray(Charsets.UTF_8).size
      if (bytesWritten + lineBytes > MAX_LOG_BYTES) {
        closeLocked()
        logFile?.let { openLocked(it, withTruncatedNotice = true) }
      }
      val currentWriter = writer ?: return
      runCatching {
        currentWriter.write(line)
        bytesWritten += lineBytes
        linesSinceFlush++
        // warn 及以上（error/fatal）立即落盘，verbose 级别批量刷新，避免拖慢 mpv 事件线程。
        if (level <= LOG_LEVEL_WARN || linesSinceFlush >= FLUSH_EVERY_LINES) {
          currentWriter.flush()
          linesSinceFlush = 0
        }
      }.onFailure { closeLocked() }
    }
  }

  private fun openLocked(file: File, withTruncatedNotice: Boolean) {
    runCatching {
      val bufferedWriter = BufferedWriter(
        OutputStreamWriter(FileOutputStream(file, false), Charsets.UTF_8),
        16 * 1024,
      )
      writer = bufferedWriter
      bytesWritten = 0
      linesSinceFlush = 0
      if (withTruncatedNotice) {
        bufferedWriter.write(TRUNCATED_NOTICE)
        bytesWritten += TRUNCATED_NOTICE.toByteArray(Charsets.UTF_8).size
      }
    }.onFailure { writer = null }
  }

  private fun closeLocked() {
    runCatching { writer?.flush() }
    runCatching { writer?.close() }
    writer = null
    linesSinceFlush = 0
  }

  private fun levelName(level: Int): String = when {
    level <= 10 -> "fatal"
    level <= 20 -> "error"
    level <= 30 -> "warn"
    level <= 40 -> "info"
    level <= 50 -> "v"
    level <= 60 -> "debug"
    else -> "trace"
  }
}