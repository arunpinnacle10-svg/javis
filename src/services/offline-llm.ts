import { AppRegistry, Platform } from 'react-native';
import type { LlamaContext } from 'llama.rn';

import { JarvisCore } from '../../modules/jarvis-core';

export interface OfflineLlmRuntimeOptions {
  modelPath?: string;
  nCtx?: number;
  nPredict?: number;
  lowRamMode?: boolean;
}

let activeCtx: LlamaContext | null = null;
let activeKey = '';
let contextPromise: Promise<LlamaContext | null> | null = null;
let idleReleaseTimer: ReturnType<typeof setTimeout> | null = null;
let opQueue: Promise<unknown> = Promise.resolve();

function serializeLlmOp<T>(fn: () => Promise<T>): Promise<T> {
  const next = opQueue.then(fn, fn);
  opQueue = next.then(
    () => undefined,
    () => undefined
  );
  return next;
}

function clearIdleTimer() {
  if (idleReleaseTimer) {
    clearTimeout(idleReleaseTimer);
    idleReleaseTimer = null;
  }
}

async function releaseContextUnsafe(): Promise<void> {
  clearIdleTimer();
  const prev = activeCtx;
  activeCtx = null;
  activeKey = '';
  contextPromise = null;
  if (prev) {
    try {
      await prev.release();
    } catch {
      // Ignore native teardown races
    }
  }
}

export function releaseOfflineLlmContext(): Promise<void> {
  clearIdleTimer();
  return serializeLlmOp(releaseContextUnsafe);
}

function scheduleIdleRelease(lowRamMode: boolean) {
  clearIdleTimer();
  // Release idle native llama context so background wake/STT stays within OS memory limits
  const delayMs = lowRamMode ? 90_000 : 240_000;
  idleReleaseTimer = setTimeout(() => {
    void releaseOfflineLlmContext();
  }, delayMs);
}

async function resolveTargetConfig(opts?: OfflineLlmRuntimeOptions): Promise<{
  modelPath: string;
  nCtx: number;
  nPredict: number;
  nThreads: number;
  lowRamMode: boolean;
} | null> {
  const status = await JarvisCore.getOfflineModelStatus();
  let modelPath = opts?.modelPath || status.modelPath;

  if (!status.extracted && status.activeTier === '0.5b' && status.bundled) {
    const res = await JarvisCore.prepareOfflineModel();
    if (!res.ready || !res.modelPath) return null;
    if (!opts?.modelPath) {
      modelPath = res.modelPath;
    }
  }

  if (!modelPath) return null;
  const lowRamMode = opts?.lowRamMode ?? status.lowRamMode;
  const nCtx = opts?.nCtx ?? (lowRamMode ? 1024 : 1536);
  const nPredict = opts?.nPredict ?? (lowRamMode ? 72 : 96);
  const nThreads = lowRamMode ? 2 : 4;
  return { modelPath, nCtx, nPredict, nThreads, lowRamMode };
}

async function getOrInitContext(
  modelPath: string,
  nCtx: number,
  nThreads: number
): Promise<LlamaContext | null> {
  if (Platform.OS !== 'android') return null;

  const targetKey = `${modelPath}:${nCtx}:${nThreads}`;
  if (activeCtx && activeKey === targetKey) {
    return activeCtx;
  }

  if (contextPromise && activeKey === targetKey) {
    return contextPromise;
  }

  if (activeCtx || contextPromise) {
    await releaseContextUnsafe();
  }

  activeKey = targetKey;
  contextPromise = (async () => {
    try {
      const { initLlama } = await import('llama.rn');
      const ctx = await initLlama({
        model: modelPath,
        n_ctx: nCtx,
        n_threads: nThreads,
        n_gpu_layers: 0,
        use_mlock: false,
      });
      activeCtx = ctx;
      return ctx;
    } catch {
      activeCtx = null;
      activeKey = '';
      contextPromise = null;
      return null;
    }
  })();

  return contextPromise;
}

function cleanModelText(raw: string | undefined): string | null {
  if (!raw) return null;
  const cleaned = raw
    .replace(/<think>[\s\S]*?<\/think>/gi, ' ')
    .replace(/<\|[^|]+\|>/g, ' ')
    .replace(/\s+/g, ' ')
    .trim();
  if (!cleaned || !/[A-Za-z0-9\u0B80-\u0BFF]/.test(cleaned)) {
    return null;
  }
  return cleaned;
}

export function runOfflineLlmPrompt(
  prompt: string,
  systemPrompt: string,
  opts?: OfflineLlmRuntimeOptions
): Promise<string | null> {
  clearIdleTimer();
  return serializeLlmOp(async () => {
    clearIdleTimer();
    const target = await resolveTargetConfig(opts);
    if (!target) return null;

    const ctx = await getOrInitContext(target.modelPath, target.nCtx, target.nThreads);
    if (!ctx) return null;

    try {
      const result = await ctx.completion({
        messages: [
          { role: 'system', content: systemPrompt },
          { role: 'user', content: prompt },
        ],
        n_predict: target.nPredict,
        temperature: 0.45,
        stop: ['<|im_end|>', '<|endoftext|>', '<|im_start|>'],
      });
      return cleanModelText(result.text);
    } catch {
      return null;
    } finally {
      scheduleIdleRelease(target.lowRamMode);
    }
  });
}

if (Platform.OS === 'android') {
  AppRegistry.registerHeadlessTask('JarvisOfflineLlmTask', () => {
    return async (taskData: {
      requestId?: string;
      prompt?: string;
      systemPrompt?: string;
      modelPath?: string;
      nCtx?: number;
      nPredict?: number;
      lowRamMode?: boolean;
    }) => {
      const requestId = taskData?.requestId;
      if (!requestId) return;
      try {
        const reply = await runOfflineLlmPrompt(
          taskData.prompt ?? '',
          taskData.systemPrompt ?? '',
          {
            modelPath: taskData.modelPath,
            nCtx: taskData.nCtx,
            nPredict: taskData.nPredict,
            lowRamMode: taskData.lowRamMode,
          }
        );
        JarvisCore.resolveOfflineLlmRequest(requestId, reply ?? '');
      } catch {
        JarvisCore.resolveOfflineLlmRequest(requestId, '');
      }
    };
  });
}
