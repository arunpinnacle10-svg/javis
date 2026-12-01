#!/usr/bin/env node
/**
 * Automatically downloads and sets up offline AI models and Sherpa-ONNX Android native binaries
 * that are excluded from Git due to GitHub file size limits.
 * Runs automatically on `npm install` (postinstall) or manually via `npm run setup-models`.
 */
import fs from 'node:fs';
import path from 'node:path';
import os from 'node:os';
import { createHash } from 'node:crypto';
import http from 'node:http';
import https from 'node:https';
import zlib from 'node:zlib';
import { fileURLToPath } from 'node:url';
import { execFileSync } from 'node:child_process';

if (process.env.JARVIS_SKIP_ASSETS === '1') {
  console.log('[jarvis-setup] Skipping asset download (JARVIS_SKIP_ASSETS=1).');
  process.exit(0);
}

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.resolve(__dirname, '..');
const JARVIS_ANDROID = path.join(ROOT, 'modules', 'jarvis-core', 'android');
const ASSETS_DIR = path.join(JARVIS_ANDROID, 'src', 'main', 'assets');
const KWS_DIR = path.join(ASSETS_DIR, 'kws');
const ASR_DIR = path.join(ASSETS_DIR, 'asr');
const ASR_MULTI_DIR = path.join(ASSETS_DIR, 'asr_multi');
const WHISPER_DIR = path.join(ASSETS_DIR, 'whisper');
const SPEAKER_DIR = path.join(ASSETS_DIR, 'speaker');
const ENHANCE_DIR = path.join(ASSETS_DIR, 'enhance');
const VAD_DIR = path.join(ASSETS_DIR, 'vad');
const RNNOISE_GENERATED_DIR = path.join(JARVIS_ANDROID, 'src', 'main', 'cpp', 'rnnoise', 'generated');
const LIBS_DIR = path.join(JARVIS_ANDROID, 'libs');
const JNILIBS_ARM64_DIR = path.join(JARVIS_ANDROID, 'src', 'main', 'jniLibs', 'arm64-v8a');
const LLM_DIR = path.join(ROOT, 'assets', 'models');

const URLS = {
  qwen05b:
    'https://huggingface.co/Qwen/Qwen2.5-0.5B-Instruct-GGUF/resolve/main/qwen2.5-0.5b-instruct-q4_k_m.gguf',
  speakerCampp:
    'https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/wespeaker_en_voxceleb_CAM++.onnx',
  sherpaAar:
    'https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.3/sherpa-onnx-2.0.3.aar',
  kwsTar:
    'https://github.com/k2-fsa/sherpa-onnx/releases/download/kws-models/sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01.tar.bz2',
  asrTar:
    'https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-moonshine-tiny-en-int8.tar.bz2',
  dolphinTar:
    'https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-dolphin-base-ctc-multi-lang-int8-2025-04-02.tar.bz2',
  whisperTar:
    'https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-whisper-base.en.tar.bz2',
  gtcrn:
    'https://github.com/k2-fsa/sherpa-onnx/releases/download/speech-enhancement-models/gtcrn_simple.onnx',
  sileroVad:
    'https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx',
  rnnoiseModel:
    'https://media.xiph.org/rnnoise/models/rnnoise_data-0a8755f8e2d834eff6a54714ecc7d75f9932e845df35f8b59bc52a7cfe6e8b37.tar.gz',
};

const RNNOISE_MODEL_SHA256 = '0a8755f8e2d834eff6a54714ecc7d75f9932e845df35f8b59bc52a7cfe6e8b37';

function hasFile(filePath, minBytes = 1024) {
  try {
    return fs.statSync(filePath).size >= minBytes;
  } catch {
    return false;
  }
}

