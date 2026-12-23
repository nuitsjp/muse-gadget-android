#include <jni.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include <stdlib.h>
#include <fcntl.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include "ww_runner.h"

typedef struct muse_ww_resampler muse_ww_resampler_t;
muse_ww_resampler_t *muse_ww_resampler_create(void);
void muse_ww_resampler_destroy(muse_ww_resampler_t *r);
void muse_ww_resampler_reset(muse_ww_resampler_t *r);
size_t muse_ww_resampler_feed(muse_ww_resampler_t *r, const int16_t *in, size_t n, int16_t *out);

typedef struct {
    ww_runner_t *runner;
    muse_ww_resampler_t *resampler;
    float peak_score;
    uint8_t *model; /* ww_runner borrows this until destroy. */
} jni_ww_ctx_t;

static void on_score_cb(void *user_ctx, float probability) {
    jni_ww_ctx_t *ctx = (jni_ww_ctx_t *)user_ctx;
    if (ctx != NULL && probability > ctx->peak_score) {
        ctx->peak_score = probability;
    }
}

/* Open once, without blocking on special files. Zero bytes would select the bundled model. */
static size_t read_model(JNIEnv *env, jbyteArray path, jni_ww_ctx_t *ctx) {
    jsize n = (*env)->GetArrayLength(env, path);
    if (n < 1 || n >= 4096) return 0;
    char name[4096];
    (*env)->GetByteArrayRegion(env, path, 0, n, (jbyte *)name);
    if ((*env)->ExceptionCheck(env) || memchr(name, 0, (size_t)n)) return 0;
    name[n] = 0;
    int fd = open(name, O_RDONLY | O_NONBLOCK | O_CLOEXEC);
    if (fd < 0) return 0;
    struct stat st;
    size_t size = 0;
    if (fstat(fd, &st) == 0 && S_ISREG(st.st_mode) && st.st_size > 0 && st.st_size <= 4 * 1024 * 1024) {
        size_t expected = (size_t)st.st_size;
        ctx->model = malloc(expected);
        if (ctx->model) {
            while (size < expected) {
                ssize_t count = read(fd, ctx->model + size, expected - size);
                if (count <= 0) break;
                size += (size_t)count;
            }
            uint8_t extra;
            if (size != expected || read(fd, &extra, 1) != 0) size = 0;
        }
    }
    close(fd);
    return size;
}

JNIEXPORT jlong JNICALL
Java_jp_nuits_muse_wakeword_MuseWakeWordNative_nativeCreate(
    JNIEnv *env,
    jclass clazz,
    jint sensitivity,
    jbyteArray model_path
) {
    (void)clazz;
    if (sensitivity < WW_SENSITIVITY_LOW || sensitivity > WW_SENSITIVITY_HIGH) {
        return 0;
    }
    jni_ww_ctx_t *ctx = (jni_ww_ctx_t *)calloc(1, sizeof(jni_ww_ctx_t));
    if (ctx == NULL) {
        return 0;
    }
    size_t size = model_path ? read_model(env, model_path, ctx) : 0;
    if (model_path && !size) {
        free(ctx->model);
        free(ctx);
        return 0;
    }
    ww_config_t cfg = {
        .model = ctx->model,
        .model_len = size,
        .sample_rate_hz = 16000,
        .sensitivity = (ww_sensitivity_t)sensitivity,
        .vad = WW_VAD_ENERGY,
    };
    ctx->runner = ww_runner_create(&cfg);
    if (ctx->runner == NULL) {
        free(ctx->model);
        free(ctx);
        return 0;
    }
    ctx->resampler = muse_ww_resampler_create();
    if (ctx->resampler == NULL) {
        ww_runner_destroy(ctx->runner);
        free(ctx->model);
        free(ctx);
        return 0;
    }
    ww_runner_set_score_hook(ctx->runner, on_score_cb, ctx);
    return (jlong)(uintptr_t)ctx;
}

