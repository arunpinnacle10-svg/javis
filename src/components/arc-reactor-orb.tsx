import { MaterialCommunityIcons } from '@expo/vector-icons';
import { useEffect } from 'react';
import { Pressable, StyleSheet, Text, View } from 'react-native';
import Animated, {
  Easing,
  useAnimatedStyle,
  useSharedValue,
  withRepeat,
  withSpring,
  withTiming,
} from 'react-native-reanimated';

import { JarvisTheme } from '@/constants/jarvis-theme';
import { JarvisState } from '../../modules/jarvis-core';

interface ArcReactorOrbProps {
  state: JarvisState;
  audioLevel: number;
  onPress: () => void;
}

const STATE_META: Record<JarvisState, { color: string; label: string; hint: string }> = {
  off: {
    color: JarvisTheme.textMuted,
    label: 'STANDBY',
    hint: 'Tap orb to wake or turn on Always-Awake',
  },
  listening_wake: {
    color: JarvisTheme.cyan,
    label: 'ALWAYS AWAKE',
    hint: 'Say "Hey Jarvis" anytime — or tap orb',
  },
  listening_awake: {
    color: JarvisTheme.green,
    label: 'STAY AWAKE',
    hint: 'Listening freely — speak your command',
  },
  listening_command: {
    color: '#38F9D7',
    label: 'LISTENING',
    hint: 'Speak your command now — tap to cancel',
  },
  thinking: {
    color: JarvisTheme.amber,
    label: 'PROCESSING',
    hint: 'Executing AI & phone controls...',
  },
  speaking: {
    color: JarvisTheme.green,
    label: 'SPEAKING',
    hint: 'Tap orb to interrupt',
  },
  error: {
    color: JarvisTheme.red,
    label: 'ATTENTION',
    hint: 'Grant microphone permission & retry',
  },
};

export function ArcReactorOrb({ state, audioLevel, onPress }: ArcReactorOrbProps) {
  const spin = useSharedValue(0);
  const pulse = useSharedValue(1);
  const meta = STATE_META[state] ?? STATE_META.off;

  useEffect(() => {
    const duration = state === 'thinking' ? 2200 : state === 'listening_command' ? 3500 : 9000;
    spin.value = 0;
    spin.value = withRepeat(
      withTiming(360, { duration, easing: Easing.linear }),
      -1,
      false
    );
  }, [spin, state]);

  useEffect(() => {
    const target = state === 'off' ? 1 : 1 + Math.min(0.22, audioLevel * 0.25);
    pulse.value = withSpring(target, { damping: 14, stiffness: 160 });
  }, [audioLevel, pulse, state]);

  const outerRingStyle = useAnimatedStyle(() => ({
    transform: [{ rotate: `${spin.value}deg` }, { scale: pulse.value }],
  }));

  const innerRingStyle = useAnimatedStyle(() => ({
    transform: [{ rotate: `${-spin.value * 1.4}deg` }],
  }));

  return (
    <View style={styles.wrapper}>
      <Pressable onPress={onPress} style={({ pressed }) => [styles.pressArea, pressed && { opacity: 0.85 }]}>
        <Animated.View style={[styles.outerGlow, { borderColor: meta.color }, outerRingStyle]}>
          <View style={[styles.outerTickTop, { backgroundColor: meta.color }]} />
          <View style={[styles.outerTickBottom, { backgroundColor: meta.color }]} />
          <View style={[styles.outerTickLeft, { backgroundColor: meta.color }]} />
          <View style={[styles.outerTickRight, { backgroundColor: meta.color }]} />
        </Animated.View>

        <Animated.View style={[styles.midRing, { borderColor: meta.color }, innerRingStyle]} />

        <View
          style={[
            styles.core,
            {
              borderColor: meta.color,
              shadowColor: meta.color,
              backgroundColor: state === 'off' ? '#09111F' : '#081D2F',
            },
          ]}>
          <MaterialCommunityIcons
            name={
              state === 'speaking'
                ? 'volume-high'
                : state === 'thinking'
                  ? 'atom'
                  : state === 'off'
                    ? 'power-standby'
                    : 'microphone'
            }
            size={36}
            color={meta.color}
          />
          <Text style={[styles.coreLabel, { color: meta.color }]}>{meta.label}</Text>
        </View>
      </Pressable>

      <Text style={styles.hintText}>{meta.hint}</Text>
    </View>
  );
}

const styles = StyleSheet.create({
  wrapper: {
    alignItems: 'center',
    justifyContent: 'center',
    paddingVertical: 10,
  },
  pressArea: {
    width: 184,
    height: 184,
    alignItems: 'center',
    justifyContent: 'center',
  },
  outerGlow: {
    position: 'absolute',
    width: 176,
    height: 176,
    borderRadius: 88,
    borderWidth: 2,
    borderStyle: 'dashed',
    opacity: 0.85,
  },
  outerTickTop: {
    position: 'absolute',
    top: -4,
    left: '50%',
    marginLeft: -2,
    width: 4,
    height: 10,
    borderRadius: 2,
  },
  outerTickBottom: {
    position: 'absolute',
    bottom: -4,
    left: '50%',
    marginLeft: -2,
    width: 4,
    height: 10,
    borderRadius: 2,
  },
  outerTickLeft: {
    position: 'absolute',
    left: -4,
    top: '50%',
    marginTop: -2,
    width: 10,
    height: 4,
    borderRadius: 2,
  },
  outerTickRight: {
    position: 'absolute',
    right: -4,
    top: '50%',
    marginTop: -2,
    width: 10,
    height: 4,
    borderRadius: 2,
  },
  midRing: {
    position: 'absolute',
    width: 146,
    height: 146,
    borderRadius: 73,
    borderWidth: 1.5,
    borderTopColor: 'transparent',
    borderBottomColor: 'transparent',
    opacity: 0.7,
  },
  core: {
    width: 118,
    height: 118,
    borderRadius: 59,
    borderWidth: 2.5,
    alignItems: 'center',
    justifyContent: 'center',
    shadowOffset: { width: 0, height: 0 },
    shadowOpacity: 0.65,
    shadowRadius: 16,
    elevation: 10,
    gap: 4,
  },
  coreLabel: {
    fontSize: 10,
    fontWeight: '800',
    letterSpacing: 1.2,
  },
  hintText: {
    marginTop: 8,
    fontSize: 12,
    color: JarvisTheme.textSecondary,
    textAlign: 'center',
  },
});
