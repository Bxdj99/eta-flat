#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "quickjs.h"

typedef struct {
    JSRuntime *rt;
    JSContext *ctx;
    int64_t deadline_mono_ms;
    int interrupted;
    JNIEnv *env;
    jobject bridge;
    jmethodID call_mid;
} EtaQuickJsState;

static int64_t eta_monotonic_ms(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (int64_t)ts.tv_sec * 1000LL + (int64_t)(ts.tv_nsec / 1000000LL);
}

static int eta_interrupt_handler(JSContext *ctx, void *opaque) {
    (void)ctx;
    EtaQuickJsState *state = (EtaQuickJsState *)opaque;
    if (!state || state->deadline_mono_ms <= 0) {
        return 0;
    }
    if (eta_monotonic_ms() > state->deadline_mono_ms) {
        state->interrupted = 1;
        return 1;
    }
    return 0;
}

static char *eta_dup_str(const char *src) {
    if (!src) return NULL;
    size_t len = strlen(src);
    char *copy = (char *)malloc(len + 1);
    if (!copy) return NULL;
    memcpy(copy, src, len + 1);
    return copy;
}

static void eta_sb_append_n(char **buf, size_t *len, size_t *cap, const char *s, size_t n) {
    if (*len + n + 1 > *cap) {
        size_t new_cap = (*cap == 0) ? 256 : *cap * 2;
        while (new_cap < *len + n + 1) {
            new_cap *= 2;
        }
        char *next = (char *)realloc(*buf, new_cap);
        if (!next) return;
        *buf = next;
        *cap = new_cap;
    }
    memcpy(*buf + *len, s, n);
    *len += n;
    (*buf)[*len] = '\0';
}

static void eta_sb_append_str(char **buf, size_t *len, size_t *cap, const char *s) {
    if (!s) return;
    eta_sb_append_n(buf, len, cap, s, strlen(s));
}

static void eta_sb_append_json_string(char **buf, size_t *len, size_t *cap, const char *s) {
    eta_sb_append_n(buf, len, cap, "\"", 1);
    if (s) {
        const unsigned char *p = (const unsigned char *)s;
        while (*p) {
            unsigned char c = *p++;
            switch (c) {
                case '"': eta_sb_append_str(buf, len, cap, "\\\""); break;
                case '\\': eta_sb_append_str(buf, len, cap, "\\\\"); break;
                case '\b': eta_sb_append_str(buf, len, cap, "\\b"); break;
                case '\f': eta_sb_append_str(buf, len, cap, "\\f"); break;
                case '\n': eta_sb_append_str(buf, len, cap, "\\n"); break;
                case '\r': eta_sb_append_str(buf, len, cap, "\\r"); break;
                case '\t': eta_sb_append_str(buf, len, cap, "\\t"); break;
                default:
                    if (c < 0x20) {
                        char esc[7];
                        snprintf(esc, sizeof(esc), "\\u%04x", (unsigned int)c);
                        eta_sb_append_str(buf, len, cap, esc);
                    } else {
                        eta_sb_append_n(buf, len, cap, (const char *)&c, 1);
                    }
                    break;
            }
        }
    }
    eta_sb_append_n(buf, len, cap, "\"", 1);
}

static char *eta_format_exception(JSContext *ctx) {
    JSValue exc = JS_GetException(ctx);
    const char *msg = JS_ToCString(ctx, exc);
    JSValue stack_val = JS_GetPropertyStr(ctx, exc, "stack");
    const char *stack = JS_IsUndefined(stack_val) ? NULL : JS_ToCString(ctx, stack_val);

    char *buf = NULL;
    size_t len = 0, cap = 0;
    eta_sb_append_str(&buf, &len, &cap, msg ? msg : "JS error");
    if (stack && stack[0] != '\0') {
        eta_sb_append_str(&buf, &len, &cap, "\n");
        eta_sb_append_str(&buf, &len, &cap, stack);
    }

    if (msg) JS_FreeCString(ctx, msg);
    if (stack) JS_FreeCString(ctx, stack);
    JS_FreeValue(ctx, stack_val);
    JS_FreeValue(ctx, exc);
    return buf ? buf : eta_dup_str("JS error");
}

