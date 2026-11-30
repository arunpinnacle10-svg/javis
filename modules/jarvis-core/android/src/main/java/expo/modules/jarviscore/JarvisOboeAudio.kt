package expo.modules.jarviscore

import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.sin

internal object JarvisOboeAudio {
  private const val TAG = "JarvisOboe"
  private var libraryReady = false

  @Volatile
  var isRunning = false
    private set

  val isAvailable: Boolean
    get() = libraryReady

  init {
    try {
      System.loadLibrary("jarvis_oboe")
      libraryReady = true
    } catch (error: UnsatisfiedLinkError) {
      Log.e(TAG, "Oboe/AEC3 native library is unavailable", error)
    }
  }

  fun prepare(flow: String): Int {
    if (!libraryReady) return -1
    val mode = when (flow) {
      "oboe_aec3" -> 1
      "oboe_system_aec3" -> 2
      else -> return -1
    }
    return nativePrepare(mode)
  }

  fun start(): Boolean {
    if (!libraryReady || nativeStart() != 0) return false
    isRunning = true
    return true
  }

  fun readPcm16(buffer: ShortArray): Int {
    if (!isRunning) return -1
    return nativeReadProcessed(buffer, buffer.size, 1000)
  }

  fun stop() {
    if (libraryReady) nativeStop()
    isRunning = false
  }

  fun clearPlayback() {
    if (libraryReady) nativeClearPlayback()
  }

  fun enqueuePcm16(pcm: ByteArray, sampleRate: Int, channels: Int): Boolean =
    isRunning && nativeEnqueuePcm16(pcm, sampleRate, channels) > 0

  fun playWakeBeep() {
    val sampleRate = 48000
    val samples = ShortArray(sampleRate * 55 / 1000) { index ->
      val envelope = 1.0 - index.toDouble() / samplesSize(sampleRate)
      val wave = sin(2.0 * PI * 880.0 * index / sampleRate)
      (wave * envelope * 2800.0).toInt().toShort()
    }
    val bytes = ByteArray(samples.size * 2)
    for (index in samples.indices) {
      val sample = samples[index].toInt()
      bytes[index * 2] = sample.toByte()
      bytes[index * 2 + 1] = (sample shr 8).toByte()
    }
    check(enqueuePcm16(bytes, sampleRate, 1)) { "Oboe could not queue the wake tone." }
  }

  fun playWav(file: File, shouldContinue: () -> Boolean, maxWaitMs: Long = 45_000L) {
    check(isRunning) { "Oboe output is not active for the selected audio flow." }
    RandomAccessFile(file, "r").use { wav ->
      require(readFourCc(wav) == "RIFF") { "TTS output is not a RIFF/WAVE file." }
      readIntLe(wav)
      require(readFourCc(wav) == "WAVE") { "TTS output has an invalid WAVE header." }

      var format = 0
      var channels = 0
      var sampleRate = 0
      var bitsPerSample = 0
      var dataOffset = -1L
      var dataLength = 0L

      while (wav.filePointer + 8 <= wav.length()) {
        val chunkId = readFourCc(wav)
        val chunkLength = Integer.toUnsignedLong(readIntLe(wav))
        val chunkStart = wav.filePointer
        val chunkEnd = chunkStart + chunkLength
        require(chunkEnd <= wav.length()) { "TTS WAVE chunk exceeds the file length." }
        when (chunkId) {
          "fmt " -> {
            require(chunkLength >= 16) { "TTS WAVE format chunk is incomplete." }
            format = readShortLe(wav)
            channels = readShortLe(wav)
            sampleRate = readIntLe(wav)
            readIntLe(wav)
            readShortLe(wav)
            bitsPerSample = readShortLe(wav)
          }
          "data" -> {
            dataOffset = chunkStart
            dataLength = chunkLength
          }
        }
        wav.seek(chunkEnd + (chunkLength and 1L))
      }

      require(format == 1 && bitsPerSample == 16) { "Only PCM16 TTS output is supported by Oboe playback." }
      require(channels in 1..2 && sampleRate in 8000..48000) { "TTS WAVE audio format is unsupported." }
      require(dataOffset >= 0 && dataLength > 0) { "TTS WAVE file contains no audio data." }

      val frameBytes = channels * 2
      val chunkBuffer = ByteArray(4096 - (4096 % frameBytes))
      wav.seek(dataOffset)
      var remaining = dataLength
      while (remaining >= frameBytes) {
        check(shouldContinue()) { "Oboe reply playback was cancelled." }
        val bytesToRead = minOf(chunkBuffer.size.toLong(), remaining).toInt()
        val alignedBytes = bytesToRead - (bytesToRead % frameBytes)
        wav.readFully(chunkBuffer, 0, alignedBytes)
        check(enqueuePcm16(chunkBuffer.copyOf(alignedBytes), sampleRate, channels)) {
          "Oboe could not queue synthesized TTS audio."
        }
        remaining -= alignedBytes
      }
    }

    val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(maxWaitMs)
    while (nativePendingPlaybackFrames() > 0) {
      check(shouldContinue()) { "Oboe reply playback was cancelled." }
      check(isRunning) { "Oboe stopped before the reply finished playing." }
      check(System.nanoTime() < deadline) { "Timed out waiting for Oboe reply playback." }
      Thread.sleep(10)
    }
    Thread.sleep(120)
  }

  private fun readFourCc(file: RandomAccessFile): String {
    val bytes = ByteArray(4)
    file.readFully(bytes)
    return String(bytes, Charsets.US_ASCII)
  }

  private fun readIntLe(file: RandomAccessFile): Int = Integer.reverseBytes(file.readInt())

  private fun readShortLe(file: RandomAccessFile): Int =
    java.lang.Short.reverseBytes(file.readShort()).toInt() and 0xffff

  private fun samplesSize(sampleRate: Int): Int = sampleRate * 55 / 1000

  @JvmStatic
  private external fun nativePrepare(flow: Int): Int

  @JvmStatic
  private external fun nativeStart(): Int

  @JvmStatic
  private external fun nativeReadProcessed(output: ShortArray, count: Int, timeoutMs: Int): Int

  @JvmStatic
  private external fun nativeEnqueuePcm16(pcm: ByteArray, sampleRate: Int, channels: Int): Int

  @JvmStatic
  private external fun nativePendingPlaybackFrames(): Int

  @JvmStatic
  private external fun nativeClearPlayback()

  @JvmStatic
  private external fun nativeStop()
}
