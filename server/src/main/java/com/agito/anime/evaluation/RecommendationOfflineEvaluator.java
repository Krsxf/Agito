package com.agito.anime.evaluation;

import com.agito.anime.recommend.RecommendationMath;
import com.agito.anime.recommend.RecommendationMath.WeightedScore;
import com.agito.anime.recommend.RecommendationMath.Weights;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 推荐算法离线评估命令行（仅 JDK + RecommendationMath，不需要数据库或 Spring）。
 *
 * <p>运行示例（仓库根目录）：
 * java -cp server/target/classes com.agito.anime.evaluation.RecommendationOfflineEvaluator \
 *   --data data/evaluation --out docs/evaluation/推荐算法离线评估报告.md</p>
 *
 * <p>协议：warm 用户用 train 评分训练，test 中 ≥8.5 的评分为相关项；
 * cold 用户无训练行为，仅给兴趣标签，test 作为其潜在相关项。
 * 所有策略使用相同候选集（已上线 24 部，warm 排除 train 已看），
 * 排序由生产 RecommendationMath 完成（指标按每用户宏平均）。</p>
 */
public final class RecommendationOfflineEvaluator {

    private static final double RELEVANT_THRESHOLD = 8.5;
    private static final int K_MAX = 10;
    private static final int K_SMALL = 5;
    private static final long EVAL_SEED = 20261221L;
    private static final int COLD_THRESHOLD = 20;
    private static final Weights DEFAULT_WEIGHTS = new Weights(0.40, 0.30, 0.20, 0.10);

    private enum Strategy {
        HYBRID("混合四因子（生产口径）"),
        CONTENT("仅画像内容"),
        CF("仅协同过滤"),
        HOT("仅热门补偿"),
        RANDOM("仅随机探索"),
        COLD_START("冷启动（画像+热门+探索）");

        final String label;

        Strategy(String label) {
            this.label = label;
        }
    }

    public static void main(String[] args) throws Exception {
        Path dataDir = Paths.get("data", "evaluation");
        Path output = Paths.get("docs", "evaluation", "推荐算法离线评估报告.md");
        for (int i = 0; i < args.length; i++) {
            if ("--data".equals(args[i]) && i + 1 < args.length) dataDir = Paths.get(args[++i]);
            else if ("--out".equals(args[i]) && i + 1 < args.length) output = Paths.get(args[++i]);
            else if ("--help".equals(args[i]) || "-h".equals(args[i])) {
                System.out.println("用法：RecommendationOfflineEvaluator [--data data/evaluation] [--out docs/evaluation/推荐算法离线评估报告.md]");
                return;
            }
        }
        Evaluation evaluation = new Evaluation(dataDir);
        String report = evaluation.render();
        if (output.getParent() != null) Files.createDirectories(output.getParent());
        Files.writeString(output, report, StandardCharsets.UTF_8);
        System.out.println("离线评估完成，报告已写入：" + output.toAbsolutePath());
        System.out.println(evaluation.stdoutSummary());
    }

    static final class Evaluation {
        final Map<Long, AnimeItem> animes = new LinkedHashMap<>();
        final List<UserItem> users = new ArrayList<>();
        final Map<String, Set<String>> interests = new LinkedHashMap<>();
        final Map<String, Map<Long, Double>> trainRatings = new LinkedHashMap<>();
        final Map<String, Map<Long, Double>> testRatings = new LinkedHashMap<>();
        final Map<String, UserContext> contexts = new LinkedHashMap<>();

        Evaluation(Path dataDir) throws IOException {
            loadAnime(dataDir.resolve("seed_anime.csv"));
            loadUsers(dataDir.resolve("seed_users.csv"));
            loadInterests(dataDir.resolve("seed_interests.csv"));
            loadRatings(dataDir.resolve("seed_ratings.csv"));
            for (UserItem user : users) {
                trainRatings.putIfAbsent(user.id(), new LinkedHashMap<>());
                testRatings.putIfAbsent(user.id(), new LinkedHashMap<>());
                contexts.put(user.id(), buildContext(user));
            }
        }