function downloadFile(url, destPath, label, redirects = 0) {
  if (redirects > 8) {
    return Promise.reject(new Error(`Too many redirects for ${url}`));
  }
  fs.mkdirSync(path.dirname(destPath), { recursive: true });
  const tmpPath = `${destPath}.part`;

  return new Promise((resolve, reject) => {
    const client = url.startsWith('https:') ? https : http;
    const req = client.get(
      url,
      { headers: { 'User-Agent': 'JarvisRepoSetup/1.0' } },
      (res) => {
        const status = res.statusCode || 0;
        if ([301, 302, 303, 307, 308].includes(status) && res.headers.location) {
          res.resume();
          const nextUrl = new URL(res.headers.location, url).toString();
          resolve(downloadFile(nextUrl, destPath, label, redirects + 1));
          return;
        }
        if (status < 200 || status >= 300) {
          res.resume();
          reject(new Error(`HTTP ${status} downloading ${label} (${url})`));
          return;
        }

        const total = Number(res.headers['content-length'] || 0);
        let received = 0;
        let lastPct = -10;
        const out = fs.createWriteStream(tmpPath);

        res.on('data', (chunk) => {
          received += chunk.length;
          if (total > 0) {
            const pct = Math.floor((received * 100) / total);
            if (pct >= lastPct + 10 || pct === 100) {
              lastPct = pct;
              const mb = (received / 1048576).toFixed(1);
              const totalMb = (total / 1048576).toFixed(1);
              process.stdout.write(`\r[jarvis-setup] ${label}: ${pct}% (${mb}/${totalMb} MB)   `);
            }
          }
        });

        res.pipe(out);
        out.on('finish', () => {
          out.close(() => {
            fs.renameSync(tmpPath, destPath);
            if (total > 0) process.stdout.write('\n');
            else console.log(`[jarvis-setup] Downloaded ${label}`);
            resolve();
          });
        });
        out.on('error', (err) => {
          try { fs.unlinkSync(tmpPath); } catch {}
          reject(err);
        });
      }
    );
    req.on('error', (err) => {
      try { fs.unlinkSync(tmpPath); } catch {}
      reject(err);
    });
  });
}

function extractZipEntries(zipPath, picker) {
  const buf = fs.readFileSync(zipPath);
  // Locate End of Central Directory (0x06054b50) from end
  let eocdOffset = -1;
  for (let i = buf.length - 22; i >= Math.max(0, buf.length - 65558); i--) {
    if (buf.readUInt32LE(i) === 0x06054b50) {
      eocdOffset = i;
      break;
    }
  }
  if (eocdOffset < 0) throw new Error(`Invalid ZIP/AAR archive: ${zipPath}`);

  const totalEntries = buf.readUInt16LE(eocdOffset + 10);
  let cdOffset = buf.readUInt32LE(eocdOffset + 16);

  for (let i = 0; i < totalEntries; i++) {
    if (buf.readUInt32LE(cdOffset) !== 0x02014b50) {
      throw new Error('Corrupt ZIP central directory entry');
    }
    const method = buf.readUInt16LE(cdOffset + 10);
    const compSize = buf.readUInt32LE(cdOffset + 20);
    const nameLen = buf.readUInt16LE(cdOffset + 28);
    const extraLen = buf.readUInt16LE(cdOffset + 30);
    const commentLen = buf.readUInt16LE(cdOffset + 32);
    const localHeaderOffset = buf.readUInt32LE(cdOffset + 42);
    const entryName = buf.toString('utf8', cdOffset + 46, cdOffset + 46 + nameLen);

    cdOffset += 46 + nameLen + extraLen + commentLen;

    const outPath = picker(entryName);
    if (!outPath) continue;

    if (buf.readUInt32LE(localHeaderOffset) !== 0x04034b50) {
      throw new Error(`Invalid local header for ${entryName}`);
    }
    const localNameLen = buf.readUInt16LE(localHeaderOffset + 26);
    const localExtraLen = buf.readUInt16LE(localHeaderOffset + 28);
    const dataStart = localHeaderOffset + 30 + localNameLen + localExtraLen;
    const rawSlice = buf.subarray(dataStart, dataStart + compSize);

    let data;
    if (method === 0) data = rawSlice;
    else if (method === 8) data = zlib.inflateRawSync(rawSlice);
    else throw new Error(`Unsupported ZIP compression method ${method} for ${entryName}`);

    fs.mkdirSync(path.dirname(outPath), { recursive: true });
    fs.writeFileSync(outPath, data);
  }
}

