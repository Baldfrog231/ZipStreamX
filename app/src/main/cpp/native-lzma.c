/* Native LZMA1/LZMA2 + BCJ/Delta decoder (liblzma) for ZipStreamX .7z entries.
 *
 * The filter chain is supplied by Java in decode order (first filter applied
 * to the packed stream first), mirroring commons-compress's ordered coders.
 * Input is pulled from a Java InputStream on demand; output is written into a
 * caller-supplied byte[]. Return values of fill: >=0 bytes produced,
 * -1 clean stream end, -1000-ret for a liblzma error, -2000 for truncated input.
 */
#include <jni.h>
#include <lzma.h>
#include <stdlib.h>
#include <string.h>

typedef struct {
    lzma_stream strm;
    void *inbuf;          /* malloc'd refill buffer */
    size_t in_capacity;
    void **options;       /* per-filter malloc'd options to free later */
    int option_count;
    int ended;
    int input_eof;
} narrow_ctx;

static uint32_t le32(const unsigned char *p) {
    return (uint32_t)p[0] | ((uint32_t)p[1] << 8) | ((uint32_t)p[2] << 16) | ((uint32_t)p[3] << 24);
}

/* LZMA2 dictionary size from the 7z one-byte encoding. */
static uint32_t lzma2_dict_size(unsigned char b) {
    if (b > 40) return UINT32_MAX;
    return (uint32_t)(2u | (b & 1u)) << (b / 2 + 11);
}

static void *make_options(lzma_vli id, const unsigned char *props, jsize props_len) {
    if (id == LZMA_FILTER_LZMA1) {
        if (props_len < 5) return NULL;
        lzma_options_lzma *o = calloc(1, sizeof(*o));
        if (!o) return NULL;
        lzma_lzma_preset(o, 6);
        unsigned d = props[0];
        o->lc = d % 9;
        d /= 9;
        o->lp = d % 5;
        o->pb = d / 5;
        o->dict_size = le32(props + 1);
        if (o->dict_size == 0) o->dict_size = 4096;
        return o;
    }
    if (id == LZMA_FILTER_LZMA2) {
        lzma_options_lzma *o = calloc(1, sizeof(*o));
        if (!o) return NULL;
        lzma_lzma_preset(o, 6);
        o->dict_size = props_len >= 1 ? lzma2_dict_size(props[0]) : (1u << 23);
        if (o->dict_size == UINT32_MAX) { free(o); return NULL; }
        return o;
    }
    if (id == LZMA_FILTER_DELTA) {
        lzma_options_delta *o = calloc(1, sizeof(*o));
        if (!o) return NULL;
        o->dist = props_len >= 1 ? (uint32_t)props[0] + 1 : 1;
        return o;
    }
    /* BCJ filters (LZMA_FILTER_X86/POWERPC/IA64/ARM/ARMTHUMB/SPARC) */
    lzma_options_bcj *o = calloc(1, sizeof(*o));
    if (!o) return NULL;
    o->start_offset = props_len >= 4 ? le32(props) : 0;
    return o;
}

JNIEXPORT jlong JNICALL
Java_dev_minis_zipstreamx_NativeLzma_nativeCreate(JNIEnv *env, jclass clazz,
                                                   jlongArray filterIds,
                                                   jobjectArray filterProps) {
    (void)clazz;
    jsize count = filterIds ? (*env)->GetArrayLength(env, filterIds) : 0;
    narrow_ctx *ctx = calloc(1, sizeof(*ctx));
    if (!ctx) return 0;
    ctx->strm = (lzma_stream)LZMA_STREAM_INIT;
    ctx->in_capacity = 65536;
    ctx->inbuf = malloc(ctx->in_capacity);
    ctx->options = calloc(count > 0 ? count : 1, sizeof(void *));
    ctx->option_count = count;
    lzma_filter *filters = calloc(count + 1, sizeof(lzma_filter));
    if (!ctx->inbuf || !ctx->options || !filters) {
        free(ctx->inbuf); free(ctx->options); free(filters); free(ctx);
        return 0;
    }
    jlong *ids = NULL;
    if (count > 0) {
        ids = (*env)->GetLongArrayElements(env, filterIds, NULL);
        if (!ids) { free(ctx->inbuf); free(ctx->options); free(filters); free(ctx); return 0; }
    }
    int ok = 1;
    for (jsize i = 0; i < count; i++) {
        unsigned char props_buf[16];
        jsize plen = 0;
        if (filterProps) {
            jobject p = (*env)->GetObjectArrayElement(env, filterProps, i);
            if (p) {
                plen = (*env)->GetArrayLength(env, (jbyteArray)p);
                if (plen > (jsize)sizeof(props_buf)) plen = sizeof(props_buf);
                if (plen > 0) (*env)->GetByteArrayRegion(env, (jbyteArray)p, 0, plen, (jbyte *)props_buf);
                (*env)->DeleteLocalRef(env, p);
            }
        }
        filters[i].id = (lzma_vli)ids[i];
        filters[i].options = make_options(filters[i].id, props_buf, plen);
        ctx->options[i] = filters[i].options;
        /* Copy/unknown filters are mapped away in Java; NULL options is only
           valid for filters that take none, which our mapping never emits. */
        if (!filters[i].options) ok = 0;
    }
    filters[count].id = UINT64_MAX;
    filters[count].options = NULL;
    if (ids) (*env)->ReleaseLongArrayElements(env, filterIds, ids, JNI_ABORT);
    lzma_ret ret = ok ? lzma_raw_decoder(&ctx->strm, filters) : LZMA_OPTIONS_ERROR;
    free(filters);
    if (ret != LZMA_OK) {
        for (jsize i = 0; i < count; i++) free(ctx->options[i]);
        free(ctx->options); free(ctx->inbuf); free(ctx);
        return 0;
    }
    return (jlong)(uintptr_t)ctx;
}

