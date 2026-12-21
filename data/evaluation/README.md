# 推荐算法离线评估种子数据

本目录只服务离线评估，**不会自动导入业务库**，也不会影响首页真实用户数据。

| 文件 | 内容 | 说明 |
|---|---|---|
| `seed_anime.csv` | 24 部已上线番剧：ID、名称、标签、热度、综合评分 | 由 `sql/02_init_data.sql` 的全新演示库快照导出；标签与热度是课程演示口径，不是实时平台数据 |
| `seed_users.csv` | 16 个种子用户：ID、口味标签、行为数、cohort | 12 个 `warm`（行为数≥冷启动阈值 20）、4 个 `cold`（0 行为，仅兴趣标签） |
| `seed_interests.csv` | 用户-兴趣标签 | 模拟注册时选择的兴趣画像 |
| `seed_ratings.csv` | 159 条评分：用户名、番剧 ID、1~10 分、train/test | **人工构造的合成评分**，不是真实用户数据 |

## 构造与留出协议

- warm 用户分属 4 类口味（少年热血、治愈日常、悬疑科幻、国漫运动搞笑），每类 3 人，对同口味番剧给 8.8~9.6 的高分、对对照番剧给 4.0~5.2 的低分；每人留出 2 条 ≥8.5 的高分番剧作为 test，其余评分作为 train。
- cold 用户没有任何 train 评分，只给注册兴趣标签；test 是合成“潜在高分偏好”，仅用于算冷启动 TopK 命中，不作为特征或协同矩阵输入。
- 相关项 = test 中 ≥8.5 的番剧。P@K、R@K、F1、HitRate、NDCG 均按用户宏平均；覆盖率 = 所有用户 TopK 并集 / 24。
- 评估实现：`server/src/main/java/com/agito/anime/evaluation/RecommendationOfflineEvaluator.java`；排序与在线共用 `RecommendationMath`。
- 离线评估是合成小样本的算法链路验证，不能当作真实线上业务效果或模型泛化保证。

## 复现

在仓库根目录、已完成 `mvn test package` 后：

```powershell
java "-Dfile.encoding=UTF-8" -cp server\target\classes com.agito.anime.evaluation.RecommendationOfflineEvaluator --data data\evaluation --out docs\evaluation\推荐算法离线评估报告.md
```

结果解读与局限见 [离线评估报告](../../docs/evaluation/推荐算法离线评估报告.md)。