function findFilesRecursive(dir, list = []) {
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) findFilesRecursive(full, list);
    else list.push(full);
  }
  return list;
}

async function ensureQwenModel() {
  const dest = path.join(LLM_DIR, 'qwen2.5-0.5b-instruct-q4_k_m.gguf');
  if (hasFile(dest, 400_000_000)) {
    console.log('[jarvis-setup] Qwen2.5-0.5B GGUF already present.');
    return;
  }
  await downloadFile(URLS.qwen05b, dest, 'Qwen2.5-0.5B Q4_K_M GGUF');
}

async function ensureSpeakerModel() {
  const dest = path.join(SPEAKER_DIR, 'speaker_model.onnx');
  if (hasFile(dest, 20_000_000)) {
    console.log('[jarvis-setup] Speaker Biometrics ONNX model already present.');
    return;
  }
  await downloadFile(URLS.speakerCampp, dest, 'WeSpeaker CAM++ Voice Biometrics');
}

async function ensureSherpaNative(tmpDir) {
  const jarDest = path.join(LIBS_DIR, 'sherpa-onnx-2.0.3.jar');
  const neededSo = [
    'libonnxruntime.so',
    'libsherpa-onnx-c-api.so',
    'libsherpa-onnx-cxx-api.so',
    'libsherpa-onnx-jni.so',
  ];
  const allReady =
    hasFile(jarDest, 100_000) &&
    neededSo.every((name) => hasFile(path.join(JNILIBS_ARM64_DIR, name), 100_000));
  if (allReady) {
    console.log('[jarvis-setup] Sherpa-ONNX JAR & ARM64 .so libs already present.');
    return;
  }

  const aarPath = path.join(tmpDir, 'sherpa-onnx-2.0.3.aar');
  await downloadFile(URLS.sherpaAar, aarPath, 'Sherpa-ONNX Android AAR 2.0.3');
  console.log('[jarvis-setup] Extracting Sherpa-ONNX JAR & arm64-v8a .so libs...');
  extractZipEntries(aarPath, (entryName) => {
    if (entryName === 'classes.jar') return jarDest;
    if (entryName.startsWith('jni/arm64-v8a/') && entryName.endsWith('.so')) {
      return path.join(JNILIBS_ARM64_DIR, path.basename(entryName));
    }
    return null;
  });
}

async function ensureKwsModels(tmpDir) {
  const needed = ['encoder.int8.onnx', 'decoder.int8.onnx', 'joiner.int8.onnx', 'tokens.txt'];
  if (needed.every((n) => hasFile(path.join(KWS_DIR, n), 1024))) {
    console.log('[jarvis-setup] Wake-word (KWS) ONNX models already present.');
    return;
  }

  const tarPath = path.join(tmpDir, 'kws.tar.bz2');
  const extDir = path.join(tmpDir, 'kws');
  fs.mkdirSync(extDir, { recursive: true });
  await downloadFile(URLS.kwsTar, tarPath, 'Sherpa-ONNX Wake-Word KWS');
  console.log('[jarvis-setup] Extracting Wake-Word KWS model...');
  execFileSync('tar', ['-xjf', tarPath, '-C', extDir], { stdio: 'inherit' });

  const files = findFilesRecursive(extDir);
  fs.mkdirSync(KWS_DIR, { recursive: true });
  const copyFirst = (regex, outName) => {
    const hit = files.find((f) => regex.test(path.basename(f)));
    if (!hit) throw new Error(`Missing ${outName} in extracted KWS archive`);
    fs.copyFileSync(hit, path.join(KWS_DIR, outName));
  };
  copyFirst(/^encoder.*\.int8\.onnx$/, 'encoder.int8.onnx');
  copyFirst(/^decoder.*\.onnx$/, 'decoder.int8.onnx');
  copyFirst(/^joiner.*\.int8\.onnx$/, 'joiner.int8.onnx');
  if (!hasFile(path.join(KWS_DIR, 'tokens.txt'), 100)) {
    copyFirst(/^tokens\.txt$/, 'tokens.txt');
  }
}