static JSValue eta_host_call_fn(JSContext *ctx, JSValueConst this_val, int argc, JSValueConst *argv) {
    (void)this_val;
    EtaQuickJsState *state = (EtaQuickJsState *)JS_GetRuntimeOpaque(JS_GetRuntime(ctx));
    if (!state || !state->env || !state->bridge || !state->call_mid) {
        return JS_ThrowInternalError(ctx, "Host bridge unavailable");
    }
    if (argc < 1) {
        return JS_ThrowTypeError(ctx, "Missing host method");
    }

    const char *method_c = JS_ToCString(ctx, argv[0]);
    if (!method_c) {
        return JS_EXCEPTION;
    }
    const char *args_c = (argc >= 2 && !JS_IsUndefined(argv[1]) && !JS_IsNull(argv[1]))
        ? JS_ToCString(ctx, argv[1])
        : NULL;

    JNIEnv *env = state->env;
    jstring j_method = (*env)->NewStringUTF(env, method_c);
    jstring j_args = (*env)->NewStringUTF(env, args_c ? args_c : "[]");

    JS_FreeCString(ctx, method_c);
    if (args_c) JS_FreeCString(ctx, args_c);

    if (!j_method || !j_args) {
        if (j_method) (*env)->DeleteLocalRef(env, j_method);
        if (j_args) (*env)->DeleteLocalRef(env, j_args);
        return JS_ThrowOutOfMemory(ctx);
    }

    jstring j_ret = (jstring)(*env)->CallObjectMethod(env, state->bridge, state->call_mid, j_method, j_args);
    (*env)->DeleteLocalRef(env, j_method);
    (*env)->DeleteLocalRef(env, j_args);

    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        if (j_ret) (*env)->DeleteLocalRef(env, j_ret);
        return JS_ThrowInternalError(ctx, "Host bridge threw an exception");
    }

    if (!j_ret) {
        return JS_NULL;
    }

    const char *ret_c = (*env)->GetStringUTFChars(env, j_ret, NULL);
    JSValue js_ret = ret_c ? JS_NewString(ctx, ret_c) : JS_NULL;
    if (ret_c) (*env)->ReleaseStringUTFChars(env, j_ret, ret_c);
    (*env)->DeleteLocalRef(env, j_ret);
    return js_ret;
}

static void eta_install_bridge_global(JSContext *ctx) {
    JSValue global = JS_GetGlobalObject(ctx);
    JSValue fn = JS_NewCFunction(ctx, eta_host_call_fn, "__eta_host_call", 2);
    JS_SetPropertyStr(ctx, global, "__eta_host_call", fn);
    JS_FreeValue(ctx, global);
}

static jstring eta_build_result_envelope(
    JNIEnv *env,
    int ok,
    const char *value_json,
    const char *error_msg,
    int interrupted
) {
    char *buf = NULL;
    size_t len = 0, cap = 0;
    if (ok) {
        eta_sb_append_str(&buf, &len, &cap, "{\"ok\":true,\"value\":");
        eta_sb_append_str(&buf, &len, &cap, value_json ? value_json : "null");
        eta_sb_append_str(&buf, &len, &cap, "}");
    } else {
        eta_sb_append_str(&buf, &len, &cap, "{\"ok\":false,\"interrupted\":");
        eta_sb_append_str(&buf, &len, &cap, interrupted ? "true" : "false");
        eta_sb_append_str(&buf, &len, &cap, ",\"error\":");
        eta_sb_append_json_string(&buf, &len, &cap, error_msg ? error_msg : "Unknown JS error");
        eta_sb_append_str(&buf, &len, &cap, "}");
    }
    jstring result = (*env)->NewStringUTF(env, buf ? buf : "{\"ok\":false,\"error\":\"OOM\"}");
    free(buf);
    return result;
}

