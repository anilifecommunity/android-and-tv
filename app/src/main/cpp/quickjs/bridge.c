#include <jni.h>
#include <stdint.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#ifdef _WIN32
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#endif
#include "upstream/quickjs.h"

#define MAX_WIRE (8 * 1024 * 1024)
#define MAX_SCRIPT (1024 * 1024)
#define MAX_PENDING 32
#define MAX_REQUESTS 64

typedef struct {
    int id, used, sent;
    JSValue method, arguments, resolve, reject;
} Request;

typedef struct {
    JSRuntime *runtime;
    JSContext *context;
    JNIEnv *env;
    jobject host;
    jmethodID html_method;
    JSValue result, unhandled[MAX_PENDING];
    Request requests[MAX_PENDING];
    atomic_int cancelled;
    uint64_t deadline;
    const char *failure;
    int active, serializing, next_id, request_count, unhandled_count;
} Engine;

static uint64_t monotonic_ms(void) {
#ifdef _WIN32
    LARGE_INTEGER now, frequency;
    QueryPerformanceCounter(&now);
    QueryPerformanceFrequency(&frequency);
    return (uint64_t)(now.QuadPart / frequency.QuadPart) * 1000
        + (uint64_t)(now.QuadPart % frequency.QuadPart) * 1000 / frequency.QuadPart;
#else
    struct timespec now;
    clock_gettime(CLOCK_MONOTONIC, &now);
    return (uint64_t)now.tv_sec * 1000 + (uint64_t)now.tv_nsec / 1000000;
#endif
}

static void fail(Engine *engine, const char *reason) {
    if (!engine->failure) engine->failure = reason;
}

static int interrupted(JSRuntime *runtime, void *opaque) {
    (void)runtime;
    Engine *engine = opaque;
    if (atomic_load_explicit(&engine->cancelled, memory_order_relaxed)) fail(engine, "cancelled");
    if (engine->active && monotonic_ms() >= engine->deadline) fail(engine, "timeout");
    return engine->failure != NULL;
}

static void discard_exception(Engine *engine) {
    JSValue error = JS_GetException(engine->context);
    JS_FreeValue(engine->context, error);
    if (!engine->failure) fail(engine, "script");
}

static JSValue encode(Engine *engine, JSValueConst value) {
    engine->serializing = 1;
    JSValue encoded = JS_JSONStringify(engine->context, value, JS_UNDEFINED, JS_UNDEFINED);
    engine->serializing = 0;
    if (JS_IsUndefined(encoded)) return JS_NewString(engine->context, "null");
    return encoded;
}

static void release_request(Engine *engine, Request *request) {
    if (!request->used) return;
    JS_FreeValue(engine->context, request->method);
    JS_FreeValue(engine->context, request->arguments);
    JS_FreeValue(engine->context, request->resolve);
    JS_FreeValue(engine->context, request->reject);
    request->used = 0;
}

static JSValue host_request(JSContext *context, JSValueConst receiver, int count, JSValueConst *arguments) {
    (void)receiver;
    Engine *engine = JS_GetContextOpaque(context);
    if (!engine->active || engine->serializing || engine->failure)
        return JS_ThrowTypeError(context, "Host request outside an active source operation");
    if (count != 2 || !JS_IsString(arguments[0])) return JS_ThrowTypeError(context, "Invalid host request");
    size_t method_size;
    const char *method = JS_ToCStringLen(context, &method_size, arguments[0]);
    if (!method) return JS_EXCEPTION;
    int valid = method_size >= 1 && method_size <= 64;
    for (size_t i = 0; i < method_size && valid; i++) {
        char c = method[i];
        valid = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_' || c == '-' || c == '.';
    }
    JS_FreeCString(context, method);
    if (!valid) return JS_ThrowTypeError(context, "Invalid host method");
    Request *request = NULL;
    for (int i = 0; i < MAX_PENDING && !request; i++) if (!engine->requests[i].used) request = &engine->requests[i];
    if (!request || engine->request_count >= MAX_REQUESTS) {
        fail(engine, "limit");
        return JS_ThrowRangeError(context, "Source request limit");
    }
    JSValue json = encode(engine, arguments[1]);
    if (JS_IsException(json)) return json;
    size_t size;
    const char *bytes = JS_ToCStringLen(context, &size, json);
    if (!bytes) { JS_FreeValue(context, json); return JS_EXCEPTION; }
    JS_FreeCString(context, bytes);
    if (size > MAX_WIRE / 2) { JS_FreeValue(context, json); return JS_ThrowRangeError(context, "Source request byte limit"); }
    JSValue callbacks[2] = { JS_UNDEFINED, JS_UNDEFINED };
    JSValue promise = JS_NewPromiseCapability(context, callbacks);
    if (JS_IsException(promise)) {
        JS_FreeValue(context, json);
        JS_FreeValue(context, callbacks[0]); JS_FreeValue(context, callbacks[1]);
        return promise;
    }
    request->id = ++engine->next_id;
    request->used = 1; request->sent = 0;
    request->method = JS_DupValue(context, arguments[0]);
    request->arguments = json; request->resolve = callbacks[0]; request->reject = callbacks[1];
    engine->request_count++;
    return promise;
}