async function ensureAsrModels(tmpDir) {
  const needed = [
    'preprocess.onnx',
    'encode.int8.onnx',
    'uncached_decode.int8.onnx',
    'cached_decode.int8.onnx',
    'tokens.txt',
  ];
  if (needed.every((n) => hasFile(path.join(ASR_DIR, n), 1024))) {
    console.log('[jarvis-setup] Moonshine STT (ASR) models already present.');
    return;
  }

  const tarPath = path.join(tmpDir, 'asr.tar.bz2');
  const extDir = path.join(tmpDir, 'asr');
  fs.mkdirSync(extDir, { recursive: true });
  await downloadFile(URLS.asrTar, tarPath, 'Sherpa-ONNX Moonshine STT');
  console.log('[jarvis-setup] Extracting Moonshine STT model...');
  execFileSync('tar', ['-xjf', tarPath, '-C', extDir], { stdio: 'inherit' });

  const files = findFilesRecursive(extDir);
  fs.mkdirSync(ASR_DIR, { recursive: true });
  for (const name of needed) {
    const dest = path.join(ASR_DIR, name);
    if (hasFile(dest, 1024)) continue;
    const hit = files.find((f) => path.basename(f) === name);
    if (!hit) throw new Error(`Missing ${name} in extracted ASR archive`);
    fs.copyFileSync(hit, dest);
  }
}

async function ensureDolphinModels(tmpDir) {
  const needed = ['model.int8.onnx', 'tokens.txt'];
  if (needed.every((n) => hasFile(path.join(ASR_MULTI_DIR, n), 1024))) {
    console.log('[jarvis-setup] Dolphin Tamil+English ASR models already present.');
    return;
  }

  const tarPath = path.join(tmpDir, 'dolphin.tar.bz2');
  const extDir = path.join(tmpDir, 'dolphin');
  fs.mkdirSync(extDir, { recursive: true });
  await downloadFile(URLS.dolphinTar, tarPath, 'Sherpa-ONNX Dolphin Tamil+English STT');
  console.log('[jarvis-setup] Extracting Dolphin Tamil+English ASR model...');
  execFileSync('tar', ['-xjf', tarPath, '-C', extDir], { stdio: 'inherit' });

  const files = findFilesRecursive(extDir);
  fs.mkdirSync(ASR_MULTI_DIR, { recursive: true });
  for (const name of needed) {
    const dest = path.join(ASR_MULTI_DIR, name);
    if (hasFile(dest, 1024)) continue;
    const hit = files.find((f) => path.basename(f) === name);
    if (!hit) throw new Error(`Missing ${name} in extracted Dolphin archive`);
    fs.copyFileSync(hit, dest);
  }
}

async function ensureWhisperModels(tmpDir) {
  const needed = ['encoder.int8.onnx', 'decoder.int8.onnx', 'tokens.txt'];
  if (needed.every((n) => hasFile(path.join(WHISPER_DIR, n), 1024))) {
    console.log('[jarvis-setup] Whisper (base.en int8) STT models already present.');
    return;
  }

  const tarPath = path.join(tmpDir, 'whisper.tar.bz2');
  const extDir = path.join(tmpDir, 'whisper');
  fs.mkdirSync(extDir, { recursive: true });
  await downloadFile(URLS.whisperTar, tarPath, 'Sherpa-ONNX Whisper base.en int8 STT');
  console.log('[jarvis-setup] Extracting Whisper base.en STT model...');
  execFileSync('tar', ['-xjf', tarPath, '-C', extDir], { stdio: 'inherit' });

  const files = findFilesRecursive(extDir);
  fs.mkdirSync(WHISPER_DIR, { recursive: true });
  const copyFirst = (regex, outName) => {
    const hit = files.find((f) => regex.test(path.basename(f)));
    if (!hit) throw new Error(`Missing ${outName} in extracted Whisper archive`);
    fs.copyFileSync(hit, path.join(WHISPER_DIR, outName));
  };
  copyFirst(/encoder\.int8\.onnx$/, 'encoder.int8.onnx');
  copyFirst(/decoder\.int8\.onnx$/, 'decoder.int8.onnx');
  if (!hasFile(path.join(WHISPER_DIR, 'tokens.txt'), 100)) {
    copyFirst(/tokens\.txt$/, 'tokens.txt');
  }
}

