// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.onnx.*

/** Owns one voice's native model. Callback samples stay inside the engine process. */
class LocalSynthesizer private constructor(context: Context,private val voice: LocalVoice) : AutoCloseable {
    private val tts: OfflineTts
    val sampleRate: Int
    init {
        val base=ModelResources.root(context)
        if(!ModelResources.ttsReady(base)) throw AudioFailure("MODEL_MISSING","Install local reading resources first")
        val started=SystemClock.elapsedRealtime()
        tts=if(voice.bilingual)matcha(context,"$base/tts") else kokoro("$base/tts")
        sampleRate=tts.sampleRate()
        Log.i("TakuAudio","loaded ${voice.id} in ${SystemClock.elapsedRealtime()-started} ms")
    }
    fun generate(text: String,speed: Float,callback: (FloatArray)->Int) {
        // Matcha leaves syllables out when it is asked to hurry, see [stretch].
        if(!voice.bilingual || speed<=1f)tts.generateWithCallback(text,voice.speaker,speed,SpeechOutputCallback(callback))
        else tts.generateWithCallback(text,voice.speaker,1f,SpeechOutputCallback{callback(stretch(it,sampleRate,speed))})
    }
    override fun close(){if(voice.bilingual)slot.put(this) else tts.release()}

    private fun kokoro(path: String)=OfflineTts(config=OfflineTtsConfig(model=OfflineTtsModelConfig(kokoro=OfflineTtsKokoroModelConfig(
        model="$path/model.onnx",voices="$path/voices.bin",tokens="$path/tokens.txt",dataDir="$path/espeak-ng-data",
        lexicon="$path/lexicon-us-en.txt,$path/lexicon-zh.txt",dictDir="$path/dict"),numThreads=2),
        ruleFsts="$path/date-zh.fst,$path/number-zh.fst,$path/phone-zh.fst",maxNumSentences=1))

    /** Read from this APK, so an engine update brings the voice along. espeak needs real files and shares Kokoro's. */
    private fun matcha(context: Context,shared: String)=OfflineTts(context.assets,OfflineTtsConfig(model=OfflineTtsModelConfig(matcha=OfflineTtsMatchaModelConfig(
        acousticModel="matcha/model-steps-3.onnx",vocoder="matcha/vocos-16khz-univ.onnx",lexicon="matcha/lexicon.txt",
        tokens="matcha/tokens.txt",dataDir="$shared/espeak-ng-data"),numThreads=2),
        ruleFsts="matcha/phone-zh.fst,matcha/date-zh.fst,matcha/number-zh.fst",maxNumSentences=1))

    companion object {
        /** Conversations speak in bursts, and loading takes longer than synthesis. Kokoro is too large to hold. */
        private const val IDLE_MS=60_000L
        private val main=Handler(Looper.getMainLooper())
        private val expire: Runnable=Runnable{slot.expire()}
        private val slot: ModelSlot<LocalSynthesizer> =ModelSlot({it.tts.release()},
            {main.removeCallbacks(expire);main.postDelayed(expire,IDLE_MS)},{main.removeCallbacks(expire)})

        fun open(context: Context,voice: LocalVoice): LocalSynthesizer=
            if(voice.bilingual)slot.take{LocalSynthesizer(context,voice)} else LocalSynthesizer(context,voice)
        /** While held, the bilingual voice stays loaded between replies. */
        fun hold(on: Boolean)=slot.hold(on)
        /** Loads a held voice before its first reply. Takes seconds, so never on the main thread. */
        fun prepare(context: Context,voice: LocalVoice)=slot.fill{LocalSynthesizer(context,voice)}
    }
}
/** JNI needs invoke(float[]): Integer; an indy lambda does not expose that method. */
internal class SpeechOutputCallback(private val action: (FloatArray)->Int) : (FloatArray)->Int {
    override fun invoke(samples: FloatArray): Int=action(samples)
}
