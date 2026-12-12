%{
  name: :mob_kokoro,
  mob_version: "~> 0.9",
  plugin_spec_version: 1,
  description:
    "Kokoro text-to-speech (sherpa-onnx) rendered to audio files, played with Media3 " <>
      "and a MediaSession (lock screen, headset buttons)",
  nifs: [
    # :module is the C/Erlang NIF name (a valid C token), NOT an Elixir
    # module: ERL_NIF_INIT uses it as both the registered module name and the
    # static-init C symbol prefix.
    %{module: :mob_kokoro_nif, native_dir: "priv/native/jni", lang: :c, platform: :android}
  ],
  android: %{
    bridge_kt: [
      "priv/native/android/MobKokoroBridge.kt",
      "priv/native/android/MobKokoroPlaybackService.kt",
      "priv/native/android/WavWriter.kt"
    ],
    bridge_class: "io.mob.kokoro.MobKokoroBridge",
    permissions: [
      "android.permission.FOREGROUND_SERVICE",
      "android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK",
      "android.permission.POST_NOTIFICATIONS"
    ],
    gradle_deps: [
      # JitPack: the host adds the repository (see host_requirements).
      "com.github.k2-fsa.sherpa-onnx:sherpa-onnx:v1.13.8",
      # Same version as the host template's media3-exoplayer / media3-ui.
      "androidx.media3:media3-exoplayer:1.3.1",
      "androidx.media3:media3-session:1.3.1"
    ],
    manifest_application_snippets: [
      """
      <service android:name="io.mob.kokoro.MobKokoroPlaybackService"
          android:exported="true"
          android:foregroundServiceType="mediaPlayback">
          <intent-filter>
              <action android:name="androidx.media3.session.MediaSessionService" />
          </intent-filter>
      </service>
      """
    ]
  },
  host_requirements: [
    "sherpa-onnx comes from JitPack. Add it to android/build.gradle: " <>
      "allprojects { repositories { google(); mavenCentral(); maven { url 'https://jitpack.io' } } }",
    "The sherpa-onnx AAR carries four ABIs (about 30 MB each). Limit android/app/build.gradle " <>
      "to the ABIs you ship, e.g. ndk { abiFilters 'arm64-v8a' }.",
    "Kokoro model files (300+ MB) are not in the APK. Put them on the device and pass their " <>
      "paths to MobKokoro.load/1."
  ],
  # On-device proof, run by `mix mob.selftest` (see Mob.Plugin.SelfTest).
  selftest: MobKokoro.SelfTest
}
