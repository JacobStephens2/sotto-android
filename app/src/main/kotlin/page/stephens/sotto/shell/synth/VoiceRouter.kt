package page.stephens.sotto.shell.synth

import page.stephens.sotto.engine.narrate.EngineInfo
import page.stephens.sotto.engine.narrate.ManagedSynthesizer

/**
 * One synthesizer for every voice id: "ph_" ids go to Phonon, the rest to Kokoro. Each
 * engine loads on the first chunk that needs it and stays until [close]. Runs on the
 * coordinator's single lane, like the engines behind it.
 */
class VoiceRouter(
    private val openKokoro: () -> ManagedSynthesizer,
    private val openPhonon: () -> ManagedSynthesizer,
) : ManagedSynthesizer {
    private var kokoro: ManagedSynthesizer? = null
    private var phonon: ManagedSynthesizer? = null
    private var closed = false

    // Both engines speak at 24 kHz, so asking for the rate loads neither.
    override val sampleRate: Int get() = SAMPLE_RATE

    override fun prepare(voiceId: String): EngineInfo? = engineFor(voiceId).prepare(voiceId)

    override fun synthesize(text: String, voiceId: String): FloatArray =
        engineFor(voiceId).synthesize(text, voiceId)

    override fun close() {
        closed = true
        try {
            kokoro?.close()
        } finally {
            kokoro = null
            try {
                phonon?.close()
            } finally {
                phonon = null
            }
        }
    }

    private fun engineFor(voiceId: String): ManagedSynthesizer {
        check(!closed) { "The voices are closed" }
        return if (PhononVoices.isPhonon(voiceId)) {
            phonon ?: checked(openPhonon()).also { phonon = it }
        } else {
            kokoro ?: checked(openKokoro()).also { kokoro = it }
        }
    }

    private fun checked(engine: ManagedSynthesizer): ManagedSynthesizer {
        val rate = engine.sampleRate
        if (rate != SAMPLE_RATE) {
            engine.close()
            error("Expected $SAMPLE_RATE Hz from the voice engine, got $rate")
        }
        return engine
    }

    private companion object {
        const val SAMPLE_RATE = 24_000
    }
}
