#define _GNU_SOURCE
#include <android/log.h>
#include <errno.h>
#include <jni.h>
#include <pthread.h>
#include <sched.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#include "tinyasr.h"

#define LOG_TAG "TinyAsrJni"
#define MAX_ASR_THREADS 4
#define PUSH_CHUNK_SAMPLES 80000

static pthread_once_t g_cpu_once = PTHREAD_ONCE_INIT;
static cpu_set_t g_big_mask;
static int g_has_big_mask = 0;
static int g_big_count = 1;

static int read_cpu_scores(const char *fmt, int *scores, int max_cpus, int *max_score) {
    int n = 0;
    *max_score = 0;
    for (; n < max_cpus; n++) {
        char path[96];
        snprintf(path, sizeof(path), fmt, n);
        FILE *f = fopen(path, "r");
        if (f == NULL) break;
        if (fscanf(f, "%d", &scores[n]) != 1) scores[n] = 0;
        fclose(f);
        if (scores[n] > *max_score) *max_score = scores[n];
    }
    return n;
}

static void detect_big_cores(void) {
    int cap[CPU_SETSIZE];
    int max_cap = 0;
    int n = read_cpu_scores("/sys/devices/system/cpu/cpu%d/cpu_capacity", cap, CPU_SETSIZE, &max_cap);
    if (n <= 0 || max_cap <= 0) {
        /* Older Android 10 head units (DiLink 3.0 / kernel 4.14) expose cpufreq max freq instead of cpu_capacity. */
        n = read_cpu_scores("/sys/devices/system/cpu/cpu%d/cpufreq/cpuinfo_max_freq", cap, CPU_SETSIZE, &max_cap);
    }
    CPU_ZERO(&g_big_mask);
    g_has_big_mask = 0;
    if (max_cap <= 0 || n <= 0) {
        long online = sysconf(_SC_NPROCESSORS_ONLN);
        if (online <= 0) online = 1;
        g_big_count = online > MAX_ASR_THREADS ? MAX_ASR_THREADS : (int)online;
        return;
    }
    int count90 = 0;
    for (int i = 0; i < n; i++) {
        if ((int64_t)cap[i] * 10 >= (int64_t)max_cap * 9) count90++;
    }
    /* Tri-cluster SoCs (1 prime + 3 perf + 4 little): include perf cores at >= 60% max score. */
    int thresh_num = (count90 >= 2) ? 9 : 6;
    int selected = 0;
    for (int i = 0; i < n; i++) {
        if ((int64_t)cap[i] * 10 >= (int64_t)max_cap * thresh_num) {
            CPU_SET(i, &g_big_mask);
            selected++;
        }
    }
    if (selected <= 0) {
        g_big_count = 1;
        return;
    }
    g_has_big_mask = 1;
    g_big_count = selected > MAX_ASR_THREADS ? MAX_ASR_THREADS : selected;
}

static int pin_to_big_cores(cpu_set_t *prev_mask, int *saved_prev) {
    pthread_once(&g_cpu_once, detect_big_cores);
    if (saved_prev != NULL) *saved_prev = 0;
    if (g_has_big_mask && CPU_COUNT(&g_big_mask) > 0 && prev_mask != NULL && saved_prev != NULL) {
        CPU_ZERO(prev_mask);
        if (sched_getaffinity(0, sizeof(*prev_mask), prev_mask) != 0) {
            __android_log_print(ANDROID_LOG_WARN, LOG_TAG, "sched_getaffinity failed: %d", errno);
            return g_big_count > 0 ? g_big_count : 1;
        }
        if (sched_setaffinity(0, sizeof(g_big_mask), &g_big_mask) == 0) {
            *saved_prev = 1;
        } else {
            __android_log_print(ANDROID_LOG_WARN, LOG_TAG, "sched_setaffinity pin failed: %d", errno);
        }
    }
    return g_big_count > 0 ? g_big_count : 1;
}

static void restore_affinity(const cpu_set_t *prev_mask, int saved_prev) {
    if (saved_prev && sched_setaffinity(0, sizeof(*prev_mask), prev_mask) != 0) {
        __android_log_print(ANDROID_LOG_WARN, LOG_TAG, "sched_setaffinity restore failed: %d", errno);
    }
}

