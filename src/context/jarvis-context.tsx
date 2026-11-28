import React, { createContext, useContext } from 'react';

import { useJarvis } from '@/hooks/use-jarvis';

type JarvisContextValue = ReturnType<typeof useJarvis>;

const JarvisContext = createContext<JarvisContextValue | null>(null);

export function JarvisProvider({ children }: { children: React.ReactNode }) {
  const value = useJarvis();
  return <JarvisContext.Provider value={value}>{children}</JarvisContext.Provider>;
}

export function useJarvisContext(): JarvisContextValue {
  const ctx = useContext(JarvisContext);
  if (!ctx) {
    throw new Error('useJarvisContext must be used inside JarvisProvider');
  }
  return ctx;
}