JNIEXPORT void JNICALL
Java_jp_nuits_muse_wakeword_MuseWakeWordNative_nativeDestroy(
    JNIEnv *env,
    jclass clazz,
    jlong handle
) {
    (void)env;
    (void)clazz;
    jni_ww_ctx_t *ctx = (jni_ww_ctx_t *)(uintptr_t)handle;
    if (ctx == NULL) {
        return;
    }
    if (ctx->resampler != NULL) {
        muse_ww_resampler_destroy(ctx->resampler);
        ctx->resampler = NULL;
    }
    if (ctx->runner != NULL) {
        ww_runner_destroy(ctx->runner);
        ctx->runner = NULL;
    }
    free(ctx->model);
    free(ctx);
}

JNIEXPORT jboolean JNICALL
Java_jp_nuits_muse_wakeword_MuseWakeWordNative_nativeReset(
    JNIEnv *env,
    jclass clazz,
    jlong handle
) {
    (void)env;
    (void)clazz;
    jni_ww_ctx_t *ctx = (jni_ww_ctx_t *)(uintptr_t)handle;
    if (ctx == NULL || ctx->runner == NULL || ctx->resampler == NULL) {
        return JNI_FALSE;
    }
    muse_ww_resampler_reset(ctx->resampler);
    ww_runner_reset(ctx->runner);
    ctx->peak_score = 0.0f;
    return ww_runner_ok(ctx->runner) ? JNI_TRUE : JNI_FALSE;
}

/*
 * Feeds 24 kHz mono signed 16-bit PCM frames, resamples to 16 kHz in native C,
 * and runs ExecuTorch + ESP-NN wake-word detection.
 * Returns: 1 = wake detected, 0 = no wake, -1 = error.
 */
JNIEXPORT jint JNICALL
Java_jp_nuits_muse_wakeword_MuseWakeWordNative_nativeFeed24k(
    JNIEnv *env,
    jclass clazz,
    jlong handle,
    jshortArray pcm24k,
    jint frames
) {
    (void)clazz;
    jni_ww_ctx_t *ctx = (jni_ww_ctx_t *)(uintptr_t)handle;
    if (ctx == NULL || ctx->runner == NULL || ctx->resampler == NULL || pcm24k == NULL || frames < 0) {
        return -1;
    }
    if (frames == 0) {
        return 0;
    }
    jsize len = (*env)->GetArrayLength(env, pcm24k);
    if (frames > len) {
        return -1;
    }
    jshort *in_ptr = (*env)->GetShortArrayElements(env, pcm24k, NULL);
    if (in_ptr == NULL) {
        return -1;
    }

    int16_t stack_out[1600];
    int result = 0;
    int offset = 0;
    while (offset < frames) {
        int chunk = frames - offset;
        if (chunk > 2394) {
            chunk = 2394; /* <= 1597 output samples at 2:3 ratio */
        }
        size_t n16 = muse_ww_resampler_feed(
            ctx->resampler,
            (const int16_t *)(in_ptr + offset),
            (size_t)chunk,
            stack_out
        );
        if (n16 > 0) {
            ww_event_t ev = ww_runner_feed(ctx->runner, stack_out, n16);
            if (ev == WW_EVENT_WAKE) {
                result = 1;
            }
            if (!ww_runner_ok(ctx->runner)) {
                result = -1;
                break;
            }
        }
        offset += chunk;
    }

    (*env)->ReleaseShortArrayElements(env, pcm24k, in_ptr, JNI_ABORT);
    return result;
}

JNIEXPORT jfloat JNICALL
Java_jp_nuits_muse_wakeword_MuseWakeWordNative_nativeTakePeakScore(
    JNIEnv *env,
    jclass clazz,
    jlong handle
) {
    (void)env;
    (void)clazz;
    jni_ww_ctx_t *ctx = (jni_ww_ctx_t *)(uintptr_t)handle;
    if (ctx == NULL) {
        return 0.0f;
    }
    float score = ctx->peak_score;
    ctx->peak_score = 0.0f;
    return score;
}
