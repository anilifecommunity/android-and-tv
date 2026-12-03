/* Exercise the patched internal allocator itself, with the production engine. */
#include "upstream/quickjs.c"

static void refused(JSContext *context, int element_size, int old_size, int requested) {
    void *array = NULL;
    int size = old_size;
    assert(js_realloc_array(context, &array, element_size, &size, requested) == -1);
    assert(array == NULL && size == old_size);
    JS_FreeValue(context, JS_GetException(context));
}

int main(void) {
    JSRuntime *runtime = JS_NewRuntime();
    assert(runtime);
    JS_SetMemoryLimit(runtime, 8 * 1024 * 1024);
    JSContext *context = JS_NewContext(runtime);
    assert(context);
    void *array = NULL;
    int size = 0;
    assert(js_resize_array(context, &array, sizeof(int), &size, 3) == 0);
    assert(size >= 3);
    int previous_size = size;
    void *previous_array = array;
    assert(js_resize_array(context, &array, sizeof(int), &size, 1) == 0);
    assert(size == previous_size && array == previous_array);
    js_free(context, array);
    /* The unpatched signed multiplication wraps INT32_MAX squared to one byte. */
    refused(context, INT32_MAX, 0, INT32_MAX);
    refused(context, 8, INT32_MAX, INT32_MAX);
    refused(context, 8, 0, 1 << 30);
    refused(context, 0, 0, 1);
    refused(context, 8, -1, 1);
    refused(context, 8, 0, -1);
    JS_FreeContext(context);
    JS_FreeRuntime(runtime);
    return 0;
}
