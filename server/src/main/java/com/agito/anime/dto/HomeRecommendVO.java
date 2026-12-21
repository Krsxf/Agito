package com.agito.anime.dto;

import lombok.Data;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * 首页三栏目推荐出参（界面文档 4.4 节）：
 * today 今日推荐 / guess 猜你喜欢 / newAnime 新番速递
 */
@Data
public class HomeRecommendVO {
    private List<Card> today;
    private List<Card> guess;
    private List<NewCard> newAnime;
    /** 冷启动状态提示（行为不足 20 条时为 true，前端可展示引导文案） */
    private Boolean coldStart;
    /** 推荐模式：GUEST / COLD_START / HYBRID / CONTENT_FALLBACK */
    private String mode;
    private String modeLabel;
    /** 本轮实际生效权重（仅可用因子归一化后）与后台配置原始权重 */
    private Map<String, BigDecimal> weights;
    private Map<String, BigDecimal> configuredWeights;
    /** 面向用户/验收人的本轮推荐口径说明 */
    private String explanation;
    private Integer coldThreshold;

    @Data
    public static class Card {
        private Long id;
        private String title;
        private String tag;
        private BigDecimal score;
        private Integer airStatus;
        /** 封面 URL（服务器上传静态资源，为空时前端渐变占位） */
        private String coverUrl;
        /** 可解释推荐分：0~100，两位小数；factors 为参与融合的原始因子值（缺失因子为 0） */
        private BigDecimal recommendScore;
        private Map<String, BigDecimal> factors;
        /** 简要推荐依据，如“画像 0.81 · 协同 0.76 · 热门 0.98 · 探索 0.37” */
        private String reason;
    }

    @Data
    public static class NewCard {
        private Long id;
        private String title;
        private Integer weekday;
        private Integer episodeCount;
        private String studio;
        private String coverUrl;
    }
}