static void set_error(JNIEnv *env, jobjectArray err_out, const char *msg) {
    if (err_out == NULL || msg == NULL) return;
    if ((*env)->GetArrayLength(env, err_out) <= 0) return;
    /* ASCII/basic UTF-8 error text from tinyasr; scrub non-ASCII bytes defensively for NewStringUTF. */
    size_t len = strlen(msg);
    char *safe = (char *)malloc(len + 1);
    if (safe == NULL) return;
    for (size_t i = 0; i < len; i++) {
        unsigned char c = (unsigned char)msg[i];
        safe[i] = (c >= 0x20 && c < 0x7F) ? (char)c : '?';
    }
    safe[len] = '\0';
    jstring jmsg = (*env)->NewStringUTF(env, safe);
    free(safe);
    if (jmsg != NULL) {
        (*env)->SetObjectArrayElement(env, err_out, 0, jmsg);
        (*env)->DeleteLocalRef(env, jmsg);
    }
}

typedef struct {
    char *data;
    size_t len;
    size_t cap;
} str_buf;

static int buf_append(str_buf *b, const char *s, size_t n) {
    if (n == 0) return 1;
    if (b->len + n > b->cap) {
        size_t new_cap = b->cap == 0 ? 512 : b->cap * 2;
        while (new_cap < b->len + n) {
            if (new_cap > (SIZE_MAX / 2)) return 0;
            new_cap *= 2;
        }
        char *next = (char *)realloc(b->data, new_cap);
        if (next == NULL) return 0;
        b->data = next;
        b->cap = new_cap;
    }
    memcpy(b->data + b->len, s, n);
    b->len += n;
    return 1;
}

static int drain_file(tinyasr_file *f, str_buf *out, int *has_items) {
    for (;;) {
        const char *piece = tinyasr_file_next(f);
        if (piece == NULL) return 1;
        size_t plen = strlen(piece);
        /* tinyasr_file_next returns a JSON array "[{...},...]"; strip outer brackets to merge. */
        if (plen < 2 || piece[0] != '[' || piece[plen - 1] != ']') continue;
        const char *inner = piece + 1;
        size_t inner_len = plen - 2;
        while (inner_len > 0 && (*inner == ' ' || *inner == '\t' || *inner == '\n' || *inner == '\r')) {
            inner++;
            inner_len--;
        }
        if (inner_len == 0) continue;
        if (*has_items && !buf_append(out, ",", 1)) return 0;
        if (!buf_append(out, inner, inner_len)) return 0;
        *has_items = 1;
    }
}

JNIEXPORT jint JNICALL
Java_com_bydmate_app_voice_TinyAsrNative_nativeVersion(JNIEnv *env, jclass cls) {
    (void)env;
    (void)cls;
    return (jint)tinyasr_version();
}

JNIEXPORT jlong JNICALL
Java_com_bydmate_app_voice_TinyAsrNative_nativeLoadFile(
    JNIEnv *env,
    jclass cls,
    jstring asr_path,
    jstring vad_path,
    jobjectArray err_out
) {
    (void)cls;
    if (asr_path == NULL || vad_path == NULL) {
        set_error(env, err_out, "null model or vad path");
        return 0;
    }
    const char *asr_c = (*env)->GetStringUTFChars(env, asr_path, NULL);
    const char *vad_c = (*env)->GetStringUTFChars(env, vad_path, NULL);
    if (asr_c == NULL || vad_c == NULL) {
        if (asr_c != NULL) (*env)->ReleaseStringUTFChars(env, asr_path, asr_c);
        if (vad_c != NULL) (*env)->ReleaseStringUTFChars(env, vad_path, vad_c);
        set_error(env, err_out, "GetStringUTFChars failed");
        return 0;
    }
    cpu_set_t prev_mask;
    int saved_prev = 0;
    int threads = pin_to_big_cores(&prev_mask, &saved_prev);
    char err_buf[512];
    err_buf[0] = '\0';
    tinyasr_models *m = tinyasr_load_file(asr_c, vad_c, err_buf, sizeof(err_buf));
    restore_affinity(&prev_mask, saved_prev);
    (*env)->ReleaseStringUTFChars(env, asr_path, asr_c);
    (*env)->ReleaseStringUTFChars(env, vad_path, vad_c);
    if (m == NULL) {
        set_error(env, err_out, err_buf[0] != '\0' ? err_buf : "tinyasr_load_file failed");
        return 0;
    }
    tinyasr_set_threads(m, (uint32_t)threads);
    return (jlong)(uintptr_t)m;
}

