%% mob_kokoro_nif: Erlang stub for the C NIF in priv/native/jni/mob_kokoro_nif.c.
%%
%% On device the NIF is statically linked into the host binary. On a host dev
%% build it isn't, so on_load tolerates the failure (the module stays loadable)
%% and every function falls back to nif_error, except available/0 (false).
-module(mob_kokoro_nif).
-export([available/0, call/1, set_owner/0]).
-on_load(init/0).

init() ->
    case erlang:load_nif("mob_kokoro_nif", 0) of
        ok -> ok;
        {error, _} -> ok
    end.

available() -> false.

call(_Json) -> erlang:nif_error(nif_not_loaded).

set_owner() -> erlang:nif_error(nif_not_loaded).
