cmake_minimum_required(VERSION 3.22.1)
project(jarvis_native C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

find_package(oboe REQUIRED CONFIG)

set(RNNOISE_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/rnnoise")
set(RNNOISE_MODEL "${RNNOISE_ROOT}/generated/rnnoise_data.c")

if(EXISTS "${RNNOISE_MODEL}")
  add_library(jarvis_rnnoise SHARED
    rnnoise_jni.c
    "${RNNOISE_ROOT}/src/celt_lpc.c"
    "${RNNOISE_ROOT}/src/denoise.c"
    "${RNNOISE_ROOT}/src/kiss_fft.c"
    "${RNNOISE_ROOT}/src/nnet.c"
    "${RNNOISE_ROOT}/src/nnet_default.c"
    "${RNNOISE_ROOT}/src/parse_lpcnet_weights.c"
    "${RNNOISE_ROOT}/src/pitch.c"
    "${RNNOISE_ROOT}/src/rnn.c"
    "${RNNOISE_ROOT}/src/rnnoise_tables.c"
    "${RNNOISE_MODEL}"
  )

  target_include_directories(jarvis_rnnoise PRIVATE
    "${RNNOISE_ROOT}/include"
    "${RNNOISE_ROOT}/src"
    "${RNNOISE_ROOT}/generated"
  )
  target_compile_definitions(jarvis_rnnoise PRIVATE RNNOISE_BUILD)
  target_compile_options(jarvis_rnnoise PRIVATE -O2)
  target_link_libraries(jarvis_rnnoise PRIVATE log m)
else()
  message(WARNING "RNNoise model sources are missing; run npm run setup-models to enable RNNoise.")
endif()

set(AEC3_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/aec3")
set(WEBRTC_ROOT "${AEC3_ROOT}/vendor/webrtc-audio-processing/webrtc")
set(ABSL_ROOT "${AEC3_ROOT}/vendor/abseil-cpp")
include("${AEC3_ROOT}/sources.cmake")

set(AEC3_SOURCES
  jarvis_oboe_audio.cpp
  "${AEC3_ROOT}/aec3_apm.cpp"
  "${CMAKE_CURRENT_SOURCE_DIR}/speexdsp/resample.c"
)
foreach(source ${WEBRTC_SOURCES} ${WEBRTC_ANDROID_SOURCES} ${WEBRTC_NEON_SOURCES})
  list(APPEND AEC3_SOURCES "${WEBRTC_ROOT}/${source}")
endforeach()
foreach(source ${ABSL_SOURCES})
  list(APPEND AEC3_SOURCES "${ABSL_ROOT}/${source}")
endforeach()

add_library(jarvis_oboe SHARED ${AEC3_SOURCES})
target_include_directories(jarvis_oboe PRIVATE
  "${WEBRTC_ROOT}"
  "${ABSL_ROOT}"
  "${CMAKE_CURRENT_SOURCE_DIR}/speexdsp"
)
set_source_files_properties(
  jarvis_oboe_audio.cpp
  "${CMAKE_CURRENT_SOURCE_DIR}/speexdsp/resample.c"
  PROPERTIES COMPILE_DEFINITIONS "FLOATING_POINT;RANDOM_PREFIX=jarvis_speex"
)
target_compile_definitions(jarvis_oboe PRIVATE
  WEBRTC_POSIX
  WEBRTC_ANDROID
  WEBRTC_LINUX
  WEBRTC_LIBRARY_IMPL
  WEBRTC_APM_DEBUG_DUMP=0
  WEBRTC_HAS_NEON
  WEBRTC_ARCH_ARM64
  NDEBUG
  OUTSIDE_SPEEX
)
target_compile_options(jarvis_oboe PRIVATE -O2 -fvisibility=hidden -ffunction-sections -fdata-sections -w)
target_link_options(jarvis_oboe PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL)
find_library(LOG_LIB log)
target_link_libraries(jarvis_oboe PRIVATE oboe::oboe ${LOG_LIB} m)
