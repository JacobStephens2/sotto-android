package page.stephens.sotto.shell.synth

// The fast engine: Phonon 31M (q8) on the CPU, for voice ids that start with "ph_"
// (ADR-012, proposed). Only builds made with -Pphonon carry its library and checkpoint.

import android.content.Context
import android.system.Os
import page.stephens.sotto.engine.narrate.EngineInfo
import page.stephens.sotto.engine.narrate.ManagedSynthesizer
import java.io.File
import java.io.FileOutputStream

class PhononSynthesizer(context: Context, private val threads: Int = THREADS) : ManagedSynthesizer {
    private val phonon: PhononLibrary

    init {
        check(PhononVoices.runsHere) { "This phone's processor cannot run the fast voices" }
        val checkpoint = materialize(context)
        fixThreads(threads)
        phonon = PhononLibrary(checkpoint)
    }

    override val sampleRate: Int get() = SAMPLE_RATE

    override fun prepare(voiceId: String) = EngineInfo("Phonon 31M q8", threads, voiceId)

    override fun synthesize(text: String, voiceId: String): FloatArray {
        val voice = PhononVoices.named(voiceId)
        // Phonon refuses a chunk with nothing to say, which would fail the whole oration.
        if (text.none(Char::isLetterOrDigit)) return FloatArray(SAMPLE_RATE / 4)
        return phonon.speak(text, voice.checkpointName, PhononVoices.seedFor(text))
    }

    override fun close() = phonon.close()

    /** The library reads files, not assets: copy the checkpoint out once per version of it. */
    private fun materialize(context: Context): File {
        val version = context.assets.open("$ASSETS/VERSION").bufferedReader().use { it.readText().trim() }
        // Not backed up: 64 MB the APK can always put back.
        val root = File(context.noBackupFilesDir, ASSETS)
        val out = File(root, version)
        if (out.isDirectory) return out
        root.deleteRecursively()
        val partial = File(root, "partial")
        fun copy(asset: String, to: File) {
            val children = context.assets.list(asset).orEmpty()
            if (children.isEmpty()) {
                context.assets.open(asset).use { from ->
                    FileOutputStream(to).use { from.copyTo(it); it.fd.sync() }
                }
            } else {
                to.mkdirs()
                children.forEach { copy("$asset/$it", File(to, it)) }
            }
        }
        copy(ASSETS, partial)
        check(partial.renameTo(out)) { "Could not store the fast voices" }
        return out
    }

    companion object {
        /** Ordinary narration's thread count: a constant, as another count can give a chunk other samples. */
        const val THREADS = 2
        const val SAMPLE_RATE = 24_000
        private const val ASSETS = "phonon"

        /** The library fixes its thread count at the first load in a process. */
        @Volatile var fixedThreads: Int? = null
            private set

        // Refuses rather than runs on: an oration must not resume at whatever count the Lab
        // happened to start with, because its samples could differ (ADR-012).
        @Synchronized
        private fun fixThreads(threads: Int) {
            val fixed = fixedThreads
            if (fixed == null) {
                Os.setenv("RAYON_NUM_THREADS", threads.toString(), true)
                fixedThreads = threads
            } else {
                check(fixed == threads) {
                    "The fast voices already started with $fixed threads. Close Sotto fully and open it again to use $threads."
                }
            }
        }
    }
}