        private void loadAnime(Path file) throws IOException {
            for (List<String> row : readCsv(file)) {
                long id = Long.parseLong(row.get(0).trim());
                Set<String> tags = new LinkedHashSet<>();
                if (!row.get(2).isBlank()) Collections.addAll(tags, row.get(2).split("\\|"));
                animes.put(id, new AnimeItem(id, row.get(1), Collections.unmodifiableSet(tags),
                        Double.parseDouble(row.get(3)), Double.parseDouble(row.get(4))));
            }
        }

        private void loadUsers(Path file) throws IOException {
            for (List<String> row : readCsv(file)) {
                users.add(new UserItem(row.get(0), row.get(1), Integer.parseInt(row.get(2).trim()), row.get(3)));
            }
        }

        private void loadInterests(Path file) throws IOException {
            for (List<String> row : readCsv(file)) {
                interests.computeIfAbsent(row.get(0), k -> new LinkedHashSet<>()).add(row.get(1));
            }
        }

        private void loadRatings(Path file) throws IOException {
            for (List<String> row : readCsv(file)) {
                String uid = row.get(0);
                long animeId = Long.parseLong(row.get(1).trim());
                double score = Double.parseDouble(row.get(2));
                Map<String, Map<Long, Double>> target = "test".equals(row.get(3)) ? testRatings : trainRatings;
                target.computeIfAbsent(uid, k -> new LinkedHashMap<>()).put(animeId, score);
            }
        }

        private UserContext buildContext(UserItem user) {
            Map<Long, Double> train = trainRatings.getOrDefault(user.id(), Map.of());
            Map<String, Double> affinity = RecommendationMath.buildTagAffinity(
                    interests.getOrDefault(user.id(), Set.of()), train, Map.of(), tags());
            Map<Long, Double> profile = RecommendationMath.contentScores(affinity, tags());
            Map<Long, Double> cf = Map.of();
            if (user.behaviorCount() >= COLD_THRESHOLD) {
                Map<Long, Map<Long, Double>> others = new LinkedHashMap<>();
                for (UserItem other : users) {
                    if (!other.id().equals(user.id())) {
                        others.put((long) Math.abs(other.id().hashCode()), trainRatings.getOrDefault(other.id(), Map.of()));
                    }
                }
                cf = RecommendationMath.collaborativeScores((long) Math.abs(user.id().hashCode()), train, others, 5);
            }
            return new UserContext(user, train, profile, cf);
        }

        private Map<Long, Set<String>> tags() {
            Map<Long, Set<String>> map = new LinkedHashMap<>();
            for (AnimeItem anime : animes.values()) map.put(anime.id(), anime.tags());
            return map;
        }

        private Set<String> activeFactors(UserItem user, Strategy strategy) {
            UserContext ctx = contexts.get(user.id());
            Set<String> active = new LinkedHashSet<>();
            switch (strategy) {
                case HYBRID -> {
                    if (!ctx.profile().isEmpty()) active.add(RecommendationMath.PROFILE);
                    if (!ctx.cf().isEmpty()) active.add(RecommendationMath.CF);
                    active.add(RecommendationMath.HOT);
                    active.add(RecommendationMath.RANDOM);
                }
                case COLD_START -> {
                    if (!ctx.profile().isEmpty()) active.add(RecommendationMath.PROFILE);
                    active.add(RecommendationMath.HOT);
                    active.add(RecommendationMath.RANDOM);
                }
                case CONTENT -> active.add(RecommendationMath.PROFILE);
                case CF -> active.add(RecommendationMath.CF);
                case HOT -> active.add(RecommendationMath.HOT);
                case RANDOM -> active.add(RecommendationMath.RANDOM);
                default -> { }
            }
            return active;
        }

        private Weights weightsFor(Strategy strategy) {
            return switch (strategy) {
                case CONTENT -> new Weights(1, 0, 0, 0);
                case CF -> new Weights(0, 1, 0, 0);
                case HOT -> new Weights(0, 0, 1, 0);
                case RANDOM -> new Weights(0, 0, 0, 1);
                default -> DEFAULT_WEIGHTS;
            };
        }

