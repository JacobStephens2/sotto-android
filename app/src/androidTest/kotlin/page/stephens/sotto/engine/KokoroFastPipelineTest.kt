package page.stephens.sotto.engine

// The faster Kokoro through the app's own sherpa-onnx and onnxruntime, beside
// RealPipelineTest: it loads, speaks for a sane time, and repeats exactly in one process,
// after other chunks, and after a reload (constitution rule 8).
// Skipped in a build without -Pphonon.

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
import page.stephens.sotto.shell.synth.FastKokoro
import page.stephens.sotto.shell.synth.SherpaSynthesizer

@RunWith(AndroidJUnit4::class)
class KokoroFastPipelineTest {

    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext

    private fun open() = SherpaSynthesizer(ctx, sidOf = FastKokoro::sidOf, modelAsset = FastKokoro.MODEL_ASSET)

    @Test
    fun theSameChunkTwiceIsTheSameSamplesAndTheSameAudio() {
        assumeTrue(BuildConfig.PHONON)
        val text = "The quick brown fox jumps over the lazy dog. " +
            "A measured number beats an estimated one."
        val first = open().use { synth ->
            assertEquals(24_000, synth.sampleRate)
            assertEquals("Kokoro-82M fast", synth.prepare("kf_heart").name)
            val pcm = synth.synthesize(text, "kf_heart")
            val secs = pcm.size.toDouble() / synth.sampleRate
            assertTrue("duration $secs s sane for ~16 words", secs in 3.0..12.0)
            assertTrue("it speaks", pcm.maxOf { kotlin.math.abs(it) } in 0.05f..1.5f)
            synth.synthesize("Something else entirely.", "kf_heart")
            assertArrayEquals(pcm, synth.synthesize(text, "kf_heart"), 0f)
            pcm
        }
        // A resume after a restart starts from a newly loaded model.
        open().use { synth ->
            val again = synth.synthesize(text, "kf_heart")
            assertArrayEquals(first, again, 0f)
            val aac = AdtsAacEncoder(synth.sampleRate)
            assertArrayEquals(aac.encode(first), aac.encode(again))
        }
    }
}