JNIEXPORT jlong JNICALL
Java_io_github_mangi_eta_agent_plugin_js_QuickJsNativeBridge_nativeCreate(
    JNIEnv *env,
    jobject thiz,
    jlong memory_limit_bytes,
    jlong max_stack_size_bytes
) {
    (void)env;
    (void)thiz;
    JSRuntime *rt = JS_NewRuntime();
    if (!rt) return 0;

    if (memory_limit_bytes > 0) {
        JS_SetMemoryLimit(rt, (size_t)memory_limit_bytes);
    }
    if (max_stack_size_bytes > 0) {
        JS_SetMaxStackSize(rt, (size_t)max_stack_size_bytes);
    }

    JSContext *ctx = JS_NewContext(rt);
    if (!ctx) {
        JS_FreeRuntime(rt);
        return 0;
    }

    EtaQuickJsState *state = (EtaQuickJsState *)calloc(1, sizeof(EtaQuickJsState));
    if (!state) {
        JS_FreeContext(ctx);
        JS_FreeRuntime(rt);
        return 0;
    }
    state->rt = rt;
    state->ctx = ctx;
    JS_SetRuntimeOpaque(rt, state);
    JS_SetInterruptHandler(rt, eta_interrupt_handler, state);
    eta_install_bridge_global(ctx);
    return (jlong)(intptr_t)state;
}

JNIEXPORT void JNICALL
Java_io_github_mangi_eta_agent_plugin_js_QuickJsNativeBridge_nativeDestroy(
    JNIEnv *env,
    jobject thiz,
    jlong handle
) {
    (void)env;
    (void)thiz;
    EtaQuickJsState *state = (EtaQuickJsState *)(intptr_t)handle;
    if (!state) return;
    if (state->ctx) JS_FreeContext(state->ctx);
    if (state->rt) JS_FreeRuntime(state->rt);
    free(state);
}

JNIEXPORT void JNICALL
Java_io_github_mangi_eta_agent_plugin_js_QuickJsNativeBridge_nativeSetTimeoutMs(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jlong timeout_ms
) {
    (void)env;
    (void)thiz;
    EtaQuickJsState *state = (EtaQuickJsState *)(intptr_t)handle;
    if (!state) return;
    state->interrupted = 0;
    if (timeout_ms > 0) {
        state->deadline_mono_ms = eta_monotonic_ms() + (int64_t)timeout_ms;
    } else {
        state->deadline_mono_ms = 0;
    }
}

