package com.agito.anime.recommend;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SplittableRandom;

/**
 * 首页推荐的可解释纯函数内核：内容画像、协同过滤、四因子融合与探索分。
 *
 * <p>本类不依赖 Spring/数据库，在线推荐服务与离线评估程序共用同一套计算，
 * 避免“报告里一套算法、线上另一套算法”。四因子均归一化到 [0,1]，
 * 融合得分为 0~1，接口层再乘 100 输出保留两位小数的推荐分。</p>
 */
public final class RecommendationMath {

    public static final String PROFILE = "profile";
    public static final String CF = "cf";
    public static final String HOT = "hot";
    public static final String RANDOM = "random";
    public static final List<String> FACTORS = List.of(PROFILE, CF, HOT, RANDOM);
    public static final double CF_POSITIVE_RATING = 7.0;

    private RecommendationMath() {}

    /** 后台 rec_config 四因子权重：画像匹配 / 协同过滤 / 热门补偿 / 随机探索。 */
    public record Weights(double profile, double cf, double hot, double random) {
        public double by(String factor) {
            return switch (factor) {
                case PROFILE -> profile;
                case CF -> cf;
                case HOT -> hot;
                case RANDOM -> random;
                default -> 0.0;
            };
        }
    }

    /**
     * 融合结果。total 未四舍五入（便于稳定排序），factors 为原始因子分，
     * weights 为仅对当前可用因子归一化后的有效权重（其和为 1）。
     */
    public record WeightedScore(double total, Map<String, Double> factors, Map<String, Double> weights) {}

    /**
     * 仅对“本次可用且配置权重>0”的因子归一化；如果可用权重之和为 0，
     * 退化为热门补偿 100%，保证首页不因权重极端配置而全为 0 分。
     */
    public static Map<String, Double> effectiveWeights(Weights weights, Set<String> activeFactors) {
        LinkedHashMap<String, Double> result = new LinkedHashMap<>();
        double sum = 0.0;
        for (String factor : FACTORS) {
            double w = weights == null ? 0.0 : sanitizeWeight(weights.by(factor));
            if (activeFactors.contains(factor) && w > 0.0) {
                result.put(factor, w);
                sum += w;
            }
        }
        if (sum <= 0.0) {
            LinkedHashMap<String, Double> fallback = new LinkedHashMap<>();
            fallback.put(HOT, 1.0);
            return Collections.unmodifiableMap(fallback);
        }
        for (Map.Entry<String, Double> e : result.entrySet()) {
            e.setValue(e.getValue() / sum);
        }
        return Collections.unmodifiableMap(result);
    }

    /**
     * 融合四因子。profile/cf/hot 由调用方按同一口径归一化后传入；
     * 随机探索分由 (用户, 番剧, 探索种子) 确定性生成，换一批时更换种子。
     * 非可用因子（游客无画像/冷启动未启用协同过滤）不参与分母，避免“被动降权”。
     */
    public static WeightedScore blend(long userId, long animeId, double profile, double cf, double hot,
                                      Weights weights, Set<String> activeFactors, long explorationSeed) {
        double p = activeFactors.contains(PROFILE) ? clamp01(profile) : 0.0;
        double c = activeFactors.contains(CF) ? clamp01(cf) : 0.0;
        double h = activeFactors.contains(HOT) ? clamp01(hot) : 0.0;
        double r = activeFactors.contains(RANDOM) ? exploration(userId, animeId, explorationSeed) : 0.0;

        LinkedHashMap<String, Double> factors = new LinkedHashMap<>();
        factors.put(PROFILE, p);
        factors.put(CF, c);
        factors.put(HOT, h);
        factors.put(RANDOM, r);

        Map<String, Double> effective = effectiveWeights(weights, activeFactors);
        double total = 0.0;
        for (Map.Entry<String, Double> e : effective.entrySet()) {
            total += e.getValue() * factors.getOrDefault(e.getKey(), 0.0);
        }
        return new WeightedScore(total, Collections.unmodifiableMap(factors), effective);
    }

    /** 确定性探索分：同一轮同一用户同一番剧恒定，换一批更换 seed 后得到新的探索向量。 */
    public static double exploration(long userId, long animeId, long seed) {
        long mixed = seed ^ (userId * 0x9E3779B97F4A7C15L) ^ (animeId * 0xC2B2AE3D27D4EB4FL);
        return new SplittableRandom(mixed).nextDouble();
    }

    public static double pearson(Map<Long, Double> a, Map<Long, Double> b) {
        Set<Long> common = new HashSet<>(a.keySet());
        common.retainAll(b.keySet());
        if (common.size() < 2) return 0.0;
        double ma = common.stream().mapToDouble(a::get).average().orElse(0);
        double mb = common.stream().mapToDouble(b::get).average().orElse(0);
        double num = 0, da = 0, db = 0;
        for (Long k : common) {
            double x = a.get(k) - ma, y = b.get(k) - mb;
            num += x * y;
            da += x * x;
            db += y * y;
        }
        if (da == 0.0 || db == 0.0) return 0.0;
        return num / Math.sqrt(da * db);
    }