JNIEXPORT jint JNICALL
Java_dev_minis_zipstreamx_NativeLzma_nativeFill(JNIEnv *env, jclass clazz, jlong handle,
                                                 jobject input, jbyteArray scratch,
                                                 jbyteArray out, jint off, jint len) {
    (void)clazz;
    narrow_ctx *ctx = (narrow_ctx *)(uintptr_t)handle;
    if (!ctx || ctx->ended) return -1;
    jclass inputClass = (*env)->GetObjectClass(env, input);
    jmethodID readMethod = (*env)->GetMethodID(env, inputClass, "read", "([B)I");
    if (!readMethod) { (*env)->DeleteLocalRef(env, inputClass); return -2000; }
    jbyte *outBuf = (*env)->GetByteArrayElements(env, out, NULL);
    if (!outBuf) { (*env)->DeleteLocalRef(env, inputClass); return -2000; }
    ctx->strm.next_out = (uint8_t *)(outBuf + off);
    ctx->strm.avail_out = (size_t)len;
    jint result = 0;
    for (;;) {
        if (ctx->strm.avail_in == 0 && !ctx->input_eof) {
            jint n = (*env)->CallIntMethod(env, input, readMethod, scratch);
            if ((*env)->ExceptionCheck(env)) {
                (*env)->ExceptionDescribe(env);
                (*env)->ExceptionClear(env);
                result = -2000;
                break;
            }
            if (n < 0) {
                ctx->input_eof = 1;
            } else if (n > 0) {
                jsize cap = (*env)->GetArrayLength(env, scratch);
                if (n > cap) n = cap;
                (*env)->GetByteArrayRegion(env, scratch, 0, n, (jbyte *)ctx->inbuf);
                ctx->strm.next_in = (const uint8_t *)ctx->inbuf;
                ctx->strm.avail_in = (size_t)n;
            }
        }
        if (ctx->strm.avail_in == 0 && ctx->input_eof) {
            /* No more codes to run: report truncation unless already ended. */
            result = (size_t)len - ctx->strm.avail_out > 0
                         ? (jint)((size_t)len - ctx->strm.avail_out)
                         : -2000;
            break;
        }
        lzma_action action = ctx->input_eof ? LZMA_FINISH : LZMA_RUN;
        lzma_ret ret = lzma_code(&ctx->strm, action);
        size_t produced = (size_t)len - ctx->strm.avail_out;
        if (ret == LZMA_STREAM_END) {
            ctx->ended = 1;
            result = produced > 0 ? (jint)produced : -1;
            break;
        }
        if (ret != LZMA_OK) {
            result = produced > 0 ? (jint)produced : (jint)(-1000 - (int)ret);
            break;
        }
        if (produced > 0) { result = (jint)produced; break; }
        if (ctx->strm.avail_in == 0 && ctx->input_eof) {
            result = -2000;
            break;
        }
        /* produced == 0 and more input needed: loop to refill. */
    }
    (*env)->ReleaseByteArrayElements(env, out, outBuf, 0);
    (*env)->DeleteLocalRef(env, inputClass);
    return result;
}

JNIEXPORT void JNICALL
Java_dev_minis_zipstreamx_NativeLzma_nativeDestroy(JNIEnv *env, jclass clazz, jlong handle) {
    (void)env; (void)clazz;
    narrow_ctx *ctx = (narrow_ctx *)(uintptr_t)handle;
    if (!ctx) return;
    lzma_end(&ctx->strm);
    /* Options must outlive the stream (liblzma may reference them); free now. */
    for (int i = 0; i < ctx->option_count; i++) free(ctx->options[i]);
    free(ctx->options);
    free(ctx->inbuf);
    free(ctx);
}
