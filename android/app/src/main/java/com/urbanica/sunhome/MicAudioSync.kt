package com.urbanica.sunhome

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

class MicAudioSync(
    private val context: Context,
    private val onColor: (r: Int, g: Int, b: Int, brPct: Int, level: Double) -> Unit,
    private val onError: (String) -> Unit,
) {
    @Volatile
    var isRunning = false
        private set

    @Volatile
    var mode = "disco"

    @Volatile
    var sensitivity = 1.5

    @Volatile
    var baseRgb = intArrayOf(0, 180, 255)

    private var worker: Thread? = null
    private var huePos = 0f

    fun hasRecordPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    fun start() {
        if (isRunning) return
        if (!hasRecordPermission()) {
            onError("Нужно разрешение на микрофон")
            return
        }
        val sampleRate = 22050
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            onError("Аудиовход недоступен")
            return
        }
        val rec = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                max(minBuf, 2048),
            )
        } catch (e: Exception) {
            onError(e.message ?: "Ошибка микрофона")
            return
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            onError("Микрофон не инициализирован")
            return
        }

        isRunning = true
        worker = thread(name = "SunHomeMic") {
            val buf = ShortArray(512)
            var smooth = 0.0
            try {
                rec.startRecording()
                while (isRunning) {
                    val read = rec.read(buf, 0, buf.size)
                    if (read <= 0) continue

                    var sumSq = 0.0
                    var zeroCross = 0
                    var prev = buf[0].toInt()
                    for (i in 0 until read) {
                        val v = buf[i].toInt()
                        val norm = v / 32768.0
                        sumSq += norm * norm
                        if ((v >= 0 && prev < 0) || (v < 0 && prev >= 0)) zeroCross++
                        prev = v
                    }
                    val rms = sqrt(sumSq / read)
                    val level = min(1.0, rms * sensitivity * 4.5)
                    smooth = smooth * 0.55 + level * 0.45
                    val br = max(12, min(100, (14 + smooth * 86).roundToInt()))

                    val rgb = when (mode) {
                        "pulse" -> baseRgb
                        "spectrum" -> {
                            val zcrRatio = min(1.0, zeroCross.toDouble() / (read * 0.35))
                            val c = Color.HSVToColor(floatArrayOf((zcrRatio * 300.0).toFloat(), 0.95f, 1f))
                            intArrayOf(Color.red(c), Color.green(c), Color.blue(c))
                        }
                        else -> {
                            huePos = (huePos + (2f + (smooth * 18f).toFloat())) % 360f
                            val c = Color.HSVToColor(floatArrayOf(huePos, 0.96f, 1f))
                            intArrayOf(Color.red(c), Color.green(c), Color.blue(c))
                        }
                    }

                    onColor(rgb[0], rgb[1], rgb[2], br, smooth)
                    Thread.sleep(45)
                }
            } catch (e: Exception) {
                if (isRunning) onError(e.message ?: "Ошибка светомузыки")
            } finally {
                isRunning = false
                try {
                    rec.stop()
                } catch (_: Exception) {
                }
                rec.release()
            }
        }
    }

    fun stop() {
        isRunning = false
        worker = null
    }
}