JNIEXPORT jstring JNICALL
Java_io_github_mangi_eta_agent_plugin_js_QuickJsNativeBridge_nativeEval(
    JNIEnv *env,
    jobject thiz,
    jlong handle,
    jstring code_j,
    jstring filename_j,
    jobject bridge
) {
    (void)thiz;
    EtaQuickJsState *state = (EtaQuickJsState *)(intptr_t)handle;
    if (!state || !state->ctx || !code_j) {
        return eta_build_result_envelope(env, 0, NULL, "Invalid QuickJS runtime handle", 0);
    }

    const char *code = (*env)->GetStringUTFChars(env, code_j, NULL);
    const char *filename = filename_j ? (*env)->GetStringUTFChars(env, filename_j, NULL) : NULL;
    if (!code) {
        if (filename) (*env)->ReleaseStringUTFChars(env, filename_j, filename);
        return eta_build_result_envelope(env, 0, NULL, "Failed to read JS source string", 0);
    }

    JNIEnv *prev_env = state->env;
    jobject prev_bridge = state->bridge;
    jmethodID prev_call_mid = state->call_mid;

    state->env = env;
    state->bridge = bridge;
    state->call_mid = NULL;
    if (bridge) {
        jclass cls = (*env)->GetObjectClass(env, bridge);
        state->call_mid = (*env)->GetMethodID(env, cls, "call", "(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;");
        (*env)->DeleteLocalRef(env, cls);
    }

    JSValue val = JS_Eval(
        state->ctx,
        code,
        strlen(code),
        filename ? filename : "plugin.js",
        JS_EVAL_TYPE_GLOBAL
    );

    (*env)->ReleaseStringUTFChars(env, code_j, code);
    if (filename) (*env)->ReleaseStringUTFChars(env, filename_j, filename);

    jstring out;
    if (JS_IsException(val)) {
        char *err = eta_format_exception(state->ctx);
        const char *msg = state->interrupted ? "脚本执行超时已被强行中断" : err;
        out = eta_build_result_envelope(env, 0, NULL, msg, state->interrupted);
        free(err);
    } else if (JS_IsUndefined(val) || JS_IsNull(val)) {
        out = eta_build_result_envelope(env, 1, "null", NULL, 0);
    } else {
        JSValue json_val = JS_JSONStringify(state->ctx, val, JS_UNDEFINED, JS_UNDEFINED);
        if (JS_IsException(json_val)) {
            JSValue exc = JS_GetException(state->ctx);
            JS_FreeValue(state->ctx, exc);
            const char *fallback = JS_ToCString(state->ctx, val);
            char *wrapped = NULL;
            size_t len = 0, cap = 0;
            eta_sb_append_json_string(&wrapped, &len, &cap, fallback ? fallback : "");
            out = eta_build_result_envelope(env, 1, wrapped, NULL, 0);
            free(wrapped);
            if (fallback) JS_FreeCString(state->ctx, fallback);
        } else if (JS_IsUndefined(json_val)) {
            out = eta_build_result_envelope(env, 1, "null", NULL, 0);
        } else {
            const char *json_c = JS_ToCString(state->ctx, json_val);
            out = eta_build_result_envelope(env, 1, json_c ? json_c : "null", NULL, 0);
            if (json_c) JS_FreeCString(state->ctx, json_c);
        }
        JS_FreeValue(state->ctx, json_val);
    }

    JS_FreeValue(state->ctx, val);
    state->env = prev_env;
    state->bridge = prev_bridge;
    state->call_mid = prev_call_mid;
    return out;
}

JNIEXPORT jstring JNICALL
Java_io_github_mangi_eta_agent_plugin_js_QuickJsNativeBridge_nativeCheckSyntax(
    JNIEnv *env,
    jobject thiz,
    jstring code_j,
    jstring filename_j
) {
    (void)thiz;
    if (!code_j) {
        return eta_build_result_envelope(env, 0, NULL, "Empty JS source", 0);
    }

    JSRuntime *rt = JS_NewRuntime();
    if (!rt) {
        return eta_build_result_envelope(env, 0, NULL, "Failed to allocate QuickJS runtime", 0);
    }
    JS_SetMemoryLimit(rt, 8 * 1024 * 1024);
    JS_SetMaxStackSize(rt, 512 * 1024);
    JSContext *ctx = JS_NewContext(rt);
    if (!ctx) {
        JS_FreeRuntime(rt);
        return eta_build_result_envelope(env, 0, NULL, "Failed to allocate QuickJS context", 0);
    }

    const char *code = (*env)->GetStringUTFChars(env, code_j, NULL);
    const char *filename = filename_j ? (*env)->GetStringUTFChars(env, filename_j, NULL) : NULL;

    JSValue compiled = JS_Eval(
        ctx,
        code,
        strlen(code),
        filename ? filename : "plugin.js",
        JS_EVAL_TYPE_GLOBAL | JS_EVAL_FLAG_COMPILE_ONLY
    );

    (*env)->ReleaseStringUTFChars(env, code_j, code);
    if (filename) (*env)->ReleaseStringUTFChars(env, filename_j, filename);

    jstring out;
    if (JS_IsException(compiled)) {
        char *err = eta_format_exception(ctx);
        out = eta_build_result_envelope(env, 0, NULL, err, 0);
        free(err);
    } else {
        out = eta_build_result_envelope(env, 1, "true", NULL, 0);
    }

    JS_FreeValue(ctx, compiled);
    JS_FreeContext(ctx);
    JS_FreeRuntime(rt);
    return out;
}
