/*
 * JNI bridge between com.baba.callvault.transcription.TinyAsrNative and the tinyasr C API
 * (https://github.com/dkaraush/tinyasr, GPL-3.0-or-later). Adapted from ampl0/tinyasr's
 * app/src/main/cpp/tinyasr_jni.c (GPL-3.0). Only the whole-file API is bridged: the app
 * transcribes finished recordings.
 *
 * All calls for one models object come from one thread (TinyAsrEngine's own executor).
 */
#define _GNU_SOURCE
#include <android/log.h>
#include <jni.h>
#include <malloc.h>
#include <sched.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "tinyasr.h"

#define TAG "CV:TinyAsr"

/*
 * Pins the calling thread to the fast cores and returns how many there are (0: unknown).
 * "Fast" = cpu_capacity >= 70% of the largest. The reference code used 90%, which on a phone
 * with one prime core (Exynos 1580 in the A56: 1 + 3 Cortex-A720, 4 Cortex-A520) would leave
 * a single thread; 70% keeps all four A720 cores and still leaves the A520 cores to the phone.
 */
static int pin_to_fast_cores(void) {
    static int cap[CPU_SETSIZE];
    int n = 0, max = 0, fast = 0;
    for (; n < CPU_SETSIZE; n++) {
        char path[64];
        snprintf(path, sizeof path, "/sys/devices/system/cpu/cpu%d/cpu_capacity", n);
        FILE *f = fopen(path, "r");
        if (f == NULL) break;
        if (fscanf(f, "%d", &cap[n]) != 1) cap[n] = 0;
        fclose(f);
        if (cap[n] > max) max = cap[n];
    }
    cpu_set_t set;
    CPU_ZERO(&set);
    for (int i = 0; i < n; i++)
        if (max > 0 && cap[i] * 10 >= max * 7) { CPU_SET(i, &set); fast++; }
    if (fast > 0) sched_setaffinity(0, sizeof set, &set);
    return fast;
}

static uint8_t *read_file(const char *path, size_t *len) {
    *len = 0;
    if (path == NULL) return NULL;
    FILE *f = fopen(path, "rb");
    if (f == NULL) return NULL;
    if (fseek(f, 0, SEEK_END) != 0) { fclose(f); return NULL; }
    long n = ftell(f);
    if (n <= 0 || fseek(f, 0, SEEK_SET) != 0) { fclose(f); return NULL; }
    uint8_t *b = (uint8_t *)malloc((size_t)n);
    if (b == NULL) { fclose(f); return NULL; }
    size_t got = fread(b, 1, (size_t)n, f);
    fclose(f);
    if (got != (size_t)n) { free(b); return NULL; }
    *len = got;
    return b;
}

static char *dup_utf(JNIEnv *env, jstring s) {
    if (s == NULL) return NULL;
    const char *c = (*env)->GetStringUTFChars(env, s, NULL);
    if (c == NULL) return NULL;
    char *d = strdup(c);
    (*env)->ReleaseStringUTFChars(env, s, c);
    return d;
}

JNIEXPORT jint JNICALL
Java_com_baba_callvault_transcription_TinyAsrNative_version(JNIEnv *env, jobject thiz) {
    (void)env; (void)thiz;
    return (jint)tinyasr_version();
}

