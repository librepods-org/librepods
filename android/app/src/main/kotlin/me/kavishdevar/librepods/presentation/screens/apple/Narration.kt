package me.kavishdevar.librepods.presentation.screens.apple

import android.content.Context
import android.media.AudioFormat
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import me.kavishdevar.librepods.R
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

// Synthesize once with an installed offline voice. Both passes use the same PCM.
internal suspend fun narration(context: Context): ShortArray = withTimeout(15000) {
    val init = CompletableDeferred<Int>()
    val engine = TextToSpeech(context.applicationContext) { init.complete(it) }
    val output = File.createTempFile("voice", ".wav", context.cacheDir)
    try {
        check(init.await() == TextToSpeech.SUCCESS)
        val locale = context.resources.configuration.locales[0]
        val language = if (locale.language == "it") "it" else "en"
        val voice = engine.voices.filter { it.locale.language == language && !it.isNetworkConnectionRequired &&
            TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features }
            .maxByOrNull { it.quality + if (it.locale == locale) 1000 else 0 }
        check(voice != null && engine.setVoice(voice) == TextToSpeech.SUCCESS)
        val done = CompletableDeferred<Boolean>()
        val pcm = ByteArrayOutputStream()
        var rate = 0
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) {}
            override fun onBeginSynthesis(id: String, hz: Int, format: Int, channels: Int) {
                if (channels == 1 && format == AudioFormat.ENCODING_PCM_16BIT && hz in 8000..48000) rate = hz
            }
            override fun onAudioAvailable(id: String, audio: ByteArray) {
                if (pcm.size() + audio.size <= 1440000) pcm.write(audio) else done.complete(false)
            }
            override fun onDone(id: String) { done.complete(true) }
            @Deprecated("Required by Android")
            override fun onError(id: String) { done.complete(false) }
        })
        check(engine.synthesizeToFile(context.getString(R.string.voice_sample), Bundle(), output, "voice") == TextToSpeech.SUCCESS)
        check(done.await() && rate > 0 && pcm.size() in (rate * 2)..(rate * 28))
        val data = ByteBuffer.wrap(pcm.toByteArray()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val samples = ShortArray(data.remaining())
        data.get(samples)
        normalizeVoice(samples, rate)
    } finally {
        engine.stop()
        engine.shutdown()
        output.delete()
    }
}
