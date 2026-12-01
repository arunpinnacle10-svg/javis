import { requireOptionalNativeModule, EventSubscription } from 'expo-modules-core';
import { Platform } from 'react-native';

export type JarvisState =
  | 'off'
  | 'listening_wake'
  | 'listening_awake'
  | 'listening_command'
  | 'thinking'
  | 'speaking'
  | 'error';

export type AiProvider = 'hybrid' | 'gemini' | 'groq' | 'offline';
export type NewsCategory = 'general' | 'tech' | 'world' | 'business' | 'science' | 'india' | 'tamil';
export type OfflineModelTier = 'auto' | '0.5b' | '1.5b';
export type JarvisLanguageMode = 'auto' | 'en' | 'ta';
export type VoiceAudioFlow = 'legacy' | 'oboe_aec3' | 'oboe_system_aec3';
export type MicSourceMode = 'auto' | 'voice_recognition' | 'mic' | 'voice_communication' | 'unprocessed';
export type VoiceDenoiser = 'gtcrn' | 'rnnoise';
export type SttEngine = 'auto' | 'moonshine' | 'dolphin' | 'whisper';

export interface JarvisConfig {
  alwaysAwake: boolean;
  autoStartOnBoot: boolean;
  aiProvider: AiProvider;
  geminiApiKey: string;
  groqApiKey: string;
  geminiModel: string;
  groqModel: string;
  wakeSensitivity: number;
  speakResponses: boolean;
  speechRate: number;
  speechPitch: number;
  voiceName: string;
  newsCategory: NewsCategory;
  overlayEnabled: boolean;
  keepCpuAwake: boolean;
  offlineModelTier: OfflineModelTier;
  voiceBiometricsEnabled: boolean;
  voiceMatchThreshold: number;
  languageMode: JarvisLanguageMode;
  farFieldCapture: boolean;
  audioCaptureFlow: VoiceAudioFlow;
  voiceDenoiser: VoiceDenoiser;
  micSourceMode: MicSourceMode;
  sttEngine: SttEngine;
  bluetoothMicEnabled: boolean;
}

export interface JarvisPermissionsStatus {
  microphone: boolean;
  notificationsPost: boolean;
  accessibility: boolean;
  notificationListener: boolean;
  overlay: boolean;
  batteryUnrestricted: boolean;
  defaultAssistant: boolean;
  contacts: boolean;
  callPhone: boolean;
  mediaAudio: boolean;
  writeSettings: boolean;
  dndPolicy: boolean;
  bluetoothConnect: boolean;
}

export interface JarvisDeviceStatus {
  batteryPercent: number;
  isCharging: boolean;
  network: string;
  dateTime: string;
  torchOn: boolean;
  accessibilityConnected: boolean;
  notificationsConnected: boolean;
  hasTamilTts?: boolean;
  activeMicLabel?: string;
  neuralEnhanceReady?: boolean;
  rnnoiseReady?: boolean;
  oboeAec3Ready?: boolean;
}

export interface JarvisStatus {
  serviceRunning: boolean;
  state: JarvisState;
  statusText: string;
  error: string | null;
  stayAwakeUntilMs: number;
  device: JarvisDeviceStatus;
  permissions: JarvisPermissionsStatus;
}

export interface JarvisLogEntry {
  id: string;
  role: 'user' | 'assistant';
  text: string;
  source: 'voice' | 'text';
  timestamp: number;
  actions: string[];
}

export interface JarvisNewsArticle {
  title: string;
  source: string;
  summary: string;
  url: string;
  publishedAt: string;
}

export interface JarvisNotificationItem {
  key: string;
  packageName: string;
  appName: string;
  title: string;
  text: string;
  timestamp: number;
  canReply: boolean;
}

export interface JarvisSpeedTestResult {
  connected: boolean;
  networkType: string;
  airplaneOn: boolean;
  vpnActive: boolean;
  validated: boolean;
  pingMs: number;
  downloadMbps: number;
  dnsOk: boolean;
  wifiLinkMbps: number;
  wifiRssiDbm: number;
  summary: string;
}