        private List<Ranked> rank(UserItem user, Weights weights, Set<String> active, long seed) {
            UserContext ctx = contexts.get(user.id());
            long scoringUid = Math.abs(user.id().hashCode());
            List<Ranked> ranked = new ArrayList<>();
            for (AnimeItem anime : animes.values()) {
                if (ctx.train().containsKey(anime.id())) continue;
                double p = ctx.profile().getOrDefault(anime.id(), 0.0);
                double c = ctx.cf().getOrDefault(anime.id(), 0.0);
                double h = RecommendationMath.clamp01(anime.heatScore() / 1000.0);
                WeightedScore score = RecommendationMath.blend(scoringUid, anime.id(), p, c, h, weights, active, seed);
                ranked.add(new Ranked(anime, score.total(), score));
            }
            ranked.sort((a, b) -> {
                int cmp = Double.compare(b.total(), a.total());
                if (cmp != 0) return cmp;
                cmp = Double.compare(b.anime().heatScore(), a.anime().heatScore());
                if (cmp != 0) return cmp;
                return Long.compare(a.anime().id(), b.anime().id());
            });
            return ranked;
        }

        private Map<String, List<Ranked>> recommend(List<UserItem> cohort, Function<UserItem, Strategy> chooser) {
            Map<String, List<Ranked>> result = new LinkedHashMap<>();
            for (UserItem user : cohort) {
                Strategy strategy = chooser.apply(user);
                List<Ranked> ranked = rank(user, weightsFor(strategy), activeFactors(user, strategy), EVAL_SEED);
                result.put(user.id(), ranked.stream().limit(K_MAX).toList());
            }
            return result;
        }

        private Metrics metrics(List<UserItem> cohort, Map<String, List<Ranked>> recs, int k) {
            double precision = 0, recall = 0, f1 = 0, hitRate = 0, ndcg = 0;
            Set<Long> covered = new LinkedHashSet<>();
            for (UserItem user : cohort) {
                List<Ranked> ranked = recs.getOrDefault(user.id(), List.of());
                Set<Long> relevant = testRatings.getOrDefault(user.id(), Map.of()).entrySet().stream()
                        .filter(e -> e.getValue() >= RELEVANT_THRESHOLD).map(Map.Entry::getKey).collect(Collectors.toSet());
                int hits = 0;
                double dcg = 0;
                for (int i = 0; i < k && i < ranked.size(); i++) {
                    long id = ranked.get(i).anime().id();
                    covered.add(id);
                    if (relevant.contains(id)) {
                        hits++;
                        dcg += 1.0 / (Math.log(i + 2) / Math.log(2));
                    }
                }
                double idcg = 0;
                for (int i = 0; i < Math.min(k, relevant.size()); i++) idcg += 1.0 / (Math.log(i + 2) / Math.log(2));
                double p = hits / (double) k;
                double r = relevant.isEmpty() ? 0.0 : hits / (double) relevant.size();
                precision += p;
                recall += r;
                f1 += p + r == 0 ? 0 : 2 * p * r / (p + r);
                hitRate += hits > 0 ? 1 : 0;
                ndcg += idcg == 0 ? 0 : dcg / idcg;
            }
            int n = Math.max(1, cohort.size());
            return new Metrics(cohort.size(), k, precision / n, recall / n, f1 / n, hitRate / n, ndcg / n,
                    covered.size() / (double) animes.size());
        }

        EvaluationResult evaluateAll() {
            List<UserItem> warm = users.stream().filter(u -> "warm".equals(u.cohort())).toList();
            List<UserItem> cold = users.stream().filter(u -> "cold".equals(u.cohort())).toList();
            Map<String, List<Ranked>> production = recommend(users,
                    u -> "warm".equals(u.cohort()) ? Strategy.HYBRID : Strategy.COLD_START);
            Map<String, List<Ranked>> warmHybrid = recommend(warm, u -> Strategy.HYBRID);
            Map<String, Map<String, List<Ranked>>> ablations = new LinkedHashMap<>();
            for (Strategy s : List.of(Strategy.HYBRID, Strategy.CONTENT, Strategy.CF, Strategy.HOT, Strategy.RANDOM)) {
                ablations.put(s.name(), recommend(warm, u -> s));
            }
            Map<String, Map<String, List<Ranked>>> coldStrategies = new LinkedHashMap<>();
            for (Strategy s : List.of(Strategy.COLD_START, Strategy.CONTENT, Strategy.HOT, Strategy.RANDOM)) {
                coldStrategies.put(s.name(), recommend(cold, u -> s));
            }
            Map<Strategy, Metrics> warmMetrics = new LinkedHashMap<>();
            for (Strategy s : List.of(Strategy.HYBRID, Strategy.CONTENT, Strategy.CF, Strategy.HOT, Strategy.RANDOM)) {
                warmMetrics.put(s, metrics(warm, ablations.get(s.name()), K_MAX));
            }
            Map<Strategy, Metrics> coldMetrics = new LinkedHashMap<>();
            for (Strategy s : List.of(Strategy.COLD_START, Strategy.CONTENT, Strategy.HOT, Strategy.RANDOM)) {
                coldMetrics.put(s, metrics(cold, coldStrategies.get(s.name()), K_MAX));
            }
            return new EvaluationResult(warm, cold, production,
                    metrics(users, production, K_SMALL), metrics(users, production, K_MAX),
                    metrics(warm, warmHybrid, K_SMALL), metrics(warm, warmHybrid, K_MAX),
                    metrics(cold, coldStrategies.get(Strategy.COLD_START.name()), K_SMALL),
                    metrics(cold, coldStrategies.get(Strategy.COLD_START.name()), K_MAX),
                    warmMetrics, coldMetrics);
        }

