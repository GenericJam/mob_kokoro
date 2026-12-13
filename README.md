# mob_kokoro

A [Mob](https://hexdocs.pm/mob) plugin: [Kokoro](https://huggingface.co/hexgrad/Kokoro-82M)
text-to-speech on Android. [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx)
renders sentences to WAV files on a background thread, with each sentence's
start offset; Media3 plays them behind a MediaSession (lock screen,
notification, headset buttons, audio focus).

```elixir
MobKokoro.subscribe()

{:ok, %{"sample_rate" => 24_000}} =
  MobKokoro.load(
    model: Path.join(dir, "model.onnx"),
    voices: Path.join(dir, "voices.bin"),
    tokens: Path.join(dir, "tokens.txt"),
    data_dir: Path.join(dir, "espeak-ng-data"),
    lang: "en-us"
  )

{:ok, _} =
  MobKokoro.render("job1", [%{id: "p0", sentences: ["Hello.", "How are you?"]}],
    out_dir: out_dir, sid: 3, sentence_gap_ms: 300, trim: true)

# {:mob_kokoro, json} arrives per rendered item; MobKokoro.decode/1 it:
# %{"type" => "rendered", "id" => "p0", "path" => ".../p0.wav", "sentences" => [...]}

MobKokoro.Player.open([%{id: "p0", path: path, sentences: [0, 1250]}], title: "Article")
MobKokoro.Player.play()
```

Render events: `"rendered"`, `"job_done"`, `"cancelled"`, `"error"`. Player
events: `"playing"`, `"item"`, `"position"`, `"ended"`. Jobs run in order;
`cancel/1` and `cancel_all/0` stop them between sentences.

## Model

The model is not in the APK (300+ MB). The plugin is built and tested with
`kokoro-multi-lang-v1_0` from
[csukuangfj/kokoro-multi-lang-v1_0](https://huggingface.co/csukuangfj/kokoro-multi-lang-v1_0);
for English, `model.onnx`, `voices.bin`, `tokens.txt` and `espeak-ng-data/`
are enough. Download them to the device and pass their paths to `load/1`.

## Installation

```elixir
# mix.exs
{:mob_kokoro, "~> 0.1"}

# mob.exs
config :mob, :plugins, [:mob_kokoro]
```

sherpa-onnx comes from JitPack, so the host adds the repository in
`android/build.gradle`:

```groovy
allprojects { repositories { google(); mavenCentral(); maven { url 'https://jitpack.io' } } }
```

The sherpa-onnx AAR carries four ABIs of about 30 MB each: limit
`android/app/build.gradle` to the ones you ship, e.g.
`ndk { abiFilters 'arm64-v8a' }`.

The package is signed; record trust in its key once per host app:

```sh
mix deps.get
mix mob.plugin.trust mob_kokoro
```

Android only. `mix mob.selftest` runs the on-device check (`MobKokoro.SelfTest`).
