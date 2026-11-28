import { MaterialCommunityIcons } from '@expo/vector-icons';
import { Tabs } from 'expo-router';

import { JarvisTheme } from '@/constants/jarvis-theme';

function iconColor(color: unknown): string {
  return typeof color === 'string' ? color : JarvisTheme.cyan;
}

export default function AppTabs() {
  return (
    <Tabs
      screenOptions={{
        headerShown: false,
        tabBarStyle: {
          backgroundColor: JarvisTheme.bgElevated,
          borderTopColor: JarvisTheme.border,
          borderTopWidth: 1,
          height: 64,
          paddingBottom: 8,
          paddingTop: 6,
        },
        tabBarActiveTintColor: JarvisTheme.cyan,
        tabBarInactiveTintColor: JarvisTheme.textMuted,
        tabBarLabelStyle: {
          fontSize: 11,
          fontWeight: '700',
          letterSpacing: 0.4,
        },
      }}>
      <Tabs.Screen
        name="index"
        options={{
          title: 'J.A.R.V.I.S',
          tabBarIcon: ({ color, size }) => (
            <MaterialCommunityIcons name="circle-double" size={size} color={iconColor(color)} />
          ),
        }}
      />
      <Tabs.Screen
        name="news"
        options={{
          title: 'News',
          tabBarIcon: ({ color, size }) => (
            <MaterialCommunityIcons
              name="newspaper-variant-outline"
              size={size}
              color={iconColor(color)}
            />
          ),
        }}
      />
      <Tabs.Screen
        name="control"
        options={{
          title: 'Controls',
          tabBarIcon: ({ color, size }) => (
            <MaterialCommunityIcons name="cellphone-cog" size={size} color={iconColor(color)} />
          ),
        }}
      />
      <Tabs.Screen
        name="settings"
        options={{
          title: 'AI Setup',
          tabBarIcon: ({ color, size }) => (
            <MaterialCommunityIcons name="tune-variant" size={size} color={iconColor(color)} />
          ),
        }}
      />
    </Tabs>
  );
}
