defmodule MobKokoro.SelfTest do
  @moduledoc """
  The plugin's on-device proof (`Mob.Plugin.SelfTest`), run by
  `mix mob.selftest`. A pass means the NIF is linked and the Kotlin bridge
  answered a status call. It loads no model.
  """
  @behaviour Mob.Plugin.SelfTest

  @impl true
  def run(%{platform: :android}) do
    case MobKokoro.status() do
      {:ok, %{"loaded" => loaded}} when is_boolean(loaded) -> :pass
      other -> {:fail, "MobKokoro.status/0 returned #{inspect(other)}"}
    end
  end

  def run(%{platform: platform}), do: {:skip, "mob_kokoro is Android only (#{platform})"}
end
