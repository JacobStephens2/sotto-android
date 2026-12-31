package page.stephens.sotto.shell.synth

// The app's own binding against the real library and checkpoint, built for the test
// machine by `tools/fetch-phonon.sh --host`; skipped where that has not run. The phone
// build of the same source is covered by PhononPipelineTest on a device.

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.File

class PhononLibraryTest {
    private val built = File("../third_party/phonon").canonicalFile
    private var library: PhononLibrary? = null

    @Before
    fun open() {
        assumeTrue("fetch-phonon.sh --host has not run", File(built, "host-x86_64/libptts_ffi.so").isFile)
        library = PhononLibrary(File(built, "checkpoint"))
    }

    @After
    fun close() { library?.close() }

    private fun speak(text: String, voice: PhononVoices.Voice = PhononVoices.all.first()) =
        library!!.speak(text, voice.checkpointName, PhononVoices.seedFor(text))

    @Test
    fun `the same chunk gives the same samples, whatever was spoken in between`() {
        val chunk = "The quick brown fox jumps over the lazy dog. A measured number beats an estimated one."
        val first = speak(chunk)
        assertTrue("${first.size / 24_000.0} s for 16 words", first.size / 24_000.0 in 3.0..12.0)
        assertTrue(first.all { it.isFinite() } && first.any { it > 0.05f || it < -0.05f })
        speak("Something else entirely.", PhononVoices.all.last())
        repeat(3) { assertArrayEquals(first, speak(chunk), 0f) }
    }

    @Test
    fun `every offered voice is in the checkpoint and sounds different`() {
        val takes = PhononVoices.all.map { speak("A short test.", it) }
        takes.forEach { assertTrue(it.isNotEmpty()) }
        takes.zipWithNext { a, b -> assertFalse(a.contentEquals(b)) }
    }

    @Test
    fun `failures carry the library's own reason`() {
        val voice = assertThrows(IllegalStateException::class.java) { library!!.speak("Hello.", "Nobody", 1) }
        assertTrue(voice.message, "Nobody" in voice.message!!)
        val folder = assertThrows(IllegalStateException::class.java) { PhononLibrary(File(built, "missing")) }
        assertTrue(folder.message, "config.json" in folder.message!!)
    }
}
