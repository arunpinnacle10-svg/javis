import { MaterialCommunityIcons } from '@expo/vector-icons';
import { useState } from 'react';
import {
  ActivityIndicator,
  Alert,
  Linking,
  Pressable,
  ScrollView,
  StyleSheet,
  Switch,
  Text,
  TextInput,
  View,
} from 'react-native';
import { SafeAreaView } from 'react-native-safe-area-context';

import { JarvisTheme } from '@/constants/jarvis-theme';
import { useJarvisContext } from '@/context/jarvis-context';
import {
  AiProvider,
  JarvisConfig,
  JarvisCore,
  JarvisLanguageMode,
  MicSourceMode,
  OfflineModelTier,
  SttEngine,
  VoiceDenoiser,
  VoiceAudioFlow,
} from '../../modules/jarvis-core';

const LANGUAGE_MODES: { key: JarvisLanguageMode; label: string }[] = [
  { key: 'auto', label: 'Both (EN + தமிழ்)' },
  { key: 'en', label: 'English' },
  { key: 'ta', label: 'தமிழ் (Tamil)' },
];

const STT_ENGINES: { key: SttEngine; label: string; hint: string }[] = [
  { key: 'auto', label: 'Auto', hint: 'Whisper for English, Dolphin for தமிழ் (falls back to Moonshine)' },
  { key: 'whisper', label: 'Whisper', hint: 'Best offline English accuracy (~74 MB)' },
  { key: 'dolphin', label: 'Dolphin', hint: 'Bilingual தமிழ் + English' },
  { key: 'moonshine', label: 'Moonshine', hint: 'Fastest, lowest RAM' },
];

const MODEL_TIERS: { key: OfflineModelTier; label: string }[] = [
  { key: 'auto', label: 'Auto (By RAM)' },
  { key: '0.5b', label: '0.5B Fast' },
  { key: '1.5b', label: '1.5B Smart' },
];

const MIC_SOURCE_MODES: { key: MicSourceMode; label: string }[] = [
  { key: 'auto', label: 'Auto' },
  { key: 'voice_recognition', label: 'Voice Recog.' },
  { key: 'mic', label: 'Raw Mic' },
  { key: 'voice_communication', label: 'VoIP' },
  { key: 'unprocessed', label: 'Unprocessed' },
];

const VOICE_DENOISERS: { key: VoiceDenoiser; label: string }[] = [
  { key: 'gtcrn', label: 'GTCRN' },
  { key: 'rnnoise', label: 'RNNoise' },
];

const AUDIO_CAPTURE_FLOWS: { key: VoiceAudioFlow; label: string; description: string }[] = [
  {
    key: 'legacy',
    label: 'Legacy AudioRecord',
    description: 'Existing 16 kHz Android capture and hardware audio effects.',
  },
  {
    key: 'oboe_aec3',
    label: 'Google Oboe + AEC3/NS',
    description: '48 kHz Oboe duplex audio, Speex resampling, WebRTC AEC3 and WebRTC noise suppression.',
  },
  {
    key: 'oboe_system_aec3',
    label: 'Google Oboe + System AEC/NS',
    description: 'Android AEC/NS followed by WebRTC AEC3 for residual echo; intended for speakerphone playback.',
  },
];

const PROVIDERS: { key: AiProvider; label: string; sub: string }[] = [
  {
    key: 'hybrid',
    label: 'Hybrid: Gemini Free + Offline Qwen2.5',
    sub: 'Uses Gemini online; falls back to RAM-tuned offline AI automatically',
  },
  {
    key: 'offline',
    label: '100% Offline AI Core (On-Device)',
    sub: 'Qwen2.5 (0.5B bundled + optional 1.5B) + Moonshine STT — zero internet needed',
  },
  {
    key: 'gemini',
    label: 'Google Gemini Free Only',
    sub: 'Voice + reasoning in one fast cloud call',
  },
  {
    key: 'groq',
    label: 'Groq Free (Llama 3.3 + Whisper)',
    sub: 'High-speed free cloud alternative',
  },
];

