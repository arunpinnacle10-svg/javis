import { MaterialCommunityIcons } from '@expo/vector-icons';
import { useCallback, useEffect, useState } from 'react';
import {
  ActivityIndicator,
  FlatList,
  Linking,
  Pressable,
  ScrollView,
  StyleSheet,
  Text,
  View,
} from 'react-native';
import { SafeAreaView } from 'react-native-safe-area-context';

import { JarvisTheme } from '@/constants/jarvis-theme';
import { useJarvisContext } from '@/context/jarvis-context';
import {
  JarvisCore,
  JarvisNewsArticle,
  NewsCategory,
} from '../../modules/jarvis-core';

const CATEGORIES: { key: NewsCategory; label: string }[] = [
  { key: 'general', label: 'Top' },
  { key: 'tamil', label: 'தமிழ்' },
  { key: 'india', label: 'India' },
  { key: 'tech', label: 'Tech' },
  { key: 'world', label: 'World' },
  { key: 'business', label: 'Business' },
  { key: 'science', label: 'Science' },
];

export default function NewsBriefingScreen() {
  const { config, updateSettings } = useJarvisContext();
  const [category, setCategory] = useState<NewsCategory>(config.newsCategory);
  const [articles, setArticles] = useState<JarvisNewsArticle[]>([]);
  const [loadedCategory, setLoadedCategory] = useState<NewsCategory | null>(null);
  const [isRefreshing, setIsRefreshing] = useState(false);
  const [speakingAll, setSpeakingAll] = useState(false);

  const loading = isRefreshing || loadedCategory !== category;

  useEffect(() => {
    let cancelled = false;
    void JarvisCore.fetchNews(category, 8).then((items) => {
      if (cancelled) return;
      setArticles(items);
      setLoadedCategory(category);
    });
    return () => {
      cancelled = true;
    };
  }, [category]);

  const handleRefresh = useCallback(async () => {
    setIsRefreshing(true);
    try {
      const items = await JarvisCore.fetchNews(category, 8);
      setArticles(items);
      setLoadedCategory(category);
    } finally {
      setIsRefreshing(false);
    }
  }, [category]);

  const handleSelectCategory = async (cat: NewsCategory) => {
    setCategory(cat);
    await updateSettings({ newsCategory: cat });
  };

  const handleReadAll = async () => {
    if (speakingAll) {
      await JarvisCore.stopSpeaking();
      setSpeakingAll(false);
      return;
    }
    if (articles.length === 0) return;
    setSpeakingAll(true);
    const intro =
      category === 'tamil'
        ? 'இதோ இன்றைய முக்கிய தமிழ் செய்திகள். '
        : `Here is your ${category} briefing. `;
    const nextLabel = category === 'tamil' ? ' அடுத்த செய்தி: ' : ' ';
    const script =
      intro +
      articles
        .slice(0, 5)
        .map((a, idx) =>
          category === 'tamil'
            ? `செய்தி ${idx + 1}: ${a.title}. ${a.summary}`
            : `Headline ${idx + 1}: ${a.title}. ${a.summary}`
        )
        .join(nextLabel);
    await JarvisCore.speakText(script);
  };

  const handleSpeakOne = async (article: JarvisNewsArticle) => {
    await JarvisCore.speakText(`${article.title}. ${article.summary}`);
  };

  return (
    <SafeAreaView style={styles.safeArea} edges={['top']}>
      <View style={styles.header}>
        <View>
          <Text style={styles.title}>NEWS BRIEFING</Text>
          <Text style={styles.subtitle}>Free live RSS feeds — no API key needed</Text>
        </View>
        <Pressable
          onPress={() => void handleReadAll()}
          style={({ pressed }) => [styles.readAllBtn, pressed && { opacity: 0.8 }]}>
          <MaterialCommunityIcons
            name={speakingAll ? 'stop-circle-outline' : 'volume-high'}
            size={18}
            color={JarvisTheme.bg}
          />
          <Text style={styles.readAllText}>{speakingAll ? 'Stop' : 'Read All'}</Text>
        </Pressable>
      </View>

      <ScrollView
        horizontal
        showsHorizontalScrollIndicator={false}
        style={styles.catScroll}
        contentContainerStyle={styles.catRow}>
        {CATEGORIES.map((c) => {
          const active = c.key === category;
          return (
            <Pressable
              key={c.key}
              onPress={() => void handleSelectCategory(c.key)}
              style={[styles.catChip, active && styles.catChipActive]}>
              <Text style={[styles.catText, active && styles.catTextActive]}>{c.label}</Text>
            </Pressable>
          );
        })}
      </ScrollView>

      {loading && articles.length === 0 ? (
        <View style={styles.center}>
          <ActivityIndicator size="large" color={JarvisTheme.cyan} />
          <Text style={styles.loadingText}>Fetching live headlines...</Text>
        </View>
      ) : (
        <FlatList
          data={articles}
          keyExtractor={(item, idx) => `${item.url}-${idx}`}
          contentContainerStyle={styles.listContent}
          refreshing={loading}
          onRefresh={() => void handleRefresh()}
          ListEmptyComponent={
            <View style={styles.emptyCard}>
              <Text style={styles.emptyText}>
                No headlines loaded yet. Pull to refresh on your Android device.
              </Text>
            </View>
          }
          renderItem={({ item }) => (
            <View style={styles.card}>
              <View style={styles.cardTop}>
                <Text style={styles.sourceBadge}>{item.source.toUpperCase()}</Text>
                <Pressable onPress={() => void handleSpeakOne(item)} style={styles.speakIconBtn}>
                  <MaterialCommunityIcons name="volume-high" size={18} color={JarvisTheme.cyan} />
                </Pressable>
              </View>
              <Text style={styles.articleTitle}>{item.title}</Text>
              {item.summary.length > 0 && (
                <Text style={styles.articleSummary}>{item.summary}</Text>
              )}
              {item.url.length > 0 && (
                <Pressable onPress={() => void Linking.openURL(item.url)} style={styles.openRow}>
                  <Text style={styles.openLink}>Open full story</Text>
                  <MaterialCommunityIcons name="open-in-new" size={14} color={JarvisTheme.cyan} />
                </Pressable>
              )}
            </View>
          )}
        />
      )}
    </SafeAreaView>
  );
}