async function ensureGtcrnModel() {
  const dest = path.join(ENHANCE_DIR, 'gtcrn_simple.onnx');
  if (hasFile(dest, 400_000)) {
    console.log('[jarvis-setup] GTCRN denoiser already present.');
    return;
  }
  fs.mkdirSync(ENHANCE_DIR, { recursive: true });
  await downloadFile(URLS.gtcrn, dest, 'Sherpa-ONNX GTCRN Speech Enhancer');
}

async function ensureSileroVad() {
  const dest = path.join(VAD_DIR, 'silero_vad.onnx');
  if (hasFile(dest, 400_000)) {
    console.log('[jarvis-setup] Silero VAD already present.');
    return;
  }
  fs.mkdirSync(VAD_DIR, { recursive: true });
  await downloadFile(URLS.sileroVad, dest, 'Silero Neural VAD');
}

async function sha256File(filePath) {
  return new Promise((resolve, reject) => {
    const hash = createHash('sha256');
    const stream = fs.createReadStream(filePath);
    stream.on('data', (chunk) => hash.update(chunk));
    stream.on('error', reject);
    stream.on('end', () => resolve(hash.digest('hex')));
  });
}

async function ensureRnnoiseModel(tmpDir) {
  const modelPath = path.join(RNNOISE_GENERATED_DIR, 'rnnoise_data.c');
  const headerPath = path.join(RNNOISE_GENERATED_DIR, 'rnnoise_data.h');
  if (hasFile(modelPath, 25_000_000) && hasFile(headerPath, 500)) {
    console.log('[jarvis-setup] RNNoise model sources already present.');
    return;
  }

  const archivePath = path.join(tmpDir, 'rnnoise-model.tar.gz');
  const extractDir = path.join(tmpDir, 'rnnoise-model');
  await downloadFile(URLS.rnnoiseModel, archivePath, 'RNNoise lightweight model');
  const actualHash = await sha256File(archivePath);
  if (actualHash !== RNNOISE_MODEL_SHA256) {
    throw new Error(`RNNoise model checksum mismatch (${actualHash})`);
  }

  fs.mkdirSync(extractDir, { recursive: true });
  execFileSync(
    'tar',
    ['-xzf', archivePath, '-C', extractDir, 'src/rnnoise_data_little.c', 'src/rnnoise_data_little.h'],
    { stdio: 'inherit' }
  );
  fs.mkdirSync(RNNOISE_GENERATED_DIR, { recursive: true });
  fs.copyFileSync(
    path.join(extractDir, 'src', 'rnnoise_data_little.c'),
    modelPath
  );
  fs.copyFileSync(
    path.join(extractDir, 'src', 'rnnoise_data_little.h'),
    headerPath
  );
}

async function main() {
  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'jarvis-assets-'));
  try {
    await ensureQwenModel();
    await ensureSpeakerModel();
    await ensureSherpaNative(tmpDir);
    await ensureKwsModels(tmpDir);
    await ensureAsrModels(tmpDir);
    await ensureDolphinModels(tmpDir);
    await ensureWhisperModels(tmpDir).catch((e) =>
      console.warn('[jarvis-setup] Whisper optional model skipped (will fall back to Moonshine):', e.message)
    );
    await ensureRnnoiseModel(tmpDir).catch((e) =>
      console.warn('[jarvis-setup] RNNoise optional model skipped:', e.message)
    );
    // Optional neural models — graceful fallback if download fails
    await ensureGtcrnModel().catch((e) =>
      console.warn('[jarvis-setup] GTCRN denoiser optional model skipped:', e.message)
    );
    await ensureSileroVad().catch((e) =>
      console.warn('[jarvis-setup] Silero VAD optional model skipped:', e.message)
    );
    console.log('[jarvis-setup] All offline models & Sherpa-ONNX native assets are ready.');
  } finally {
    fs.rmSync(tmpDir, { recursive: true, force: true });
  }
}

main().catch((err) => {
  console.error('[jarvis-setup] Asset setup failed:', err.message || err);
  console.error('[jarvis-setup] Retry with: npm run setup-models');
  process.exit(1);
});