export default function AiSettingsScreen() {
  const {
    status,
    config,
    offlineModel,
    modelExtractPercent,
    smartDownloadProgress,
    biometrics,
    biometricsEventStatus,
    voices,
    updateSettings,
    prepareOfflineModel,
    downloadSmartModel,
    cancelSmartModelDownload,
    deleteSmartModel,
    enrollSpeakerVoice,
    removeSpeakerProfile,
  } = useJarvisContext();
  const [draft, setDraft] = useState<Partial<JarvisConfig>>({});
  const [speakerInput, setSpeakerInput] = useState('Owner');

  const form: JarvisConfig = { ...config, ...draft };
  const patchField = <K extends keyof JarvisConfig>(key: K, val: JarvisConfig[K]) => {
    setDraft((prev) => ({ ...prev, [key]: val }));
  };

  const handleSave = async () => {
    await updateSettings({
      aiProvider: form.aiProvider,
      geminiApiKey: form.geminiApiKey.trim(),
      groqApiKey: form.groqApiKey.trim(),
      geminiModel: form.geminiModel.trim() || 'gemini-3.8-flash',
      groqModel: form.groqModel.trim() || 'llama-3.3-70b-versatile',
      wakeSensitivity: form.wakeSensitivity,
      speakResponses: form.speakResponses,
      speechRate: form.speechRate,
      speechPitch: form.speechPitch,
      voiceName: form.voiceName,
      autoStartOnBoot: form.autoStartOnBoot,
      overlayEnabled: form.overlayEnabled,
      keepCpuAwake: form.keepCpuAwake,
      offlineModelTier: form.offlineModelTier,
      voiceBiometricsEnabled: form.voiceBiometricsEnabled,
      voiceMatchThreshold: form.voiceMatchThreshold,
      languageMode: form.languageMode,
      farFieldCapture: form.farFieldCapture,
      audioCaptureFlow: form.audioCaptureFlow,
      voiceDenoiser: form.voiceDenoiser,
      micSourceMode: form.micSourceMode,
      sttEngine: form.sttEngine,
      bluetoothMicEnabled: form.bluetoothMicEnabled,
    });
    setDraft({});
    Alert.alert('Saved', 'Jarvis AI, language, voice biometrics, and speech settings updated.');
  };

  const handleToggleBiometrics = (nextVal: boolean) => {
    if (nextVal && biometrics.speakers.length === 0) {
      Alert.alert(
        'Enroll Your Voice First',
        'Please record at least one authorized voice sample below. Commands remain open until at least 1 voiceprint is saved.'
      );
    }
    patchField('voiceBiometricsEnabled', nextVal);
    void updateSettings({ voiceBiometricsEnabled: nextVal });
  };

  const handleEnrollVoice = async (targetName?: string) => {
    const clean = (targetName ?? speakerInput).trim() || 'Owner';
    const res = await enrollSpeakerVoice(clean);
    if (res.success) {
      Alert.alert(
        'Voiceprint Saved',
        `${res.message} Speak another phrase for "${res.speakerName ?? clean}" (up to 5 samples) to make recognition even more reliable.`
      );
    } else {
      Alert.alert('Enrollment Failed', res.message || 'Could not capture a clear voice sample.');
    }
  };

  const handleRemoveSpeaker = (name: string) => {
    Alert.alert(
      `Remove "${name}"?`,
      `Jarvis will stop accepting protected commands from "${name}"'s voice.`,
      [
        { text: 'Cancel', style: 'cancel' },
        {
          text: 'Remove',
          style: 'destructive',
          onPress: () => void removeSpeakerProfile(name),
        },
      ]
    );
  };

  const handleSelectModelTier = (tier: OfflineModelTier) => {
    if (tier === '1.5b' && !offlineModel.smartDownloaded) {
      Alert.alert(
        'Qwen2.5-1.5B Not Downloaded',
        'Download Qwen2.5-1.5B (~1.07 GB) first using the button below, or keep Auto (By RAM).'
      );
      return;
    }
    if (tier === '1.5b' && offlineModel.lowRamMode) {
      Alert.alert(
        'Low-RAM Phone Warning',
        `Your phone reports ${(offlineModel.totalRamMb / 1024).toFixed(1)} GB RAM. Qwen2.5-1.5B uses ~1.4+ GB RAM and may run slowly or close in background. Auto (0.5B) is safer on phones with 5 GB RAM or less.`,
        [
          { text: 'Keep Auto (0.5B)', style: 'cancel' },
          {
            text: 'Use 1.5B Anyway',
            onPress: () => {
              patchField('offlineModelTier', '1.5b');
              void updateSettings({ offlineModelTier: '1.5b' });
            },
          },
        ]
      );
      return;
    }
    patchField('offlineModelTier', tier);
    void updateSettings({ offlineModelTier: tier });
  };

  const handleDownloadSmart = async () => {
    const startDownload = async () => {
      const res = await downloadSmartModel();
      if (!res.success) {
        Alert.alert('Download Stopped', res.message || 'Could not download Qwen2.5-1.5B.');
      }
    };
    if (offlineModel.lowRamMode) {
      Alert.alert(
        'Download 1.5B (~1.07 GB)?',
        `Your device has ${(offlineModel.totalRamMb / 1024).toFixed(1)} GB RAM, so Auto mode will stay on fast 0.5B to protect stability. You can still download 1.5B to test it anytime.`,
        [
          { text: 'Cancel', style: 'cancel' },
          { text: 'Download (~1.07 GB)', onPress: () => void startDownload() },
        ]
      );
      return;
    }
    await startDownload();
  };

  const handleDeleteSmart = () => {
    Alert.alert(
      'Remove Qwen2.5-1.5B?',
      'Frees ~1.07 GB of phone storage while keeping the bundled Qwen2.5-0.5B model ready.',
      [
        { text: 'Cancel', style: 'cancel' },
        {
          text: 'Delete',
          style: 'destructive',
          onPress: () => void deleteSmartModel(),
        },
      ]
    );
  };

  const handleTestVoice = async () => {
    await updateSettings({
      speechRate: form.speechRate,
      speechPitch: form.speechPitch,
      voiceName: form.voiceName,
    });
    await JarvisCore.speakText(
      'Hello! All systems are online and running smoothly. How can I help you with your phone today?'
    );
  };

  return (
    <SafeAreaView style={styles.safeArea} edges={['top']}>
      <View style={styles.header}>
        <View>
          <Text style={styles.title}>AI & VOICE SETUP</Text>
          <Text style={styles.subtitle}>Bundled offline AI + Free Gemini + Humanoid voice</Text>
        </View>
        <Pressable onPress={() => void handleSave()} style={styles.saveBtn}>
          <Text style={styles.saveBtnText}>Save</Text>
        </Pressable>
      </View>

      <ScrollView contentContainerStyle={styles.content}>
        <View style={styles.guideCard}>
          <Text style={styles.guideTitle}>OFFLINE AI BRAIN + MEMORY AUTO-CHECK</Text>
          <Text style={styles.guideBody}>
            • Phone Memory:{' '}
            {offlineModel.totalRamMb > 0
              ? `${(offlineModel.totalRamMb / 1024).toFixed(1)} GB RAM (${offlineModel.availRamMb} MB free) • Recommends Qwen2.5-${offlineModel.recommendedTier.toUpperCase()}${offlineModel.lowRamMode ? ' (low-RAM profile)' : ''}`
              : 'Install APK to detect phone RAM'}
          </Text>
          <Text style={styles.guideBody}>
            • Active Offline LLM: Qwen2.5-{offlineModel.activeTier.toUpperCase()} ({offlineModel.activeTier === '1.5b' ? `${offlineModel.smartSizeMb} MB` : offlineModel.extracted ? `Ready (${offlineModel.sizeMb} MB)` : modelExtractPercent !== null ? `Extracting ${modelExtractPercent}%` : offlineModel.bundled ? 'Bundled in APK' : 'Pending APK'})
          </Text>
          <Text style={styles.guideBody}>
            • Voice Stack: Sherpa-ONNX Wake Word + Moonshine Tiny EN (100% offline)
          </Text>

          <View style={styles.sensBtns}>
            {MODEL_TIERS.map((tier) => {
              const active = form.offlineModelTier === tier.key;
              return (
                <Pressable
                  key={tier.key}
                  onPress={() => handleSelectModelTier(tier.key)}
                  style={[styles.sensChip, active && styles.sensChipActive]}>
                  <Text style={[styles.sensChipText, active && { color: JarvisTheme.cyan }]}>
                    {tier.label}
                  </Text>
                </Pressable>
              );
            })}
          </View>

          {!offlineModel.extracted && offlineModel.bundled && (
            <Pressable onPress={() => void prepareOfflineModel()} style={styles.prepBtn}>
              <Text style={styles.prepBtnText}>Extract Bundled 0.5B Model Now</Text>
            </Pressable>
          )}

          {smartDownloadProgress || offlineModel.smartDownloading ? (
            <View style={styles.downloadRow}>
              <ActivityIndicator size="small" color={JarvisTheme.cyan} />
              <Text style={styles.guideBody}>
                Downloading Qwen2.5-1.5B: {smartDownloadProgress?.percent ?? 0}%
                {smartDownloadProgress?.downloadedMb
                  ? ` (${smartDownloadProgress.downloadedMb}/${smartDownloadProgress.totalMb ?? 1066} MB)`
                  : ''}
              </Text>
              <Pressable onPress={() => void cancelSmartModelDownload()} style={styles.cancelDlBtn}>
                <Text style={styles.cancelDlText}>Cancel</Text>
              </Pressable>
            </View>
          ) : offlineModel.smartDownloaded ? (
            <View style={styles.downloadRow}>
              <Text style={styles.guideBody}>
                • Qwen2.5-1.5B Saved ({offlineModel.smartSizeMb} MB)
              </Text>
              <Pressable onPress={handleDeleteSmart} style={styles.cancelDlBtn}>
                <Text style={styles.cancelDlText}>Delete 1.5B</Text>
              </Pressable>
            </View>
          ) : (
            <Pressable onPress={() => void handleDownloadSmart()} style={styles.prepBtn}>
              <Text style={styles.prepBtnText}>
                Download Qwen2.5-1.5B (~1.07 GB • Free Storage {offlineModel.freeStorageGb.toFixed(1)} GB)
              </Text>
            </Pressable>
          )}

          <Text style={[styles.guideBody, { marginTop: 6 }]}>
            Optional Free Cloud Upgrade (0 MB extra phone RAM, smartest answers):
          </Text>
          <Pressable
            onPress={() => void Linking.openURL('https://aistudio.google.com/apikey')}
            style={styles.linkBtn}>
            <MaterialCommunityIcons name="open-in-new" size={15} color={JarvisTheme.cyan} />
            <Text style={styles.linkBtnText}>Open Google AI Studio (Free Gemini Key)</Text>
          </Pressable>
          <Pressable
            onPress={() => void Linking.openURL('https://console.groq.com/keys')}
            style={styles.linkBtn}>
            <MaterialCommunityIcons name="open-in-new" size={15} color={JarvisTheme.cyan} />
            <Text style={styles.linkBtnText}>Open Groq Console (Free Groq Key)</Text>
          </Pressable>
        </View>

        <Text style={styles.sectionLabel}>AI MODE</Text>
        <View style={styles.providerList}>
          {PROVIDERS.map((p) => {
            const active = form.aiProvider === p.key;
            return (
              <Pressable
                key={p.key}
                onPress={() => patchField('aiProvider', p.key)}
                style={[styles.providerCard, active && styles.providerCardActive]}>
                <MaterialCommunityIcons
                  name={active ? 'radiobox-marked' : 'radiobox-blank'}
                  size={20}
                  color={active ? JarvisTheme.cyan : JarvisTheme.textMuted}
                />
                <View style={styles.flex}>
                  <Text style={styles.providerTitle}>{p.label}</Text>
                  <Text style={styles.providerSub}>{p.sub}</Text>
                </View>
              </Pressable>
            );
          })}
        </View>

        <Text style={styles.sectionLabel}>CLOUD API KEYS (OPTIONAL IN HYBRID / OFFLINE)</Text>
        <View style={styles.card}>
          <Text style={styles.fieldLabel}>Google Gemini API Key</Text>
          <TextInput
            value={form.geminiApiKey}
            onChangeText={(v) => patchField('geminiApiKey', v)}
            placeholder="AIza..."
            placeholderTextColor={JarvisTheme.textMuted}
            secureTextEntry
            autoCapitalize="none"
            style={styles.input}
          />
          <Text style={styles.fieldLabel}>Gemini Model</Text>
          <TextInput
            value={form.geminiModel}
            onChangeText={(v) => patchField('geminiModel', v)}
            placeholder="gemini-3.8-flash"
            placeholderTextColor={JarvisTheme.textMuted}
            autoCapitalize="none"
            style={styles.input}
          />

          <Text style={styles.fieldLabel}>Groq API Key</Text>
          <TextInput
            value={form.groqApiKey}
            onChangeText={(v) => patchField('groqApiKey', v)}
            placeholder="gsk_..."
            placeholderTextColor={JarvisTheme.textMuted}
            secureTextEntry
            autoCapitalize="none"
            style={styles.input}
          />
          <Text style={styles.fieldLabel}>Groq Model</Text>
          <TextInput
            value={form.groqModel}
            onChangeText={(v) => patchField('groqModel', v)}
            placeholder="llama-3.3-70b-versatile"
            placeholderTextColor={JarvisTheme.textMuted}
            autoCapitalize="none"
            style={styles.input}
          />
        </View>

        <Text style={styles.sectionLabel}>VOICE LANGUAGE (ENGLISH + தமிழ்)</Text>
        <View style={styles.card}>
          <Text style={styles.fieldLabel}>
            Active Mode:{' '}
            {form.languageMode === 'auto'
              ? 'Both Tamil & English (Whisper/Dolphin Offline + Bilingual Gemini/Groq)'
              : form.languageMode === 'ta'
                ? 'Tamil Priority (Dolphin Offline தமிழ் + Bilingual Cloud)'
                : 'English Only (Whisper Offline)'}
          </Text>
          <View style={styles.sensBtns}>
            {LANGUAGE_MODES.map((m) => {
              const active = form.languageMode === m.key;
              return (
                <Pressable
                  key={m.key}
                  onPress={() => {
                    patchField('languageMode', m.key);
                    void updateSettings({ languageMode: m.key });
                  }}
                  style={[styles.sensChip, active && styles.sensChipActive]}>
                  <Text style={[styles.sensChipText, active && { color: JarvisTheme.cyan }]}>
                    {m.label}
                  </Text>
                </Pressable>
              );
            })}
          </View>
          <Text style={styles.fieldLabel}>Offline Speech-to-Text Engine</Text>
          <View style={styles.sensBtns}>
            {STT_ENGINES.map((e) => {
              const active = form.sttEngine === e.key;
              return (
                <Pressable
                  key={e.key}
                  onPress={() => {
                    patchField('sttEngine', e.key);
                    void updateSettings({ sttEngine: e.key });
                  }}
                  style={[styles.sensChip, active && styles.sensChipActive]}>
                  <Text style={[styles.sensChipText, active && { color: JarvisTheme.cyan }]}>
                    {e.label}
                  </Text>
                </Pressable>
              );
            })}
          </View>
          <Text style={styles.toggleDesc}>
            {STT_ENGINES.find((e) => e.key === form.sttEngine)?.hint}
          </Text>
          <View style={styles.downloadRow}>
            <Text style={styles.toggleDesc}>
              {status.device.hasTamilTts || voices.some((v) => v.locale.startsWith('ta'))
                ? '• Phone Tamil (ta-IN) TTS voice ready'
                : '• Tamil TTS voice pack missing — tap to install free Google Tamil voice'}
            </Text>
            <Pressable
              onPress={() => void JarvisCore.openPermissionScreen('tts_install')}
              style={styles.speakerAddBtn}>
              <Text style={styles.speakerAddText}>TTS Voices</Text>
            </Pressable>
          </View>
        </View>

        <Text style={styles.sectionLabel}>HUMANOID VOICE & SPEECH STYLE</Text>
        <View style={styles.card}>
          <View style={styles.voiceTopRow}>
            <Text style={styles.fieldLabel}>
              Speed {form.speechRate.toFixed(2)}x • Pitch {form.speechPitch.toFixed(2)}
            </Text>
            <View style={styles.testVoiceGroup}>
              <Pressable
                onPress={() => void handleTestVoice()}
                style={styles.testVoiceBtn}>
                <MaterialCommunityIcons name="volume-high" size={14} color={JarvisTheme.bg} />
                <Text style={styles.testVoiceText}>Test EN</Text>
              </Pressable>
              <Pressable
                onPress={() =>
                  void JarvisCore.speakText(
                    'வணக்கம்! ஜார்விஸ் தயாராக உள்ளது. உங்கள் போனைக் கட்டுப்படுத்த என்ன உதவி வேண்டும்?'
                  )
                }
                style={styles.testVoiceBtn}>
                <MaterialCommunityIcons name="volume-high" size={14} color={JarvisTheme.bg} />
                <Text style={styles.testVoiceText}>Test தமிழ்</Text>
              </Pressable>
            </View>
          </View>

          <View style={styles.sensBtns}>
            {[
              { label: 'Natural', rate: 1.0, pitch: 0.98 },
              { label: 'Deep AI', rate: 0.96, pitch: 0.86 },
              { label: 'Crisp Fast', rate: 1.12, pitch: 1.02 },
            ].map((preset) => (
              <Pressable
                key={preset.label}
                onPress={() => {
                  patchField('speechRate', preset.rate);
                  patchField('speechPitch', preset.pitch);
                }}
                style={[
                  styles.sensChip,
                  Math.abs(form.speechPitch - preset.pitch) < 0.03 && styles.sensChipActive,
                ]}>
                <Text
                  style={[
                    styles.sensChipText,
                    Math.abs(form.speechPitch - preset.pitch) < 0.03 && { color: JarvisTheme.cyan },
                  ]}>
                  {preset.label}
                </Text>
              </Pressable>
            ))}
          </View>

          {voices.length > 0 && (
            <ScrollView
              horizontal
              showsHorizontalScrollIndicator={false}
              contentContainerStyle={styles.voiceChips}>
              <Pressable
                onPress={() => patchField('voiceName', '')}
                style={[styles.voiceChip, form.voiceName === '' && styles.sensChipActive]}>
                <Text style={[styles.sensChipText, form.voiceName === '' && { color: JarvisTheme.cyan }]}>
                  Auto Best Voice
                </Text>
              </Pressable>
              {voices.slice(0, 8).map((v) => {
                const active = form.voiceName === v.name;
                return (
                  <Pressable
                    key={v.name}
                    onPress={() => patchField('voiceName', v.name)}
                    style={[styles.voiceChip, active && styles.sensChipActive]}>
                    <Text style={[styles.sensChipText, active && { color: JarvisTheme.cyan }]}>
                      {v.locale} ({v.name.slice(-6)})
                    </Text>
                  </Pressable>
                );
              })}
            </ScrollView>
          )}
        </View>

        <Text style={styles.sectionLabel}>VOICE BIOMETRICS (SPEAKER VERIFICATION)</Text>
        <View style={styles.card}>
          <SettingToggle
            label="Only Authorized Voices Can Command"
            desc="Verify speaker identity offline before executing voice commands"
            value={form.voiceBiometricsEnabled}
            onChange={handleToggleBiometrics}
          />
          <Text style={styles.fieldLabel}>
            Speaker Match Strictness ({form.voiceMatchThreshold.toFixed(2)})
          </Text>
          <View style={styles.sensBtns}>
            {[
              { label: 'Relaxed', val: 0.42 },
              { label: 'Balanced', val: 0.52 },
              { label: 'Strict', val: 0.64 },
            ].map((opt) => {
              const active = Math.abs(form.voiceMatchThreshold - opt.val) < 0.04;
              return (
                <Pressable
                  key={opt.label}
                  onPress={() => {
                    patchField('voiceMatchThreshold', opt.val);
                    void updateSettings({ voiceMatchThreshold: opt.val });
                  }}
                  style={[styles.sensChip, active && styles.sensChipActive]}>
                  <Text style={[styles.sensChipText, active && { color: JarvisTheme.cyan }]}>
                    {opt.label}
                  </Text>
                </Pressable>
              );
            })}
          </View>

          <Text style={[styles.fieldLabel, { marginTop: 6 }]}>
            Add / Update Authorized Voice Profile
          </Text>
          <View style={styles.enrollInputRow}>
            <TextInput
              value={speakerInput}
              onChangeText={setSpeakerInput}
              placeholder="Name (e.g. Owner, Wife, Alex)"
              placeholderTextColor={JarvisTheme.textMuted}
              style={[styles.input, styles.enrollInput]}
            />
            <Pressable
              disabled={biometricsEventStatus !== 'idle'}
              onPress={() => void handleEnrollVoice()}
              style={[
                styles.enrollBtn,
                biometricsEventStatus !== 'idle' && styles.enrollBtnDisabled,
              ]}>
              {biometricsEventStatus !== 'idle' ? (
                <ActivityIndicator size="small" color={JarvisTheme.bg} />
              ) : (
                <MaterialCommunityIcons name="microphone-plus" size={16} color={JarvisTheme.bg} />
              )}
              <Text style={styles.enrollBtnText}>
                {biometricsEventStatus === 'listening'
                  ? 'Speak now (3s)...'
                  : biometricsEventStatus === 'processing'
                    ? 'Saving...'
                    : 'Record'}
              </Text>
            </Pressable>
          </View>
          <Text style={styles.toggleDesc}>
            Tip: Speak naturally for 2–4 seconds (e.g. &quot;Hey Jarvis, check my phone and open camera&quot;). Add 2–3 samples per person for best accuracy.
          </Text>

          {biometrics.speakers.length > 0 && (
            <View style={styles.speakerList}>
              {biometrics.speakers.map((sp) => (
                <View key={sp.name} style={styles.speakerRow}>
                  <View style={styles.flex}>
                    <Text style={styles.toggleTitle}>{sp.name}</Text>
                    <Text style={styles.toggleDesc}>
                      {sp.sampleCount} voice {sp.sampleCount === 1 ? 'sample' : 'samples'} enrolled
                    </Text>
                  </View>
                  <Pressable
                    disabled={biometricsEventStatus !== 'idle'}
                    onPress={() => void handleEnrollVoice(sp.name)}
                    style={styles.speakerAddBtn}>
                    <Text style={styles.speakerAddText}>+ Sample</Text>
                  </Pressable>
                  <Pressable
                    onPress={() => handleRemoveSpeaker(sp.name)}
                    style={styles.speakerDelBtn}>
                    <MaterialCommunityIcons name="trash-can-outline" size={16} color={JarvisTheme.amber} />
                  </Pressable>
                </View>
              ))}
            </View>
          )}
        </View>

        <Text style={styles.sectionLabel}>MICROPHONE &amp; FAR-FIELD CAPTURE</Text>
        <View style={styles.card}>
          <Text style={styles.fieldLabel}>Audio Capture Flow</Text>
          <Text style={styles.toggleDesc}>
            Experimental Oboe modes route Jarvis replies and wake tones through app-owned PCM playback for the AEC3 render reference. MediaPlayer music is not included in that reference. Oboe uses the Android default audio route; legacy mic-source and Bluetooth overrides do not apply.
          </Text>
          <View style={styles.sensBtns}>
            {AUDIO_CAPTURE_FLOWS.map((flow) => {
              const active = form.audioCaptureFlow === flow.key;
              return (
                <Pressable
                  key={flow.key}
                  onPress={() => {
                    patchField('audioCaptureFlow', flow.key);
                    void updateSettings({ audioCaptureFlow: flow.key });
                  }}
                  style={[styles.sensChip, active && styles.sensChipActive]}>
                  <Text style={[styles.sensChipText, active && { color: JarvisTheme.cyan }]}>
                    {flow.label}
                  </Text>
                </Pressable>
              );
            })}
          </View>
          <Text style={styles.toggleDesc}>
            {AUDIO_CAPTURE_FLOWS.find((flow) => flow.key === form.audioCaptureFlow)?.description}
          </Text>
          {form.audioCaptureFlow !== 'legacy' && (
            <Text style={[styles.fieldLabel, { color: status.device.oboeAec3Ready ? JarvisTheme.cyan : JarvisTheme.amber }]}>
              Oboe/AEC3 native pipeline {status.device.oboeAec3Ready ? 'built' : 'unavailable; selection will report an error'}
            </Text>
          )}
          <SettingToggle
            label="Far-Field Capture Mode"
            desc="Boosts voices from 2–5 m away using multi-stage DSP + neural enhancement"
            value={form.farFieldCapture}
            onChange={(v) => {
              patchField('farFieldCapture', v);
              void updateSettings({ farFieldCapture: v });
            }}
          />
          <Text style={styles.fieldLabel}>Voice Denoiser (A/B test)</Text>
          <Text style={styles.toggleDesc}>
            Select one engine at a time. RNNoise is experimental and may use more CPU.
          </Text>
          <View style={styles.sensBtns}>
            {VOICE_DENOISERS.map((denoiser) => {
              const active = form.voiceDenoiser === denoiser.key;
              return (
                <Pressable
                  key={denoiser.key}
                  onPress={() => {
                    patchField('voiceDenoiser', denoiser.key);
                    void updateSettings({ voiceDenoiser: denoiser.key });
                  }}
                  style={[styles.sensChip, active && styles.sensChipActive]}>
                  <Text style={[styles.sensChipText, active && { color: JarvisTheme.cyan }]}>
                    {denoiser.label}
                  </Text>
                </Pressable>
              );
            })}
          </View>
          {form.voiceDenoiser === 'rnnoise' && (
            <Text style={[styles.fieldLabel, { color: status.device.rnnoiseReady ? JarvisTheme.cyan : JarvisTheme.amber }]}>
              RNNoise {status.device.rnnoiseReady ? 'ready' : 'not built; spectral fallback is active'}
            </Text>
          )}
          <SettingToggle
            label="Use Bluetooth Microphone"
            desc="Routes to BT headset when available (requires Bluetooth Connect permission)"
            value={form.bluetoothMicEnabled}
            onChange={(v) => {
              patchField('bluetoothMicEnabled', v);
              void updateSettings({ bluetoothMicEnabled: v });
            }}
          />
          <Text style={styles.fieldLabel}>Mic Audio Source</Text>
          <View style={styles.sensBtns}>
            {MIC_SOURCE_MODES.map((m) => {
              const active = form.micSourceMode === m.key;
              return (
                <Pressable
                  key={m.key}
                  onPress={() => {
                    patchField('micSourceMode', m.key);
                    void updateSettings({ micSourceMode: m.key });
                  }}
                  style={[styles.sensChip, active && styles.sensChipActive]}>
                  <Text style={[styles.sensChipText, active && { color: JarvisTheme.cyan }]}>
                    {m.label}
                  </Text>
                </Pressable>
              );
            })}
          </View>
          {status.device.activeMicLabel ? (
            <Text style={[styles.fieldLabel, { color: JarvisTheme.cyan, marginTop: 6 }]}>
              🎙 Active mic: {status.device.activeMicLabel}
            </Text>
          ) : null}
          {status.device.neuralEnhanceReady !== undefined && (
            <Text style={[styles.fieldLabel, { marginTop: 2 }]}>
              🧠 Neural enhancer:{' '}
              <Text style={{ color: status.device.neuralEnhanceReady ? JarvisTheme.cyan : JarvisTheme.textMuted }}>
                {status.device.neuralEnhanceReady ? 'Ready' : 'Model not downloaded'}
              </Text>
            </Text>
          )}
          {status.permissions.bluetoothConnect === false && form.bluetoothMicEnabled && (
            <Pressable
              onPress={() => void JarvisCore.openPermissionScreen('bluetooth_connect')}
              style={[styles.linkBtn, { marginTop: 8 }]}>
              <Text style={styles.linkBtnText}>Grant Bluetooth Connect Permission</Text>
            </Pressable>
          )}
        </View>

        <Text style={styles.sectionLabel}>WAKE WORD (&quot;HEY JARVIS&quot;) SENSITIVITY</Text>
        <View style={styles.card}>
          <Text style={styles.fieldLabel}>
            Threshold: {form.wakeSensitivity.toFixed(2)} (Lower = easier wake, Higher = fewer false triggers)
          </Text>
          <View style={styles.sensBtns}>
            {[0.15, 0.25, 0.35, 0.45].map((val) => (
              <Pressable
                key={val}
                onPress={() => patchField('wakeSensitivity', val)}
                style={[
                  styles.sensChip,
                  Math.abs(form.wakeSensitivity - val) < 0.03 && styles.sensChipActive,
                ]}>
                <Text
                  style={[
                    styles.sensChipText,
                    Math.abs(form.wakeSensitivity - val) < 0.03 && { color: JarvisTheme.cyan },
                  ]}>
                  {val === 0.15 ? 'High' : val === 0.25 ? 'Balanced' : val === 0.35 ? 'Strict' : 'Max Strict'}
                </Text>
              </Pressable>
            ))}
          </View>
        </View>

        <Text style={styles.sectionLabel}>BACKGROUND & VOICE BEHAVIOR</Text>
        <View style={styles.card}>
          <SettingToggle
            label="Speak Responses Aloud"
            desc="Jarvis speaks answers back through Android TTS"
            value={form.speakResponses}
            onChange={(v) => patchField('speakResponses', v)}
          />
          <SettingToggle
            label="Auto-Start on Phone Boot"
            desc="Restart Always-Awake wake word after phone reboot"
            value={form.autoStartOnBoot}
            onChange={(v) => patchField('autoStartOnBoot', v)}
          />
          <SettingToggle
            label="Keep CPU Awake (WakeLock)"
            desc="Prevents deep-sleep interruptions while listening"
            value={form.keepCpuAwake}
            onChange={(v) => patchField('keepCpuAwake', v)}
          />
          <SettingToggle
            label="Floating HUD Banner"
            desc="Show translucent Jarvis banner over other apps"
            value={form.overlayEnabled}
            onChange={(v) => patchField('overlayEnabled', v)}
          />
        </View>
      </ScrollView>
    </SafeAreaView>
  );
}

