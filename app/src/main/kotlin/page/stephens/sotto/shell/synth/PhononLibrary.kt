package page.stephens.sotto.shell.synth

// The C interface of Gradium's Phonon (ptts-ffi/include/ptts.h, v0.10.2) through JNA,
// after the makers' android/PhononTTS.kt (MIT OR Apache-2.0). No Android types, so the
// JVM test drives the same binding against a library built for the test machine.

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.Structure
import java.io.File

/** One loaded checkpoint. Every call blocks; use it from one thread at a time. */
internal class PhononLibrary(checkpoint: File) : AutoCloseable {
    private var handle: Pointer? =
        lib.ptts_new(checkpoint.path, UNIT_CPU, "en") ?: throw IllegalStateException(message(null))
    private var voice: String? = null

    fun speak(text: String, checkpointVoice: String, seed: Long): FloatArray {
        val open = checkNotNull(handle) { "Phonon is closed" }
        if (voice != checkpointVoice) {
            check(lib.ptts_set_voice(open, checkpointVoice) != NO) { message(open) }
            voice = checkpointVoice
        }
        lib.ptts_set_seed(open, seed)
        val frames = ArrayList<FloatArray>()
        var thrown: Throwable? = null
        // A throw must not cross the C frames: keep it, stop, and rethrow it here.
        val onFrame = Lib.FrameFn { pcm, n, _ ->
            try {
                frames.add(pcm.getFloatArray(0, n.toInt()))
                YES
            } catch (t: Throwable) {
                thrown = t
                NO
            }
        }
        val spoken = lib.ptts_speak(open, text, onFrame, null, Result())
        thrown?.let { throw it }
        check(spoken != NO) { message(open) }
        val samples = FloatArray(frames.sumOf { it.size })
        var at = 0
        for (frame in frames) {
            frame.copyInto(samples, at)
            at += frame.size
        }
        return samples
    }

    override fun close() {
        handle?.let { lib.ptts_free(it) }
        handle = null
    }

    private fun message(on: Pointer?) = "Phonon: " + (lib.ptts_last_error(on) ?: "unknown error")

    /** `PttsResult`; `size_t` is a Long on the two 64-bit ABIs Sotto builds. */
    @Structure.FieldOrder("frames", "samples", "ttfaMs", "totalMs")
    internal class Result : Structure() {
        @JvmField var frames: Int = 0
        @JvmField var samples: Long = 0
        @JvmField var ttfaMs: Double = 0.0
        @JvmField var totalMs: Double = 0.0
    }

    /**
     * ptts.h. A C `bool` is one byte: a JNA `Boolean` is four, and writes `true` as -1, which
     * is not a valid Rust bool, so both directions use `Byte` here.
     */
    @Suppress("FunctionName")
    internal interface Lib : Library {
        fun ptts_new(dir: String, unit: Int, lang: String): Pointer?
        fun ptts_speak(h: Pointer, text: String, cb: FrameFn, user: Pointer?, out: Result): Byte
        fun ptts_set_voice(h: Pointer, name: String): Byte
        fun ptts_set_seed(h: Pointer, seed: Long)
        fun ptts_last_error(h: Pointer?): String?
        fun ptts_free(h: Pointer)

        fun interface FrameFn : Callback {
            fun invoke(pcm: Pointer, n: Long, user: Pointer?): Byte
        }
    }

    private companion object {
        const val UNIT_CPU = 0
        const val NO: Byte = 0
        const val YES: Byte = 1
        val lib: Lib = Native.load("ptts_ffi", Lib::class.java,
            mapOf(Library.OPTION_STRING_ENCODING to "UTF-8"))
    }
}
