#include "api/audio/audio_processing.h"

namespace jarvis {

rtc::scoped_refptr<webrtc::AudioProcessing> CreateApm(bool useWebRtcNoiseSuppression) {
  webrtc::AudioProcessing::Config config;
  config.echo_canceller.enabled = true;
  config.echo_canceller.mobile_mode = false;
  config.high_pass_filter.enabled = true;
  config.noise_suppression.enabled = useWebRtcNoiseSuppression;
  config.gain_controller1.enabled = false;
  config.gain_controller2.enabled = false;

  webrtc::AudioProcessingBuilder builder;
  builder.SetConfig(config);
  auto apm = builder.Create();
  if (apm && apm->Initialize() != 0) return nullptr;
  return apm;
}

}  // namespace jarvis