JNIEXPORT void JNICALL
Java_com_bydmate_app_voice_TinyAsrNative_nativeFree(JNIEnv *env, jclass cls, jlong handle) {
    (void)env;
    (void)cls;
    if (handle == 0) return;
    tinyasr_free((tinyasr_models *)(uintptr_t)handle);
}

JNIEXPORT jbyteArray JNICALL
Java_com_bydmate_app_voice_TinyAsrNative_nativeTranscribeFile(
    JNIEnv *env,
    jclass cls,
    jlong handle,
    jstring lang,
    jfloatArray pcm,
    jint beam,
    jobjectArray err_out
) {
    (void)cls;
    if (handle == 0 || lang == NULL || pcm == NULL) {
        set_error(env, err_out, "invalid arguments");
        return NULL;
    }
    jsize total = (*env)->GetArrayLength(env, pcm);
    if (total <= 0) {
        jbyteArray empty = (*env)->NewByteArray(env, 2);
        if (empty != NULL) {
            const jbyte brackets[2] = {'[', ']'};
            (*env)->SetByteArrayRegion(env, empty, 0, 2, brackets);
        }
        return empty;
    }
    const char *lang_c = (*env)->GetStringUTFChars(env, lang, NULL);
    if (lang_c == NULL) {
        set_error(env, err_out, "GetStringUTFChars failed");
        return NULL;
    }
    cpu_set_t prev_mask;
    int saved_prev = 0;
    pin_to_big_cores(&prev_mask, &saved_prev);
    char err_buf[512];
    err_buf[0] = '\0';
    uint32_t beam_u = beam > 0 ? (uint32_t)beam : 4u;
    tinyasr_file *f = tinyasr_file_new(
        (const tinyasr_models *)(uintptr_t)handle,
        lang_c,
        beam_u,
        err_buf,
        sizeof(err_buf)
    );
    (*env)->ReleaseStringUTFChars(env, lang, lang_c);
    if (f == NULL) {
        restore_affinity(&prev_mask, saved_prev);
        set_error(env, err_out, err_buf[0] != '\0' ? err_buf : "tinyasr_file_new failed");
        return NULL;
    }

    float *chunk = (float *)malloc((size_t)PUSH_CHUNK_SAMPLES * sizeof(float));
    str_buf out = {NULL, 0, 0};
    int ok = (chunk != NULL) && buf_append(&out, "[", 1);
    int has_items = 0;

    if (ok) {
        jsize offset = 0;
        while (offset < total) {
            jsize n = total - offset;
            if (n > PUSH_CHUNK_SAMPLES) n = PUSH_CHUNK_SAMPLES;
            (*env)->GetFloatArrayRegion(env, pcm, offset, n, chunk);
            if ((*env)->ExceptionCheck(env)) {
                ok = 0;
                break;
            }
            tinyasr_file_push(f, chunk, (size_t)n);
            if (!drain_file(f, &out, &has_items)) {
                ok = 0;
                break;
            }
            offset += n;
        }
    }
    if (ok) {
        tinyasr_file_finish(f);
        ok = drain_file(f, &out, &has_items) && buf_append(&out, "]", 1);
    }

    free(chunk);
    tinyasr_file_free(f);
    restore_affinity(&prev_mask, saved_prev);

    if (!ok) {
        free(out.data);
        set_error(env, err_out, "out of memory or JNI copy failure");
        return NULL;
    }

    jbyteArray result = (*env)->NewByteArray(env, (jsize)out.len);
    if (result != NULL && out.len > 0) {
        (*env)->SetByteArrayRegion(env, result, 0, (jsize)out.len, (const jbyte *)out.data);
    }
    free(out.data);
    return result;
}