static JSModuleDef *deny_module(JSContext *context, const char *name, void *opaque) {
    (void)name; (void)opaque;
    JS_ThrowReferenceError(context, "Source modules are unavailable");
    return NULL;
}

static void rejection(JSContext *context, JSValueConst promise, JSValueConst reason, JS_BOOL handled, void *opaque) {
    (void)reason;
    Engine *engine = opaque;
    for (int i = 0; i < engine->unhandled_count; i++) {
        if (JS_VALUE_GET_PTR(engine->unhandled[i]) == JS_VALUE_GET_PTR(promise)) {
            if (handled) {
                JS_FreeValue(context, engine->unhandled[i]);
                engine->unhandled[i] = engine->unhandled[--engine->unhandled_count];
            }
            return;
        }
    }
    if (!handled) {
        if (engine->unhandled_count == MAX_PENDING) fail(engine, "limit");
        else engine->unhandled[engine->unhandled_count++] = JS_DupValue(context, promise);
    }
}

static void throw_java(JNIEnv *env, const char *type, const char *message) {
    jclass klass = (*env)->FindClass(env, type);
    if (klass) (*env)->ThrowNew(env, klass, message);
}

static char *input(JNIEnv *env, jbyteArray data, int limit, jsize *length) {
    if (!data || (*length = (*env)->GetArrayLength(env, data)) > limit) {
        throw_java(env, "java/lang/IllegalArgumentException", "Native source byte limit");
        return NULL;
    }
    char *bytes = malloc((size_t)*length + 1);
    if (!bytes) { throw_java(env, "java/lang/OutOfMemoryError", "Native source allocation failed"); return NULL; }
    (*env)->GetByteArrayRegion(env, data, 0, *length, (jbyte *)bytes);
    if ((*env)->ExceptionCheck(env)) { free(bytes); return NULL; }
    bytes[*length] = 0;
    return bytes;
}

static jbyteArray output(JNIEnv *env, const char *data, size_t size) {
    jbyteArray result = (*env)->NewByteArray(env, (jsize)size);
    if (result) (*env)->SetByteArrayRegion(env, result, 0, (jsize)size, (const jbyte *)data);
    return result;
}

static jbyteArray error_output(JNIEnv *env, Engine *engine) {
    const char *reason = engine->failure ? engine->failure : "script";
    char json[128];
    int size = snprintf(json, sizeof(json), "{\"status\":\"error\",\"reason\":\"%s\",\"requests\":[]}", reason);
    return output(env, json, (size_t)size);
}

static int property(Engine *engine, JSValueConst object, const char *key, JSValue value) {
    if (JS_IsException(value) || JS_SetPropertyStr(engine->context, object, key, value) < 0) {
        fail(engine, "memory");
        return 0;
    }
    return 1;
}

static Engine *handle(JNIEnv *env, jlong value) {
    if (!value) throw_java(env, "java/lang/IllegalStateException", "Source runtime is closed");
    return (Engine *)(intptr_t)value;
}