        String stdoutSummary() {
            EvaluationResult r = evaluateAll();
            return String.format(Locale.ROOT,
                    "生产策略 全部%d人：P@5=%.3f R@5=%.3f F1@5=%.3f | P@10=%.3f R@10=%.3f F1@10=%.3f NDCG@10=%.3f",
                    r.all10().users(), r.all5().precision(), r.all5().recall(), r.all5().f1(),
                    r.all10().precision(), r.all10().recall(), r.all10().f1(), r.all10().ndcg());
        }

        String render() {
            EvaluationResult r = evaluateAll();
            int trainCount = trainRatings.values().stream().mapToInt(Map::size).sum();
            int testCount = testRatings.values().stream().mapToInt(Map::size).sum();
            StringBuilder md = new StringBuilder();
            md.append("# Agito 推荐算法离线评估报告\n\n");
            md.append("- 评估日期：").append(LocalDate.now()).append("\n");
            md.append("- 算法内核：`RecommendationMath`（与在线首页推荐共用同一实现）\n");
            md.append("- 固定随机种子：`").append(EVAL_SEED).append("`；K = ").append(K_SMALL).append(" / ").append(K_MAX).append("\n");
            md.append("- 数据规模：").append(animes.size()).append(" 部已上线番剧，").append(users.size())
                    .append(" 个种子用户（warm ").append(r.warm().size()).append("，cold ").append(r.cold().size()).append("），")
                    .append(trainCount).append(" 条训练评分，").append(testCount).append(" 条留出评分\n");
            md.append("- 默认推荐权重：画像 0.40 / 协同 0.30 / 热门 0.20 / 随机 0.10；冷启动阈值：").append(COLD_THRESHOLD).append("\n\n");

            md.append("## 1. 数据来源与评估协议\n\n");
            md.append("- 番剧特征来自仓库 `data/evaluation/seed_anime.csv`：24 部已上线番剧的标签、热度、评分，源于 `sql/02_init_data.sql` 的演示口径（标签/热度是课程演示数据，不代表实时平台数据）。\n");
            md.append("- 评分来自 `data/evaluation/seed_ratings.csv`：**为离线验证人工构造的合成种子评分**，按 4 类口味聚类（少年热血、治愈日常、悬疑科幻、国漫运动搞笑）生成，共 159 条；不是真实用户数据，也不写回业务库。\n");
            md.append("- warm 用户（12 人，行为数≥阈值）：每人按固定种子留出 2 条 ≥8.5 分的高分番剧作 test，其余 train 用于画像与协同过滤；候选集排除 train 已看。\n");
            md.append("- cold 用户（4 人，0 行为）：只提供注册兴趣标签；test 仅用于计算命中，不进入任何特征或协同矩阵，模拟“新用户只有兴趣画像”的冷启动场景。\n");
            md.append("- 相关项定义：test 中评分 ≥ 8.5 的番剧。所有策略候选集和留出集一致；排序并列时按热度降序、再按 ID 升序，避免评测随机抖动。\n");
            md.append("- P@K = hits/K 宏平均；R@K = hits/相关项数 宏平均；F1 为每用户 P/R 的调和平均后宏平均；NDCG@K 使用二元相关性；覆盖率@K = 所有用户 TopK 并集番剧数 / 24。\n\n");

            md.append("## 2. 核心结果（生产策略：warm→HYBRID，cold→COLD_START）\n\n");
            md.append("| 组别 | 人数 | P@5 | R@5 | F1@5 | NDCG@5 | P@10 | R@10 | F1@10 | NDCG@10 | HitRate@10 | 覆盖率@10 |\n");
            md.append("|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|\n");
            appendMetricRow(md, "全部用户（生产混合）", r.all10().users(), r.all5(), r.all10());
            appendMetricRow(md, "warm（HYBRID）", r.warmHybrid10().users(), r.warmHybrid5(), r.warmHybrid10());
            appendMetricRow(md, "cold（COLD_START）", r.coldStart10().users(), r.coldStart5(), r.coldStart10());
            md.append("\n");

            md.append("## 3. warm 用户消融（12 人，同候选集）\n\n");
            md.append("| 排序策略 | P@10 | R@10 | F1@10 | NDCG@10 | HitRate@10 | 覆盖率@10 |\n");
            md.append("|---|---:|---:|---:|---:|---:|---:|\n");
            for (Map.Entry<Strategy, Metrics> e : r.warmMetrics().entrySet()) appendAblationRow(md, e.getKey().label, e.getValue());
            md.append("\n");

            md.append("## 4. cold 用户消融（4 人，仅兴趣画像）\n\n");
            md.append("| 排序策略 | P@10 | R@10 | F1@10 | NDCG@10 | HitRate@10 | 覆盖率@10 |\n");
            md.append("|---|---:|---:|---:|---:|---:|---:|\n");
            for (Map.Entry<Strategy, Metrics> e : r.coldMetrics().entrySet()) appendAblationRow(md, e.getKey().label, e.getValue());
            md.append("\n");

            md.append("## 5. 权重敏感性：同一用户 W07 在不同权重下的 Top5\n\n");
            md.append("固定用户、固定种子、固定候选集，只改变 `rec_config` 四因子权重，观察排序实际变化（由 `RecommendationMath` 计算，非手工编写）：\n\n");
            md.append("| 权重配置 | 画像/协同/热门/探索 | Top5 番剧（按推荐分降序） |\n");
            md.append("|---|---|---|\n");
            Map<String, Weights> scenarios = new LinkedHashMap<>();
            scenarios.put("默认权重", DEFAULT_WEIGHTS);
            scenarios.put("画像优先", new Weights(0.80, 0.05, 0.10, 0.05));
            scenarios.put("协同优先", new Weights(0.05, 0.80, 0.10, 0.05));
            scenarios.put("热门优先", new Weights(0.05, 0.05, 0.80, 0.10));
            scenarios.put("随机探索优先", new Weights(0.05, 0.05, 0.10, 0.80));
            UserItem demoUser = users.stream().filter(u -> "W07".equals(u.id())).findFirst().orElseThrow();
            Set<String> demoActive = activeFactors(demoUser, Strategy.HYBRID);
            for (Map.Entry<String, Weights> sc : scenarios.entrySet()) {
                Weights w = sc.getValue();
                List<Ranked> top = rank(demoUser, w, demoActive, EVAL_SEED).stream().limit(5).toList();
                String list = top.stream().map(x -> x.anime().title() + "(" + String.format(Locale.ROOT, "%.1f", x.total() * 100) + ")")
                        .collect(Collectors.joining("、"));
                md.append("| ").append(sc.getKey()).append(" | ")
                        .append(String.format(Locale.ROOT, "%.2f / %.2f / %.2f / %.2f", w.profile(), w.cf(), w.hot(), w.random()))
                        .append(" | ").append(list).append(" |\n");
            }
            md.append("\n");

            md.append("## 6. 如何解读与局限\n\n");
            Metrics hybrid = r.warmMetrics().get(Strategy.HYBRID);
            Metrics content = r.warmMetrics().get(Strategy.CONTENT);
            Metrics cf = r.warmMetrics().get(Strategy.CF);
            Metrics hot = r.warmMetrics().get(Strategy.HOT);
            Metrics random = r.warmMetrics().get(Strategy.RANDOM);
            md.append(String.format(Locale.ROOT,
                    "- warm 组：混合四因子 F1@10=%.3f、NDCG@10=%.3f；仅画像内容 F1@10=%.3f、仅协同 F1@10=%.3f、仅热门 F1@10=%.3f、仅随机 F1@10=%.3f。\n",
                    hybrid.f1(), hybrid.ndcg(), content.f1(), cf.f1(), hot.f1(), random.f1()));
            md.append(String.format(Locale.ROOT,
                    "- cold 组：冷启动策略 F1@10=%.3f、召回率 R@10=%.3f；说明仅靠注册兴趣标签的路径也能把部分相关番剧排进 Top10，但其稳定性需要更多真实用户验证。\n",
                    r.coldMetrics().get(Strategy.COLD_START).f1(), r.coldMetrics().get(Strategy.COLD_START).recall()));
            md.append("- 权重敏感性表用于证明四因子不是“只保存不生效”的装饰参数：同一候选集在不同权重配置下 Top5 发生变化。在线接口侧还会返回每个卡片四因子原始分、归一化权重、推荐分与模式，见第二轮接口/页面验收。\n");
            md.append("- **局限**：这是小规模、合成种子数据的离线验证（24 部番剧、16 个用户），用于证明融合链路和评估管线可运行；不能替代真实用户线上 A/B 或更大规模真实种子数据评估。冷启动的 test 为合成潜在偏好，仅用于管道验证，不应解读为真实业务精度。\n");
            md.append("- 复现：见 `docs/验收指南-第二轮.md`；评估数据在 `data/evaluation/`，所有指标由本类实时计算并写入本报告。\n");
            return md.toString();
        }

