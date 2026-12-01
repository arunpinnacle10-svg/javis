import * as Haptics from 'expo-haptics';
import { useCallback, useEffect, useState } from 'react';
import { AppState, Platform } from 'react-native';

import { releaseOfflineLlmContext, runOfflineLlmPrompt } from '@/services/offline-llm';
import {
  JarvisAutoFixResult,
  JarvisBiometricsStatus,
  JarvisConfig,
  JarvisCore,
  JarvisDiagnosticsResult,
  JarvisLogEntry,
  JarvisOfflineModelStatus,
  JarvisSpeedTestResult,
  JarvisStatus,
  JarvisVoiceOption,
} from '../../modules/jarvis-core';

const INITIAL_STATUS: JarvisStatus = {
  serviceRunning: false,
  state: 'off',
  statusText: 'Standby',
  error: null,
  stayAwakeUntilMs: 0,
  device: {
    batteryPercent: -1,
    isCharging: false,
    network: 'Unknown',
    dateTime: '',
    torchOn: false,
    accessibilityConnected: false,
    notificationsConnected: false,
  },
  permissions: {
    microphone: false,
    notificationsPost: false,
    accessibility: false,
    notificationListener: false,
    overlay: false,
    batteryUnrestricted: false,
    defaultAssistant: false,
    contacts: false,
    callPhone: false,
    mediaAudio: false,
    writeSettings: false,
    dndPolicy: false,
    bluetoothConnect: false,
  },
};

const INITIAL_CONFIG: JarvisConfig = {
  alwaysAwake: false,
  autoStartOnBoot: true,
  aiProvider: 'hybrid',
  geminiApiKey: '',
  groqApiKey: '',
  geminiModel: 'gemini-3.8-flash',
  groqModel: 'llama-3.3-70b-versatile',
  wakeSensitivity: 0.25,
  speakResponses: true,
  speechRate: 1.0,
  speechPitch: 0.98,
  voiceName: '',
  newsCategory: 'general',
  overlayEnabled: true,
  keepCpuAwake: true,
  offlineModelTier: 'auto',
  voiceBiometricsEnabled: false,
  voiceMatchThreshold: 0.52,
  languageMode: 'auto',
  farFieldCapture: true,
  audioCaptureFlow: 'legacy',
  voiceDenoiser: 'gtcrn',
  micSourceMode: 'auto' as const,
  sttEngine: 'auto',
  bluetoothMicEnabled: false,
};

const INITIAL_BIOMETRICS: JarvisBiometricsStatus = {
  enabled: false,
  threshold: 0.52,
  modelBundled: false,
  speakers: [],
};

const INITIAL_OFFLINE_MODEL: JarvisOfflineModelStatus = {
  modelName: 'qwen2.5-0.5b-instruct-q4_k_m.gguf',
  activeTier: '0.5b',
  configuredTier: 'auto',
  bundled: false,
  extracted: false,
  smartDownloaded: false,
  smartDownloading: false,
  modelPath: '',
  sizeMb: 0,
  smartSizeMb: 0,
  totalRamMb: 0,
  availRamMb: 0,
  lowRamMode: true,
  recommendedTier: '0.5b',
  freeStorageGb: 0,
  downloadError: null,
};

export interface SmartDownloadProgress {
  percent: number;
  downloadedMb?: number;
  totalMb?: number;
}

