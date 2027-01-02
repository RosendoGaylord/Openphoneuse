#include <jni.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "tinyasr.h"
#include "tinylid.h"

#define TINYASR_ERR_BUF 512

static char g_last_err[TINYASR_ERR_BUF] = {0};

static void set_err(const char *msg) {
    if (!msg) {
        g_last_err[0] = '\0';
        return;
    }
    strncpy(g_last_err, msg, TINYASR_ERR_BUF - 1);
    g_last_err[TINYASR_ERR_BUF - 1] = '\0';
}

static uint8_t *read_entire_file(const char *path, size_t *out_len) {
    if (!path) return NULL;
    FILE *f = fopen(path, "rb");
    if (!f) {
        set_err("Failed to open model file.");
        return NULL;
    }
    fseek(f, 0, SEEK_END);
    long sz = ftell(f);
    if (sz <= 0) {
        fclose(f);
        set_err("Model file is empty.");
        return NULL;
    }
    fseek(f, 0, SEEK_SET);
    uint8_t *buf = (uint8_t *)malloc((size_t)sz);
    if (!buf) {
        fclose(f);
        set_err("Out of memory reading model.");
        return NULL;
    }
    size_t got = fread(buf, 1, (size_t)sz, f);
    fclose(f);
    if (got != (size_t)sz) {
        free(buf);
        set_err("Incomplete model file read.");
        return NULL;
    }
    *out_len = (size_t)sz;
    return buf;
}

JNIEXPORT jint JNICALL
Java_com_phoneuse_tinyasr_TinyAsrNative_nativeVersion(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    return (jint)tinyasr_version();
}

JNIEXPORT jstring JNICALL
Java_com_phoneuse_tinyasr_TinyAsrNative_nativeLastError(JNIEnv *env, jclass clazz) {
    (void)clazz;
    return (*env)->NewStringUTF(env, g_last_err);
}

JNIEXPORT jlong JNICALL
Java_com_phoneuse_tinyasr_TinyAsrNative_nativeLoadModel(
    JNIEnv *env, jclass clazz, jstring asrPath, jstring vadPath, jstring paraPath
) {
    (void)clazz;
    if (!asrPath || !vadPath) {
        set_err("Missing ASR or VAD model path.");
        return 0;
    }
    const char *cAsr = (*env)->GetStringUTFChars(env, asrPath, NULL);
    const char *cVad = (*env)->GetStringUTFChars(env, vadPath, NULL);
    char err[TINYASR_ERR_BUF] = {0};

    tinyasr_models *m = tinyasr_load_file(cAsr, cVad, err, sizeof(err));
    (*env)->ReleaseStringUTFChars(env, asrPath, cAsr);
    (*env)->ReleaseStringUTFChars(env, vadPath, cVad);

    if (!m) {
        set_err(err[0] ? err : "tinyasr_load_file failed.");
        return 0;
    }
    if (paraPath) {
        const char *cPara = (*env)->GetStringUTFChars(env, paraPath, NULL);
        if (cPara && cPara[0] != '\0') {
            char perr[TINYASR_ERR_BUF] = {0};
            tinyasr_set_para_file(m, cPara, perr, sizeof(perr));
        }
        (*env)->ReleaseStringUTFChars(env, paraPath, cPara);
    }
    set_err("");
    return (jlong)(uintptr_t)m;
}

JNIEXPORT void JNICALL
Java_com_phoneuse_tinyasr_TinyAsrNative_nativeSetThreads(
    JNIEnv *env, jclass clazz, jlong handle, jint threads
) {
    (void)env;
    (void)clazz;
    if (!handle) return;
    tinyasr_models *m = (tinyasr_models *)(uintptr_t)handle;
    tinyasr_set_threads(m, threads > 0 ? (uint32_t)threads : 1);
}

JNIEXPORT void JNICALL
Java_com_phoneuse_tinyasr_TinyAsrNative_nativeFreeModel(
    JNIEnv *env, jclass clazz, jlong handle
) {
    (void)env;
    (void)clazz;
    if (!handle) return;
    tinyasr_free((tinyasr_models *)(uintptr_t)handle);
}

JNIEXPORT jlong JNICALL
Java_com_phoneuse_tinyasr_TinyAsrNative_nativeSessionNew(
    JNIEnv *env, jclass clazz, jlong modelHandle, jstring lang, jint beam, jint lowCpu
) {
    (void)clazz;
    if (!modelHandle || !lang) {
        set_err("Invalid model handle or language.");
        return 0;
    }
    tinyasr_models *m = (tinyasr_models *)(uintptr_t)modelHandle;
    const char *cLang = (*env)->GetStringUTFChars(env, lang, NULL);
    char err[TINYASR_ERR_BUF] = {0};
    tinyasr_session *s = tinyasr_session_new(
        m,
        cLang,
        NULL,
        beam > 0 ? (uint32_t)beam : 0,
        lowCpu ? 1 : 0,
        err,
        sizeof(err)
    );
    (*env)->ReleaseStringUTFChars(env, lang, cLang);
    if (!s) {
        set_err(err[0] ? err : "tinyasr_session_new failed.");
        return 0;
    }
    set_err("");
    return (jlong)(uintptr_t)s;
}

