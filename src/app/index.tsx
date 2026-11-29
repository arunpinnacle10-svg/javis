import { MaterialCommunityIcons } from '@expo/vector-icons';
import { useKeepAwake } from 'expo-keep-awake';
import { useEffect, useMemo, useState } from 'react';
import {
  ActivityIndicator,
  FlatList,
  KeyboardAvoidingView,
  Platform,
  Pressable,
  ScrollView,
  StyleSheet,
  Switch,
  Text,
  TextInput,
  View,
} from 'react-native';
import { SafeAreaView } from 'react-native-safe-area-context';

import { ArcReactorOrb } from '@/components/arc-reactor-orb';
import { JarvisTheme } from '@/constants/jarvis-theme';
import { useJarvisContext } from '@/context/jarvis-context';
import { isJarvisNativeAvailable, JarvisLogEntry } from '../../modules/jarvis-core';

const QUICK_COMMANDS = [
  'Speed test',
  'Diagnose phone',
  'Fix my phone',
  'Read news',
  'Flashlight SOS',
  'Toggle flashlight',
  'Read notifications',
  'Battery status',
  'Open WhatsApp',
];

export default function JarvisHudScreen() {
  useKeepAwake();
  const {
    status,
    config,
    logs,
    audioLevel,
    isSending,
    offlineModel,
    modelExtractPercent,
    toggleAlwaysAwake,
    triggerListenNow,
    extendListening,
    sleepAwake,
    sendCommand,
    clearLogs,
  } = useJarvisContext();

  const [input, setInput] = useState('');
  const [stayAwakeSecs, setStayAwakeSecs] = useState(0);

  useEffect(() => {
    const deadline = status.stayAwakeUntilMs;
    const syncRemaining = () => {
      setStayAwakeSecs(Math.max(0, Math.ceil((deadline - Date.now()) / 1000)));
    };
    const initTimer = setTimeout(syncRemaining, 0);
    if (deadline <= 0) {
      return () => clearTimeout(initTimer);
    }
    const id = setInterval(() => {
      const rem = Math.max(0, Math.ceil((deadline - Date.now()) / 1000));
      setStayAwakeSecs(rem);
      if (rem <= 0) {
        clearInterval(id);
      }
    }, 1000);
    return () => {
      clearTimeout(initTimer);
      clearInterval(id);
    };
  }, [status.stayAwakeUntilMs]);

  const stayAwakeActive = stayAwakeSecs > 0;
  const stayAwakeCountdown = useMemo(() => {
    const mins = Math.floor(stayAwakeSecs / 60);
    const secs = stayAwakeSecs % 60;
    return `${String(mins).padStart(2, '0')}:${String(secs).padStart(2, '0')}`;
  }, [stayAwakeSecs]);

  const reversedLogs = useMemo(() => [...logs].reverse(), [logs]);
  const activeTierLabel = offlineModel.activeTier === '1.5b' ? '1.5B' : '0.5B';
  const modeLabel = useMemo(() => {
    if (config.aiProvider === 'offline') return `OFFLINE QWEN-2.5 (${activeTierLabel})`;
    if (config.aiProvider === 'hybrid') {
      return config.geminiApiKey.trim()
        ? `HYBRID: GEMINI + ${activeTierLabel}`
        : `QWEN-${activeTierLabel} READY (ADD GEMINI OPTIONAL)`;
    }
    return config.aiProvider.toUpperCase();
  }, [activeTierLabel, config.aiProvider, config.geminiApiKey]);

  const handleSend = async (textToRun?: string) => {
    const cmd = (textToRun ?? input).trim();
    if (!cmd) return;
    if (!textToRun) setInput('');
    await sendCommand(cmd, true);
  };

  const renderLogItem = ({ item }: { item: JarvisLogEntry }) => {
    const isUser = item.role === 'user';
    return (
      <View style={[styles.logBubble, isUser ? styles.userBubble : styles.aiBubble]}>
        <View style={styles.logHeader}>
          <Text style={[styles.logAuthor, { color: isUser ? JarvisTheme.amber : JarvisTheme.cyan }]}>
            {isUser ? 'YOU' : 'J.A.R.V.I.S'}
          </Text>
          <Text style={styles.logTime}>
            {new Date(item.timestamp).toLocaleTimeString([], { hour: '2-digit', minute: '2-digit' })}
          </Text>
        </View>
        <Text style={styles.logText}>{item.text}</Text>
        {item.actions.length > 0 && (
          <View style={styles.actionsWrap}>
            {item.actions.map((act, idx) => (
              <View key={`${item.id}-act-${idx}`} style={styles.actionBadge}>
                <Text style={styles.actionBadgeText}>{act}</Text>
              </View>
            ))}
          </View>
        )}
      </View>
    );
  };

  return (
    <SafeAreaView style={styles.safeArea} edges={['top']}>
      <KeyboardAvoidingView
        style={styles.flex}
        behavior={Platform.OS === 'ios' ? 'padding' : undefined}>
        <View style={styles.header}>
          <View style={styles.flex}>
            <Text style={styles.brandTitle}>J.A.R.V.I.S // HUD</Text>
            <Text style={styles.brandSub} numberOfLines={1}>
              {status.device.batteryPercent >= 0
                ? `BAT ${status.device.batteryPercent}% • ${status.device.network} • ${modeLabel}`
                : modeLabel}
            </Text>
          </View>

          <View style={styles.awakePill}>
            <Text style={styles.awakeLabel}>ALWAYS AWAKE</Text>
            <Switch
              value={status.serviceRunning}
              onValueChange={() => void toggleAlwaysAwake()}
              trackColor={{ false: '#1D2C44', true: JarvisTheme.cyanGlow }}
              thumbColor={status.serviceRunning ? JarvisTheme.cyan : '#748BA7'}
            />
          </View>
        </View>

        {!isJarvisNativeAvailable && (
          <View style={styles.bannerWarn}>
            <MaterialCommunityIcons name="alert-outline" size={16} color={JarvisTheme.amber} />
            <Text style={styles.bannerWarnText}>
              Preview mode: install the compiled Android APK to activate Always-Awake voice, offline LLM, and full control.
            </Text>
          </View>
        )}

        {isJarvisNativeAvailable && modelExtractPercent !== null && (
          <View style={styles.bannerInfo}>
            <ActivityIndicator size="small" color={JarvisTheme.cyan} />
            <Text style={styles.bannerInfoText}>
              Preparing bundled offline Qwen2.5 AI core on device ({modelExtractPercent}%)...
            </Text>
          </View>
        )}

        {isJarvisNativeAvailable && modelExtractPercent === null && offlineModel.extracted && !config.geminiApiKey.trim() && (
          <View style={styles.bannerInfo}>
            <MaterialCommunityIcons name="cpu-64-bit" size={16} color={JarvisTheme.cyan} />
            <Text style={styles.bannerInfoText}>
              Offline Qwen2.5-{activeTierLabel} + {config.languageMode === 'ta' ? 'Dolphin Tamil' : 'Moonshine'} voice ready
              {offlineModel.lowRamMode ? ' (4 GB RAM-safe mode)' : ''}! Optional: add a free Gemini key in AI Setup.
            </Text>
          </View>
        )}

        <ArcReactorOrb
          state={status.state}
          audioLevel={audioLevel}
          onPress={() => void triggerListenNow()}
        />

        {stayAwakeActive && (
          <View style={styles.awakeTimerBanner}>
            <View style={styles.awakeDot} />
            <Text style={styles.awakeTimerText} numberOfLines={1}>
              AWAKE {stayAwakeCountdown} • Say &quot;Stop listening&quot; anytime
            </Text>
            <Pressable
              onPress={() => void extendListening()}
              style={({ pressed }) => [styles.awakeActionBtn, pressed && { opacity: 0.75 }]}>
              <Text style={styles.awakeActionText}>+10m</Text>
            </Pressable>
            <Pressable
              onPress={() => void sleepAwake()}
              style={({ pressed }) => [styles.sleepBtn, pressed && { opacity: 0.75 }]}>
              <Text style={styles.sleepBtnText}>Sleep</Text>
            </Pressable>
          </View>
        )}

        <ScrollView
          horizontal
          showsHorizontalScrollIndicator={false}
          contentContainerStyle={styles.chipsRow}
          style={styles.chipsScroll}>
          {QUICK_COMMANDS.map((cmd) => (
            <Pressable
              key={cmd}
              onPress={() => void handleSend(cmd)}
              style={({ pressed }) => [styles.chip, pressed && styles.chipPressed]}>
              <Text style={styles.chipText}>{cmd}</Text>
            </Pressable>
          ))}
        </ScrollView>

        <View style={styles.logHeaderRow}>
          <Text style={styles.sectionTitle}>COMMAND LOG</Text>
          {logs.length > 0 && (
            <Pressable onPress={() => void clearLogs()}>
              <Text style={styles.clearBtn}>Clear</Text>
            </Pressable>
          )}
        </View>

        <FlatList
          data={reversedLogs}
          keyExtractor={(item) => item.id}
          renderItem={renderLogItem}
          style={styles.logList}
          contentContainerStyle={styles.logContent}
          ListEmptyComponent={
            <View style={styles.emptyBox}>
              <Text style={styles.emptyText}>
                Tap the Orb or toggle Always Awake and say &quot;Hey Jarvis&quot;, &quot;Hey Buddy&quot;, or &quot;Wake up&quot;. Once awake, keep speaking freely for 10 min until you say &quot;Stop listening&quot;.
              </Text>
            </View>
          }
        />

        <View style={styles.inputRow}>
          <TextInput
            value={input}
            onChangeText={setInput}
            placeholder="Ask Jarvis anything or control your phone..."
            placeholderTextColor={JarvisTheme.textMuted}
            style={styles.textInput}
            returnKeyType="send"
            onSubmitEditing={() => void handleSend()}
          />
          <Pressable
            onPress={() => void handleSend()}
            disabled={isSending || !input.trim()}
            style={({ pressed }) => [
              styles.sendBtn,
              (!input.trim() || isSending) && styles.sendBtnDisabled,
              pressed && { opacity: 0.8 },
            ]}>
            {isSending ? (
              <ActivityIndicator size="small" color={JarvisTheme.bg} />
            ) : (
              <MaterialCommunityIcons name="send" size={20} color={JarvisTheme.bg} />
            )}
          </Pressable>
        </View>
      </KeyboardAvoidingView>
    </SafeAreaView>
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
    paddingTop: 6,
    paddingBottom: 8,
    borderBottomWidth: 1,
    borderBottomColor: JarvisTheme.border,
    gap: 8,
  },
  brandTitle: {
    color: JarvisTheme.cyan,
    fontSize: 17,
    fontWeight: '800',
    letterSpacing: 1.4,
  },
  brandSub: {
    color: JarvisTheme.textSecondary,
    fontSize: 11,
    marginTop: 2,
    fontWeight: '600',
  },
  awakePill: {
    flexDirection: 'row',
    alignItems: 'center',
    backgroundColor: JarvisTheme.bgCard,
    borderWidth: 1,
    borderColor: JarvisTheme.border,
    borderRadius: 20,
    paddingLeft: 10,
    paddingRight: 4,
    paddingVertical: 2,
    gap: 4,
  },
  awakeLabel: {
    color: JarvisTheme.textPrimary,
    fontSize: 10,
    fontWeight: '800',
    letterSpacing: 0.6,
  },
  bannerWarn: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 8,
    backgroundColor: JarvisTheme.amberSoft,
    borderColor: JarvisTheme.amber,
    borderWidth: 1,
    marginHorizontal: 16,
    marginTop: 8,
    padding: 10,
    borderRadius: 10,
  },
  bannerWarnText: {
    flex: 1,
    color: JarvisTheme.amber,
    fontSize: 11,
    lineHeight: 15,
  },
  bannerInfo: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 8,
    backgroundColor: JarvisTheme.cyanSoft,
    borderColor: JarvisTheme.border,
    borderWidth: 1,
    marginHorizontal: 16,
    marginTop: 8,
    padding: 10,
    borderRadius: 10,
  },
  bannerInfoText: {
    flex: 1,
    color: JarvisTheme.textPrimary,
    fontSize: 11,
    lineHeight: 15,
  },
  awakeTimerBanner: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 8,
    backgroundColor: '#0B231D',
    borderColor: JarvisTheme.green,
    borderWidth: 1,
    marginHorizontal: 16,
    marginBottom: 8,
    paddingHorizontal: 12,
    paddingVertical: 7,
    borderRadius: 12,
  },
  awakeDot: {
    width: 8,
    height: 8,
    borderRadius: 4,
    backgroundColor: JarvisTheme.green,
  },
  awakeTimerText: {
    flex: 1,
    color: JarvisTheme.green,
    fontSize: 11,
    fontWeight: '700',
  },
  awakeActionBtn: {
    backgroundColor: JarvisTheme.cyanSoft,
    borderColor: JarvisTheme.cyan,
    borderWidth: 1,
    borderRadius: 10,
    paddingHorizontal: 9,
    paddingVertical: 4,
  },
  awakeActionText: {
    color: JarvisTheme.cyan,
    fontSize: 11,
    fontWeight: '800',
  },
  sleepBtn: {
    backgroundColor: '#26141C',
    borderColor: JarvisTheme.amber,
    borderWidth: 1,
    borderRadius: 10,
    paddingHorizontal: 10,
    paddingVertical: 4,
  },
  sleepBtnText: {
    color: JarvisTheme.amber,
    fontSize: 11,
    fontWeight: '800',
  },
  chipsScroll: {
    maxHeight: 42,
    marginTop: 2,
  },
  chipsRow: {
    paddingHorizontal: 16,
    gap: 8,
    alignItems: 'center',
  },
  chip: {
    backgroundColor: JarvisTheme.bgCard,
    borderColor: JarvisTheme.border,
    borderWidth: 1,
    paddingHorizontal: 12,
    paddingVertical: 7,
    borderRadius: 16,
  },
  chipPressed: {
    borderColor: JarvisTheme.cyan,
    backgroundColor: JarvisTheme.cyanSoft,
  },
  chipText: {
    color: JarvisTheme.textPrimary,
    fontSize: 12,
    fontWeight: '600',
  },
  logHeaderRow: {
    flexDirection: 'row',
    justifyContent: 'space-between',
    alignItems: 'center',
    paddingHorizontal: 16,
    marginTop: 10,
    marginBottom: 4,
  },
  sectionTitle: {
    color: JarvisTheme.textMuted,
    fontSize: 11,
    fontWeight: '800',
    letterSpacing: 1.1,
  },
  clearBtn: {
    color: JarvisTheme.cyan,
    fontSize: 12,
    fontWeight: '600',
  },
  logList: {
    flex: 1,
  },
  logContent: {
    paddingHorizontal: 16,
    paddingBottom: 12,
    gap: 8,
  },
  logBubble: {
    padding: 12,
    borderRadius: 12,
    borderWidth: 1,
  },
  userBubble: {
    backgroundColor: '#121B2E',
    borderColor: '#293B5C',
  },
  aiBubble: {
    backgroundColor: JarvisTheme.bgCard,
    borderColor: JarvisTheme.border,
  },
  logHeader: {
    flexDirection: 'row',
    justifyContent: 'space-between',
    marginBottom: 4,
  },
  logAuthor: {
    fontSize: 10,
    fontWeight: '800',
    letterSpacing: 0.8,
  },
  logTime: {
    fontSize: 10,
    color: JarvisTheme.textMuted,
  },
  logText: {
    color: JarvisTheme.textPrimary,
    fontSize: 13.5,
    lineHeight: 19,
  },
  actionsWrap: {
    flexDirection: 'row',
    flexWrap: 'wrap',
    gap: 6,
    marginTop: 8,
  },
  actionBadge: {
    backgroundColor: JarvisTheme.cyanSoft,
    borderColor: JarvisTheme.border,
    borderWidth: 1,
    borderRadius: 6,
    paddingHorizontal: 7,
    paddingVertical: 2,
  },
  actionBadgeText: {
    color: JarvisTheme.cyan,
    fontSize: 10,
    fontWeight: '600',
  },
  emptyBox: {
    backgroundColor: JarvisTheme.bgElevated,
    borderColor: JarvisTheme.border,
    borderWidth: 1,
    borderRadius: 12,
    padding: 16,
    marginTop: 6,
  },
  emptyText: {
    color: JarvisTheme.textSecondary,
    fontSize: 13,
    lineHeight: 19,
    textAlign: 'center',
  },
  inputRow: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 8,
    paddingHorizontal: 14,
    paddingVertical: 10,
    borderTopWidth: 1,
    borderTopColor: JarvisTheme.border,
    backgroundColor: JarvisTheme.bgElevated,
  },
  textInput: {
    flex: 1,
    backgroundColor: JarvisTheme.bgInput,
    borderColor: JarvisTheme.border,
    borderWidth: 1,
    borderRadius: 22,
    paddingHorizontal: 16,
    paddingVertical: 10,
    color: JarvisTheme.textPrimary,
    fontSize: 14,
  },
  sendBtn: {
    width: 42,
    height: 42,
    borderRadius: 21,
    backgroundColor: JarvisTheme.cyan,
    alignItems: 'center',
    justifyContent: 'center',
  },
  sendBtnDisabled: {
    opacity: 0.4,
  },
});