export function useJarvis() {
  const [status, setStatus] = useState<JarvisStatus>(INITIAL_STATUS);
  const [config, setConfig] = useState<JarvisConfig>(INITIAL_CONFIG);
  const [logs, setLogs] = useState<JarvisLogEntry[]>([]);
  const [audioLevel, setAudioLevel] = useState(0);
  const [isSending, setIsSending] = useState(false);
  const [offlineModel, setOfflineModel] = useState<JarvisOfflineModelStatus>(INITIAL_OFFLINE_MODEL);
  const [modelExtractPercent, setModelExtractPercent] = useState<number | null>(null);
  const [smartDownloadProgress, setSmartDownloadProgress] = useState<SmartDownloadProgress | null>(null);
  const [voices, setVoices] = useState<JarvisVoiceOption[]>([]);
  const [diagnostics, setDiagnostics] = useState<JarvisDiagnosticsResult | null>(null);
  const [speedTest, setSpeedTest] = useState<JarvisSpeedTestResult | null>(null);
  const [lastFixResult, setLastFixResult] = useState<JarvisAutoFixResult | null>(null);
  const [isDiagnosing, setIsDiagnosing] = useState(false);
  const [isTestingSpeed, setIsTestingSpeed] = useState(false);
  const [biometrics, setBiometrics] = useState<JarvisBiometricsStatus>(INITIAL_BIOMETRICS);
  const [biometricsEventStatus, setBiometricsEventStatus] = useState<'idle' | 'listening' | 'processing'>('idle');

  const refresh = useCallback(async () => {
    const [st, cfg, history, modelSt, voiceList, bio] = await Promise.all([
      JarvisCore.getStatus(),
      JarvisCore.getConfig(),
      JarvisCore.getLogs(),
      JarvisCore.getOfflineModelStatus(),
      JarvisCore.getAvailableVoices(),
      JarvisCore.getSpeakerProfiles(),
    ]);
    setStatus(st);
    setConfig(cfg);
    setLogs(history);
    setOfflineModel(modelSt);
    setVoices(voiceList);
    setBiometrics(bio);
  }, []);

  useEffect(() => {
    let cancelled = false;

    void Promise.all([
      JarvisCore.getStatus(),
      JarvisCore.getConfig(),
      JarvisCore.getLogs(),
      JarvisCore.getOfflineModelStatus(),
      JarvisCore.getAvailableVoices(),
      JarvisCore.getSpeakerProfiles(),
    ]).then(([st, cfg, history, modelSt, voiceList, bio]) => {
      if (cancelled) return;
      setStatus(st);
      setConfig(cfg);
      setLogs(history);
      setOfflineModel(modelSt);
      setVoices(voiceList);
      setBiometrics(bio);

      // Automatically unpack the bundled GGUF model once in the background on Android
      if (Platform.OS === 'android' && modelSt.bundled && !modelSt.extracted) {
        void JarvisCore.prepareOfflineModel().then((res) => {
          if (!cancelled && res.ready) {
            void JarvisCore.getOfflineModelStatus().then((nextSt) => {
              if (!cancelled) setOfflineModel(nextSt);
            });
          }
        });
      }
    });

    const subState = JarvisCore.addListener('onStateChange', (ev) => {
      setStatus((prev) => ({
        ...prev,
        state: ev.state,
        statusText: ev.statusText,
        error: ev.error,
        serviceRunning: ev.serviceRunning,
        stayAwakeUntilMs: ev.stayAwakeUntilMs ?? prev.stayAwakeUntilMs,
      }));
    });

    const subLevel = JarvisCore.addListener('onAudioLevel', (ev) => {
      setAudioLevel(ev.level);
    });

    const subWake = JarvisCore.addListener('onWakeWord', () => {
      void Haptics.impactAsync(Haptics.ImpactFeedbackStyle.Medium);
    });

    const subLog = JarvisCore.addListener('onLogEntry', (entry) => {
      setLogs((prev) => {
        if (prev.some((x) => x.id === entry.id)) return prev;
        return [...prev.slice(-59), entry];
      });
    });

    const subPerm = JarvisCore.addListener('onPermissionUpdate', () => {
      void refresh();
    });

    const subProgress = JarvisCore.addListener('onOfflineModelProgress', (ev) => {
      if (ev.mode === 'download') {
        if (ev.ready || ev.error) {
          setSmartDownloadProgress(null);
          void JarvisCore.getOfflineModelStatus().then(setOfflineModel);
        } else {
          setSmartDownloadProgress({
            percent: ev.percent,
            downloadedMb: ev.downloadedMb,
            totalMb: ev.totalMb,
          });
        }
        return;
      }
      setModelExtractPercent(ev.ready ? null : ev.percent);
      if (ev.ready) {
        void JarvisCore.getOfflineModelStatus().then(setOfflineModel);
      }
    });

    const subOfflineLlm = JarvisCore.addListener('onOfflineLlmRequest', (ev) => {
      void runOfflineLlmPrompt(ev.prompt, ev.systemPrompt, {
        modelPath: ev.modelPath,
        nCtx: ev.nCtx,
        nPredict: ev.nPredict,
        lowRamMode: ev.lowRamMode,
      }).then((text) => {
        JarvisCore.resolveOfflineLlmRequest(ev.requestId, text ?? '');
      });
    });

    const subBio = JarvisCore.addListener('onVoiceBiometricsEvent', (ev) => {
      if (ev.status === 'listening' || ev.status === 'processing') {
        setBiometricsEventStatus(ev.status);
      } else {
        setBiometricsEventStatus('idle');
      }
    });

    const appStateSub = AppState.addEventListener('change', (next) => {
      if (next === 'active') {
        void refresh();
      }
    });

    return () => {
      cancelled = true;
      subState?.remove();
      subLevel?.remove();
      subWake?.remove();
      subLog?.remove();
      subPerm?.remove();
      subProgress?.remove();
      subOfflineLlm?.remove();
      subBio?.remove();
      appStateSub.remove();
    };
  }, [refresh]);

  const toggleAlwaysAwake = useCallback(async () => {
    await Haptics.selectionAsync();
    if (status.serviceRunning) {
      await JarvisCore.stopAlwaysAwake();
    } else {
      await JarvisCore.requestRuntimePermissions();
      await JarvisCore.startAlwaysAwake();
    }
    await refresh();
  }, [refresh, status.serviceRunning]);

  const triggerListenNow = useCallback(async () => {
    await Haptics.impactAsync(Haptics.ImpactFeedbackStyle.Heavy);
    if (
      status.state === 'listening_command' ||
      status.state === 'thinking' ||
      status.state === 'speaking'
    ) {
      await JarvisCore.cancelActive();
    } else {
      await JarvisCore.requestRuntimePermissions();
      await JarvisCore.triggerListenNow();
    }
    await refresh();
  }, [refresh, status.state]);

  const extendListening = useCallback(async () => {
    await Haptics.selectionAsync();
    await JarvisCore.requestRuntimePermissions();
    await JarvisCore.extendListening();
    await refresh();
  }, [refresh]);

  const sleepAwake = useCallback(async () => {
    await Haptics.selectionAsync();
    await JarvisCore.sleepAwake();
    await refresh();
  }, [refresh]);

  const sendCommand = useCallback(
    async (text: string, speakReply = true) => {
      const trimmed = text.trim();
      if (!trimmed || isSending) return null;
      setIsSending(true);
      try {
        const res = await JarvisCore.sendCommand(trimmed, speakReply);
        await refresh();
        return res;
      } finally {
        setIsSending(false);
      }
    },
    [isSending, refresh]
  );

  const updateSettings = useCallback(
    async (patch: Partial<JarvisConfig>) => {
      const next = await JarvisCore.updateConfig(patch);
      setConfig(next);
      if (patch.offlineModelTier !== undefined) {
        await releaseOfflineLlmContext();
        const modelSt = await JarvisCore.getOfflineModelStatus();
        setOfflineModel(modelSt);
      }
      return next;
    },
    []
  );

  const requestRuntimePermissions = useCallback(async () => {
    await JarvisCore.requestRuntimePermissions();
    await refresh();
  }, [refresh]);

  const openPermissionScreen = useCallback(async (kind: string) => {
    await JarvisCore.openPermissionScreen(kind);
  }, []);

  const clearLogs = useCallback(async () => {
    await JarvisCore.clearLogs();
    setLogs([]);
  }, []);

  const runDiagnostics = useCallback(async () => {
    setIsDiagnosing(true);
    try {
      const res = await JarvisCore.runFullDiagnostics();
      setDiagnostics(res);
      return res;
    } finally {
      setIsDiagnosing(false);
    }
  }, []);

  const autoFixPhone = useCallback(async () => {
    setIsDiagnosing(true);
    try {
      const fix = await JarvisCore.autoResolveIssues();
      setLastFixResult(fix);
      const res = await JarvisCore.runFullDiagnostics();
      setDiagnostics(res);
      await JarvisCore.speakText(fix.summary);
      return fix;
    } finally {
      setIsDiagnosing(false);
    }
  }, []);

  const runSpeedTest = useCallback(async () => {
    setIsTestingSpeed(true);
    try {
      const res = await JarvisCore.runSpeedTest();
      setSpeedTest(res);
      return res;
    } finally {
      setIsTestingSpeed(false);
    }
  }, []);

  const prepareOfflineModel = useCallback(async () => {
    const res = await JarvisCore.prepareOfflineModel();
    await refresh();
    return res;
  }, [refresh]);

  const downloadSmartModel = useCallback(async () => {
    setSmartDownloadProgress({ percent: 0 });
    try {
      const res = await JarvisCore.downloadSmartModel();
      await refresh();
      return res;
    } finally {
      setSmartDownloadProgress(null);
    }
  }, [refresh]);

  const cancelSmartModelDownload = useCallback(async () => {
    await JarvisCore.cancelSmartModelDownload();
    setSmartDownloadProgress(null);
    await refresh();
  }, [refresh]);

  const deleteSmartModel = useCallback(async () => {
    await releaseOfflineLlmContext();
    const ok = await JarvisCore.deleteSmartModel();
    await refresh();
    return ok;
  }, [refresh]);

  const enrollSpeakerVoice = useCallback(
    async (speakerName: string) => {
      setBiometricsEventStatus('listening');
      try {
        await JarvisCore.requestRuntimePermissions();
        const res = await JarvisCore.enrollSpeakerVoice(speakerName);
        await refresh();
        return res;
      } finally {
        setBiometricsEventStatus('idle');
      }
    },
    [refresh]
  );

  const removeSpeakerProfile = useCallback(
    async (speakerName: string) => {
      const ok = await JarvisCore.removeSpeakerProfile(speakerName);
      await refresh();
      return ok;
    },
    [refresh]
  );

  return {
    status,
    config,
    logs,
    audioLevel,
    isSending,
    offlineModel,
    modelExtractPercent,
    smartDownloadProgress,
    biometrics,
    biometricsEventStatus,
    voices,
    diagnostics,
    speedTest,
    lastFixResult,
    isDiagnosing,
    isTestingSpeed,
    refresh,
    toggleAlwaysAwake,
    triggerListenNow,
    extendListening,
    sleepAwake,
    sendCommand,
    updateSettings,
    requestRuntimePermissions,
    openPermissionScreen,
    clearLogs,
    runDiagnostics,
    autoFixPhone,
    runSpeedTest,
    prepareOfflineModel,
    downloadSmartModel,
    cancelSmartModelDownload,
    deleteSmartModel,
    enrollSpeakerVoice,
    removeSpeakerProfile,
  };
}
