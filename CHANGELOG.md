# Changelog

## [0.1.0]

First release.

- `MobKokoro.load/1`, `unload/0`, `status/0`: a Kokoro model through
  sherpa-onnx 1.13.8 (espeak-ng frontend).
- `MobKokoro.render/3`, `cancel/1`, `cancel_all/0`: render jobs on a
  background thread, one WAV file per item with each sentence's start offset;
  optional silence trimming, sentence gaps and per-item tails.
- `MobKokoro.Player`: Media3 playback of the rendered files behind a
  MediaSession, with previous and next by sentence.
- `MobKokoro.available?/0`.