function SettingToggle({
  label,
  desc,
  value,
  onChange,
}: {
  label: string;
  desc: string;
  value: boolean;
  onChange: (v: boolean) => void;
}) {
  return (
    <View style={styles.toggleRow}>
      <View style={styles.flex}>
        <Text style={styles.toggleTitle}>{label}</Text>
        <Text style={styles.toggleDesc}>{desc}</Text>
      </View>
      <Switch
        value={value}
        onValueChange={onChange}
        trackColor={{ false: '#1D2C44', true: JarvisTheme.cyanGlow }}
        thumbColor={value ? JarvisTheme.cyan : '#748BA7'}
      />
    </View>
  );
}

const styles = StyleSheet.create({
  safeArea: {
    flex: 1,
    backgroundColor: JarvisTheme.bg,
  },
  flex: {
    flex: 1,
  },
  header: {
    flexDirection: 'row',
    justifyContent: 'space-between',
    alignItems: 'center',
    paddingHorizontal: 16,
    paddingVertical: 12,
    borderBottomWidth: 1,
    borderBottomColor: JarvisTheme.border,
  },
  title: {
    color: JarvisTheme.cyan,
    fontSize: 17,
    fontWeight: '800',
    letterSpacing: 1.2,
  },
  subtitle: {
    color: JarvisTheme.textSecondary,
    fontSize: 11,
    marginTop: 2,
  },
  saveBtn: {
    backgroundColor: JarvisTheme.cyan,
    paddingHorizontal: 16,
    paddingVertical: 8,
    borderRadius: 16,
  },
  saveBtnText: {
    color: JarvisTheme.bg,
    fontSize: 13,
    fontWeight: '800',
  },
  content: {
    padding: 16,
    gap: 12,
    paddingBottom: 32,
  },
  guideCard: {
    backgroundColor: JarvisTheme.cyanSoft,
    borderColor: JarvisTheme.cyan,
    borderWidth: 1,
    borderRadius: 14,
    padding: 14,
    gap: 5,
  },
  guideTitle: {
    color: JarvisTheme.cyan,
    fontSize: 12,
    fontWeight: '800',
    letterSpacing: 0.6,
  },
  guideBody: {
    color: JarvisTheme.textPrimary,
    fontSize: 12,
    lineHeight: 17,
  },
  prepBtn: {
    backgroundColor: JarvisTheme.cyan,
    paddingVertical: 8,
    paddingHorizontal: 12,
    borderRadius: 10,
    alignItems: 'center',
    marginTop: 4,
  },
  prepBtnText: {
    color: JarvisTheme.bg,
    fontSize: 12,
    fontWeight: '800',
  },
  downloadRow: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    gap: 8,
    marginTop: 4,
  },
  cancelDlBtn: {
    borderWidth: 1,
    borderColor: JarvisTheme.amber,
    paddingHorizontal: 10,
    paddingVertical: 5,
    borderRadius: 10,
  },
  cancelDlText: {
    color: JarvisTheme.amber,
    fontSize: 11,
    fontWeight: '700',
  },
  linkBtn: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 6,
    paddingVertical: 3,
  },
  linkBtnText: {
    color: JarvisTheme.cyan,
    fontSize: 12.5,
    fontWeight: '700',
    textDecorationLine: 'underline',
  },
  sectionLabel: {
    color: JarvisTheme.textMuted,
    fontSize: 11,
    fontWeight: '800',
    letterSpacing: 1.1,
    marginTop: 4,
  },
  providerList: {
    gap: 8,
  },
  providerCard: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 12,
    backgroundColor: JarvisTheme.bgCard,
    borderColor: JarvisTheme.border,
    borderWidth: 1,
    borderRadius: 12,
    padding: 12,
  },
  providerCardActive: {
    borderColor: JarvisTheme.cyan,
    backgroundColor: JarvisTheme.cyanSoft,
  },
  providerTitle: {
    color: JarvisTheme.textPrimary,
    fontSize: 13.5,
    fontWeight: '700',
  },
  providerSub: {
    color: JarvisTheme.textSecondary,
    fontSize: 11.5,
  },
  card: {
    backgroundColor: JarvisTheme.bgCard,
    borderColor: JarvisTheme.border,
    borderWidth: 1,
    borderRadius: 14,
    padding: 14,
    gap: 8,
  },
  fieldLabel: {
    color: JarvisTheme.textSecondary,
    fontSize: 12,
    fontWeight: '600',
  },
  input: {
    backgroundColor: JarvisTheme.bgInput,
    borderColor: JarvisTheme.border,
    borderWidth: 1,
    borderRadius: 10,
    paddingHorizontal: 12,
    paddingVertical: 9,
    color: JarvisTheme.textPrimary,
    fontSize: 13.5,
    marginBottom: 4,
  },
  voiceTopRow: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    gap: 8,
  },
  testVoiceGroup: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 6,
  },
  testVoiceBtn: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 4,
    backgroundColor: JarvisTheme.cyan,
    paddingHorizontal: 10,
    paddingVertical: 6,
    borderRadius: 12,
  },
  testVoiceText: {
    color: JarvisTheme.bg,
    fontSize: 11,
    fontWeight: '800',
  },
  voiceChips: {
    gap: 8,
    paddingTop: 4,
  },
  voiceChip: {
    borderWidth: 1,
    borderColor: JarvisTheme.border,
    backgroundColor: JarvisTheme.bgInput,
    borderRadius: 10,
    paddingVertical: 7,
    paddingHorizontal: 10,
  },
  sensBtns: {
    flexDirection: 'row',
    gap: 8,
    marginTop: 4,
  },
  sensChip: {
    flex: 1,
    borderWidth: 1,
    borderColor: JarvisTheme.border,
    backgroundColor: JarvisTheme.bgInput,
    borderRadius: 10,
    paddingVertical: 8,
    alignItems: 'center',
  },
  sensChipActive: {
    borderColor: JarvisTheme.cyan,
    backgroundColor: JarvisTheme.cyanSoft,
  },
  sensChipText: {
    color: JarvisTheme.textSecondary,
    fontSize: 11,
    fontWeight: '700',
  },
  toggleRow: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 10,
    paddingVertical: 6,
  },
  toggleTitle: {
    color: JarvisTheme.textPrimary,
    fontSize: 13.5,
    fontWeight: '700',
  },
  toggleDesc: {
    color: JarvisTheme.textSecondary,
    fontSize: 11.5,
  },
  enrollInputRow: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 8,
  },
  enrollInput: {
    flex: 1,
    marginBottom: 0,
  },
  enrollBtn: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 6,
    backgroundColor: JarvisTheme.cyan,
    paddingHorizontal: 14,
    paddingVertical: 10,
    borderRadius: 10,
  },
  enrollBtnDisabled: {
    opacity: 0.75,
  },
  enrollBtnText: {
    color: JarvisTheme.bg,
    fontSize: 12,
    fontWeight: '800',
  },
  speakerList: {
    marginTop: 6,
    gap: 8,
  },
  speakerRow: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 8,
    backgroundColor: JarvisTheme.bgInput,
    borderColor: JarvisTheme.border,
    borderWidth: 1,
    borderRadius: 10,
    paddingHorizontal: 10,
    paddingVertical: 8,
  },
  speakerAddBtn: {
    borderWidth: 1,
    borderColor: JarvisTheme.cyan,
    borderRadius: 8,
    paddingHorizontal: 9,
    paddingVertical: 5,
  },
  speakerAddText: {
    color: JarvisTheme.cyan,
    fontSize: 11,
    fontWeight: '700',
  },
  speakerDelBtn: {
    padding: 5,
  },
});
