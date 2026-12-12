# mob_kokoro

A [Mob](https://hexdocs.pm/mob) plugin.

## Installation

```elixir
# mix.exs
{:mob_kokoro, "~> 0.1"}

# mob.exs
config :mob, :plugins, [:mob_kokoro]
```

The package is signed; record trust in its key once per host app:

```sh
mix deps.get
mix mob.plugin.trust mob_kokoro
```
