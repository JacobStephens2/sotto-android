package page.stephens.sotto.shell.synth

import page.stephens.sotto.BuildConfig
import java.io.File

// The fast voices (ADR-012, proposed): their ids, their names in the checkpoint,
// and whether this build and this phone can speak them.
internal object PhononVoices {
    const val PREFIX = "ph_"

    data class Voice(val id: String, val checkpointName: String, val label: String)

    val all = listOf(
        Voice("ph_harper", "Harper", "Harper · fast voice, female"),
        Voice("ph_zoey", "Zoey", "Zoey · fast voice, female"),
        Voice("ph_lottie", "Lottie", "Lottie · fast voice, female"),
        Voice("ph_hugh", "Hugh", "Hugh · fast voice, male"),
    )

    /** The voices to offer: none unless this build carries Phonon and this processor runs it. */
    val offered: List<Voice> by lazy {
        if (BuildConfig.PHONON && runsHere) all else emptyList()
    }

    val runsHere: Boolean by lazy {
        val cpuinfo = runCatching { File("/proc/cpuinfo").readText() }.getOrDefault("")
        processorRunsPhonon(System.getProperty("os.arch").orEmpty(), cpuinfo)
    }

    fun isPhonon(voiceId: String) = voiceId.startsWith(PREFIX)

    fun named(voiceId: String): Voice =
        all.firstOrNull { it.id == voiceId } ?: throw IllegalArgumentException("Unknown fast voice: $voiceId")

    /**
     * The arm64 library is compiled for ARMv8.2 dot products and half-precision floats and
     * dies on an illegal instruction without them, so every core has to list both. Anything
     * unreadable counts as missing. The x86_64 library (debug builds, emulators) is baseline.
     */
    fun processorRunsPhonon(arch: String, cpuinfo: String): Boolean = when (arch) {
        "aarch64", "arm64" -> {
            val cores = cpuinfo.lineSequence().filter { it.startsWith("Features") }
                .map { it.substringAfter(':').trim().split(Regex("\\s+")).toSet() }.toList()
            cores.isNotEmpty() && cores.all { it.containsAll(listOf("asimddp", "fphp", "asimdhp")) }
        }
        "x86_64", "amd64" -> true
        else -> false
    }

    /**
     * Phonon draws random numbers, so the seed comes from the chunk itself: the same chunk
     * gives the same samples on a resume (constitution rule 8). FNV-1a, 64 bits, UTF-8.
     */
    fun seedFor(text: String): Long =
        text.toByteArray(Charsets.UTF_8).fold(-0x340d631b7bdddcdbL) { hash, byte ->
            (hash xor (byte.toLong() and 0xff)) * 0x100000001b3L
        }
}
