package expo.modules.jarviscore

import android.util.Log

internal object JarvisRnnoise {
  private const val TAG = "JarvisRnnoise"

  val isAvailable: Boolean = try {
    System.loadLibrary("jarvis_rnnoise")
    true
  } catch (error: UnsatisfiedLinkError) {
    Log.w(TAG, "RNNoise native library is unavailable", error)
    false
  }

  private external fun denoiseNative(samples: FloatArray): FloatArray?

  fun denoise(samples: FloatArray): FloatArray? {
    if (!isAvailable) return null
    return try {
      denoiseNative(samples)
    } catch (error: UnsatisfiedLinkError) {
      Log.e(TAG, "RNNoise native denoising failed", error)
      null
    }
  }
}