        private void appendMetricRow(StringBuilder md, String name, int users, Metrics m5, Metrics m10) {
            md.append("| ").append(name).append(" | ").append(users).append(" | ")
                    .append(f3(m5.precision())).append(" | ").append(f3(m5.recall())).append(" | ").append(f3(m5.f1())).append(" | ").append(f3(m5.ndcg())).append(" | ")
                    .append(f3(m10.precision())).append(" | ").append(f3(m10.recall())).append(" | ").append(f3(m10.f1())).append(" | ").append(f3(m10.ndcg())).append(" | ")
                    .append(f3(m10.hitRate())).append(" | ").append(f3(m10.coverage())).append(" |\n");
        }

        private void appendAblationRow(StringBuilder md, String name, Metrics m) {
            md.append("| ").append(name).append(" | ").append(f3(m.precision())).append(" | ").append(f3(m.recall())).append(" | ")
                    .append(f3(m.f1())).append(" | ").append(f3(m.ndcg())).append(" | ").append(f3(m.hitRate())).append(" | ").append(f3(m.coverage())).append(" |\n");
        }

        private static String f3(double v) {
            return String.format(Locale.ROOT, "%.3f", v);
        }
    }

    private record AnimeItem(long id, String title, Set<String> tags, double heatScore, double totalScore) {}
    private record UserItem(String id, String label, int behaviorCount, String cohort) {}
    private record UserContext(UserItem user, Map<Long, Double> train, Map<Long, Double> profile, Map<Long, Double> cf) {}
    private record Ranked(AnimeItem anime, double total, WeightedScore score) {}
    private record Metrics(int users, int k, double precision, double recall, double f1, double hitRate, double ndcg, double coverage) {}
    private record EvaluationResult(List<UserItem> warm, List<UserItem> cold,
                                    Map<String, List<Ranked>> production,
                                    Metrics all5, Metrics all10, Metrics warmHybrid5, Metrics warmHybrid10,
                                    Metrics coldStart5, Metrics coldStart10,
                                    Map<Strategy, Metrics> warmMetrics, Map<Strategy, Metrics> coldMetrics) {}

    // ---------- CSV loading (minimal RFC4180 quoting support) ----------
    static List<String> parseCsvLine(String line) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quoted) {
                if (c == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        cur.append('"'); i++;
                    } else quoted = false;
                } else cur.append(c);
            } else if (c == '"') quoted = true;
            else if (c == ',') {
                out.add(cur.toString()); cur.setLength(0);
            } else cur.append(c);
        }
        out.add(cur.toString());
        return out;
    }

    static List<List<String>> readCsv(Path file) throws IOException {
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        List<List<String>> rows = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i);
            if (i == 0 && line.startsWith("\uFEFF")) line = line.substring(1);
            if (line.isBlank()) continue;
            if (i == 0) continue;
            rows.add(parseCsvLine(line));
        }
        return rows;
    }
}