export interface JarvisDiagnosticIssue {
  id: string;
  category: string;
  severity: 'ok' | 'warn' | 'critical';
  title: string;
  detail: string;
  autoFixable: boolean;
  fixPanel: string | null;
}

export interface JarvisDiagnosticsResult {
  healthScore: number;
  freeStorageGb: number;
  totalStorageGb: number;
  availRamMb: number;
  batteryPercent: number;
  temperatureC: number;
  cacheMb: number;
  issues: JarvisDiagnosticIssue[];
  summary: string;
}

export interface JarvisAutoFixResult {
  fixed: string[];
  needsManual: string[];
  healthScore: number;
  summary: string;
}

export interface JarvisVoiceOption {
  name: string;
  locale: string;
  quality: number;
  offline: boolean;
}

export interface JarvisOfflineModelStatus {
  modelName: string;
  activeTier: '0.5b' | '1.5b';
  configuredTier: OfflineModelTier;
  bundled: boolean;
  extracted: boolean;
  smartDownloaded: boolean;
  smartDownloading: boolean;
  modelPath: string;
  sizeMb: number;
  smartSizeMb: number;
  totalRamMb: number;
  availRamMb: number;
  lowRamMode: boolean;
  recommendedTier: '0.5b' | '1.5b';
  freeStorageGb: number;
  downloadError?: string | null;
}

export interface JarvisSpeakerProfile {
  name: string;
  sampleCount: number;
  createdAt: number;
}

export interface JarvisBiometricsStatus {
  enabled: boolean;
  threshold: number;
  modelBundled: boolean;
  speakers: JarvisSpeakerProfile[];
}

type JarvisEvents = {
  onStateChange: (payload: {
    state: JarvisState;
    statusText: string;
    error: string | null;
    serviceRunning: boolean;
    stayAwakeUntilMs?: number;
  }) => void;
  onWakeWord: (payload: { keyword: string; timestamp: number }) => void;
  onAudioLevel: (payload: { level: number }) => void;
  onLogEntry: (payload: JarvisLogEntry) => void;
  onPermissionUpdate: (payload: Record<string, boolean>) => void;
  onOfflineLlmRequest: (payload: {
    requestId: string;
    prompt: string;
    systemPrompt: string;
    modelPath?: string;
    modelName?: string;
    activeTier?: '0.5b' | '1.5b';
    nCtx?: number;
    nPredict?: number;
    lowRamMode?: boolean;
  }) => void;
  onOfflineModelProgress: (payload: {
    percent: number;
    ready: boolean;
    mode?: 'extract' | 'download';
    downloadedMb?: number;
    totalMb?: number;
    error?: string;
  }) => void;
  onVoiceBiometricsEvent: (payload: {
    status: 'listening' | 'processing' | 'done' | 'error';
    speakerName?: string;
  }) => void;
};