/* Pins this thread, loads the model + VAD (tinyasr copies them, so the file buffers are freed at once). */
JNIEXPORT jlong JNICALL
Java_com_baba_callvault_transcription_TinyAsrNative_load(JNIEnv *env, jobject thiz,
                                                          jstring modelPath, jstring vadPath, jint maxThreads) {
    (void)thiz;
    char *mp = dup_utf(env, modelPath), *vp = dup_utf(env, vadPath);
    size_t mn = 0, vn = 0;
    uint8_t *mb = read_file(mp, &mn), *vb = read_file(vp, &vn);
    free(mp); free(vp);
    tinyasr_models *m = NULL;
    if (mb != NULL && vb != NULL) {
        char err[256] = {0};
        m = tinyasr_load(mb, mn, vb, vn, err, sizeof err);
        if (m == NULL) __android_log_print(ANDROID_LOG_ERROR, TAG, "tinyasr_load: %s", err);
    } else {
        __android_log_print(ANDROID_LOG_ERROR, TAG, "cannot read model or VAD file");
    }
    free(mb); free(vb);
    if (m != NULL) {
        int fast = pin_to_fast_cores();
        int t = fast > 0 ? fast : 2;
        if (maxThreads > 0 && t > maxThreads) t = maxThreads;
        tinyasr_set_threads(m, (uint32_t)t);
        __android_log_print(ANDROID_LOG_INFO, TAG, "loaded, %d fast core(s), %d thread(s)", fast, t);
    }
    return (jlong)(intptr_t)m;
}

JNIEXPORT void JNICALL
Java_com_baba_callvault_transcription_TinyAsrNative_free(JNIEnv *env, jobject thiz, jlong m) {
    (void)env; (void)thiz;
    tinyasr_free((tinyasr_models *)(intptr_t)m);
#ifdef M_PURGE
    /* Hand the freed model memory back to the system now (bionic keeps it otherwise), so the app's
     * memory falls back after each job instead of staying at its peak (A56 bench, 9 Dec). */
    mallopt(M_PURGE, 0);
#endif
}

JNIEXPORT jlong JNICALL
Java_com_baba_callvault_transcription_TinyAsrNative_fileNew(JNIEnv *env, jobject thiz, jlong m,
                                                             jfloatArray pcm, jstring langs, jint beam) {
    (void)thiz;
    if (m == 0 || pcm == NULL) return 0;
    jsize n = (*env)->GetArrayLength(env, pcm);
    if (n <= 0) return 0;
    jfloat *p = (*env)->GetFloatArrayElements(env, pcm, NULL);
    if (p == NULL) return 0;
    char *l = dup_utf(env, langs);
    tinyasr_file *f = tinyasr_file_new((const tinyasr_models *)(intptr_t)m, p, (size_t)n, l, (uint32_t)beam);
    free(l);
    (*env)->ReleaseFloatArrayElements(env, pcm, p, JNI_ABORT);
    return (jlong)(intptr_t)f;
}

JNIEXPORT jstring JNICALL
Java_com_baba_callvault_transcription_TinyAsrNative_fileNext(JNIEnv *env, jobject thiz, jlong f) {
    (void)thiz;
    if (f == 0) return NULL;
    const char *r = tinyasr_file_next((tinyasr_file *)(intptr_t)f);
    return r == NULL ? NULL : (*env)->NewStringUTF(env, r);
}

JNIEXPORT jfloat JNICALL
Java_com_baba_callvault_transcription_TinyAsrNative_fileProgress(JNIEnv *env, jobject thiz, jlong f) {
    (void)env; (void)thiz;
    return (jfloat)tinyasr_file_progress((const tinyasr_file *)(intptr_t)f);
}

JNIEXPORT void JNICALL
Java_com_baba_callvault_transcription_TinyAsrNative_fileFree(JNIEnv *env, jobject thiz, jlong f) {
    (void)env; (void)thiz;
    tinyasr_file_free((tinyasr_file *)(intptr_t)f);
}

/* The model's own language codes ("fa", "en", ...), as its file declares them. */
JNIEXPORT jint JNICALL
Java_com_baba_callvault_transcription_TinyAsrNative_langCount(JNIEnv *env, jobject thiz, jlong m) {
    (void)env; (void)thiz;
    return (jint)tinyasr_lang_count((const tinyasr_models *)(intptr_t)m);
}

JNIEXPORT jstring JNICALL
Java_com_baba_callvault_transcription_TinyAsrNative_lang(JNIEnv *env, jobject thiz, jlong m, jint i) {
    (void)thiz;
    const char *c = tinyasr_lang((const tinyasr_models *)(intptr_t)m, (uint32_t)i);
    return c == NULL ? NULL : (*env)->NewStringUTF(env, c);
}
