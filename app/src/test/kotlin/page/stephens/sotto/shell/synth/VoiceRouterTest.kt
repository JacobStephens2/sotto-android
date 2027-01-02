package page.stephens.sotto.shell.synth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import page.stephens.sotto.engine.narrate.EngineInfo
import page.stephens.sotto.engine.narrate.ManagedSynthesizer

class VoiceRouterTest {
    private val events = mutableListOf<String>()

    private inner class FakeEngine(
        private val name: String,
        override val sampleRate: Int = 24_000,
        private val closeFailure: Exception? = null,
    ) : ManagedSynthesizer {
        init { events += "open $name" }
        override fun prepare(voiceId: String) = EngineInfo(name, 2, voiceId)
        override fun synthesize(text: String, voiceId: String): FloatArray {
            events += "$name $voiceId"
            return floatArrayOf(1f)
        }
        override fun close() {
            events += "close $name"
            closeFailure?.let { throw it }
        }
    }

    private fun router(
        kokoro: () -> ManagedSynthesizer = { FakeEngine("kokoro") },
        phonon: () -> ManagedSynthesizer = { FakeEngine("phonon") },
        fast: () -> ManagedSynthesizer = { FakeEngine("fast") },
    ) = VoiceRouter {
        when (it) {
            VoiceEngine.KOKORO -> kokoro()
            VoiceEngine.KOKORO_FAST -> fast()
            VoiceEngine.PHONON -> phonon()
        }
    }

    @Test
    fun `the two Kokoros are never loaded together, and Phonon stays`() {
        val router = router()
        router.synthesize("One.", "ph_hugh")
        router.synthesize("Two.", "af_heart")
        events.clear()
        router.synthesize("Three.", "kf_heart")
        router.synthesize("Four.", "af_heart")
        assertEquals(listOf("close kokoro", "open fast", "fast kf_heart",
            "close fast", "open kokoro", "kokoro af_heart"), events)
        events.clear()
        router.close()
        assertEquals(listOf("close phonon", "close kokoro"), events)
    }

    @Test
    fun `a faster Kokoro id names the same voice, and unknown ids are refused`() {
        assertEquals(SherpaSynthesizer.DEFAULT_SIDS("af_heart"), FastKokoro.sidOf("kf_heart"))
        assertThrows(IllegalArgumentException::class.java) { FastKokoro.sidOf("kf_nobody") }
    }

    @Test
    fun `each engine loads on its first voice and once`() {
        val router = router()
        assertEquals(24_000, router.sampleRate)
        assertEquals(emptyList<String>(), events)
        router.synthesize("One.", "af_heart")
        router.synthesize("Two.", "bm_george")
        assertEquals(listOf("open kokoro", "kokoro af_heart", "kokoro bm_george"), events)
        events.clear()
        router.synthesize("Three.", "ph_hugh")
        router.synthesize("Four.", "af_heart")
        router.synthesize("Five.", "ph_zoey")
        assertEquals(listOf("open phonon", "phonon ph_hugh", "kokoro af_heart", "phonon ph_zoey"), events)
    }

    @Test
    fun `preparing a voice loads and names only its own engine`() {
        val router = router()
        assertEquals(EngineInfo("phonon", 2, "ph_harper"), router.prepare("ph_harper"))
        assertEquals(EngineInfo("kokoro", 2, "lab_sid_0"), router.prepare("lab_sid_0"))
        assertEquals(listOf("open phonon", "open kokoro"), events)
    }

    @Test
    fun `close frees every loaded engine even when the first fails, and only those`() {
        val both = router(kokoro = { FakeEngine("kokoro", closeFailure = IllegalStateException("stuck")) })
        both.synthesize("One.", "af_heart")
        both.synthesize("Two.", "ph_hugh")
        events.clear()
        assertThrows(IllegalStateException::class.java) { both.close() }
        assertEquals(listOf("close kokoro", "close phonon"), events)
        events.clear()

        router().close()
        assertEquals(emptyList<String>(), events)
    }

    @Test
    fun `a closed router does not load again`() {
        val router = router()
        router.close()
        assertThrows(IllegalStateException::class.java) { router.synthesize("One.", "af_heart") }
        assertEquals(emptyList<String>(), events)
    }

    @Test
    fun `an engine at another rate is refused and freed`() {
        val router = router(phonon = { FakeEngine("phonon", sampleRate = 48_000) })
        val refusal = assertThrows(IllegalStateException::class.java) { router.synthesize("One.", "ph_hugh") }
        assertTrue(refusal.message!!.contains("48000"))
        assertEquals(listOf("open phonon", "close phonon"), events)
    }

    @Test
    fun `an engine that cannot load leaves the other usable`() {
        val router = router(phonon = { error("no fast voices here") })
        assertThrows(IllegalStateException::class.java) { router.synthesize("One.", "ph_hugh") }
        assertEquals(1, router.synthesize("Two.", "af_heart").size)
    }
}