interface NativeJarvisModule {
  getStatus(): Promise<JarvisStatus>;
  requestRuntimePermissions(): Promise<Record<string, unknown>>;
  startAlwaysAwake(): Promise<{ started: boolean; reason?: string }>;
  stopAlwaysAwake(): Promise<{ stopped: boolean }>;
  triggerListenNow(): Promise<{ ok: boolean; reason?: string }>;
  cancelActive(): Promise<boolean>;
  extendListening(): Promise<{ ok: boolean }>;
  sleepAwake(): Promise<{ ok: boolean }>;
  getConfig(): Promise<JarvisConfig>;
  updateConfig(patch: Partial<JarvisConfig>): Promise<JarvisConfig>;
  sendCommand(text: string, speakReply: boolean): Promise<{ reply: string; actions: string[] }>;
  executeOfflineActionJson(
    actionJson: string
  ): Promise<{ name: string; success: boolean; message: string; observation?: string }>;
  speakText(text: string): Promise<boolean>;
  stopSpeaking(): Promise<boolean>;
  getAvailableVoices(): Promise<JarvisVoiceOption[]>;
  getLogs(): Promise<JarvisLogEntry[]>;
  clearLogs(): Promise<boolean>;
  fetchNews(category: string, limit: number): Promise<JarvisNewsArticle[]>;
  getNotifications(): Promise<JarvisNotificationItem[]>;
  getInstalledApps(): Promise<string[]>;
  getScreenSnapshot(): Promise<{ available: boolean; packageName: string; summary: string }>;
  runSpeedTest(): Promise<JarvisSpeedTestResult>;
  runFullDiagnostics(): Promise<JarvisDiagnosticsResult>;
  autoResolveIssues(): Promise<JarvisAutoFixResult>;
  getOfflineModelStatus(): Promise<JarvisOfflineModelStatus>;
  prepareOfflineModel(): Promise<{ ready: boolean; modelPath: string }>;
  downloadSmartModel(): Promise<{ success: boolean; message: string }>;
  cancelSmartModelDownload(): Promise<boolean>;
  deleteSmartModel(): Promise<boolean>;
  getSpeakerProfiles(): Promise<JarvisBiometricsStatus>;
  enrollSpeakerVoice(speakerName: string): Promise<{
    success: boolean;
    speakerName?: string;
    sampleCount?: number;
    totalSpeakers?: number;
    message: string;
  }>;
  removeSpeakerProfile(speakerName: string): Promise<boolean>;
  clearSpeakerProfiles(): Promise<boolean>;
  resolveOfflineLlmRequest(requestId: string, responseText: string): boolean;
  openPermissionScreen(kind: string): Promise<boolean>;
  addListener<K extends keyof JarvisEvents>(eventName: K, listener: JarvisEvents[K]): EventSubscription;
}

const native =
  Platform.OS === 'android'
    ? requireOptionalNativeModule<NativeJarvisModule>('JarvisCore')
    : null;

export const isJarvisNativeAvailable = Boolean(native);

const FALLBACK_CONFIG: JarvisConfig = {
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
  micSourceMode: 'auto',
  sttEngine: 'auto',
  bluetoothMicEnabled: false,
};