JNIEXPORT jstring JNICALL
Java_com_phoneuse_tinyasr_TinyAsrNative_nativeSessionPush(
    JNIEnv *env, jclass clazz, jlong sessionHandle, jfloatArray pcm
) {
    (void)clazz;
    if (!sessionHandle || !pcm) return (*env)->NewStringUTF(env, "[]");
    tinyasr_session *s = (tinyasr_session *)(uintptr_t)sessionHandle;
    jsize n = (*env)->GetArrayLength(env, pcm);
    if (n <= 0) return (*env)->NewStringUTF(env, "[]");
    jfloat *buf = (*env)->GetFloatArrayElements(env, pcm, NULL);
    if (!buf) return (*env)->NewStringUTF(env, "[]");
    const char *json = tinyasr_session_push(s, buf, (size_t)n);
    (*env)->ReleaseFloatArrayElements(env, pcm, buf, JNI_ABORT);
    return (*env)->NewStringUTF(env, json ? json : "[]");
}

JNIEXPORT jstring JNICALL
Java_com_phoneuse_tinyasr_TinyAsrNative_nativeSessionFinish(
    JNIEnv *env, jclass clazz, jlong sessionHandle
) {
    (void)clazz;
    if (!sessionHandle) return (*env)->NewStringUTF(env, "[]");
    tinyasr_session *s = (tinyasr_session *)(uintptr_t)sessionHandle;
    const char *json = tinyasr_session_finish(s);
    return (*env)->NewStringUTF(env, json ? json : "[]");
}

JNIEXPORT void JNICALL
Java_com_phoneuse_tinyasr_TinyAsrNative_nativeSessionFree(
    JNIEnv *env, jclass clazz, jlong sessionHandle
) {
    (void)env;
    (void)clazz;
    if (!sessionHandle) return;
    tinyasr_session_free((tinyasr_session *)(uintptr_t)sessionHandle);
}

JNIEXPORT jlong JNICALL
Java_com_phoneuse_tinyasr_TinyAsrNative_nativeLoadLid(
    JNIEnv *env, jclass clazz, jstring lidPath, jstring vadPath
) {
    (void)clazz;
    if (!lidPath) return 0;
    const char *cLid = (*env)->GetStringUTFChars(env, lidPath, NULL);
    size_t lidLen = 0;
    uint8_t *lidBuf = read_entire_file(cLid, &lidLen);
    (*env)->ReleaseStringUTFChars(env, lidPath, cLid);
    if (!lidBuf) return 0;
    TinylidModel *lid = tinylid_load(lidBuf, lidLen);
    free(lidBuf);
    if (!lid) {
        set_err("tinylid_load failed.");
        return 0;
    }
    if (vadPath) {
        const char *cVad = (*env)->GetStringUTFChars(env, vadPath, NULL);
        if (cVad && cVad[0] != '\0') {
            size_t vadLen = 0;
            uint8_t *vadBuf = read_entire_file(cVad, &vadLen);
            if (vadBuf) {
                tinylid_set_vad(lid, vadBuf, vadLen);
                free(vadBuf);
            }
        }
        (*env)->ReleaseStringUTFChars(env, vadPath, cVad);
    }
    return (jlong)(uintptr_t)lid;
}

JNIEXPORT jstring JNICALL
Java_com_phoneuse_tinyasr_TinyAsrNative_nativeLidDetect(
    JNIEnv *env, jclass clazz, jlong lidHandle, jfloatArray pcm, jstring candidates
) {
    (void)clazz;
    if (!lidHandle || !pcm || !candidates) return NULL;
    TinylidModel *lid = (TinylidModel *)(uintptr_t)lidHandle;
    jsize n = (*env)->GetArrayLength(env, pcm);
    if (n <= 0) return NULL;
    jfloat *buf = (*env)->GetFloatArrayElements(env, pcm, NULL);
    if (!buf) return NULL;
    const char *cCands = (*env)->GetStringUTFChars(env, candidates, NULL);
    char langOut[32] = {0};
    float prob = 0.0f;
    int32_t rc = tinylid_detect(lid, buf, (size_t)n, cCands, langOut, sizeof(langOut), &prob);
    (*env)->ReleaseStringUTFChars(env, candidates, cCands);
    (*env)->ReleaseFloatArrayElements(env, pcm, buf, JNI_ABORT);
    if (rc != 1 || langOut[0] == '\0') return NULL;
    return (*env)->NewStringUTF(env, langOut);
}

JNIEXPORT void JNICALL
Java_com_phoneuse_tinyasr_TinyAsrNative_nativeLidFree(
    JNIEnv *env, jclass clazz, jlong lidHandle
) {
    (void)env;
    (void)clazz;
    if (!lidHandle) return;
    tinylid_free((TinylidModel *)(uintptr_t)lidHandle);
}
