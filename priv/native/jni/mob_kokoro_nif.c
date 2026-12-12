/*
 * mob_kokoro_nif.c (Android): MobKokoro's NIF over the Kotlin bridge
 * io.mob.kokoro.MobKokoroBridge (priv/native/android).
 *
 * The bridge takes one JSON command and answers one JSON reply, so the C side
 * stays a thin pipe and every command lives in Kotlin:
 *
 *   available()     -> true
 *   call(JsonBin)   -> {ok, JsonBin} | {error, {jni, Reason}}
 *   set_owner()     -> ok   (the calling process receives the events)
 *
 * Events (render progress, player position) come from Kotlin threads through
 * nativeDeliver(byte[]) and reach the owner as {mob_kokoro, JsonBin}.
 *
 * Reason: no_jenv | bridge_not_registered | too_large | alloc | call_failed.
 *
 * nativeRegister runs from MobPluginBootstrap.registerAll (MainActivity.onCreate)
 * before the BEAM starts, while the app class loader is on the stack. call/1 is
 * a dirty CPU NIF: "load" reads a 300 MB model and takes seconds.
 */

#include <erl_nif.h>
#include <jni.h>
#include <pthread.h>
#include <stdint.h>
#include <string.h>

/* mob core exports, linked into the same .so. */
extern JNIEnv *get_jenv(int *attached);
extern JavaVM *g_jvm;

static jclass g_cls = NULL;
static jmethodID g_call = NULL;

static pthread_mutex_t g_owner_lock = PTHREAD_MUTEX_INITIALIZER;
static ErlNifPid g_owner;
static int g_has_owner = 0;

JNIEXPORT void JNICALL
Java_io_mob_kokoro_MobKokoroBridge_nativeRegister(JNIEnv *jenv, jclass cls) {
    if (g_cls != NULL)
        return;
    jmethodID call = (*jenv)->GetStaticMethodID(jenv, cls, "callBridge", "([B)[B");
    if ((*jenv)->ExceptionCheck(jenv)) {
        (*jenv)->ExceptionClear(jenv);
        return;
    }
    g_call = call;
    g_cls = (jclass)(*jenv)->NewGlobalRef(jenv, cls);
}

/* Called from Kotlin threads (render thread, main looper): not a BEAM thread,
 * so enif_send gets a NULL caller env. */
JNIEXPORT void JNICALL
Java_io_mob_kokoro_MobKokoroBridge_nativeDeliver(JNIEnv *jenv, jclass cls, jbyteArray json) {
    (void)cls;
    if (json == NULL)
        return;
    jsize len = (*jenv)->GetArrayLength(jenv, json);

    pthread_mutex_lock(&g_owner_lock);
    if (g_has_owner) {
        ErlNifEnv *env = enif_alloc_env();
        ErlNifBinary bin;
        if (env && enif_alloc_binary((size_t)len, &bin)) {
            (*jenv)->GetByteArrayRegion(jenv, json, 0, len, (jbyte *)bin.data);
            if ((*jenv)->ExceptionCheck(jenv)) {
                (*jenv)->ExceptionClear(jenv);
                enif_release_binary(&bin);
            } else {
                ERL_NIF_TERM msg = enif_make_tuple2(env, enif_make_atom(env, "mob_kokoro"),
                                                    enif_make_binary(env, &bin));
                enif_send(NULL, &g_owner, env, msg);
            }
        }
        if (env)
            enif_free_env(env);
    }
    pthread_mutex_unlock(&g_owner_lock);
}

static ERL_NIF_TERM mk_jni_error(ErlNifEnv *env, const char *reason) {
    return enif_make_tuple2(
        env, enif_make_atom(env, "error"),
        enif_make_tuple2(env, enif_make_atom(env, "jni"), enif_make_atom(env, reason)));
}

static ERL_NIF_TERM mk_available(ErlNifEnv *env, int argc, const ERL_NIF_TERM argv[]) {
    (void)argc;
    (void)argv;
    return enif_make_atom(env, "true");
}

static ERL_NIF_TERM mk_set_owner(ErlNifEnv *env, int argc, const ERL_NIF_TERM argv[]) {
    (void)argc;
    (void)argv;
    ErlNifPid self;
    if (!enif_self(env, &self))
        return enif_make_badarg(env);
    pthread_mutex_lock(&g_owner_lock);
    g_owner = self;
    g_has_owner = 1;
    pthread_mutex_unlock(&g_owner_lock);
    return enif_make_atom(env, "ok");
}

static ERL_NIF_TERM mk_call(ErlNifEnv *env, int argc, const ERL_NIF_TERM argv[]) {
    (void)argc;
    ErlNifBinary req;
    if (!enif_inspect_binary(env, argv[0], &req))
        return enif_make_badarg(env);
    if (req.size > (size_t)INT32_MAX)
        return mk_jni_error(env, "too_large");
    if (g_cls == NULL)
        return mk_jni_error(env, "bridge_not_registered");

    int attached = 0;
    JNIEnv *jenv = get_jenv(&attached);
    if (!jenv)
        return mk_jni_error(env, "no_jenv");

    ERL_NIF_TERM result;
    jbyteArray jreq = (*jenv)->NewByteArray(jenv, (jsize)req.size);
    if (jreq == NULL || (*jenv)->ExceptionCheck(jenv)) {
        (*jenv)->ExceptionClear(jenv);
        result = mk_jni_error(env, "alloc");
        goto done;
    }
    (*jenv)->SetByteArrayRegion(jenv, jreq, 0, (jsize)req.size, (const jbyte *)req.data);

    jbyteArray ret = (jbyteArray)(*jenv)->CallStaticObjectMethod(jenv, g_cls, g_call, jreq);
    (*jenv)->DeleteLocalRef(jenv, jreq);
    if ((*jenv)->ExceptionCheck(jenv) || ret == NULL) {
        (*jenv)->ExceptionClear(jenv);
        result = mk_jni_error(env, "call_failed");
        goto done;
    }

    jsize len = (*jenv)->GetArrayLength(jenv, ret);
    ErlNifBinary bin;
    if (!enif_alloc_binary((size_t)len, &bin)) {
        (*jenv)->DeleteLocalRef(jenv, ret);
        result = mk_jni_error(env, "alloc");
        goto done;
    }
    (*jenv)->GetByteArrayRegion(jenv, ret, 0, len, (jbyte *)bin.data);
    (*jenv)->DeleteLocalRef(jenv, ret);
    result = enif_make_tuple2(env, enif_make_atom(env, "ok"), enif_make_binary(env, &bin));

done:
    if (attached)
        (*g_jvm)->DetachCurrentThread(g_jvm);
    return result;
}

static ErlNifFunc nif_funcs[] = {
    {"available", 0, mk_available, 0},
    {"set_owner", 0, mk_set_owner, 0},
    {"call", 1, mk_call, ERL_NIF_DIRTY_JOB_CPU_BOUND},
};

ERL_NIF_INIT(mob_kokoro_nif, nif_funcs, NULL, NULL, NULL, NULL)