static JSValue html_text(JSContext *context, JSValueConst receiver, int count, JSValueConst *arguments) {
    (void)receiver;
    Engine *engine = JS_GetContextOpaque(context);
    if (!engine->active || interrupted(engine->runtime, engine))
        return JS_ThrowTypeError(context, "Source HTML request outside an active operation");
    if (count != 2 || !JS_IsString(arguments[0]) || !JS_IsBool(arguments[1]))
        return JS_ThrowTypeError(context, "Invalid source HTML request");
    size_t size;
    const char *bytes = JS_ToCStringLen(context, &size, arguments[0]);
    if (!bytes) return JS_EXCEPTION;
    if (size > 4 * 1024 * 1024) {
        JS_FreeCString(context, bytes);
        return JS_ThrowRangeError(context, "Source HTML byte limit");
    }
    JNIEnv *env = engine->env;
    jbyteArray input_bytes = output(env, bytes, size);
    JS_FreeCString(context, bytes);
    if (!input_bytes) goto java_error;
    jbyteArray result = (*env)->CallObjectMethod(env, engine->host, engine->html_method,
        input_bytes, (jboolean)JS_ToBool(context, arguments[1]));
    (*env)->DeleteLocalRef(env, input_bytes);
    if ((*env)->ExceptionCheck(env) || !result) {
        if (result) (*env)->DeleteLocalRef(env, result);
        goto java_error;
    }
    jsize length;
    char *text = input(env, result, 4 * 1024 * 1024, &length);
    (*env)->DeleteLocalRef(env, result);
    if (!text) goto java_error;
    JSValue value = JS_NewStringLen(context, text, (size_t)length);
    free(text);
    if (interrupted(engine->runtime, engine)) {
        JS_FreeValue(context, value);
        return JS_ThrowInternalError(context, "Source HTML request interrupted");
    }
    return value;
 java_error:
    // The Java parser exposes no exception text or application authority to source code.
    if ((*env)->ExceptionCheck(env)) (*env)->ExceptionClear(env);
    return JS_ThrowRangeError(context, "Source HTML conversion failed");
}

JNIEXPORT jlong JNICALL Java_com_anilili_data_extensions_QuickJsNative_create(JNIEnv *env, jobject self, jint memory) {
    (void)self;
    if (memory < 1024 * 1024 || memory > 64 * 1024 * 1024) {
        throw_java(env, "java/lang/IllegalArgumentException", "Invalid source heap limit"); return 0;
    }
    Engine *engine = calloc(1, sizeof(*engine));
    if (!engine) return 0;
    atomic_init(&engine->cancelled, 0);
    engine->result = JS_UNDEFINED;
    engine->runtime = JS_NewRuntime();
    if (!engine->runtime) { free(engine); return 0; }
    JS_SetMemoryLimit(engine->runtime, (size_t)memory);
    JS_SetMaxStackSize(engine->runtime, 256 * 1024);
    JS_SetCanBlock(engine->runtime, 0);
    JS_SetInterruptHandler(engine->runtime, interrupted, engine);
    JS_SetModuleLoaderFunc(engine->runtime, NULL, deny_module, NULL);
    engine->context = JS_NewContext(engine->runtime);
    if (!engine->context) { JS_FreeRuntime(engine->runtime); free(engine); return 0; }
    engine->env = env;
    engine->host = (*env)->NewGlobalRef(env, self);
    jclass host_class = engine->host ? (*env)->GetObjectClass(env, self) : NULL;
    engine->html_method = host_class ? (*env)->GetMethodID(env, host_class, "extractHtml", "([BZ)[B") : NULL;
    if (host_class) (*env)->DeleteLocalRef(env, host_class);
    if (!engine->host || !engine->html_method) {
        if (engine->host) (*env)->DeleteGlobalRef(env, engine->host);
        JS_FreeContext(engine->context); JS_FreeRuntime(engine->runtime); free(engine); return 0;
    }
    JS_SetContextOpaque(engine->context, engine);
    JS_SetHostPromiseRejectionTracker(engine->runtime, rejection, engine);
    JSValue global = JS_GetGlobalObject(engine->context);
    JSValue function = JS_NewCFunction(engine->context, host_request, "__anilifeHost", 2);
    int defined = JS_IsException(global) || JS_IsException(function) ? -1 :
        JS_DefinePropertyValueStr(engine->context, global, "__anilifeHost", function, JS_PROP_ENUMERABLE);
    if (JS_IsException(global)) JS_FreeValue(engine->context, function);
    JSValue html_function = JS_NewCFunction(engine->context, html_text, "__anilifeHtmlText", 2);
    if (JS_IsException(html_function) || JS_IsException(global)) {
        JS_FreeValue(engine->context, html_function); defined = -1;
    } else if (JS_DefinePropertyValueStr(engine->context, global, "__anilifeHtmlText", html_function, JS_PROP_ENUMERABLE) < 0) defined = -1;
    JS_FreeValue(engine->context, global);
    if (defined < 0) {
        (*env)->DeleteGlobalRef(env, engine->host);
        JS_FreeContext(engine->context); JS_FreeRuntime(engine->runtime); free(engine); return 0;
    }
    return (jlong)(intptr_t)engine;
}

