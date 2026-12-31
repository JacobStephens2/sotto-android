package page.stephens.sotto.shell.synth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PhononVoicesTest {
    private val pixel = "processor\t: 0\nFeatures\t: fp asimd aes crc32 atomics fphp asimdhp cpuid asimdrdm lrcpc dcpop asimddp\n"
    private val older = "processor\t: 0\nFeatures\t: fp asimd evtstrm aes pmull sha1 sha2 crc32 cpuid\n"

    @Test
    fun `every fast voice has the prefix, a label that says so, and a preview`() {
        assertEquals(4, PhononVoices.all.map { it.id }.toSet().size)
        PhononVoices.all.forEach {
            assertTrue(it.id, PhononVoices.isPhonon(it.id))
            assertTrue(it.label, "fast voice" in it.label)
            assertEquals(it.checkpointName, PhononVoices.named(it.id).checkpointName)
            assertTrue(it.id, File("src/phonon/assets/previews/${it.id}.mp3").length() > 10_000)
        }
        assertFalse(PhononVoices.isPhonon("af_heart"))
        assertThrows(IllegalArgumentException::class.java) { PhononVoices.named("ph_nobody") }
    }

    @Test
    fun `the arm64 library needs dot products and half precision on every core`() {
        assertTrue(PhononVoices.processorRunsPhonon("aarch64", pixel + pixel))
        assertFalse(PhononVoices.processorRunsPhonon("aarch64", older))
        assertFalse(PhononVoices.processorRunsPhonon("aarch64", pixel + older))
        assertFalse(PhononVoices.processorRunsPhonon("aarch64", pixel.replace(" asimddp", "")))
        assertFalse(PhononVoices.processorRunsPhonon("aarch64", pixel.replace(" asimdhp", "")))
        assertFalse("an unreadable list counts as missing", PhononVoices.processorRunsPhonon("aarch64", ""))
        assertTrue(PhononVoices.processorRunsPhonon("x86_64", ""))
        assertFalse(PhononVoices.processorRunsPhonon("armv7l", pixel))
    }

    @Test
    fun `the seed depends on the chunk alone`() {
        // Published FNV-1a 64 values, so a change of formula cannot pass unseen.
        assertEquals(0xcbf29ce484222325uL.toLong(), PhononVoices.seedFor(""))
        assertEquals(0xaf63dc4c8601ec8cuL.toLong(), PhononVoices.seedFor("a"))
        assertEquals(0x85944171f73967e8uL.toLong(), PhononVoices.seedFor("foobar"))
        assertNotEquals(PhononVoices.seedFor("One chunk."), PhononVoices.seedFor("Another chunk."))
    }
}
