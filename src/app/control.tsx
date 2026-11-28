import { MaterialCommunityIcons } from '@expo/vector-icons';
import { useState } from 'react';
import {
  ActivityIndicator,
  Pressable,
  ScrollView,
  StyleSheet,
  Text,
  View,
} from 'react-native';
import { SafeAreaView } from 'react-native-safe-area-context';

import { JarvisTheme } from '@/constants/jarvis-theme';
import { useJarvisContext } from '@/context/jarvis-context';
import { JarvisCore, JarvisNotificationItem } from '../../modules/jarvis-core';

interface PermissionRow {
  key: string;
  title: string;
  desc: string;
  granted: boolean;
  onPress: () => void;
}

export default function ControlCenterScreen() {
  const {
    status,
    diagnostics,
    speedTest,
    lastFixResult,
    isDiagnosing,
    isTestingSpeed,
    requestRuntimePermissions,
    openPermissionScreen,
    sendCommand,
    runDiagnostics,
    autoFixPhone,
    runSpeedTest,
    refresh,
  } = useJarvisContext();

  const [notifications, setNotifications] = useState<JarvisNotificationItem[]>([]);
  const [screenPreview, setScreenPreview] = useState<string>('');

  const permRows: PermissionRow[] = [
    {
      key: 'mic',
      title: 'Microphone, Calls & Contacts',
      desc: 'Required for Always-Awake voice, dialing, and contacts',
      granted: status.permissions.microphone && status.permissions.notificationsPost,
      onPress: () => void requestRuntimePermissions(),
    },
    {
      key: 'battery',
      title: 'Battery Optimization Unrestricted',
      desc: 'Prevents Android from killing Jarvis when screen is off',
      granted: status.permissions.batteryUnrestricted,
      onPress: () => void openPermissionScreen('battery'),
    },
    {
      key: 'accessibility',
      title: 'Accessibility Phone Control',
      desc: 'Lets Jarvis read screen UI, tap buttons, type, scroll, and lock screen',
      granted: status.permissions.accessibility,
      onPress: () => void openPermissionScreen('accessibility'),
    },
    {
      key: 'notifications',
      title: 'Notification Reader & Reply',
      desc: 'Lets Jarvis read incoming alerts aloud and reply hands-free',
      granted: status.permissions.notificationListener,
      onPress: () => void openPermissionScreen('notifications'),
    },
    {
      key: 'overlay',
      title: 'Floating HUD Overlay',
      desc: 'Shows Jarvis banner on top of any app when woken by voice',
      granted: status.permissions.overlay,
      onPress: () => void openPermissionScreen('overlay'),
    },
    {
      key: 'assistant',
      title: 'Default Phone Assistant',
      desc: 'Bind power/corner gesture to wake Jarvis anywhere',
      granted: status.permissions.defaultAssistant,
      onPress: () => void openPermissionScreen('assistant'),
    },
    {
      key: 'mediaAudio',
      title: 'Offline Music Library Access',
      desc: 'Lets Jarvis search & play MP3 songs stored on your phone',
      granted: status.permissions.mediaAudio,
      onPress: () => void requestRuntimePermissions(),
    },
    {
      key: 'writeSettings',
      title: 'Modify System Settings (Brightness)',
      desc: 'Lets Jarvis adjust screen brightness up, down, or exact %',
      granted: status.permissions.writeSettings,
      onPress: () => void openPermissionScreen('write_settings'),
    },
    {
      key: 'dndPolicy',
      title: 'Do Not Disturb Control',
      desc: 'Lets Jarvis switch Do Not Disturb mode on or off',
      granted: status.permissions.dndPolicy,
      onPress: () => void openPermissionScreen('dnd'),
    },
  ];

  const handleLoadNotifications = async () => {
    const items = await JarvisCore.getNotifications();
    setNotifications(items);
  };

  const handleReadScreen = async () => {
    const snap = await JarvisCore.getScreenSnapshot();
    setScreenPreview(snap.summary);
  };

  return (
    <SafeAreaView style={styles.safeArea} edges={['top']}>
      <View style={styles.header}>
        <View>
          <Text style={styles.title}>SYSTEM DOCTOR & CONTROL</Text>
          <Text style={styles.subtitle}>Speed test, auto-repair, and A-to-Z phone control</Text>
        </View>
        <Pressable onPress={() => void refresh()} style={styles.refreshBtn}>
          <MaterialCommunityIcons name="refresh" size={18} color={JarvisTheme.cyan} />
        </Pressable>
      </View>

      <ScrollView contentContainerStyle={styles.content}>
        <Text style={styles.sectionLabel}>NETWORK SPEED & CONNECTION TEST</Text>
        <View style={styles.cardPad}>
          <View style={styles.rowBetween}>
            <View style={styles.flex}>
              <Text style={styles.permTitle}>
                {speedTest
                  ? `${speedTest.networkType} • ${speedTest.downloadMbps} Mbps`
                  : `Network: ${status.device.network}`}
              </Text>
              <Text style={styles.permDesc}>
                {speedTest
                  ? `${speedTest.pingMs >= 0 ? `Ping ${speedTest.pingMs} ms • ` : ''}DNS ${
                      speedTest.dnsOk ? 'OK' : 'Failed'
                    }${speedTest.wifiLinkMbps > 0 ? ` • Wi-Fi Link ${speedTest.wifiLinkMbps} Mbps` : ''}`
                  : 'Run a live throughput, latency, and DNS check'}
              </Text>
            </View>
            <Pressable
              onPress={() => void runSpeedTest()}
              disabled={isTestingSpeed}
              style={styles.actionPill}>
              {isTestingSpeed ? (
                <ActivityIndicator size="small" color={JarvisTheme.bg} />
              ) : (
                <Text style={styles.actionPillText}>Test Speed</Text>
              )}
            </Pressable>
          </View>
          {speedTest && <Text style={styles.summaryNote}>{speedTest.summary}</Text>}
        </View>

        <Text style={styles.sectionLabel}>MOBILE ISSUE SCANNER & AUTO-FIX</Text>
        <View style={styles.cardPad}>
          <View style={styles.diagRow}>
            <Pressable
              onPress={() => void runDiagnostics()}
              disabled={isDiagnosing}
              style={styles.diagBtn}>
              <Text style={styles.diagBtnText}>
                {isDiagnosing ? 'Scanning...' : 'Scan Phone Problems'}
              </Text>
            </Pressable>
            <Pressable
              onPress={() => void autoFixPhone()}
              disabled={isDiagnosing}
              style={styles.fixBtn}>
              <Text style={styles.fixBtnText}>Auto-Fix Issues</Text>
            </Pressable>
          </View>

          {diagnostics && (
            <View style={styles.diagStatsWrap}>
              <View style={styles.statRow}>
                <Text style={styles.healthBadge}>HEALTH {diagnostics.healthScore}%</Text>
                <Text style={styles.statMeta}>
                  Free {diagnostics.freeStorageGb}/{diagnostics.totalStorageGb} GB • RAM {diagnostics.availRamMb} MB • {diagnostics.temperatureC.toFixed(1)}°C
                </Text>
              </View>
              {diagnostics.issues.map((issue) => (
                <Pressable
                  key={issue.id}
                  onPress={() => {
                    if (issue.fixPanel) void openPermissionScreen(issue.fixPanel);
                  }}
                  style={styles.issueRow}>
                  <MaterialCommunityIcons
                    name={
                      issue.severity === 'ok'
                        ? 'check-circle-outline'
                        : issue.severity === 'critical'
                          ? 'alert-octagon-outline'
                          : 'alert-outline'
                    }
                    size={18}
                    color={
                      issue.severity === 'ok'
                        ? JarvisTheme.green
                        : issue.severity === 'critical'
                          ? JarvisTheme.red
                          : JarvisTheme.amber
                    }
                  />
                  <View style={styles.flex}>
                    <Text style={styles.issueTitle}>{issue.title}</Text>
                    <Text style={styles.issueDetail}>{issue.detail}</Text>
                  </View>
                  {issue.fixPanel && <Text style={styles.fixLink}>Fix</Text>}
                </Pressable>
              ))}
            </View>
          )}

          {lastFixResult && <Text style={styles.summaryNote}>{lastFixResult.summary}</Text>}
        </View>

        <Text style={styles.sectionLabel}>DIRECT A-TO-Z PHONE CONTROLS</Text>
        <View style={styles.grid}>
          {[
            { label: 'Play Music', icon: 'play', cmd: 'Play music' },
            { label: 'Pause Music', icon: 'pause', cmd: 'Pause music' },
            { label: 'Next / Change', icon: 'skip-next', cmd: 'Change song' },
            { label: 'Prev Song', icon: 'skip-previous', cmd: 'Previous song' },
            { label: 'Bright +', icon: 'brightness-6', cmd: 'Brightness up' },
            { label: 'Bright -', icon: 'brightness-4', cmd: 'Brightness down' },
            { label: 'DND On', icon: 'bell-off-outline', cmd: 'Turn on do not disturb' },
            { label: 'DND Off', icon: 'bell-ring-outline', cmd: 'Turn off do not disturb' },
            { label: 'Flashlight', icon: 'flashlight', cmd: 'Toggle flashlight' },
            { label: 'Flash SOS', icon: 'alarm-light-outline', cmd: 'Flashlight SOS' },
            { label: 'Volume +', icon: 'volume-plus', cmd: 'Volume up' },
            { label: 'Volume -', icon: 'volume-minus', cmd: 'Volume down' },
            { label: 'Screenshot', icon: 'cellphone-screenshot', cmd: 'Take screenshot' },
            { label: 'Quick Settings', icon: 'tune', cmd: 'Open quick settings' },
            { label: 'Wi-Fi Panel', icon: 'wifi', cmd: 'Open wifi' },
            { label: 'Bluetooth', icon: 'bluetooth', cmd: 'Open bluetooth' },
            { label: 'Storage', icon: 'harddisk', cmd: 'Open storage' },
            { label: 'Lock Screen', icon: 'lock-outline', cmd: 'Lock screen' },
          ].map((btn) => (
            <Pressable
              key={btn.label}
              onPress={() => void sendCommand(btn.cmd, false)}
              style={({ pressed }) => [styles.gridBtn, pressed && styles.gridBtnPressed]}>
              <MaterialCommunityIcons
                name={btn.icon as keyof typeof MaterialCommunityIcons.glyphMap}
                size={22}
                color={JarvisTheme.cyan}
              />
              <Text style={styles.gridText}>{btn.label}</Text>
            </Pressable>
          ))}
        </View>

        <Text style={styles.sectionLabel}>SYSTEM PERMISSIONS CHECKLIST</Text>
        <View style={styles.card}>
          {permRows.map((row, idx) => (
            <Pressable
              key={row.key}
              onPress={row.onPress}
              style={[
                styles.permRow,
                idx < permRows.length - 1 && styles.permBorder,
              ]}>
              <MaterialCommunityIcons
                name={row.granted ? 'check-circle' : 'alert-circle-outline'}
                size={22}
                color={row.granted ? JarvisTheme.green : JarvisTheme.amber}
              />
              <View style={styles.permInfo}>
                <Text style={styles.permTitle}>{row.title}</Text>
                <Text style={styles.permDesc}>{row.desc}</Text>
              </View>
              <View style={[styles.badge, row.granted ? styles.badgeOk : styles.badgeTodo]}>
                <Text style={[styles.badgeText, { color: row.granted ? JarvisTheme.green : JarvisTheme.amber }]}>
                  {row.granted ? 'ACTIVE' : 'ENABLE'}
                </Text>
              </View>
            </Pressable>
          ))}
        </View>

        <Text style={styles.sectionLabel}>LIVE SCREEN & NOTIFICATIONS</Text>
        <View style={styles.diagRow}>
          <Pressable onPress={() => void handleLoadNotifications()} style={styles.diagBtn}>
            <Text style={styles.diagBtnText}>Fetch Notifications</Text>
          </Pressable>
          <Pressable onPress={() => void handleReadScreen()} style={styles.diagBtn}>
            <Text style={styles.diagBtnText}>Test Screen Reader</Text>
          </Pressable>
        </View>

        {screenPreview.length > 0 && (
          <View style={styles.previewCard}>
            <Text style={styles.previewTitle}>ACTIVE ACCESSIBILITY SNAPSHOT</Text>
            <Text style={styles.previewBody}>{screenPreview}</Text>
          </View>
        )}

        {notifications.length > 0 && (
          <View style={styles.previewCard}>
            <Text style={styles.previewTitle}>RECENT NOTIFICATIONS ({notifications.length})</Text>
            {notifications.slice(0, 6).map((n) => (
              <View key={n.key} style={styles.notifItem}>
                <Text style={styles.notifApp}>
                  {n.appName} — {n.title}
                </Text>
                <Text style={styles.notifBody}>{n.text}</Text>
              </View>
            ))}
          </View>
        )}
      </ScrollView>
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
  refreshBtn: {
    padding: 8,
    backgroundColor: JarvisTheme.bgCard,
    borderRadius: 10,
    borderWidth: 1,
    borderColor: JarvisTheme.border,
  },
  content: {
    padding: 16,
    gap: 12,
    paddingBottom: 28,
  },
  sectionLabel: {
    color: JarvisTheme.textMuted,
    fontSize: 11,
    fontWeight: '800',
    letterSpacing: 1.1,
    marginTop: 4,
  },
  card: {
    backgroundColor: JarvisTheme.bgCard,
    borderColor: JarvisTheme.border,
    borderWidth: 1,
    borderRadius: 14,
    overflow: 'hidden',
  },
  cardPad: {
    backgroundColor: JarvisTheme.bgCard,
    borderColor: JarvisTheme.border,
    borderWidth: 1,
    borderRadius: 14,
    padding: 14,
    gap: 10,
  },
  rowBetween: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 10,
  },
  actionPill: {
    backgroundColor: JarvisTheme.cyan,
    paddingHorizontal: 14,
    paddingVertical: 8,
    borderRadius: 16,
    minWidth: 92,
    alignItems: 'center',
  },
  actionPillText: {
    color: JarvisTheme.bg,
    fontSize: 12,
    fontWeight: '800',
  },
  summaryNote: {
    color: JarvisTheme.textPrimary,
    fontSize: 12,
    lineHeight: 17,
    backgroundColor: JarvisTheme.bgElevated,
    padding: 10,
    borderRadius: 10,
    borderWidth: 1,
    borderColor: JarvisTheme.border,
  },
  diagStatsWrap: {
    gap: 8,
  },
  statRow: {
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    flexWrap: 'wrap',
    gap: 6,
  },
  healthBadge: {
    color: JarvisTheme.green,
    fontSize: 11,
    fontWeight: '800',
    backgroundColor: JarvisTheme.greenSoft,
    paddingHorizontal: 8,
    paddingVertical: 3,
    borderRadius: 6,
  },
  statMeta: {
    color: JarvisTheme.textSecondary,
    fontSize: 11,
  },
  issueRow: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 8,
    backgroundColor: JarvisTheme.bgElevated,
    padding: 10,
    borderRadius: 10,
    borderWidth: 1,
    borderColor: JarvisTheme.border,
  },
  issueTitle: {
    color: JarvisTheme.textPrimary,
    fontSize: 12.5,
    fontWeight: '700',
  },
  issueDetail: {
    color: JarvisTheme.textSecondary,
    fontSize: 11,
    marginTop: 1,
  },
  fixLink: {
    color: JarvisTheme.cyan,
    fontSize: 12,
    fontWeight: '800',
    paddingHorizontal: 8,
  },
  permRow: {
    flexDirection: 'row',
    alignItems: 'center',
    padding: 13,
    gap: 12,
  },
  permBorder: {
    borderBottomWidth: 1,
    borderBottomColor: JarvisTheme.border,
  },
  permInfo: {
    flex: 1,
  },
  permTitle: {
    color: JarvisTheme.textPrimary,
    fontSize: 13.5,
    fontWeight: '700',
  },
  permDesc: {
    color: JarvisTheme.textSecondary,
    fontSize: 11.5,
    marginTop: 2,
    lineHeight: 15,
  },
  badge: {
    paddingHorizontal: 9,
    paddingVertical: 4,
    borderRadius: 8,
    borderWidth: 1,
  },
  badgeOk: {
    backgroundColor: JarvisTheme.greenSoft,
    borderColor: JarvisTheme.green,
  },
  badgeTodo: {
    backgroundColor: JarvisTheme.amberSoft,
    borderColor: JarvisTheme.amber,
  },
  badgeText: {
    fontSize: 10,
    fontWeight: '800',
    letterSpacing: 0.6,
  },
  grid: {
    flexDirection: 'row',
    flexWrap: 'wrap',
    gap: 10,
  },
  gridBtn: {
    width: '48%',
    backgroundColor: JarvisTheme.bgCard,
    borderColor: JarvisTheme.border,
    borderWidth: 1,
    borderRadius: 12,
    paddingVertical: 14,
    paddingHorizontal: 12,
    flexDirection: 'row',
    alignItems: 'center',
    gap: 10,
  },
  gridBtnPressed: {
    borderColor: JarvisTheme.cyan,
    backgroundColor: JarvisTheme.cyanSoft,
  },
  gridText: {
    color: JarvisTheme.textPrimary,
    fontSize: 13,
    fontWeight: '700',
  },
  diagRow: {
    flexDirection: 'row',
    gap: 10,
  },
  diagBtn: {
    flex: 1,
    backgroundColor: JarvisTheme.cyanSoft,
    borderColor: JarvisTheme.cyan,
    borderWidth: 1,
    borderRadius: 12,
    paddingVertical: 11,
    alignItems: 'center',
  },
  diagBtnText: {
    color: JarvisTheme.cyan,
    fontSize: 12,
    fontWeight: '700',
  },
  fixBtn: {
    flex: 1,
    backgroundColor: JarvisTheme.greenSoft,
    borderColor: JarvisTheme.green,
    borderWidth: 1,
    borderRadius: 12,
    paddingVertical: 11,
    alignItems: 'center',
  },
  fixBtnText: {
    color: JarvisTheme.green,
    fontSize: 12,
    fontWeight: '800',
  },
  previewCard: {
    backgroundColor: JarvisTheme.bgElevated,
    borderColor: JarvisTheme.border,
    borderWidth: 1,
    borderRadius: 12,
    padding: 12,
    gap: 6,
  },
  previewTitle: {
    color: JarvisTheme.amber,
    fontSize: 11,
    fontWeight: '800',
  },
  previewBody: {
    color: JarvisTheme.textSecondary,
    fontSize: 11.5,
    lineHeight: 16,
  },
  notifItem: {
    borderTopWidth: 1,
    borderTopColor: JarvisTheme.border,
    paddingTop: 6,
  },
  notifApp: {
    color: JarvisTheme.textPrimary,
    fontSize: 12,
    fontWeight: '700',
  },
  notifBody: {
    color: JarvisTheme.textSecondary,
    fontSize: 11.5,
  },
});