JNIEXPORT void JNICALL Java_com_anilili_data_extensions_QuickJsNative_begin(JNIEnv *env, jobject self, jlong value, jbyteArray code, jint timeout) {
    (void)self;
    Engine *engine = handle(env, value);
    if (!engine) return;
    if (engine->active || engine->failure || timeout < 1 || timeout > 60000) {
        throw_java(env, "java/lang/IllegalStateException", "Invalid source operation"); return;
    }
    jsize size;
    char *bytes = input(env, code, MAX_SCRIPT, &size);
    if (!bytes) return;
    engine->active = 1; engine->request_count = 0; engine->next_id = 0;
    engine->deadline = monotonic_ms() + (uint64_t)timeout;
    JS_UpdateStackTop(engine->runtime);
    if (!interrupted(engine->runtime, engine)) {
        engine->result = JS_Eval(engine->context, bytes, (size_t)size, "source.js", JS_EVAL_TYPE_GLOBAL);
        if (JS_IsException(engine->result)) { engine->result = JS_UNDEFINED; discard_exception(engine); }
    }
    free(bytes);
}

JNIEXPORT jbyteArray JNICALL Java_com_anilili_data_extensions_QuickJsNative_step(JNIEnv *env, jobject self, jlong value) {
    (void)self;
    Engine *engine = handle(env, value);
    if (!engine) return NULL;
    if (!engine->active) { throw_java(env, "java/lang/IllegalStateException", "No active source operation"); return NULL; }
    JS_UpdateStackTop(engine->runtime);
    interrupted(engine->runtime, engine);
    for (int i = 0; i < 64 && !engine->failure && JS_IsJobPending(engine->runtime); i++) {
        JSContext *context;
        if (JS_ExecutePendingJob(engine->runtime, &context) < 0) discard_exception(engine);
        interrupted(engine->runtime, engine);
    }
    if (engine->failure) return error_output(env, engine);
    int pending = 0;
    for (int i = 0; i < MAX_PENDING; i++) pending += engine->requests[i].used;
    int state = JS_PromiseState(engine->context, engine->result);
    if (state == JS_PROMISE_REJECTED) { fail(engine, "script"); return error_output(env, engine); }
    int complete = state != JS_PROMISE_PENDING && pending == 0 && !JS_IsJobPending(engine->runtime);
    JSContext *context = engine->context;
    JSValue root = JS_NewObjectProto(context, JS_NULL);
    if (JS_IsException(root)) { fail(engine, "memory"); return error_output(env, engine); }
    int valid = property(engine, root, "status", JS_NewString(context, complete ? "complete" : "pending"));
    JSValue requests = JS_NewArray(context);
    if (JS_IsException(requests)) { JS_FreeValue(context, root); fail(engine, "memory"); return error_output(env, engine); }
    if (JS_SetPrototype(context, requests, JS_NULL) < 0) valid = 0;
    uint32_t index = 0;
    for (int i = 0; i < MAX_PENDING; i++) {
        Request *request = &engine->requests[i];
        if (!request->used || request->sent) continue;
        JSValue row = JS_NewObjectProto(context, JS_NULL);
        if (JS_IsException(row)) { valid = 0; break; }
        valid &= property(engine, row, "id", JS_NewInt32(context, request->id));
        valid &= property(engine, row, "method", JS_DupValue(context, request->method));
        valid &= property(engine, row, "arguments", JS_DupValue(context, request->arguments));
        if (JS_SetPropertyUint32(context, requests, index++, row) < 0) valid = 0;
        request->sent = 1;
    }
    valid &= property(engine, root, "requests", requests);
    if (!valid) { JS_FreeValue(context, root); fail(engine, "memory"); return error_output(env, engine); }
    if (complete) {
        if (engine->unhandled_count) { JS_FreeValue(context, root); fail(engine, "script"); return error_output(env, engine); }
        JSValue result = state == JS_PROMISE_FULFILLED ? JS_PromiseResult(context, engine->result) : JS_DupValue(context, engine->result);
        JSValue encoded = encode(engine, result);
        JS_FreeValue(context, result);
        if (JS_IsException(encoded) || JS_IsJobPending(engine->runtime)) {
            JS_FreeValue(context, encoded); JS_FreeValue(context, root);
            discard_exception(engine); return error_output(env, engine);
        }
        if (!property(engine, root, "value", encoded)) { JS_FreeValue(context, root); return error_output(env, engine); }
    }
    JSValue encoded = encode(engine, root);
    JS_FreeValue(context, root);
    if (JS_IsException(encoded)) { discard_exception(engine); return error_output(env, engine); }
    size_t size;
    const char *bytes = JS_ToCStringLen(context, &size, encoded);
    if (!bytes || size > MAX_WIRE) {
        if (bytes) JS_FreeCString(context, bytes);
        JS_FreeValue(context, encoded); fail(engine, "limit"); return error_output(env, engine);
    }
    interrupted(engine->runtime, engine);
    if (engine->failure) {
        JS_FreeCString(context, bytes); JS_FreeValue(context, encoded); return error_output(env, engine);
    }
    jbyteArray response = output(env, bytes, size);
    JS_FreeCString(context, bytes); JS_FreeValue(context, encoded);
    if (complete) {
        JS_FreeValue(context, engine->result); engine->result = JS_UNDEFINED; engine->active = 0;
    }
    return response;
}

