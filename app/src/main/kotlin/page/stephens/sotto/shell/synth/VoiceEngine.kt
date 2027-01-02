package page.stephens.sotto.shell.synth

import page.stephens.sotto.BuildConfig

/** What speaks a voice id. The id alone decides, so an oration always resumes on its own engine. */
enum class VoiceEngine(val label: String, val threads: Int) {
    KOKORO("Kokoro today", 4),
    KOKORO_FAST("Kokoro fast", 4),
    PHONON("Phonon", PhononSynthesizer.THREADS);

    companion object {
        fun of(voiceId: String): VoiceEngine = when {
            PhononVoices.isPhonon(voiceId) -> PHONON
            FastKokoro.isFast(voiceId) -> KOKORO_FAST
            else -> KOKORO
        }

        /** The engines this build carries and this phone can run. */
        val offered: List<VoiceEngine> by lazy {
            listOfNotNull(KOKORO, KOKORO_FAST.takeIf { BuildConfig.PHONON }, PHONON.takeIf { PhononVoices.offered.isNotEmpty() })
        }
    }
}

/**
 * Full-precision Kokoro with its arithmetic rearranged to run faster, and its random noise
 * replaced by a stored table, so a chunk repeats exactly (tools/kokoro-fast/rewrite.py).
 * The same voices from the same training audio. Only builds made with -Pphonon carry it.
 */
internal object FastKokoro {
    private const val PREFIX = "kf_"
    const val MODEL_ASSET = "kokoro-fast/model.onnx"

    /** Ids offered in the picker, with their labels: one voice until a phone has measured it. */
    val offered: List<Pair<String, String>> =
        if (BuildConfig.PHONON) listOf("kf_heart" to "Heart · US female, faster Kokoro") else emptyList()

    fun isFast(voiceId: String) = voiceId.startsWith(PREFIX)

    fun sidOf(voiceId: String): Int {
        require(voiceId == "kf_heart") { "Unknown faster Kokoro voice: $voiceId" }
        return SherpaSynthesizer.DEFAULT_SIDS("af_heart")
    }
}
