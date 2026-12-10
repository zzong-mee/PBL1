package com.guideeye.app.audio

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.guideeye.app.R
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

internal object RiskLatencyLog {
    private const val FILE_NAME = "risk-latency.log"
    private const val MAX_BYTES = 64L * 1024
    private const val DISPLAY_COUNT = 20
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())

    data class Sample(val event: String, val source: String, val receivedAt: Long,
                      val decidedAt: Long, val queuedAt: Long, val playedAt: Long,
                      val scheduledAt: Long? = null, val ttcSeconds: Double? = null) {
        fun format(): String {
            val scheduled = scheduledAt?.let {
                " | 스캔 예정 대기 ${(it - queuedAt).coerceAtLeast(0)} ms" +
                    " | 예정 이후 ${(playedAt - maxOf(it, queuedAt)).coerceAtLeast(0)} ms"
            }.orEmpty()
            val ttc = ttcSeconds?.let { " | TTC %.2f초".format(Locale.ROOT, it) }.orEmpty()
            return "$event $source$ttc | 전체 ${playedAt - receivedAt} ms | " +
                "수신~판정 ${decidedAt - receivedAt} ms | 판정~대기열 ${queuedAt - decidedAt} ms | " +
                "대기열~재생 요청 ${playedAt - queuedAt} ms" + scheduled
        }
    }

    fun recordInterval(context: Context, samples: List<Sample>, paused: Boolean, partial: Boolean = false) {
        val date = System.currentTimeMillis()
        worker.execute {
            val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT).format(Date(date))
            val period = if (partial) "종료 구간" else "1초 구간"
            val summary = if (samples.isNotEmpty()) samples.joinToString("\t") { it.format() }
                else if (paused) "PAUSED · 일시정지" else "IDLE · 재생 이벤트 없음"
            val entry = "$time  $period\t$summary"
            Log.i("ThirdEyeRiskLatency", entry)
            runCatching {
                val file = File(context.filesDir, FILE_NAME)
                if (file.length() >= MAX_BYTES) {
                    val kept = file.readLines().takeLast(DISPLAY_COUNT)
                    file.writeText(kept.joinToString("\n", postfix = "\n"))
                }
                file.appendText(entry + "\n")
            }.onFailure { Log.e("ThirdEyeRiskLatency", "Could not save warning latency", it) }
        }
    }

    fun readRecent(context: Context, onResult: (String?) -> Unit) {
        worker.execute {
            val result = runCatching {
                val file = File(context.filesDir, FILE_NAME)
                if (!file.exists()) context.getString(R.string.risk_latency_empty)
                else file.readLines().takeLast(DISPLAY_COUNT).asReversed().joinToString("\n\n") { it.replace('\t', '\n') }
                    .ifBlank { context.getString(R.string.risk_latency_empty) }
            }.getOrNull()
            main.post { onResult(result) }
        }
    }
}
