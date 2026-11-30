#include <jni.h>

#include <oboe/Oboe.h>
#include <speex_resampler.h>

#include "api/audio/audio_processing.h"

#include <algorithm>
#include <array>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdint>
#include <cstring>
#include <memory>
#include <mutex>
#include <thread>
#include <vector>

namespace jarvis {
rtc::scoped_refptr<webrtc::AudioProcessing> CreateApm(bool useWebRtcNoiseSuppression);
}

namespace {

constexpr int kDeviceRate = 48000;
constexpr int kApmRate = 16000;
constexpr int kDeviceFrame = kDeviceRate / 100;
constexpr int kApmFrame = kApmRate / 100;
constexpr int kDirectAec3Flow = 1;
constexpr int kSystemAec3Flow = 2;

template <size_t Capacity>
class FloatRing {
 public:
  bool write(const float* source, size_t count) {
    const uint64_t writeAt = writeAt_.load(std::memory_order_relaxed);
    const uint64_t readAt = readAt_.load(std::memory_order_acquire);
    if (count > Capacity - static_cast<size_t>(writeAt - readAt)) return false;
    for (size_t i = 0; i < count; ++i) values_[(writeAt + i) % Capacity] = source[i];
    writeAt_.store(writeAt + count, std::memory_order_release);
    return true;
  }

  size_t read(float* target, size_t count) {
    const uint64_t readAt = readAt_.load(std::memory_order_relaxed);
    const uint64_t writeAt = writeAt_.load(std::memory_order_acquire);
    const size_t available = static_cast<size_t>(writeAt - readAt);
    const size_t copied = std::min(count, available);
    for (size_t i = 0; i < copied; ++i) target[i] = values_[(readAt + i) % Capacity];
    readAt_.store(readAt + copied, std::memory_order_release);
    return copied;
  }

  size_t available() const {
    return static_cast<size_t>(
        writeAt_.load(std::memory_order_acquire) - readAt_.load(std::memory_order_acquire));
  }

  void clear() {
    readAt_.store(writeAt_.load(std::memory_order_acquire), std::memory_order_release);
  }