JNIEXPORT void JNICALL Java_com_anilili_data_extensions_QuickJsNative_respond(JNIEnv *env, jobject self, jlong value, jint id, jbyteArray data, jboolean rejected) {
    (void)self;
    Engine *engine = handle(env, value);
    if (!engine) return;
    Request *request = NULL;
    for (int i = 0; i < MAX_PENDING; i++) if (engine->requests[i].used && engine->requests[i].sent && engine->requests[i].id == id) request = &engine->requests[i];
    if (!engine->active || engine->failure || !request) {
        throw_java(env, "java/lang/IllegalArgumentException", "Unknown source response"); return;
    }
    interrupted(engine->runtime, engine);
    if (engine->failure) return;
    jsize size;
    char *bytes = input(env, data, MAX_WIRE, &size);
    if (!bytes) return;
    JS_UpdateStackTop(engine->runtime);
    JSValue response = JS_ParseJSON(engine->context, bytes, (size_t)size, "response.json");
    free(bytes);
    if (JS_IsException(response)) { discard_exception(engine); return; }
    JSValue callback = JS_DupValue(engine->context, rejected ? request->reject : request->resolve);
    release_request(engine, request);
    JSValue result = JS_Call(engine->context, callback, JS_UNDEFINED, 1, &response);
    JS_FreeValue(engine->context, callback); JS_FreeValue(engine->context, response);
    if (JS_IsException(result)) discard_exception(engine);
    else JS_FreeValue(engine->context, result);
}

JNIEXPORT void JNICALL Java_com_anilili_data_extensions_QuickJsNative_interrupt(JNIEnv *env, jobject self, jlong value) {
    (void)self;
    Engine *engine = handle(env, value);
    if (engine) atomic_store_explicit(&engine->cancelled, 1, memory_order_relaxed);
}

JNIEXPORT jlong JNICALL Java_com_anilili_data_extensions_QuickJsNative_memoryUsage(JNIEnv *env, jobject self, jlong value) {
    (void)self;
    Engine *engine = handle(env, value);
    if (!engine) return 0;
    JSMemoryUsage usage;
    JS_ComputeMemoryUsage(engine->runtime, &usage);
    return (jlong)usage.malloc_size;
}

JNIEXPORT void JNICALL Java_com_anilili_data_extensions_QuickJsNative_dispose(JNIEnv *env, jobject self, jlong value) {
    (void)env; (void)self;
    Engine *engine = (Engine *)(intptr_t)value;
    if (!engine) return;
    JS_SetHostPromiseRejectionTracker(engine->runtime, NULL, NULL);
    for (int i = 0; i < MAX_PENDING; i++) release_request(engine, &engine->requests[i]);
    for (int i = 0; i < engine->unhandled_count; i++) JS_FreeValue(engine->context, engine->unhandled[i]);
    JS_FreeValue(engine->context, engine->result);
    JS_FreeContext(engine->context);
    JS_RunGC(engine->runtime);
    JS_FreeRuntime(engine->runtime);
    (*env)->DeleteGlobalRef(env, engine->host);
    free(engine);
}
