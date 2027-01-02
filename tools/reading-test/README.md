# Reading test

Does a voice read long documents without wrong, skipped or repeated words, and without drifting? Two speech
recognisers transcribe the audio; a word counts as wrong only if both miss it (`agreed`).

```
python3 score.py NAME --cmd 'COMMAND {text} {wav}'   # voice each passage, then score
python3 score.py NAME                                # score wav/NAME/<id>.wav made earlier
python3 score.py --help                              # what each number means
python3 t_norm.py                                    # checks of the word comparison itself
python3 plant.py                                     # plants known faults in a clean reading, for score.py to find
```

Needs numpy, soundfile, sherpa-onnx 1.13.2 and ffmpeg. Put these in `models/` (or set `ASR_MODELS`), from the
k2-fsa/sherpa-onnx releases `asr-models` and `tts-models`:
`sherpa-onnx-nemo-parakeet-tdt-0.6b-v2-int8`, `sherpa-onnx-moonshine-base-en-quantized-2026-02-27`,
`sherpa-onnx-whisper-small.en` (only for `hand.py`), and `kokoro-multi-lang-v1_0` (its word list; or set
`KOKORO_LEXICON`). `prep.py` also needs `SOTTO_WEB`, a checkout of the Sotto web app.

## Results on the four open passages (6,083 words, `results/`)

| Voice | Words wrong in both recognisers |
|---|---|
| Kokoro int8 (today) | 0.05% |
| Kokoro full precision | 0.08% |
| Kitten nano | 0.18% |
| Kitten mini | 0.25% |
| Supertonic 3 | 1.10% |
| Supertonic 2 | 2.27% |

Phonon and the faster Kokoro have not been scored.

## The hidden passages are not here

This repository is public, and the test only counts if whoever tunes a voice has not seen the text. Choose at least
eight long passages (stories, talks, technical and legal text), put them in `texts/sealed/`, keep them out of git, and
run with `--split sealed`, which prints totals only. The person or agent choosing must not be the one tuning.

## Open passages

| id | source | licence |
|---|---|---|
| dev/d1 | standardebooks/jacob-riis_how-the-other-half-lives, chapter 1, opening | US public domain (CC0 edition) |
| dev/d2 | standardebooks/samuel-butler_erewhon, chapter 14 | US public domain (CC0 edition) |
| dev/d3 | kubernetes/website, content/en/docs/concepts/overview/_index.md | CC BY 4.0, The Kubernetes Authors |
| dev/d4 | 18F/guides, derisking-government-tech/home/software-solutions.md, opening | US government work, CC0 |

## Listening page

`listening-page/` holds the source of the owner's blind voice comparison. `key.b64` says which clip is which voice.
**Do not decode it for the owner until they have rated all twelve clips.** The audio is on the owner's private page.