 private:
  std::array<float, Capacity> values_{};
  alignas(64) std::atomic<uint64_t> writeAt_{0};
  alignas(64) std::atomic<uint64_t> readAt_{0};
};

class JarvisOboeEngine final : public oboe::AudioStreamDataCallback,
                               public oboe::AudioStreamErrorCallback {
 public:
  explicit JarvisOboeEngine(int flow) : flow_(flow) {}

  ~JarvisOboeEngine() override { stop(); }

  int prepare() {
    if (flow_ != kDirectAec3Flow && flow_ != kSystemAec3Flow) return -1;

    oboe::AudioStreamBuilder outputBuilder;
    outputBuilder.setDirection(oboe::Direction::Output)
        ->setSampleRate(kDeviceRate)
        ->setChannelCount(1)
        ->setFormat(oboe::AudioFormat::Float)
        ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
        ->setSharingMode(oboe::SharingMode::Shared)
        ->setFramesPerDataCallback(kDeviceFrame)
        ->setUsage(flow_ == kSystemAec3Flow ? oboe::Usage::VoiceCommunication : oboe::Usage::Media)
        ->setContentType(oboe::ContentType::Speech)
        ->setFormatConversionAllowed(true)
        ->setChannelConversionAllowed(true)
        ->setDataCallback(this)
        ->setErrorCallback(this);
    const oboe::Result outputResult = outputBuilder.openStream(outputStream_);
    if (outputResult != oboe::Result::OK || !outputStream_) return static_cast<int>(outputResult);
    if (outputStream_->getSampleRate() != kDeviceRate ||
        outputStream_->getFormat() != oboe::AudioFormat::Float ||
        outputStream_->getChannelCount() != 1) {
      closeStreams();
      return static_cast<int>(oboe::Result::ErrorInvalidFormat);
    }

    oboe::AudioStreamBuilder inputBuilder;
    inputBuilder.setDirection(oboe::Direction::Input)
        ->setSampleRate(kDeviceRate)
        ->setChannelCount(1)
        ->setFormat(oboe::AudioFormat::Float)
        ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
        ->setSharingMode(oboe::SharingMode::Shared)
        ->setFramesPerDataCallback(kDeviceFrame)
        ->setInputPreset(flow_ == kSystemAec3Flow
                             ? oboe::InputPreset::VoiceCommunication
                             : oboe::InputPreset::VoiceRecognition)
        ->setFormatConversionAllowed(true)
        ->setChannelConversionAllowed(true)
        ->setDataCallback(this)
        ->setErrorCallback(this);
    if (flow_ == kSystemAec3Flow) inputBuilder.setSessionId(oboe::SessionId::Allocate);

    const oboe::Result inputResult = inputBuilder.openStream(inputStream_);
    if (inputResult != oboe::Result::OK || !inputStream_) {
      closeStreams();
      return static_cast<int>(inputResult);
    }
    if (inputStream_->getSampleRate() != kDeviceRate ||
        inputStream_->getFormat() != oboe::AudioFormat::Float ||
        inputStream_->getChannelCount() != 1) {
      closeStreams();
      return static_cast<int>(oboe::Result::ErrorInvalidFormat);
    }

    apm_ = jarvis::CreateApm(flow_ == kDirectAec3Flow);
    if (!apm_) {
      closeStreams();
      return -2;
    }
    int captureError = RESAMPLER_ERR_SUCCESS;
    captureResampler_ = speex_resampler_init(1, kDeviceRate, kApmRate, 3,
                                               &captureError);
    int renderError = RESAMPLER_ERR_SUCCESS;
    renderResampler_ = speex_resampler_init(1, kDeviceRate, kApmRate, 3,
                                              &renderError);
    if (!captureResampler_ || !renderResampler_) {
      closeStreams();
      destroyResamplers();
      apm_ = nullptr;
      return -3;
    }

    return static_cast<int>(inputStream_->getSessionId());
  }

  int start() {
    if (!inputStream_ || !outputStream_ || !apm_) return -1;
    running_.store(true, std::memory_order_release);
    worker_ = std::thread(&JarvisOboeEngine::processAudio, this);
    auto result = outputStream_->requestStart();
    if (result != oboe::Result::OK) {
      stop();
      return static_cast<int>(result);
    }
    result = inputStream_->requestStart();
    if (result != oboe::Result::OK) {
      stop();
      return static_cast<int>(result);
    }
    return 0;
  }

  void stop() {
    running_.store(false, std::memory_order_release);
    ready_.notify_all();
    if (inputStream_) inputStream_->requestStop();
    if (outputStream_) outputStream_->requestStop();
    if (worker_.joinable()) worker_.join();
    closeStreams();
    destroyResamplers();
    apm_ = nullptr;
  }

  oboe::DataCallbackResult onAudioReady(oboe::AudioStream* stream, void* audioData,
                                        int32_t numFrames) override {
    if (numFrames <= 0 || !audioData) return oboe::DataCallbackResult::Continue;
    if (stream->getDirection() == oboe::Direction::Input) {
      const auto* samples = static_cast<const float*>(audioData);
      captureRing_.write(samples, static_cast<size_t>(numFrames));
    } else {
      auto* samples = static_cast<float*>(audioData);
      std::fill_n(samples, numFrames, 0.0f);
      if (clearPlaybackRequested_.exchange(false, std::memory_order_acq_rel)) {
        playbackRing_.clear();
      }
      playbackRing_.read(samples, static_cast<size_t>(numFrames));
      renderRing_.write(samples, static_cast<size_t>(numFrames));
    }
    ready_.notify_one();
    return oboe::DataCallbackResult::Continue;
  }

  void onErrorAfterClose(oboe::AudioStream*, oboe::Result error) override {
    streamError_.store(static_cast<int>(error), std::memory_order_release);
    running_.store(false, std::memory_order_release);
    ready_.notify_all();
  }

  bool enqueuePcm16(const int16_t* input, size_t sampleCount, int sampleRate, int channels) {
    if (!running_.load(std::memory_order_acquire) || !input || sampleCount == 0 ||
        sampleRate < 8000 || sampleRate > 48000 || (channels != 1 && channels != 2)) {
      return false;
    }

    std::lock_guard<std::mutex> enqueueLock(enqueueMutex_);
    if (!playbackResampler_ || playbackRate_ != sampleRate) {
      if (playbackResampler_) speex_resampler_destroy(playbackResampler_);
      int error = RESAMPLER_ERR_SUCCESS;
      playbackResampler_ = speex_resampler_init(1, static_cast<spx_uint32_t>(sampleRate),
                                                 kDeviceRate, 3, &error);
      if (!playbackResampler_ || error != RESAMPLER_ERR_SUCCESS) return false;
      playbackRate_ = sampleRate;
    }

    const size_t frameCount = sampleCount / static_cast<size_t>(channels);
    std::vector<float> mono(frameCount);
    for (size_t i = 0; i < frameCount; ++i) {
      int32_t value = input[i * channels];
      if (channels == 2) value = (value + input[i * channels + 1]) / 2;
      mono[i] = static_cast<float>(value) / 32768.0f;
    }
    const size_t maxOutput = frameCount * kDeviceRate / static_cast<size_t>(sampleRate) + 128;
    std::vector<float> converted(maxOutput);
    spx_uint32_t inputLength = static_cast<spx_uint32_t>(mono.size());
    spx_uint32_t outputLength = static_cast<spx_uint32_t>(converted.size());
    const int result = speex_resampler_process_float(playbackResampler_, 0, mono.data(),
                                                      &inputLength, converted.data(), &outputLength);
    if (result != RESAMPLER_ERR_SUCCESS) return false;

    size_t written = 0;
    while (written < outputLength && running_.load(std::memory_order_acquire)) {
      const size_t remaining = outputLength - written;
      if (playbackRing_.write(converted.data() + written, remaining)) {
        written = outputLength;
      } else {
        const size_t available = playbackRing_.available();
        const size_t capacity = kPlaybackCapacity;
        const size_t free = capacity > available ? capacity - available : 0;
        if (free > 0) {
          const size_t part = std::min(remaining, free);
          if (playbackRing_.write(converted.data() + written, part)) written += part;
        }
        if (written < outputLength) std::this_thread::sleep_for(std::chrono::milliseconds(2));
      }
    }
    return written == outputLength;
  }

  void clearPlayback() {
    clearPlaybackRequested_.store(true, std::memory_order_release);
  }

  int pendingPlaybackFrames() const { return static_cast<int>(playbackRing_.available()); }

  int readProcessed(int16_t* target, int count, int timeoutMs) {
    if (!target || count <= 0) return -1;
    std::unique_lock<std::mutex> lock(processedMutex_);
    ready_.wait_for(lock, std::chrono::milliseconds(timeoutMs), [this, count] {
      return processedRing_.available() >= static_cast<size_t>(count) ||
             !running_.load(std::memory_order_acquire);
    });
    if (processedRing_.available() < static_cast<size_t>(count)) {
      return streamError_.load(std::memory_order_acquire) != 0 ? -1 : 0;
    }
    std::array<float, kApmFrame * 8> buffer{};
    if (count > static_cast<int>(buffer.size())) return -1;
    const size_t read = processedRing_.read(buffer.data(), static_cast<size_t>(count));
    for (size_t i = 0; i < read; ++i) {
      const float sample = std::clamp(buffer[i], -1.0f, 1.0f);
      target[i] = static_cast<int16_t>(std::lrint(sample * 32767.0f));
    }
    return static_cast<int>(read);
  }

 private:
  static constexpr size_t kCaptureCapacity = kDeviceRate * 2;
  static constexpr size_t kPlaybackCapacity = kDeviceRate * 6;
  static constexpr size_t kProcessedCapacity = kApmRate * 3;

  void processAudio() {
    const webrtc::StreamConfig config(kApmRate, 1);
    std::array<float, kDeviceFrame> capture48{};
    std::array<float, kDeviceFrame> render48{};
    std::array<float, kApmFrame> capture16{};
    std::array<float, kApmFrame> render16{};
    std::array<float, kApmFrame> reverseOut{};
    std::array<float, kApmFrame> processed{};

    while (running_.load(std::memory_order_acquire)) {
      if (captureRing_.available() < kDeviceFrame || renderRing_.available() < kDeviceFrame) {
        std::unique_lock<std::mutex> lock(processedMutex_);
        ready_.wait_for(lock, std::chrono::milliseconds(2));
        continue;
      }
      if (captureRing_.read(capture48.data(), capture48.size()) != capture48.size() ||
          renderRing_.read(render48.data(), render48.size()) != render48.size()) {
        continue;
      }

      spx_uint32_t captureInputLength = kDeviceFrame;
      spx_uint32_t captureOutputLength = kApmFrame;
      spx_uint32_t renderInputLength = kDeviceFrame;
      spx_uint32_t renderOutputLength = kApmFrame;
      if (speex_resampler_process_float(captureResampler_, 0, capture48.data(),
                                        &captureInputLength, capture16.data(),
                                        &captureOutputLength) != RESAMPLER_ERR_SUCCESS ||
          speex_resampler_process_float(renderResampler_, 0, render48.data(),
                                        &renderInputLength, render16.data(),
                                        &renderOutputLength) != RESAMPLER_ERR_SUCCESS ||
          captureOutputLength != kApmFrame || renderOutputLength != kApmFrame) {
        streamError_.store(-4, std::memory_order_release);
        running_.store(false, std::memory_order_release);
        ready_.notify_all();
        break;
      }

      const float* renderInput[1] = {render16.data()};
      float* reverseOutput[1] = {reverseOut.data()};
      int result = apm_->ProcessReverseStream(renderInput, config, config, reverseOutput);
      if (result == 0) result = apm_->set_stream_delay_ms(40);
      const float* captureInput[1] = {capture16.data()};
      float* captureOutput[1] = {processed.data()};
      if (result == 0) result = apm_->ProcessStream(captureInput, config, config, captureOutput);
      if (result != 0 || !processedRing_.write(processed.data(), processed.size())) {
        streamError_.store(result != 0 ? result : -5, std::memory_order_release);
        running_.store(false, std::memory_order_release);
        ready_.notify_all();
        break;
      }
      ready_.notify_all();
    }
  }

  void closeStreams() {
    if (inputStream_) {
      inputStream_->close();
      inputStream_.reset();
    }
    if (outputStream_) {
      outputStream_->close();
      outputStream_.reset();
    }
  }

  void destroyResamplers() {
    if (captureResampler_) {
      speex_resampler_destroy(captureResampler_);
      captureResampler_ = nullptr;
    }
    if (renderResampler_) {
      speex_resampler_destroy(renderResampler_);
      renderResampler_ = nullptr;
    }
    if (playbackResampler_) {
      speex_resampler_destroy(playbackResampler_);
      playbackResampler_ = nullptr;
    }
  }

  int flow_;
  std::shared_ptr<oboe::AudioStream> inputStream_;
  std::shared_ptr<oboe::AudioStream> outputStream_;
  rtc::scoped_refptr<webrtc::AudioProcessing> apm_;
  SpeexResamplerState* captureResampler_ = nullptr;
  SpeexResamplerState* renderResampler_ = nullptr;
  SpeexResamplerState* playbackResampler_ = nullptr;
  int playbackRate_ = 0;
  std::mutex enqueueMutex_;
  FloatRing<kCaptureCapacity> captureRing_;
  FloatRing<kCaptureCapacity> renderRing_;
  FloatRing<kPlaybackCapacity> playbackRing_;
  FloatRing<kProcessedCapacity> processedRing_;
  std::atomic<bool> running_{false};
  std::atomic<bool> clearPlaybackRequested_{false};
  std::atomic<int> streamError_{0};
  std::thread worker_;
  std::mutex processedMutex_;
  std::condition_variable ready_;
};

std::mutex gEngineMutex;
std::shared_ptr<JarvisOboeEngine> gEngine;

std::shared_ptr<JarvisOboeEngine> currentEngine() {
  std::lock_guard<std::mutex> lock(gEngineMutex);
  return gEngine;
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL
Java_expo_modules_jarviscore_JarvisOboeAudio_nativePrepare(JNIEnv*, jclass, jint flow) {
  std::lock_guard<std::mutex> lock(gEngineMutex);
  if (gEngine) return -10;
  auto engine = std::make_shared<JarvisOboeEngine>(flow);
  const int result = engine->prepare();
  if (result < 0) return result;
  gEngine = std::move(engine);
  return result;
}

extern "C" JNIEXPORT jint JNICALL
Java_expo_modules_jarviscore_JarvisOboeAudio_nativeStart(JNIEnv*, jclass) {
  auto engine = currentEngine();
  return engine ? engine->start() : -1;
}

extern "C" JNIEXPORT jint JNICALL
Java_expo_modules_jarviscore_JarvisOboeAudio_nativeReadProcessed(
    JNIEnv* env, jclass, jshortArray output, jint count, jint timeoutMs) {
  auto engine = currentEngine();
  if (!engine || !output || count <= 0 || env->GetArrayLength(output) < count) return -1;
  jshort* samples = env->GetShortArrayElements(output, nullptr);
  if (!samples) return -1;
  const int read = engine->readProcessed(reinterpret_cast<int16_t*>(samples), count, timeoutMs);
  env->ReleaseShortArrayElements(output, samples, read > 0 ? 0 : JNI_ABORT);
  return read;
}

extern "C" JNIEXPORT jint JNICALL
Java_expo_modules_jarviscore_JarvisOboeAudio_nativeEnqueuePcm16(
    JNIEnv* env, jclass, jbyteArray pcm, jint sampleRate, jint channels) {
  auto engine = currentEngine();
  if (!engine || !pcm || (channels != 1 && channels != 2)) return -1;
  const jsize byteCount = env->GetArrayLength(pcm);
  if (byteCount < 2 || byteCount % (2 * channels) != 0) return -1;
  jbyte* bytes = env->GetByteArrayElements(pcm, nullptr);
  if (!bytes) return -1;
  const size_t count = static_cast<size_t>(byteCount / 2);
  std::vector<int16_t> samples(count);
  std::memcpy(samples.data(), bytes, static_cast<size_t>(byteCount));
  const bool queued = engine->enqueuePcm16(samples.data(), count, sampleRate, channels);
  env->ReleaseByteArrayElements(pcm, bytes, JNI_ABORT);
  return queued ? byteCount / (2 * channels) : -1;
}

extern "C" JNIEXPORT jint JNICALL
Java_expo_modules_jarviscore_JarvisOboeAudio_nativePendingPlaybackFrames(JNIEnv*, jclass) {
  auto engine = currentEngine();
  return engine ? engine->pendingPlaybackFrames() : 0;
}

extern "C" JNIEXPORT void JNICALL
Java_expo_modules_jarviscore_JarvisOboeAudio_nativeClearPlayback(JNIEnv*, jclass) {
  auto engine = currentEngine();
  if (engine) engine->clearPlayback();
}

extern "C" JNIEXPORT void JNICALL
Java_expo_modules_jarviscore_JarvisOboeAudio_nativeStop(JNIEnv*, jclass) {
  std::shared_ptr<JarvisOboeEngine> engine;
  {
    std::lock_guard<std::mutex> lock(gEngineMutex);
    engine = std::move(gEngine);
  }
  if (engine) engine->stop();
}
