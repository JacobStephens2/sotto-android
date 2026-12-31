package page.stephens.sotto.engine

// Real-components smoke for the fast voices, beside RealPipelineTest: Phonon through
// the app's own wrapper plus hardware AAC/ADTS. Resume rests on the first assertion:
// the same chunk, narrated again, is the same samples (constitution rule 8).
// Skipped in a build without -Pphonon and on a processor that cannot run it.

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import page.stephens.sotto.BuildConfig
import page.stephens.sotto.shell.synth.AdtsAacEncoder
import page.stephens.sotto.shell.synth.PhononSynthesizer
import page.stephens.sotto.shell.synth.PhononVoices

@RunWith(AndroidJUnit4::class)
class PhononPipelineTest {

    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun theSameChunkTwiceIsTheSameSamplesAndTheSameAudio() {
        assumeTrue(BuildConfig.PHONON && PhononVoices.runsHere)
        val text = "The quick brown fox jumps over the lazy dog. " +
            "A measured number beats an estimated one."
        val (first, encoded) = PhononSynthesizer(ctx).use { synth ->
            assertEquals(24_000, synth.sampleRate)
            val pcm = synth.synthesize(text, "ph_harper")
            val secs = pcm.size.toDouble() / synth.sampleRate
            assertTrue("duration $secs s sane for ~16 words", secs in 3.0..12.0)
            synth.synthesize("Something else entirely.", "ph_hugh")
            repeat(3) { assertArrayEquals(pcm, synth.synthesize(text, "ph_harper"), 0f) }
            assertTrue("a chunk with nothing to say is a pause", synth.synthesize("* * *", "ph_harper").all { it == 0f })
            pcm to AdtsAacEncoder(synth.sampleRate).encode(pcm)
        }
        // A resume after a restart starts from a newly loaded model.
        PhononSynthesizer(ctx).use { synth ->
            val again = synth.synthesize(text, "ph_harper")
            assertArrayEquals(first, again, 0f)
            assertArrayEquals(encoded, AdtsAacEncoder(synth.sampleRate).encode(again))
        }
    }
}
