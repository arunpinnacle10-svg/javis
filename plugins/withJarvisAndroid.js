const fs = require('fs');
const path = require('path');
const {
  withAppBuildGradle,
  withDangerousMod,
  withGradleProperties,
  withProjectBuildGradle,
} = require('expo/config-plugins');

const KEEP_RULES = `
# Keep Sherpa-ONNX & llama.rn JNI bindings intact in release builds
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keep class expo.modules.jarviscore.** { *; }
-keep class com.rnllama.** { *; }
`;

const LLAMA_CMAKE_GUARD = `
// Cap llama.rn object path length & parallel compile jobs on Windows NDK
subprojects { sub ->
  if (sub.name == 'llama.rn' || sub.name == 'llama_rn') {
    sub.pluginManager.withPlugin('com.android.library') {
      sub.android {
        defaultConfig {
          externalNativeBuild {
            cmake {
              arguments "-DCMAKE_OBJECT_PATH_MAX=210", "-DCMAKE_JOB_POOLS=compile=3", "-DCMAKE_JOB_POOL_COMPILE=compile", "-DCMAKE_JOB_POOL_LINK=compile"
            }
          }
        }
      }
    }
  }
}
`;

function setGradleProp(props, key, value) {
  const idx = props.findIndex((p) => p.type === 'property' && p.key === key);
  if (idx >= 0) {
    props[idx].value = value;
  } else {
    props.push({ type: 'property', key, value });
  }
}

function withJarvisAndroid(config) {
  config = withGradleProperties(config, (cfg) => {
    const props = cfg.modResults;
    setGradleProp(props, 'org.gradle.jvmargs', '-Xmx4096m -XX:MaxMetaspaceSize=768m');
    setGradleProp(props, 'org.gradle.workers.max', '2');
    // Build baseline + modern SIMD variants; avoids 8x parallel Windows clang LTO builds & APK bloat
    setGradleProp(props, 'rnllamaVariants', 'rnllama,rnllama_v8,rnllama_v8_2_dotprod');
    return cfg;
  });

  config = withProjectBuildGradle(config, (cfg) => {
    let contents = cfg.modResults.contents;
    if (!contents.includes('CMAKE_JOB_POOLS=compile=3')) {
      contents = `${contents.trimEnd()}\n${LLAMA_CMAKE_GUARD}`;
      cfg.modResults.contents = contents;
    }
    return cfg;
  });

  config = withAppBuildGradle(config, (cfg) => {
    let contents = cfg.modResults.contents;
    if (!contents.includes("pickFirsts += ['**/libc++_shared.so'")) {
      contents = contents.replace(
        /android\s*\{/,
        `android {\n    packagingOptions {\n        jniLibs {\n            pickFirsts += ['**/libc++_shared.so']\n        }\n    }`
      );
    }
    if (!contents.includes("abiFilters 'arm64-v8a'")) {
      contents = contents.replace(
        /defaultConfig\s*\{/,
        `defaultConfig {\n        ndk {\n            abiFilters 'arm64-v8a'\n        }`
      );
    }
    if (!contents.includes('CMAKE_OBJECT_PATH_MAX')) {
      contents = contents.replace(
        /defaultConfig\s*\{/,
        `defaultConfig {\n        externalNativeBuild {\n            cmake {\n                arguments "-DCMAKE_OBJECT_PATH_MAX=245"\n            }\n        }`
      );
    }
    if (!contents.includes('buildStagingDirectory')) {
      contents = contents.replace(
        /android\s*\{/,
        `android {\n    externalNativeBuild {\n        cmake {\n            buildStagingDirectory file("\${rootDir}/c")\n        }\n    }`
      );
    }
    if (!contents.includes("assets.srcDirs += ['../../assets/models']")) {
      contents = contents.replace(
        /android\s*\{/,
        `android {\n    sourceSets {\n        main {\n            assets.srcDirs += ['../../assets/models']\n        }\n    }`
      );
    }
    if (!contents.includes("noCompress += ['gguf', 'onnx', 'bin']")) {
      contents = contents.replace(
        /androidResources\s*\{/,
        `androidResources {\n        noCompress += ['gguf', 'onnx', 'bin']`
      );
    }
    cfg.modResults.contents = contents;
    return cfg;
  });

  config = withDangerousMod(config, [
    'android',
    async (cfg) => {
      const proguardPath = path.join(
        cfg.modRequest.platformProjectRoot,
        'app',
        'proguard-rules.pro'
      );
      if (fs.existsSync(proguardPath)) {
        const existing = fs.readFileSync(proguardPath, 'utf8');
        if (!existing.includes('com.rnllama')) {
          fs.writeFileSync(proguardPath, `${existing.trimEnd()}\n${KEEP_RULES}`);
        }
      }
      return cfg;
    },
  ]);

  return config;
}

module.exports = withJarvisAndroid;