const styles = StyleSheet.create({
  safeArea: {
    flex: 1,
    backgroundColor: JarvisTheme.bg,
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
  readAllBtn: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 6,
    backgroundColor: JarvisTheme.cyan,
    paddingHorizontal: 12,
    paddingVertical: 8,
    borderRadius: 18,
  },
  readAllText: {
    color: JarvisTheme.bg,
    fontSize: 12,
    fontWeight: '800',
  },
  catScroll: {
    maxHeight: 50,
  },
  catRow: {
    paddingHorizontal: 16,
    paddingVertical: 8,
    gap: 8,
    alignItems: 'center',
  },
  catChip: {
    backgroundColor: JarvisTheme.bgCard,
    borderColor: JarvisTheme.border,
    borderWidth: 1,
    paddingHorizontal: 14,
    paddingVertical: 6,
    borderRadius: 16,
  },
  catChipActive: {
    backgroundColor: JarvisTheme.cyanSoft,
    borderColor: JarvisTheme.cyan,
  },
  catText: {
    color: JarvisTheme.textSecondary,
    fontSize: 12,
    fontWeight: '700',
  },
  catTextActive: {
    color: JarvisTheme.cyan,
  },
  center: {
    flex: 1,
    alignItems: 'center',
    justifyContent: 'center',
    gap: 10,
  },
  loadingText: {
    color: JarvisTheme.textSecondary,
    fontSize: 13,
  },
  listContent: {
    padding: 16,
    gap: 12,
  },
  card: {
    backgroundColor: JarvisTheme.bgCard,
    borderColor: JarvisTheme.border,
    borderWidth: 1,
    borderRadius: 14,
    padding: 14,
    gap: 8,
  },
  cardTop: {
    flexDirection: 'row',
    justifyContent: 'space-between',
    alignItems: 'center',
  },
  sourceBadge: {
    color: JarvisTheme.amber,
    fontSize: 10,
    fontWeight: '800',
    letterSpacing: 0.8,
  },
  speakIconBtn: {
    padding: 4,
  },
  articleTitle: {
    color: JarvisTheme.textPrimary,
    fontSize: 15,
    fontWeight: '700',
    lineHeight: 21,
  },
  articleSummary: {
    color: JarvisTheme.textSecondary,
    fontSize: 13,
    lineHeight: 18,
  },
  openRow: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 4,
    marginTop: 2,
  },
  openLink: {
    color: JarvisTheme.cyan,
    fontSize: 12,
    fontWeight: '600',
  },
  emptyCard: {
    backgroundColor: JarvisTheme.bgElevated,
    borderColor: JarvisTheme.border,
    borderWidth: 1,
    borderRadius: 12,
    padding: 18,
  },
  emptyText: {
    color: JarvisTheme.textSecondary,
    textAlign: 'center',
    fontSize: 13,
    lineHeight: 19,
  },
});
