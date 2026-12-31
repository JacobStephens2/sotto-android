# Attributions

Sotto is GPL-3.0 (see LICENSE) and stands on:

- **Kokoro-82M** - the voice. Apache-2.0, trained on documented public-domain
  and permissively licensed audio. Weights packaged by the sherpa-onnx project
  (kokoro-multi-lang-v1_0, int8).
- **sherpa-onnx** (k2-fsa) - on-device inference runtime and Kotlin API.
  Apache-2.0.
- **espeak-ng** - grapheme-to-phoneme data and code, bundled inside
  sherpa-onnx. **GPL-3.0** - the reason Sotto itself is GPL-3.0: the combined
  work distributes espeak-ng, so copyleft applies to the whole, and we prefer
  saying so plainly to engineering around it.
- **ONNX Runtime** (Microsoft) - MIT.
- **AndroidX / Jetpack Compose / Media3** - Apache-2.0.
- **EB Garamond** (Octavio Pardo and the EB Garamond Project Authors) - the
  headline serif. SIL Open Font License 1.1 (`licenses/OFL-EBGaramond.txt`).
- **MedievalSharp** (Wojciech Kalinowski) - the medieval display face of the
  *Sotto* wordmark. SIL Open Font License 1.1 (`licenses/OFL-MedievalSharp.txt`).

The seven voice previews bundled in the app were synthesized with Kokoro-82M.

## Only in the fast-voices test build (`-Pphonon`, ADR-012, proposed)

Releases do not contain these.

- **Phonon 31M** (Gradium) - the fast voices. The model is published under
  Apache-2.0 (`licenses/Apache-2.0.txt`). Its makers do not document its training
  data. The build carries a copy rebuilt from the Core ML bundle of their v0.10.2
  release, with stand-in time embedders, and quantised to 8 bits (changed files, as
  Apache-2.0 section 4(b) asks us to say).
- **Phonon voices** Harper, Zoey, Lottie and Hugh (Gradium's voice catalog) - their
  licence is separate from the model's and is **still to be confirmed**.
- **xn-ptts** (Gradium) - the C library that runs Phonon, v0.10.2 with one change,
  `tools/phonon/ptts-ffi-inline-decode.patch`; the Kotlin binding follows its
  `PhononTTS.kt`. MIT OR Apache-2.0 (`licenses/MIT-xn-ptts.txt`,
  `licenses/Apache-2.0.txt`). It links other Rust crates under MIT, Apache-2.0, BSD,
  Zlib, Unicode-3.0 and similar permissive terms; their notices must be collected
  before any release carries it.
- **JNA** (Java Native Access) 5.17.0 - calls that library. LGPL-2.1-or-later OR
  Apache-2.0; used under Apache-2.0.

The four fast-voice previews were made with Phonon 31M.