const FALLBACK_STATUS: JarvisStatus = {
  serviceRunning: false,
  state: 'off',
  statusText: Platform.OS === 'android' ? 'Requires Android APK' : 'Android only',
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

export const JarvisCore = {
  async getStatus(): Promise<JarvisStatus> {
    if (!native) return FALLBACK_STATUS;
    return native.getStatus();
  },
  async requestRuntimePermissions() {
    if (!native) return {};
    return native.requestRuntimePermissions();
  },
  async startAlwaysAwake() {
    if (!native) return { started: false, reason: 'Native module unavailable.' };
    return native.startAlwaysAwake();
  },
  async stopAlwaysAwake() {
    if (!native) return { stopped: true };
    return native.stopAlwaysAwake();
  },
  async triggerListenNow() {
    if (!native) return { ok: false, reason: 'Native module unavailable.' };
    return native.triggerListenNow();
  },
  async cancelActive() {
    if (!native) return false;
    return native.cancelActive();
  },
  async extendListening() {
    if (!native) return { ok: false };
    return native.extendListening();
  },
  async sleepAwake() {
    if (!native) return { ok: false };
    return native.sleepAwake();
  },
  async getConfig(): Promise<JarvisConfig> {
    if (!native) return FALLBACK_CONFIG;
    return native.getConfig();
  },
  async updateConfig(patch: Partial<JarvisConfig>): Promise<JarvisConfig> {
    if (!native) return { ...FALLBACK_CONFIG, ...patch };
    return native.updateConfig(patch);
  },
  async sendCommand(text: string, speakReply = true) {
    if (!native) {
      return {
        reply: 'Native Android module is only active inside the Android APK.',
        actions: [],
      };
    }
    return native.sendCommand(text, speakReply);
  },
  async executeOfflineActionJson(actionJson: string) {
    if (!native) return { name: 'noop', success: false, message: 'Unavailable' };
    return native.executeOfflineActionJson(actionJson);
  },
  async speakText(text: string) {
    if (!native) return false;
    return native.speakText(text);
  },
  async stopSpeaking() {
    if (!native) return false;
    return native.stopSpeaking();
  },
  async getAvailableVoices(): Promise<JarvisVoiceOption[]> {
    if (!native) return [];
    return native.getAvailableVoices();
  },
  async getLogs(): Promise<JarvisLogEntry[]> {
    if (!native) return [];
    return native.getLogs();
  },
  async clearLogs() {
    if (!native) return false;
    return native.clearLogs();
  },
  async fetchNews(category: NewsCategory, limit = 8): Promise<JarvisNewsArticle[]> {
    if (!native) return [];
    return native.fetchNews(category, limit);
  },
  async getNotifications(): Promise<JarvisNotificationItem[]> {
    if (!native) return [];
    return native.getNotifications();
  },
  async getInstalledApps(): Promise<string[]> {
    if (!native) return [];
    return native.getInstalledApps();
  },
  async getScreenSnapshot() {
    if (!native) return { available: false, packageName: '', summary: 'Unavailable' };
    return native.getScreenSnapshot();
  },
  async runSpeedTest(): Promise<JarvisSpeedTestResult> {
    if (!native) {
      return {
        connected: false,
        networkType: 'Unknown',
        airplaneOn: false,
        vpnActive: false,
        validated: false,
        pingMs: -1,
        downloadMbps: 0,
        dnsOk: false,
        wifiLinkMbps: -1,
        wifiRssiDbm: 0,
        summary: 'Install the Android APK to run device speed tests.',
      };
    }
    return native.runSpeedTest();
  },
  async runFullDiagnostics(): Promise<JarvisDiagnosticsResult> {
    if (!native) {
      return {
        healthScore: 0,
        freeStorageGb: 0,
        totalStorageGb: 0,
        availRamMb: 0,
        batteryPercent: -1,
        temperatureC: 0,
        cacheMb: 0,
        issues: [],
        summary: 'Install the Android APK to run phone diagnostics.',
      };
    }
    return native.runFullDiagnostics();
  },
  async autoResolveIssues(): Promise<JarvisAutoFixResult> {
    if (!native) {
      return {
        fixed: [],
        needsManual: [],
        healthScore: 0,
        summary: 'Install the Android APK to auto-fix mobile issues.',
      };
    }
    return native.autoResolveIssues();
  },
  async getOfflineModelStatus(): Promise<JarvisOfflineModelStatus> {
    if (!native) {
      return {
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
    }
    return native.getOfflineModelStatus();
  },
  async prepareOfflineModel() {
    if (!native) return { ready: false, modelPath: '' };
    return native.prepareOfflineModel();
  },
  async downloadSmartModel() {
    if (!native) return { success: false, message: 'Install the Android APK first.' };
    return native.downloadSmartModel();
  },
  async cancelSmartModelDownload() {
    if (!native) return false;
    return native.cancelSmartModelDownload();
  },
  async deleteSmartModel() {
    if (!native) return false;
    return native.deleteSmartModel();
  },
  async getSpeakerProfiles(): Promise<JarvisBiometricsStatus> {
    if (!native) {
      return { enabled: false, threshold: 0.52, modelBundled: false, speakers: [] };
    }
    return native.getSpeakerProfiles();
  },
  async enrollSpeakerVoice(speakerName: string) {
    if (!native) {
      return { success: false, message: 'Install the Android APK to enroll voice biometrics.' };
    }
    return native.enrollSpeakerVoice(speakerName);
  },
  async removeSpeakerProfile(speakerName: string) {
    if (!native) return false;
    return native.removeSpeakerProfile(speakerName);
  },
  async clearSpeakerProfiles() {
    if (!native) return false;
    return native.clearSpeakerProfiles();
  },
  resolveOfflineLlmRequest(requestId: string, responseText: string) {
    if (!native) return false;
    return native.resolveOfflineLlmRequest(requestId, responseText);
  },
  async openPermissionScreen(kind: string) {
    if (!native) return false;
    return native.openPermissionScreen(kind);
  },
  addListener<K extends keyof JarvisEvents>(
    eventName: K,
    listener: JarvisEvents[K]
  ): EventSubscription | null {
    if (!native) return null;
    return native.addListener(eventName, listener);
  },
};
