defmodule MobKokoro do
  @moduledoc """
  Kokoro text-to-speech on Android: render paragraphs to WAV files with
  sherpa-onnx, then play them with Media3 behind a MediaSession (lock screen,
  notification, headset buttons, audio focus).

  Every call is one JSON command to the Kotlin bridge (`MobKokoroBridge`).
  Replies are maps with string keys.

  Events go to the process that called `subscribe/0`, as `{:mob_kokoro, json}`.
  Decode them with `decode/1`. Types: `"rendered"`, `"job_done"`, `"cancelled"`,
  `"error"` (render), `"playing"`, `"item"`, `"position"`, `"ended"` (player).

      MobKokoro.subscribe()
      {:ok, %{"sample_rate" => 24000}} = MobKokoro.load(model: ..., voices: ..., tokens: ..., data_dir: ...)
      {:ok, _} = MobKokoro.render("job1", [%{id: "p0", sentences: ["Hello.", "World."]}], out_dir: dir)
  """

  @type reply :: {:ok, map()} | {:error, term()}

  @doc "Send the plugin's events to the calling process."
  @spec subscribe() :: :ok
  def subscribe, do: :mob_kokoro_nif.set_owner()

  @doc "Decode an event message's JSON."
  @spec decode(binary()) :: map()
  def decode(json) when is_binary(json), do: JSON.decode!(json)

  @doc """
  Load a Kokoro model (replaces any loaded one). Options: `:model`, `:voices`,
  `:tokens` (paths, required); `:data_dir` (espeak-ng-data, sherpa-onnx 1.x
  frontend); `:lexicon`, `:lang`; `:threads` (default 2); `:debug`.
  """
  @spec load(keyword() | map()) :: reply()
  def load(opts), do: call("load", opts)

  @spec unload() :: reply()
  def unload, do: call("unload", %{})

  @spec status() :: reply()
  def status, do: call("status", %{})

  @doc """
  Render items to `<out_dir>/<id>.wav`, each with a `<id>.json` of sentence
  start offsets. One `generate` call per sentence. Returns at once; progress
  arrives as events. Options: `:out_dir` (required), `:sid`, `:speed`,
  `:sentence_gap_ms`, `:paragraph_tail_ms` (silence after each item, default
  350). An item's own `:tail_ms` overrides `:paragraph_tail_ms` for it.
  """
  @spec render(String.t(), [%{required(:id) => String.t(), required(:sentences) => [String.t()], optional(:tail_ms) => non_neg_integer()}], keyword()) :: reply()
  def render(job, paragraphs, opts) do
    call("render", Map.merge(Map.new(opts), %{job: job, paragraphs: paragraphs}))
  end

  @spec cancel(String.t()) :: reply()
  def cancel(job), do: call("cancel", %{job: job})

  @doc "Cancel every render job submitted so far, running or queued."
  @spec cancel_all() :: reply()
  def cancel_all, do: call("cancel", %{job: "*"})

  defmodule Player do
    @moduledoc "Media3 playback of rendered files, one playlist item per paragraph."

    @doc """
    Replace the playlist. `items`: `[%{id:, path:, title?:, sentences?: [start_ms]}]`.
    With `sentences`, previous/next (notification, headset, `next/0`) move by
    sentence. Options: `:title` (article), `:subtitle`, `:start_item`, `:start_ms`.
    """
    def open(items, opts \\ []),
      do: MobKokoro.call("player_open", Map.merge(Map.new(opts), %{items: items}))

    @doc "Add newly rendered paragraphs to the end of the playlist."
    def append(items, opts \\ []),
      do: MobKokoro.call("player_append", Map.merge(Map.new(opts), %{items: items}))

    def play, do: MobKokoro.call("player_play", %{})
    def pause, do: MobKokoro.call("player_pause", %{})
    def stop, do: MobKokoro.call("player_stop", %{})
    def seek(item, ms), do: MobKokoro.call("player_seek", %{item: item, ms: ms})
    def seek_by(ms), do: MobKokoro.call("player_seek_by", %{ms: ms})
    @doc "Keep the first `keep` playlist items, dropping the rest (their text changed)."
    def trim(keep), do: MobKokoro.call("player_trim", %{keep: keep})
    def speed(speed), do: MobKokoro.call("player_speed", %{speed: speed})
    @doc "Next sentence (or next item when it has no sentence starts)."
    def next, do: MobKokoro.call("player_next", %{})
    @doc "Previous sentence; within 1.5 s of a sentence's start, the one before."
    def previous, do: MobKokoro.call("player_previous", %{})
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
