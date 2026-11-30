#include <jni.h>
#include <math.h>
#include <stdlib.h>

#include "rnnoise.h"

#define INPUT_RATE_FRAME 160
#define RNNOISE_RATE_FRAME 480
#define PCM_SCALE 32768.0f

static float clamp_sample(float sample) {
  if (!isfinite(sample)) return 0.0f;
  if (sample > 1.0f) return 1.0f;
  if (sample < -1.0f) return -1.0f;
  return sample;
}

JNIEXPORT jfloatArray JNICALL
Java_expo_modules_jarviscore_JarvisRnnoise_denoiseNative(
    JNIEnv *env,
    jobject thiz,
    jfloatArray input) {
  (void)thiz;
  if (input == NULL) return NULL;

  const jsize sample_count = (*env)->GetArrayLength(env, input);
  jfloatArray result = (*env)->NewFloatArray(env, sample_count);
  if (result == NULL || sample_count == 0) return result;

  jfloat *source = (*env)->GetFloatArrayElements(env, input, NULL);
  if (source == NULL) return NULL;

  float *output = (float *)calloc((size_t)sample_count, sizeof(float));
  DenoiseState *state = rnnoise_create(NULL);
  if (output == NULL || state == NULL) {
    free(output);
    if (state != NULL) rnnoise_destroy(state);
    (*env)->ReleaseFloatArrayElements(env, input, source, JNI_ABORT);
    return NULL;
  }

  const int frame_count = (sample_count + INPUT_RATE_FRAME - 1) / INPUT_RATE_FRAME;
  float input_frame[RNNOISE_RATE_FRAME];
  float output_frame[RNNOISE_RATE_FRAME];

  for (int frame = 0; frame <= frame_count; frame++) {
    const int frame_start = frame * INPUT_RATE_FRAME;
    for (int i = 0; i < INPUT_RATE_FRAME; i++) {
      const int sample_index = frame_start + i;
      const float current = sample_index < sample_count
          ? clamp_sample(source[sample_index]) * PCM_SCALE
          : 0.0f;
      const float next = sample_index + 1 < sample_count
          ? clamp_sample(source[sample_index + 1]) * PCM_SCALE
          : 0.0f;

      input_frame[i * 3] = current;
      input_frame[i * 3 + 1] = (2.0f * current + next) / 3.0f;
      input_frame[i * 3 + 2] = (current + 2.0f * next) / 3.0f;
    }

    rnnoise_process_frame(state, output_frame, input_frame);

    if (frame == 0) continue;
    const int output_start = (frame - 1) * INPUT_RATE_FRAME;
    for (int i = 0; i < INPUT_RATE_FRAME && output_start + i < sample_count; i++) {
      const float downsampled =
          (output_frame[i * 3] + output_frame[i * 3 + 1] + output_frame[i * 3 + 2]) / 3.0f;
      output[output_start + i] = downsampled / PCM_SCALE;
    }
  }

  (*env)->SetFloatArrayRegion(env, result, 0, sample_count, output);
  (*env)->ReleaseFloatArrayElements(env, input, source, JNI_ABORT);
  rnnoise_destroy(state);
  free(output);
  return result;
}
