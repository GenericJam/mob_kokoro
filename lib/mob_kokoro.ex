defmodule MobKokoro do
  @moduledoc """
  [Kokoro](https://huggingface.co/hexgrad/Kokoro-82M) text-to-speech on
  Android: render sentences to WAV files with
  [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx), then play them with
  Media3 behind a MediaSession (lock screen, notification, headset buttons,
  audio focus). Android only.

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

      receive do
        {:mob_kokoro, json} ->
          %{"type" => "rendered", "path" => path, "sentences" => sentences} = MobKokoro.decode(json)
          starts = Enum.map(sentences, & &1["start_ms"])
          MobKokoro.Player.open([%{id: "p0", path: path, sentences: starts}], title: "Article")
          MobKokoro.Player.play()
      end

  ## Calls and replies

  Every function sends one command to the Kotlin bridge and returns its reply:
  `{:ok, map}` with string keys, or `{:error, reason}`. Off the phone (a host
  build, tests) there is no NIF and every call raises `ErlangError`
  (`:nif_not_loaded`); check `available?/0` first where that matters.

  ## Events

  Events go to the process that last called `subscribe/0`, as
  `{:mob_kokoro, json}`; `decode/1` turns `json` into a map with string keys
  and a `"type"`.

  Render events, for the job named in `"job"`:

    * `"rendered"`: one item is on disk. `"id"`, `"index"` (within the job),
      `"path"`, `"audio_ms"`, `"synth_ms"` (time spent generating), and
      `"sentences"`: `[%{"start_ms", "audio_ms", "synth_ms", "chars"}]`.
    * `"job_done"`: every item rendered. `"audio_ms"`, `"synth_ms"`,
      `"wall_ms"`, `"first_paragraph_ms"` (time to the first item),
      `"memory"` (`"VmRSS"`, `"VmHWM"` in kB).
    * `"cancelled"`: stopped by `cancel/1` or `cancel_all/0`. The item being
      rendered is discarded; earlier ones stay on disk.
    * `"error"`: `"reason"` (`"not_loaded"` when no model is loaded).

  Player events carry the player's state (see `MobKokoro.Player`):

    * `"playing"`: playback started or stopped.
    * `"item"`: moved to another playlist item; `"reason"` is Media3's
      transition reason.
    * `"position"`: every 250 ms while playing.
    * `"ended"`: the end of the last item.

  ## Model

  The model is not in the APK (300+ MB). The plugin is built and tested with
  `kokoro-multi-lang-v1_0` from
  [csukuangfj/kokoro-multi-lang-v1_0](https://huggingface.co/csukuangfj/kokoro-multi-lang-v1_0);
  for English, `model.onnx`, `voices.bin`, `tokens.txt` and `espeak-ng-data/`
  are enough. Its speaker ids (`:sid`) are listed in the model's
  `speaker2id` metadata: `0` is `af_alloy`, `3` is `af_heart`, `11` is
  `am_adam`, and so on.
  """

  @typedoc "A bridge reply: `{:ok, map}` with string keys, or `{:error, reason}`."
  @type reply :: {:ok, map()} | {:error, term()}

  @typedoc """
  One item to render: a file of its own. `:id` names the files
  (`<id>.wav`, `<id>.json`); `:tail_ms` is the silence after its last
  sentence (default: the job's `:paragraph_tail_ms`).
  """
  @type item :: %{
          required(:id) => String.t(),
          required(:sentences) => [String.t()],
          optional(:tail_ms) => non_neg_integer()
        }

  @doc "True when the NIF is linked (on the phone)."
  @spec available?() :: boolean()
  def available?, do: :mob_kokoro_nif.available()

  @doc """
  Send the plugin's events to the calling process, as `{:mob_kokoro, json}`.
  Only one process receives them: the last one to call this.
  """
  @spec subscribe() :: :ok
  def subscribe, do: :mob_kokoro_nif.set_owner()

  @doc "Decode an event message's JSON into a map with string keys."
  @spec decode(binary()) :: map()
  def decode(json) when is_binary(json), do: JSON.decode!(json)

  @doc """
  Load a Kokoro model, replacing any loaded one. Takes about 2 s and 650 MB
  on a mid-range phone.

  Options:

    * `:model`, `:voices`, `:tokens` (required): paths to `model.onnx`,
      `voices.bin` and `tokens.txt`.
    * `:data_dir`: the `espeak-ng-data` directory (the espeak-ng frontend).
    * `:lexicon`, `:lang`: e.g. `lang: "en-us"`.
    * `:threads`: inference threads (default 2).
    * `:silence_scale`: sherpa-onnx's silence scale (default 0.2).
    * `:debug`: sherpa-onnx debug logging (default false).

  The reply has `"sample_rate"`, `"speakers"`, `"threads"`, `"model"`,
  `"load_ms"` and `"memory"` (`"VmRSS"`, `"VmHWM"` in kB).
  """
  @spec load(keyword() | map()) :: reply()
  def load(opts), do: call("load", opts)

  @doc "Release the loaded model and its memory."
  @spec unload() :: reply()
  def unload, do: call("unload", %{})

  @doc """
  The engine's state: `"loaded"`, `"engine"` (the `load/1` reply, or nil),
  `"current_job"`, `"queued_jobs"` and `"memory"`.
  """
  @spec status() :: reply()
  def status, do: call("status", %{})

  @doc """
  Queue a render job named `job` and return at once; progress arrives as
  events (see the module docs). Jobs run one at a time, in order.

  Each item becomes `<out_dir>/<id>.wav` (16-bit mono PCM, written as
  `<id>.wav.part` and renamed when complete) and `<id>.json`: `"id"`,
  `"sample_rate"`, `"audio_ms"` and the `"sentences"` with their start
  offsets. Every sentence is one `generate` call.

  Options:

    * `:out_dir` (required): where the files go; created if missing.
    * `:sid`: the speaker id (default 0).
    * `:speed`: 1.0 is normal (default).
    * `:sentence_gap_ms`: silence between sentences (default 0).
    * `:paragraph_tail_ms`: silence after each item, unless it has its own
      `:tail_ms` (default 350).
    * `:trim`: cut Kokoro's own silence before and after each sentence
      (keeping 20 ms before and 60 ms after the sound), so the gaps are
      exactly the ones asked for (default false).
  """
  @spec render(String.t(), [item()], keyword()) :: reply()
  def render(job, items, opts) do
    call("render", Map.merge(Map.new(opts), %{job: job, paragraphs: items}))
  end

  @doc """
  Cancel `job`, running or queued. It stops between sentences and sends
  `"cancelled"`.
  """
  @spec cancel(String.t()) :: reply()
  def cancel(job), do: call("cancel", %{job: job})

  @doc "Cancel every render job submitted so far, running or queued."
  @spec cancel_all() :: reply()
  def cancel_all, do: call("cancel", %{job: "*"})

  defmodule Player do
    @moduledoc """
    Media3 playback of rendered files: one playlist item per file, behind a
    MediaSession, so the lock screen, the notification, headset buttons and
    audio focus work. It keeps playing with the app in the background
    (Media3's `mediaPlayback` foreground service).

    Every call replies `{:ok, %{"state" => state}}`. The state, which player
    events carry too:

      * `"playing"`: whether it is playing.
      * `"item"`, `"item_id"`: the current playlist index and its id.
      * `"ms"`, `"duration_ms"`: the position within the item, and its length.
      * `"count"`: playlist items.
      * `"speed"`: the playback speed.
      * `"state"`: Media3's playback state (1 idle, 2 buffering, 3 ready,
        4 ended).

    An item can carry its sentences' start offsets (`sentences: [ms]`, as
    `MobKokoro.render/3` reports them). Then previous and next, from the
    notification, a headset or `next/0` and `previous/0`, move by sentence
    instead of by item.
    """

    @typedoc "A file to play: `:path` from a `\"rendered\"` event."
    @type item :: %{
            required(:id) => String.t(),
            required(:path) => String.t(),
            optional(:title) => String.t(),
            optional(:sentences) => [non_neg_integer()]
          }

    @doc """
    Replace the playlist and prepare it (paused). Options: `:title` (shown
    in the notification for items without their own), `:subtitle`,
    `:start_item` and `:start_ms` (where to start, default 0).
    """
    @spec open([item()], keyword()) :: MobKokoro.reply()
    def open(items, opts \\ []),
      do: MobKokoro.call("player_open", Map.merge(Map.new(opts), %{items: items}))

    @doc """
    Add items to the end of the playlist, as rendering finishes them (same
    options as `open/2`). When playback had already run off the end, it
    continues with the first new item.
    """
    @spec append([item()], keyword()) :: MobKokoro.reply()
    def append(items, opts \\ []),
      do: MobKokoro.call("player_append", Map.merge(Map.new(opts), %{items: items}))

    @doc "Play (preparing the playlist again after `stop/0`)."
    @spec play() :: MobKokoro.reply()
    def play, do: MobKokoro.call("player_play", %{})

    @doc "Pause, keeping the position."
    @spec pause() :: MobKokoro.reply()
    def pause, do: MobKokoro.call("player_pause", %{})

    @doc "Stop playback; `play/0` prepares the playlist again."
    @spec stop() :: MobKokoro.reply()
    def stop, do: MobKokoro.call("player_stop", %{})

    @doc "Go to `ms` within playlist item `item`."
    @spec seek(non_neg_integer(), non_neg_integer()) :: MobKokoro.reply()
    def seek(item, ms), do: MobKokoro.call("player_seek", %{item: item, ms: ms})

    @doc """
    Move by `ms` (negative is back) within the current item; going back past
    its start goes to the start of the previous item.
    """
    @spec seek_by(integer()) :: MobKokoro.reply()
    def seek_by(ms), do: MobKokoro.call("player_seek_by", %{ms: ms})

    @doc "Keep the first `keep` playlist items, dropping the rest (their text changed)."
    @spec trim(non_neg_integer()) :: MobKokoro.reply()
    def trim(keep), do: MobKokoro.call("player_trim", %{keep: keep})

    @doc "Set the playback speed (1.0 is normal); the pitch is kept."
    @spec speed(number()) :: MobKokoro.reply()
    def speed(speed), do: MobKokoro.call("player_speed", %{speed: speed})

    @doc "Next sentence, or the next item when this one has no sentence starts."
    @spec next() :: MobKokoro.reply()
    def next, do: MobKokoro.call("player_next", %{})

    @doc """
    Back to the start of the current sentence; within 1.5 s of its start, to
    the previous sentence (or item, when it has no sentence starts).
    """
    @spec previous() :: MobKokoro.reply()
    def previous, do: MobKokoro.call("player_previous", %{})

    @doc "The player's state, changing nothing."
    @spec state() :: MobKokoro.reply()
    def state, do: MobKokoro.call("player_state", %{})
  end

  @doc false
  @spec call(String.t(), keyword() | map()) :: reply()
  def call(cmd, args) do
    req = args |> Map.new() |> Map.put(:cmd, cmd) |> JSON.encode!()

    case :mob_kokoro_nif.call(req) do
      {:ok, json} ->
        case JSON.decode!(json) do
          %{"ok" => true} = reply -> {:ok, Map.delete(reply, "ok")}
          %{"error" => reason} -> {:error, reason}
        end

      {:error, _} = error ->
        error
    end
  end
end
