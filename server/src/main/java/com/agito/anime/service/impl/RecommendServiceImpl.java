package com.agito.anime.service.impl;

import com.agito.anime.dto.HomeRecommendVO;
import com.agito.anime.entity.Anime;
import com.agito.anime.entity.AnimeTag;
import com.agito.anime.entity.RecConfig;
import com.agito.anime.mapper.AnimeMapper;
import com.agito.anime.mapper.AnimeTagMapper;
import com.agito.anime.mapper.RecConfigMapper;
import com.agito.anime.mapper.UserMapper;
import com.agito.anime.recommend.RecommendationMath;
import com.agito.anime.recommend.RecommendationMath.WeightedScore;
import com.agito.anime.recommend.RecommendationMath.Weights;
import com.agito.anime.service.RecommendService;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.github.benmanes.caffeine.cache.Cache;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;

/**
 * 推荐服务（需求 3.4.1/3.4.3、详细设计第五章）。
 *
 * <p>四因子真实参与排序：画像匹配、协同过滤、热门补偿、随机探索。
 * 游客只有热门+探索；行为不足阈值的冷启动用户走“兴趣画像+热门补偿+探索”，
 * 协同因子不可用时不进入分母；行为充足且有正相似邻居的用户启用协同过滤，
 * 按后台配置的四因子权重归一化融合，并返回逐卡片因子分与推荐分用于解释。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RecommendServiceImpl implements RecommendService {

    private static final int CF_NEIGHBORS = 5;

    private final AnimeMapper animeMapper;
    private final AnimeTagMapper animeTagMapper;
    private final RecConfigMapper recConfigMapper;
    private final UserMapper userMapper;
    private final JdbcTemplate jdbcTemplate;
    private final Cache<String, Object> recCache;
    /** 换一批/缓存重建时换探索种子，使 w_random 具有可见、可复现的探索效果。 */
    private final AtomicLong explorationSequence = new AtomicLong(System.currentTimeMillis());

    @Override
    public HomeRecommendVO homeRecommend(Long uid) {
        RecConfig cfg = loadConfig();
        String cacheKey = cacheKey(uid);
        HomeRecommendVO cached = (HomeRecommendVO) recCache.getIfPresent(cacheKey);
        if (cached != null) {
            return cached;   // 缓存命中：1.5 秒内响应（4.3.3 节时间特性）
        }
        HomeRecommendVO vo = compute(uid, cfg, explorationSequence.incrementAndGet(), Set.of(), Set.of());
        recCache.put(cacheKey, vo);
        return vo;
    }

    @Override
    public HomeRecommendVO refreshBatch(Long uid, String column) {
        // 先取旧一轮展示列表，换种子重算时目标栏目排除旧展示项，避免“换一批”仍有重复。
        String cacheKey = cacheKey(uid);
        HomeRecommendVO previous = (HomeRecommendVO) recCache.getIfPresent(cacheKey);
        Set<Long> excludeToday = Set.of();
        Set<Long> excludeGuess = Set.of();
        if (previous != null) {
            if ("guess".equals(column)) excludeGuess = idsOf(previous.getGuess());
            else excludeToday = idsOf(previous.getToday());
        }
        recCache.invalidate(cacheKey);
        RecConfig cfg = loadConfig();
        HomeRecommendVO vo = compute(uid, cfg, explorationSequence.incrementAndGet(), excludeToday, excludeGuess);
        recCache.put(cacheKey, vo);
        return vo;
    }

    /**
     * 计算一轮三栏目。excludeToday/excludeGuess 仅用于“换一批”排除旧展示；
     * 普通计算两者均空。四因子打分、排序顺序与离线评估共用 RecommendationMath。
     */
    private HomeRecommendVO compute(Long uid, RecConfig cfg, long explorationSeed,
                                     Set<Long> excludeToday, Set<Long> excludeGuess) {
        int size = Math.max(1, cfg.getHomeSize() == null ? 10 : cfg.getHomeSize());
        List<Anime> all = animeMapper.selectList(
                new LambdaQueryWrapper<Anime>().eq(Anime::getState, 1).orderByAsc(Anime::getId));
        Map<Long, Set<String>> tagsByAnime = loadTags();
        Set<Long> seen = uid == null ? Set.of() : loadSeen(uid);
        List<Anime> candidates = all.stream().filter(a -> !seen.contains(a.getId())).collect(Collectors.toList());

        List<String> interests = uid == null ? List.of() : loadInterests(uid);
        Map<Long, Double> myRatings = uid == null ? Map.of() : loadRatings(uid);
        Map<Long, Double> extraSignals = uid == null ? Map.of() : loadExtraTagSignals(uid);
        Map<String, Double> tagAffinity = RecommendationMath.buildTagAffinity(interests, myRatings, extraSignals, tagsByAnime);
        Map<Long, Double> profileScores = RecommendationMath.contentScores(tagAffinity, tagsByAnime);

        boolean guest = uid == null;
        boolean cold = true;
        boolean cfAvailable = false;
        Map<Long, Double> cfScores = Map.of();
        if (!guest) {
            var user = userMapper.selectById(uid);
            int behavior = user == null || user.getBehaviorCount() == null ? 0 : user.getBehaviorCount();
            int threshold = cfg.getColdThreshold() == null ? 20 : cfg.getColdThreshold();
            cold = behavior < threshold;
            if (!cold) {
                cfScores = RecommendationMath.collaborativeScores(
                        uid, myRatings, loadOtherRatings(uid), CF_NEIGHBORS);
                cfAvailable = !cfScores.isEmpty();
            }
        }

        LinkedHashSet<String> active = new LinkedHashSet<>();
        active.add(RecommendationMath.HOT);
        active.add(RecommendationMath.RANDOM);
        if (!guest && !profileScores.isEmpty()) active.add(RecommendationMath.PROFILE);
        if (!guest && !cold && cfAvailable) active.add(RecommendationMath.CF);

        String mode;
        String modeLabel;
        if (guest) {
            mode = "GUEST";
            modeLabel = "游客热门";
        } else if (cold) {
            mode = "COLD_START";
            modeLabel = "冷启动：兴趣画像 + 热门补偿";
        } else if (cfAvailable) {
            mode = "HYBRID";
            modeLabel = "融合推荐：画像 + 协同 + 热门 + 探索";
        } else {
            mode = "CONTENT_FALLBACK";
            modeLabel = "内容回退：暂无足够共同评分邻居";
        }

        Weights weights = new Weights(
                d(cfg.getWProfile(), 0.40), d(cfg.getWCf(), 0.30),
                d(cfg.getWHot(), 0.20), d(cfg.getWRandom(), 0.10));
        long scoringUid = uid == null ? 0L : uid;
        List<ScoredAnime> ranked = new ArrayList<>();
        for (Anime a : candidates) {
            double profile = profileScores.getOrDefault(a.getId(), 0.0);
            double cf = cfScores.getOrDefault(a.getId(), 0.0);
            double hot = RecommendationMath.clamp01(
                    a.getHeatScore() == null ? 0.0 : a.getHeatScore().doubleValue() / 1000.0);
            WeightedScore score = RecommendationMath.blend(scoringUid, a.getId(), profile, cf, hot,
                    weights, active, explorationSeed);
            ranked.add(new ScoredAnime(a, score));
        }
        ranked.sort((left, right) -> {
            int c = Double.compare(right.score().total(), left.score().total());
            if (c != 0) return c;
            double lh = left.anime().getHeatScore() == null ? 0.0 : left.anime().getHeatScore().doubleValue();
            double rh = right.anime().getHeatScore() == null ? 0.0 : right.anime().getHeatScore().doubleValue();
            c = Double.compare(rh, lh);
            if (c != 0) return c;
            return Long.compare(left.anime().getId(), right.anime().getId());
        });

        // 今日推荐：综合得分 TopN（换一批时排除旧今日项）。
        LinkedHashSet<Long> todayIds = new LinkedHashSet<>();
        List<ScoredAnime> todayRanked = select(ranked, size, todayIds, excludeToday);
        // 猜你喜欢：排除今日已展示 + 本人已交互项；不足时再向下顺延，绝不在足够候选时与今日重复。
        LinkedHashSet<Long> guessIds = new LinkedHashSet<>();
        List<ScoredAnime> guessRanked = new ArrayList<>();
        for (ScoredAnime s : ranked) {
            if (guessRanked.size() >= size) break;
            long id = s.anime().getId();
            if (!todayIds.contains(id) && !excludeGuess.contains(id) && guessIds.add(id)) guessRanked.add(s);
        }
        if (guessRanked.size() < size) {
            for (ScoredAnime s : ranked) {
                if (guessRanked.size() >= size) break;
                long id = s.anime().getId();
                if (!todayIds.contains(id) && guessIds.add(id)) guessRanked.add(s);
            }
        }
        if (guessRanked.size() < size) {
            for (ScoredAnime s : ranked) {
                if (guessRanked.size() >= size) break;
                if (guessIds.add(s.anime().getId())) guessRanked.add(s);
            }
        }

        List<Long> cardIds = new ArrayList<>();
        todayRanked.forEach(s -> cardIds.add(s.anime().getId()));
        guessRanked.forEach(s -> cardIds.add(s.anime().getId()));
        Map<Long, String> primaryTags = primaryTags(cardIds);
        Map<String, Double> effective = RecommendationMath.effectiveWeights(weights, active);

        HomeRecommendVO vo = new HomeRecommendVO();
        vo.setToday(todayRanked.stream().map(s -> toCard(s, primaryTags.get(s.anime().getId()))).collect(Collectors.toList()));
        vo.setGuess(guessRanked.stream().map(s -> toCard(s, primaryTags.get(s.anime().getId()))).collect(Collectors.toList()));
        vo.setColdStart(guest || cold);
        vo.setMode(mode);
        vo.setModeLabel(modeLabel);
        vo.setWeights(toWeightMap(effective, 4));
        vo.setConfiguredWeights(toWeightMap(Map.of(
                RecommendationMath.PROFILE, weights.profile(), RecommendationMath.CF, weights.cf(),
                RecommendationMath.HOT, weights.hot(), RecommendationMath.RANDOM, weights.random()), 2));
        vo.setColdThreshold(cfg.getColdThreshold());
        vo.setExplanation(buildExplanation(mode, weights, effective, cfg.getColdThreshold(), cfAvailable));

        // 新番速递：连载中/待上线，按热度排序（与个性化四因子排序相互独立）。
        List<Anime> newAnime = animeMapper.selectList(
                new LambdaQueryWrapper<Anime>()
                        .eq(Anime::getState, 1)
                        .in(Anime::getAirStatus, 1, 3)
                        .orderByDesc(Anime::getHeatScore)
                        .last("LIMIT " + size));
        vo.setNewAnime(newAnime.stream().map(this::toNewCard).collect(Collectors.toList()));
        return vo;
    }

    /** 从排序结果取最多 limit 个未选中项：先遵守 exclude，再（仅不足时）忽略 exclude 补齐。 */
    private List<ScoredAnime> select(List<ScoredAnime> ranked, int limit, Set<Long> chosen, Set<Long> exclude) {
        List<ScoredAnime> result = new ArrayList<>();
        for (ScoredAnime s : ranked) {
            if (result.size() >= limit) break;
            long id = s.anime().getId();
            if (!exclude.contains(id) && chosen.add(id)) result.add(s);
        }
        if (result.size() < limit) {
            for (ScoredAnime s : ranked) {
                if (result.size() >= limit) break;
                if (chosen.add(s.anime().getId())) result.add(s);
            }
        }
        return result;
    }

    @Override
    public void recalculate() {
        RecConfig cfg = loadConfig();
        List<Anime> all = animeMapper.selectList(
                new LambdaQueryWrapper<Anime>().eq(Anime::getState, 1));
        Long maxPlay = all.stream().map(Anime::getPlayCount).filter(Objects::nonNull).max(Long::compareTo).orElse(1L);
        int maxFollow = all.stream().map(Anime::getFollowCount).filter(Objects::nonNull).max(Integer::compareTo).orElse(1);
        int maxRate = all.stream().map(Anime::getRatingCount).filter(Objects::nonNull).max(Integer::compareTo).orElse(1);
        int maxSocial = all.stream().map(Anime::getSocialDiscussion).filter(Objects::nonNull).max(Integer::compareTo).orElse(1);
        for (Anime a : all) {
            double play = a.getPlayCount() == null ? 0 : (double) a.getPlayCount() / maxPlay;
            double follow = a.getFollowCount() == null ? 0 : (double) a.getFollowCount() / maxFollow;
            double rate = a.getRatingCount() == null ? 0 : (double) a.getRatingCount() / maxRate;
            double social = a.getSocialDiscussion() == null ? 0 : (double) a.getSocialDiscussion() / maxSocial;
            // 热度分公式为需求固定权重 0.35/0.30/0.20/0.15，与 rec_config 四因子推荐权重用途不同。
            double heat = play * 0.35 + follow * 0.30 + rate * 0.20 + social * 0.15;
            Anime upd = new Anime();
            upd.setId(a.getId());
            upd.setHeatScore(BigDecimal.valueOf(heat * 1000).setScale(2, RoundingMode.HALF_UP));
            animeMapper.updateById(upd);
        }
        cfg.setLastRecalc(java.time.LocalDateTime.now());
        recConfigMapper.updateById(cfg);
        recCache.invalidateAll();
        log.info("推荐全量重算完成：{} 条；热度分采用固定权重 0.35/0.30/0.20/0.15；已清空推荐缓存", all.size());
    }

    @Override
    public void evictUser(Long uid) {
        recCache.invalidate(cacheKey(uid));
    }

    // ---------------- 数据装配 ----------------

    private String cacheKey(Long uid) {
        return "home:" + (uid == null ? "guest" : uid);
    }

    private Set<Long> idsOf(List<HomeRecommendVO.Card> cards) {
        if (cards == null || cards.isEmpty()) return Set.of();
        return cards.stream().map(HomeRecommendVO.Card::getId).collect(Collectors.toUnmodifiableSet());
    }

    /** 已交互集合：评分、收藏、追番、补番清单中的番剧不再作为新内容推荐。 */
    private Set<Long> loadSeen(long uid) {
        List<Long> ids = jdbcTemplate.queryForList(
                "SELECT anime_id FROM `rating` WHERE user_id = ? " +
                "UNION SELECT anime_id FROM favorite WHERE user_id = ? " +
                "UNION SELECT anime_id FROM follow WHERE user_id = ? " +
                "UNION SELECT anime_id FROM catchup WHERE user_id = ?",
                Long.class, uid, uid, uid, uid);
        return new LinkedHashSet<>(ids);
    }

    private List<String> loadInterests(long uid) {
        return jdbcTemplate.queryForList(
                "SELECT t.tag_name FROM user_interest ui JOIN interest_tag t ON ui.tag_id = t.id WHERE ui.user_id = ?",
                String.class, uid);
    }

    private Map<Long, Double> loadRatings(long uid) {
        Map<Long, Double> map = new HashMap<>();
        jdbcTemplate.query("SELECT anime_id, score FROM `rating` WHERE user_id = ?", rs -> {
            map.put(rs.getLong(1), rs.getDouble(2));
        }, uid);
        return map;
    }

    private Map<Long, Map<Long, Double>> loadOtherRatings(long uid) {
        Map<Long, Map<Long, Double>> byUser = new HashMap<>();
        jdbcTemplate.query("SELECT user_id, anime_id, score FROM `rating` WHERE user_id <> ?", rs -> {
            byUser.computeIfAbsent(rs.getLong(1), k -> new HashMap<>()).put(rs.getLong(2), rs.getDouble(3));
        }, uid);
        return byUser;
    }

    private Map<Long, Double> loadExtraTagSignals(long uid) {
        Map<Long, Double> signals = new HashMap<>();
        jdbcTemplate.query("SELECT anime_id FROM favorite WHERE user_id = ?", rs -> {
            signals.merge(rs.getLong(1), 0.40, Double::sum);
        }, uid);
        jdbcTemplate.query("SELECT anime_id, follow_status FROM follow WHERE user_id = ?", rs -> {
            signals.merge(rs.getLong(1), rs.getInt(2) == 2 ? 0.45 : 0.30, Double::sum);
        }, uid);
        jdbcTemplate.query("SELECT anime_id FROM catchup WHERE user_id = ? AND catchup_status = 2", rs -> {
            signals.merge(rs.getLong(1), 0.50, Double::sum);
        }, uid);
        return signals;
    }

    private Map<Long, Set<String>> loadTags() {
        Map<Long, Set<String>> tags = new LinkedHashMap<>();
        for (AnimeTag t : animeTagMapper.selectList(
                new LambdaQueryWrapper<AnimeTag>().orderByAsc(AnimeTag::getId))) {
            if (t.getAnimeId() == null || t.getTag() == null || t.getTag().isBlank()) continue;
            tags.computeIfAbsent(t.getAnimeId(), k -> new LinkedHashSet<>()).add(t.getTag());
        }
        return RecommendationMath.deepCopyTags(tags);
    }

    private Map<Long, String> primaryTags(List<Long> ids) {
        Map<Long, String> result = new HashMap<>();
        Set<Long> unique = new LinkedHashSet<>(ids);
        if (unique.isEmpty()) return result;
        List<AnimeTag> tags = animeTagMapper.selectList(
                new LambdaQueryWrapper<AnimeTag>().in(AnimeTag::getAnimeId, unique).orderByAsc(AnimeTag::getId));
        for (AnimeTag t : tags) result.putIfAbsent(t.getAnimeId(), t.getTag());
        return result;
    }

    private RecConfig loadConfig() {
        RecConfig cfg = recConfigMapper.selectById(1L);
        if (cfg == null) {
            cfg = new RecConfig();
            cfg.setId(1L);
            cfg.setWProfile(new BigDecimal("0.40"));
            cfg.setWCf(new BigDecimal("0.30"));
            cfg.setWHot(new BigDecimal("0.20"));
            cfg.setWRandom(new BigDecimal("0.10"));
            cfg.setHomeSize(10);
            cfg.setCacheMinutes(30);
            cfg.setColdThreshold(20);
            recConfigMapper.insert(cfg);
        }
        return cfg;
    }

    // ---------------- DTO / 可解释输出 ----------------

    private HomeRecommendVO.Card toCard(ScoredAnime scored, String tag) {
        Anime a = scored.anime();
        HomeRecommendVO.Card c = new HomeRecommendVO.Card();
        c.setId(a.getId());
        c.setTitle(a.getTitle());
        c.setTag(tag);
        c.setScore(a.getTotalScore());
        c.setAirStatus(a.getAirStatus());
        c.setCoverUrl(a.getCoverUrl());
        c.setRecommendScore(BigDecimal.valueOf(scored.score().total() * 100.0).setScale(2, RoundingMode.HALF_UP));
        LinkedHashMap<String, BigDecimal> factors = new LinkedHashMap<>();
        for (String factor : RecommendationMath.FACTORS) {
            factors.put(factor, BigDecimal.valueOf(scored.score().factors().getOrDefault(factor, 0.0))
                    .setScale(4, RoundingMode.HALF_UP));
        }
        c.setFactors(factors);
        c.setReason(describe(scored.score()));
        return c;
    }

    private String describe(WeightedScore score) {
        List<String> parts = new ArrayList<>();
        for (String factor : RecommendationMath.FACTORS) {
            double w = score.weights().getOrDefault(factor, 0.0);
            if (w <= 0) continue;
            parts.add(label(factor) + " " + String.format(Locale.ROOT, "%.2f", score.factors().getOrDefault(factor, 0.0)));
        }
        return String.join(" · ", parts);
    }

    private String label(String factor) {
        return switch (factor) {
            case RecommendationMath.PROFILE -> "画像";
            case RecommendationMath.CF -> "协同";
            case RecommendationMath.HOT -> "热门";
            case RecommendationMath.RANDOM -> "探索";
            default -> factor;
        };
    }

    private String buildExplanation(String mode, Weights configured, Map<String, Double> effective,
                                    Integer threshold, boolean cfAvailable) {
        String weightText = effective.entrySet().stream()
                .filter(e -> e.getValue() > 0)
                .map(e -> label(e.getKey()) + String.format(Locale.ROOT, " %.1f%%", e.getValue() * 100))
                .collect(Collectors.joining(" · "));
        return switch (mode) {
            case "GUEST" -> "游客模式：按「" + weightText + "」排序；登录后启用兴趣画像，行为充足后融合协同过滤。";
            case "COLD_START" -> "冷启动：当前行为数低于阈值 " + threshold
                    + "，协同过滤暂不参与，按「" + weightText + "」排序（不可用因子不计入分母）。";
            case "HYBRID" -> "融合推荐：行为数已达阈值 " + threshold
                    + " 且存在正相似邻居，按「" + weightText + "」对画像、协同、热门、探索四因子加权排序。";
            default -> "行为数已达阈值 " + threshold
                    + "，但暂无共同评分≥2 的正相似邻居，协同因子暂不可用；按「" + weightText + "」排序。";
        };
    }

    private Map<String, BigDecimal> toWeightMap(Map<String, Double> source, int scale) {
        LinkedHashMap<String, BigDecimal> result = new LinkedHashMap<>();
        for (String factor : RecommendationMath.FACTORS) {
            double v = source == null ? 0.0 : source.getOrDefault(factor, 0.0);
            result.put(factor, BigDecimal.valueOf(v).setScale(scale, RoundingMode.HALF_UP));
        }
        return result;
    }

    private HomeRecommendVO.NewCard toNewCard(Anime a) {
        HomeRecommendVO.NewCard c = new HomeRecommendVO.NewCard();
        c.setId(a.getId());
        c.setTitle(a.getTitle());
        c.setWeekday(a.getWeekday());
        c.setEpisodeCount(a.getEpisodeCount());
        c.setStudio(a.getStudio());
        c.setCoverUrl(a.getCoverUrl());
        return c;
    }

    private double d(BigDecimal v, double fallback) {
        return v == null ? fallback : v.doubleValue();
    }

    private record ScoredAnime(Anime anime, WeightedScore score) {}
}
