package page.stephens.sotto.shell.synth

import page.stephens.sotto.engine.narrate.EngineInfo
import page.stephens.sotto.engine.narrate.ManagedSynthesizer

/**
 * One synthesizer for every voice id: [VoiceEngine.of] picks the engine. Each engine loads
 * on the first chunk that needs it and stays until [close], except that the two Kokoros
 * never share memory: opening one frees the other. Runs on the coordinator's single lane,
 * like the engines behind it.
 */
class VoiceRouter(private val open: (VoiceEngine) -> ManagedSynthesizer) : ManagedSynthesizer {
    private val loaded = linkedMapOf<VoiceEngine, ManagedSynthesizer>()
    private var closed = false

    // Every engine speaks at 24 kHz, so asking for the rate loads none.
    override val sampleRate: Int get() = SAMPLE_RATE

    override fun prepare(voiceId: String): EngineInfo? = engineFor(voiceId).prepare(voiceId)

    override fun synthesize(text: String, voiceId: String): FloatArray =
        engineFor(voiceId).synthesize(text, voiceId)

    override fun close() {
        closed = true
        val engines = loaded.values.toList()
        loaded.clear()
        var failure: Throwable? = null
        engines.forEach { engine ->
            try {
                engine.close()
            } catch (e: Throwable) {
                failure?.addSuppressed(e) ?: run { failure = e }
            }
        }
        failure?.let { throw it }
    }

    private fun engineFor(voiceId: String): ManagedSynthesizer {
        check(!closed) { "The voices are closed" }
        val kind = VoiceEngine.of(voiceId)
        loaded[kind]?.let { return it }
        when (kind) {
            VoiceEngine.KOKORO -> loaded.remove(VoiceEngine.KOKORO_FAST)?.close()
            VoiceEngine.KOKORO_FAST -> loaded.remove(VoiceEngine.KOKORO)?.close()
            VoiceEngine.PHONON -> Unit
        }
        return checked(open(kind)).also { loaded[kind] = it }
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
