import '@/services/offline-llm';

import { DarkTheme, ThemeProvider } from 'expo-router';
import * as SplashScreen from 'expo-splash-screen';
import { StatusBar } from 'expo-status-bar';
import { useEffect } from 'react';

import AppTabs from '@/components/app-tabs';
import { JarvisTheme } from '@/constants/jarvis-theme';
import { JarvisProvider } from '@/context/jarvis-context';

SplashScreen.preventAutoHideAsync();

const JarvisNavTheme = {
  ...DarkTheme,
  colors: {
    ...DarkTheme.colors,
    background: JarvisTheme.bg,
    card: JarvisTheme.bgElevated,
    text: JarvisTheme.textPrimary,
    border: JarvisTheme.border,
    primary: JarvisTheme.cyan,
  },
};

export default function RootLayout() {
  useEffect(() => {
    void SplashScreen.hideAsync();
  }, []);

  return (
    <ThemeProvider value={JarvisNavTheme}>
      <JarvisProvider>
        <StatusBar style="light" />
        <AppTabs />
      </JarvisProvider>
    </ThemeProvider>
  );
}
