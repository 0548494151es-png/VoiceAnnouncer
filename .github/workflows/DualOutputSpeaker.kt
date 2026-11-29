package com.voiceannouncer

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * מקריא טקסט פעם אחת לקובץ, ואז מנגן אותו במקביל בשני יעדים:
 * רמקול הטלפון + התקן הבלוטוס (A2DP), עם חזרות.
 *
 * שימוש:
 *   val speaker = DualOutputSpeaker(context, tts) { msg -> log(msg) }
 *   speaker.speak(
 *       text = "פוקס דניאל",
 *       repeats = 4,
 *       gapMs = 600,
 *       toBluetooth = true,   // false כשהטלפון על שקט/רטט? ראה הערה למטה
 *       toSpeaker = true,     // false כשהטלפון על שקט/רטט
 *       onFinished = { ... }
 *   )
 *
 * את ההחלטה מי מהיעדים פעיל (שקט/רטט/רגיל) משאירים ללוגיקה הקיימת שלך,
 * ומעבירים אליה כאן toBluetooth / toSpeaker.
 */
class DualOutputSpeaker(
    private val context: Context,
    private val tts: TextToSpeech,
    private val log: (String) -> Unit = {}
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val main = Handler(Looper.getMainLooper())

    /** השהיה קטנה לרמקול כדי לקרב אותו להשהיית הבלוטוס ולמנוע הד. כוונן לפי הצורך (0-300). */
    var speakerDelayMs: Long = 120

    @Volatile private var activePlayers: List<MediaPlayer> = emptyList()
    @Volatile private var cancelled = false

    fun speak(
        text: String,
        repeats: Int,
        gapMs: Long = 600,
        toBluetooth: Boolean = true,
        toSpeaker: Boolean = true,
        speechRate: Float = 1.0f,
        onFinished: () -> Unit = {}
    ) {
        cancel()
        cancelled = false

        val btDevice = if (toBluetooth) findDevice(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) else null
        val spkDevice = if (toSpeaker) findDevice(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) else null

        log("הקראה כפולה: בלוטוס=${btDevice != null} רמקול=${spkDevice != null}")

        if (btDevice == null && spkDevice == null) {
            // אין יעד: אם ביקשו בלוטוס ואין A2DP והרמקול לא מותר, פשוט לא מקריאים (שקט)
            log("אין יעד פעיל להקראה")
            onFinished()
            return
        }

        val file = File(context.cacheDir, "announce_${System.nanoTime()}.wav")
        val uttId = "dual_${System.nanoTime()}"
        val done = AtomicBoolean(false)

        tts.setSpeechRate(speechRate)

        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}

            override fun onDone(utteranceId: String?) {
                if (utteranceId != uttId || !done.compareAndSet(false, true)) return
                main.post { playRepeats(file, btDevice, spkDevice, repeats, gapMs, onFinished) }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                fail(utteranceId, -1)
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                fail(utteranceId, errorCode)
            }

            private fun fail(utteranceId: String?, code: Int) {
                if (utteranceId != uttId || !done.compareAndSet(false, true)) return
                log("סינתזה נכשלה, קוד TTS=$code")
                file.delete()
                main.post { onFinished() }
            }
        })

        val result = tts.synthesizeToFile(text, Bundle(), file, uttId)
        if (result != TextToSpeech.SUCCESS) {
            done.set(true)
            log("synthesizeToFile נדחה, קוד=$result")
            main.post { onFinished() }
            return
        }

        // רשת ביטחון: אם הסינתזה נתקעת, לא נשארים תקועים
        main.postDelayed({
            if (done.compareAndSet(false, true)) {
                log("timeout בסינתזה (6 שניות)")
                tts.stop()
                file.delete()
                onFinished()
            }
        }, 6000)
    }

    fun cancel() {
        cancelled = true
        main.removeCallbacksAndMessages(null)
        releaseAll()
    }

    // ---------------------------------------------------------------

    private fun playRepeats(
        file: File,
        bt: AudioDeviceInfo?,
        spk: AudioDeviceInfo?,
        repeats: Int,
        gapMs: Long,
        onFinished: () -> Unit
    ) {
        var remaining = repeats.coerceAtLeast(1)

        fun finish() {
            releaseAll()
            file.delete()
            onFinished()
        }

        fun playOnce() {
            if (cancelled) { finish(); return }
            val targets = listOfNotNull(
                bt?.let { it to 0L },
                spk?.let { it to if (bt != null) speakerDelayMs else 0L }
            )
            val pending = AtomicInteger(targets.size)
            val players = mutableListOf<MediaPlayer>()

            val onOneDone = {
                if (pending.decrementAndGet() == 0) {
                    releaseAll()
                    remaining--
                    if (remaining > 0 && !cancelled) main.postDelayed({ playOnce() }, gapMs)
                    else finish()
                }
            }

            for ((device, delay) in targets) {
                val player = createPlayer(file, device, onOneDone)
                if (player == null) {
                    onOneDone()
                } else {
                    players.add(player)
                    main.postDelayed({
                        try { player.start() } catch (e: Exception) {
                            log("start נכשל: ${e.message}")
                            onOneDone()
                        }
                    }, delay)
                }
            }
            activePlayers = players
        }

        playOnce()
    }

    private fun createPlayer(file: File, device: AudioDeviceInfo, onDone: () -> Unit): MediaPlayer? {
        return try {
            val mp = MediaPlayer()
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            mp.setDataSource(file.absolutePath)
            val ok = mp.setPreferredDevice(device)
            log("יעד ${typeName(device.type)}: setPreferredDevice=$ok")
            mp.setVolume(1f, 1f)
            mp.setOnCompletionListener { onDone() }
            mp.setOnErrorListener { _, what, extra ->
                log("MediaPlayer שגיאה what=$what extra=$extra")
                onDone()
                true
            }
            mp.prepare()
            mp
        } catch (e: Exception) {
            log("יצירת נגן נכשלה: ${e.message}")
            null
        }
    }

    private fun findDevice(type: Int): AudioDeviceInfo? =
        audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.type == type }

    private fun releaseAll() {
        activePlayers.forEach {
            try { it.stop() } catch (_: Exception) {}
            try { it.release() } catch (_: Exception) {}
        }
        activePlayers = emptyList()
    }

    private fun typeName(type: Int) = when (type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "בלוטוס"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "רמקול"
        else -> "type=$type"
    }
}
