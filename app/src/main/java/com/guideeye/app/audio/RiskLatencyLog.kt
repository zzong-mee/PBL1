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

    fun record(context: Context, danger: Boolean, source: String, receivedAt: Long,
               decidedAt: Long, queuedAt: Long, playedAt: Long) {
        val date = System.currentTimeMillis()
        worker.execute {
            val level = if (danger) "DANGER" else "CAUTION"
            val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT).format(Date(date))
            val entry = "$time  $level  $source | 전체 ${playedAt - receivedAt} ms | " +
                "수신~판정 ${decidedAt - receivedAt} ms | 판정~대기열 ${queuedAt - decidedAt} ms | " +
                "대기열~재생 요청 ${playedAt - queuedAt} ms"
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
                else file.readLines().takeLast(DISPLAY_COUNT).asReversed().joinToString("\n\n")
                    .ifBlank { context.getString(R.string.risk_latency_empty) }
            }.getOrNull()
            main.post { onResult(result) }
        }
    }
}