    /**
     * 协同过滤：基于共同评分计算皮尔逊相似度，取正相似 Top-K 用户；
     * 只汇总其 7 分以上的未看番剧，预测分 = Σ(sim×rating)/Σsim/10 ∈ [0,1]。
     * 已评过分的番剧不进入结果；共同评分不足 2 项的用户不参与。
     */
    public static Map<Long, Double> collaborativeScores(long userId,
                                                         Map<Long, Double> targetRatings,
                                                         Map<Long, Map<Long, Double>> otherUserRatings,
                                                         int topK) {
        if (targetRatings == null || targetRatings.isEmpty() || otherUserRatings == null || otherUserRatings.isEmpty()) {
            return Collections.emptyMap();
        }
        List<Map.Entry<Long, Double>> neighbors = new ArrayList<>();
        for (Map.Entry<Long, Map<Long, Double>> e : otherUserRatings.entrySet()) {
            double sim = pearson(targetRatings, e.getValue());
            if (sim > 0.0) neighbors.add(Map.entry(e.getKey(), sim));
        }
        neighbors.sort(Comparator.<Map.Entry<Long, Double>>comparingDouble(Map.Entry::getValue).reversed()
                .thenComparingLong(Map.Entry::getKey));
        Map<Long, Double> numerator = new HashMap<>();
        Map<Long, Double> denominator = new HashMap<>();
        for (Map.Entry<Long, Double> neighbor : neighbors.stream().limit(Math.max(1, topK)).toList()) {
            Map<Long, Double> theirs = otherUserRatings.get(neighbor.getKey());
            for (Map.Entry<Long, Double> rating : theirs.entrySet()) {
                if (targetRatings.containsKey(rating.getKey()) || rating.getValue() < CF_POSITIVE_RATING) continue;
                numerator.merge(rating.getKey(), neighbor.getValue() * rating.getValue(), Double::sum);
                denominator.merge(rating.getKey(), neighbor.getValue(), Double::sum);
            }
        }
        Map<Long, Double> result = new LinkedHashMap<>();
        numerator.entrySet().stream()
                .sorted(Comparator.<Map.Entry<Long, Double>>comparingDouble(e -> e.getValue() / denominator.get(e.getKey())).reversed()
                        .thenComparingLong(Map.Entry::getKey))
                .forEach(e -> result.put(e.getKey(), clamp01(e.getValue() / denominator.get(e.getKey()) / 10.0)));
        return result;
    }

    /**
     * 标签画像：注册兴趣各记 1；历史高分（≥7）按 (score-6)/4×0.8 叠加标签偏好；
     * 收藏/追番/补完等额外行为由调用方传入标签信号权重。
     */
    public static Map<String, Double> buildTagAffinity(Collection<String> interestTags,
                                                       Map<Long, Double> ratings,
                                                       Map<Long, Double> extraTagSignals,
                                                       Map<Long, Set<String>> tagsByAnime) {
        Map<String, Double> affinity = new LinkedHashMap<>();
        if (interestTags != null) {
            for (String tag : interestTags) if (tag != null && !tag.isBlank()) affinity.merge(tag, 1.0, Double::sum);
        }
        if (ratings != null) {
            for (Map.Entry<Long, Double> r : ratings.entrySet()) {
                if (r.getValue() == null || r.getValue() < CF_POSITIVE_RATING) continue;
                double w = Math.min(1.0, Math.max(0.0, (r.getValue() - 6.0) / 4.0)) * 0.8;
                addTags(affinity, tagsByAnime.get(r.getKey()), w);
            }
        }
        if (extraTagSignals != null) {
            for (Map.Entry<Long, Double> s : extraTagSignals.entrySet()) {
                if (s.getValue() != null && s.getValue() > 0) addTags(affinity, tagsByAnime.get(s.getKey()), s.getValue());
            }
        }
        affinity.entrySet().removeIf(e -> e.getValue() == null || e.getValue() <= 0);
        return affinity;
    }

    /** 内容过滤：候选番剧命中画像标签的平均权重 / 最高标签权重，输出 [0,1]。 */
    public static Map<Long, Double> contentScores(Map<String, Double> tagAffinity,
                                                   Map<Long, Set<String>> tagsByAnime) {
        if (tagAffinity == null || tagAffinity.isEmpty() || tagsByAnime == null || tagsByAnime.isEmpty()) {
            return Collections.emptyMap();
        }
        double max = tagAffinity.values().stream().filter(Objects::nonNull).mapToDouble(Double::doubleValue).max().orElse(0);
        if (max <= 0) return Collections.emptyMap();
        Map<Long, Double> result = new LinkedHashMap<>();
        for (Map.Entry<Long, Set<String>> e : tagsByAnime.entrySet()) {
            Set<String> tags = e.getValue();
            if (tags == null || tags.isEmpty()) continue;
            double sum = 0.0;
            for (String tag : tags) sum += tagAffinity.getOrDefault(tag, 0.0);
            double score = clamp01((sum / tags.size()) / max);
            if (score > 0) result.put(e.getKey(), score);
        }
        return result;
    }

    public static Map<Long, Set<String>> deepCopyTags(Map<Long, ? extends Collection<String>> tagsByAnime) {
        Map<Long, Set<String>> result = new LinkedHashMap<>();
        for (Map.Entry<Long, ? extends Collection<String>> e : tagsByAnime.entrySet()) {
            result.put(e.getKey(), Collections.unmodifiableSet(new LinkedHashSet<>(e.getValue())));
        }
        return Collections.unmodifiableMap(result);
    }

    private static void addTags(Map<String, Double> affinity, Set<String> tags, double weight) {
        if (tags == null) return;
        for (String tag : tags) affinity.merge(tag, weight, Double::sum);
    }

    private static double sanitizeWeight(double w) {
        if (Double.isNaN(w) || Double.isInfinite(w) || w < 0.0) return 0.0;
        return Math.min(1.0, w);
    }

    public static double clamp01(double v) {
        if (Double.isNaN(v) || v < 0.0) return 0.0;
        return Math.min(1.0, v);
    }
}
