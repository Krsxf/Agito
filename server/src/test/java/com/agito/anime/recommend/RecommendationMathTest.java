package com.agito.anime.recommend;

import com.agito.anime.recommend.RecommendationMath.WeightedScore;
import com.agito.anime.recommend.RecommendationMath.Weights;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class RecommendationMathTest {

    @Test
    void fourFactorWeightsActuallyChangeTheRanking() {
        Weights profileHeavy = new Weights(0.80, 0.20, 0.0, 0.0);
        Weights cfHeavy = new Weights(0.20, 0.80, 0.0, 0.0);
        Set<String> active = Set.of(RecommendationMath.PROFILE, RecommendationMath.CF,
                RecommendationMath.HOT, RecommendationMath.RANDOM);

        WeightedScore profileStrong = RecommendationMath.blend(1L, 10L, 0.90, 0.20, 0.50,
                profileHeavy, active, 7L);
        WeightedScore cfStrong = RecommendationMath.blend(1L, 20L, 0.20, 0.90, 0.50,
                profileHeavy, active, 7L);
        assertTrue(profileStrong.total() > cfStrong.total(), "画像权重 80% 时画像强的候选应排前");

        WeightedScore profileStrongCfHeavy = RecommendationMath.blend(1L, 10L, 0.90, 0.20, 0.50,
                cfHeavy, active, 7L);
        WeightedScore cfStrongCfHeavy = RecommendationMath.blend(1L, 20L, 0.20, 0.90, 0.50,
                cfHeavy, active, 7L);
        assertTrue(cfStrongCfHeavy.total() > profileStrongCfHeavy.total(), "协同权重 80% 时协同强的候选应排前");
    }

    @Test
    void unavailableCfFactorIsExcludedFromDenominator() {
        Weights weights = new Weights(0.40, 0.30, 0.20, 0.10);
        Set<String> coldActive = Set.of(RecommendationMath.PROFILE, RecommendationMath.HOT, RecommendationMath.RANDOM);
        Map<String, Double> effective = RecommendationMath.effectiveWeights(weights, coldActive);

        assertFalse(effective.containsKey(RecommendationMath.CF), "冷启动不可用协同因子不应进入分母");
        assertEquals(1.0, effective.values().stream().mapToDouble(Double::doubleValue).sum(), 1e-9);
        assertEquals(4.0 / 7.0, effective.get(RecommendationMath.PROFILE), 1e-9);
        assertEquals(2.0 / 7.0, effective.get(RecommendationMath.HOT), 1e-9);
        assertEquals(1.0 / 7.0, effective.get(RecommendationMath.RANDOM), 1e-9);

        WeightedScore score = RecommendationMath.blend(9L, 3L, 0.70, 0.99, 0.80,
                weights, coldActive, 11L);
        assertEquals(0.0, score.factors().get(RecommendationMath.CF), "协同原始分即便传入也必须置 0");
        double expected = 0.70 * 4.0 / 7.0 + 0.80 * 2.0 / 7.0
                + RecommendationMath.exploration(9L, 3L, 11L) * 1.0 / 7.0;
        assertEquals(expected, score.total(), 1e-9);
    }

    @Test
    void zeroActiveWeightFallsBackToPopularityInsteadOfAllZeroScores() {
        Map<String, Double> effective = RecommendationMath.effectiveWeights(
                new Weights(0.0, 1.0, 0.0, 0.0), Set.of(RecommendationMath.PROFILE, RecommendationMath.HOT));
        assertEquals(1.0, effective.get(RecommendationMath.HOT));
        assertEquals(1, effective.size());
        assertEquals(0.87, RecommendationMath.blend(1L, 2L, 0.2, 0.9, 0.87,
                new Weights(0.0, 1.0, 0.0, 0.0), Set.of(RecommendationMath.PROFILE, RecommendationMath.HOT), 0L).total(), 1e-9);
    }

    @Test
    void pearsonAndCollaborativeScoringUseOnlyPositiveNeighborsAndHighRatings() {
        Map<Long, Double> target = Map.of(1L, 9.0, 2L, 8.0, 3L, 2.0);
        Map<Long, Double> similar = Map.of(1L, 10.0, 2L, 9.0, 3L, 3.0, 4L, 9.0, 5L, 6.0);
        Map<Long, Double> opposite = Map.of(1L, 1.0, 2L, 2.0, 3L, 9.0, 4L, 10.0);
        assertEquals(1.0, RecommendationMath.pearson(target, similar), 1e-9);
        assertTrue(RecommendationMath.pearson(target, opposite) < 0);

        Map<Long, Map<Long, Double>> others = new LinkedHashMap<>();
        others.put(101L, similar);
        others.put(102L, opposite);
        Map<Long, Double> scores = RecommendationMath.collaborativeScores(1L, target, others, 5);
        assertEquals(0.9, scores.get(4L), 1e-9, "正向邻居评 9 分 → 协同分 0.90");
        assertFalse(scores.containsKey(5L), "低于 7 分的邻居评分不作为高分候选");
        assertFalse(scores.containsKey(1L), "本人已评分的番剧不得成为协同候选");
        assertNull(scores.get(4L + 1000L));
    }

    @Test
    void contentProfileMatchesInterestTagsAndNormalizesToUnitRange() {
        Set<String> sciFiMystery = new LinkedHashSet<>(List.of("科幻", "悬疑"));
        Set<String> scienceFantasy = new LinkedHashSet<>(List.of("科幻", "奇幻"));
        Set<String> shounenFantasy = new LinkedHashSet<>(List.of("热血", "奇幻"));
        Map<Long, Set<String>> tags = new LinkedHashMap<>();
        tags.put(1L, sciFiMystery);
        tags.put(2L, scienceFantasy);
        tags.put(3L, shounenFantasy);

        Map<String, Double> affinity = RecommendationMath.buildTagAffinity(List.of("科幻", "悬疑"), Map.of(), Map.of(), tags);
        Map<Long, Double> scores = RecommendationMath.contentScores(affinity, tags);
        assertEquals(1.0, scores.get(1L), 1e-9);
        assertEquals(0.5, scores.get(2L), 1e-9);
        assertFalse(scores.containsKey(3L));
    }

    @Test
    void explorationIsDeterministicForSameRoundAndChangesAcrossRefreshSeeds() {
        double first = RecommendationMath.exploration(7L, 12L, 100L);
        assertEquals(first, RecommendationMath.exploration(7L, 12L, 100L), 0.0);
        assertNotEquals(first, RecommendationMath.exploration(7L, 12L, 101L));
        assertTrue(first >= 0.0 && first < 1.0);
    }
}
