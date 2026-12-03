#include <jni.h>
#include <stdint.h>
#include "rnnoise.h"

#define FRAME 480

JNIEXPORT jlong JNICALL
Java_com_babatts_overlay_capture_RnNoise_nativeCreate(JNIEnv *env, jclass clazz) {
    (void) env;
    (void) clazz;
    return rnnoise_get_frame_size() == FRAME ? (jlong) (intptr_t) rnnoise_create(NULL) : 0;
}

JNIEXPORT void JNICALL
Java_com_babatts_overlay_capture_RnNoise_nativeDestroy(JNIEnv *env, jclass clazz, jlong handle) {
    (void) env;
    (void) clazz;
    if (handle != 0) rnnoise_destroy((DenoiseState *) (intptr_t) handle);
}

/* Denoises one 480-sample frame in place (floats in the 16-bit range); returns the voice probability. */
JNIEXPORT jfloat JNICALL
Java_com_babatts_overlay_capture_RnNoise_nativeProcess(JNIEnv *env, jclass clazz, jlong handle, jfloatArray data) {
    (void) clazz;
    if (handle == 0 || (*env)->GetArrayLength(env, data) < FRAME) return 0.0f;
    float in[FRAME];
    float out[FRAME];
    (*env)->GetFloatArrayRegion(env, data, 0, FRAME, in);
    float voice = rnnoise_process_frame((DenoiseState *) (intptr_t) handle, out, in);
    (*env)->SetFloatArrayRegion(env, data, 0, FRAME, out);
    return voice;
}
