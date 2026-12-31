# ADR-012: A second on-device engine, Phonon 31M, may narrate beside Kokoro, chosen by voice

Status: proposed
Date: 2026-12-31

## Decision

A build made with `-Pphonon` carries Gradium's Phonon 31M (q8, CPU) beside
Kokoro-82M. One synthesizer routes by voice id: ids starting `ph_` go to Phonon,
all others to Kokoro. Each engine loads on first use, and both are freed when the
coordinator closes the synthesizer. The picker marks the four Phonon voices as
fast voices. Kokoro stays the default voice.

Phonon runs on **2 threads**. The seed of every chunk is derived from its text,
and the makers' C library carries one documented patch
(`tools/phonon/ptts-ffi-inline-decode.patch`) that decodes audio on the sampling
thread, so the same chunk gives the same samples (constitution rule 8).

Until this ADR is accepted, only the `fast-voices` test workflow builds it, as
separate apps (`page.stephens.sotto.fast` and `page.stephens.sotto.fast.fp32`).
Ordinary builds and releases carry Kokoro only. Two decisions are the owner's and
are not made here: whether Phonon ships at all, and whether it ever becomes the
default.

## Context

- **Kokoro has little headroom on the phone.** The sustained rate and battery use
  are in the Measurements table of `_state.md`. The owner's target is 4x sustained
  for 30 minutes at about 6% battery per hour of finished audio.
- **The case for Phonon rests on runner measurements so far.** On a GitHub arm64
  runner it needed about a quarter of Kokoro's processor time per second of audio.
  That chooses a candidate; it says nothing certain about a phone (rule 12). The
  Lab runs the same 30-minute test on either engine, and its log gives battery per
  hour of finished audio. Accepting this ADR needs those phone numbers.
- **Repeatability needed the patch, not just one thread.** As shipped, the library
  hands frames to a second thread that decodes however many have queued, and one
  call over several frames rounds differently from one call per frame. One thread
  only hides this when that thread happens to keep up. The makers' own switch for
  it (`SynthBuilder::inline_decode`) is not in their C interface.
  On an arm64 runner (2026-12-31, three chunks spoken twice, 95 s of audio, a guide
  only):

  | Threads | As shipped: chunks that repeated | Patched: chunks that repeated | Patched speed | Patched processor time per audio second |
  |---|---|---|---|---|
  | 1 | 1 of 3 | 3 of 3 | 4.7x | 0.21 s |
  | 2 | 0 to 2 of 3 | 3 of 3 | 8.3x | 0.24 s |
  | 4 | 0 of 3 | 3 of 3 | 14.1x | 0.28 s |

  Patched runs also matched across new processes. The unpatched library did 10.3x
  on 2 threads with four cores free, so the patch keeps about four fifths of its
  speed there, and all of it when two cores are all there is.
- **Two threads** cost about an eighth more processor time than one for about 1.8 times
  the speed. A phone runs slower than the runner and slows further as it warms, so
  one thread would leave little margin over the 4x target; four spend more battery
  on speed that is not needed.
- **Narration does not rely on samples being equal across thread counts.** On the
  arm64 runner 1 to 4 threads gave the same samples; on x86-64 they did not. So the
  count is a constant for narration. The library fixes it once per process, and if
  the Lab has started Phonon at another count, narration refuses until Sotto is
  reopened.

## What is not settled about provenance

- **Training data.** Gradium publishes Phonon 31M under Apache-2.0 but does not
  document what audio it was trained on; it says only that the model is distilled
  from a larger one of its own. About promises documented, public-domain and
  permissively licensed training audio for Kokoro. That promise cannot be made for
  Phonon, and it is the reason ADR-002 chose Kokoro. About says so in a build that
  carries the fast voices. Accepting this ADR means accepting that weaker claim and
  amending constitution rule 6 to match.
- **The voices' licence must be confirmed.** The voice files come from Gradium's
  separate catalog (`gradium/phonon-voices`, commit `48cc4f31`). The source README
  says voices have their own terms, and neither the bundle nor the release states
  them. No release may carry them until the terms are confirmed.
- **The test checkpoint is rebuilt, not the makers' file.** It comes from the Core
  ML bundle attached to the v0.10.2 GitHub release (which names
  `gradium/phonon-31m-en`, commit `92741c5b`). The bundle keeps only the folded
  output of the model's two time embedders, so stand-ins that return exactly that
  output take their place, and the weights are quantised here with the makers' tool.
  A shipped build must pin the makers' own checkpoint and be compared with this one
  by ear.

## Consequences (incl. what this rules out)

- The library is compiled for ARMv8.2 dot product and half-precision instructions
  and would crash without them. Sotto reads the processor's feature list, hides the
  fast voices when either is missing on any core, and refuses a `ph_` oration with a
  reason instead of loading the library.
- The checkpoint must be a real folder, so it is copied once per version from the
  APK into storage that Android does not back up: about 65 MB on top of the APK.
- New parts: Rust, cross-compiled in CI from a source pinned by commit
  (`tools/fetch-phonon.sh`), and JNA. The checkpoint is checked against a recorded
  digest. The library is not, because its bytes depend on the runner's NDK.
- `ptts-ffi` links over a hundred Rust crates statically, all under permissive licences.
  A release must ship their notices; the test build does not yet.
- Sample rates must match: both engines speak at 24 kHz, and the router refuses one
  that does not.
- Time estimates are calibrated per engine, and a fast voice shows no estimate until
  one of its orations has finished on the phone.
- No permission and no network use is added; the manifest guards are unchanged.
- Rules out: choosing the engine automatically (when the phone is slow or hot, say),
  because a voice must not change under the listener; and resuming a Kokoro oration
  with Phonon.
