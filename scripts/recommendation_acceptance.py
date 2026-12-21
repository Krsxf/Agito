#!/usr/bin/env python3
"""第二轮：四因子推荐权重真实生效的接口验收（标准库 only）。

运行前先启动新后端（8080），并建议使用可丢弃验收库；脚本会：
1. 调整 rec_config 并调用全量重算；
2. 注册 3 个 warm 种子用户并写入评分，让目标用户拥有真实正相似邻居；
3. 分别用画像优先/协同优先/热门优先权重（随机权重设 0 以隔离随机噪声）
   请求首页，验证排序改变、推荐分与因子/权重一致、换一批不重复；
4. 最后在 finally 中恢复默认配置并重算，不留下测试权重。
"""
from __future__ import annotations

import sys
from typing import Any

from acceptance_smoke import Api, Checker, Failure, register


DEFAULT = {"wProfile": 0.40, "wCf": 0.30, "wHot": 0.20, "wRandom": 0.10,
           "homeSize": 10, "cacheMinutes": 30, "coldThreshold": 20}
TEST_BASE = {"homeSize": 5, "cacheMinutes": 30, "coldThreshold": 4}


def set_config(api: Api, admin: str, payload: dict[str, Any]) -> None:
    api.call("POST", "/admin/rec-config", payload, token=admin)
    api.call("POST", "/admin/rec-config/recalc", token=admin)


def home(api: Api, token: str | None) -> dict[str, Any]:
    return api.call("GET", "/home/recommend", token=token)


def ids(cards: list[dict[str, Any]]) -> list[int]:
    return [int(c["id"]) for c in cards]


def approx_score(weights: dict[str, Any], factors: dict[str, Any]) -> float:
    return sum(float(weights[k]) * float(factors[k]) for k in ("profile", "cf", "hot", "random")) * 100.0


def main() -> int:
    api = Api("http://127.0.0.1:8080")
    c = Checker()
    admin = api.login("boss", "admin123")["token"]
    try:
        # 统一的测试配置：缩小栏目数便于检查去重，同时把冷启动阈值临时设为 4。
        set_config(api, admin, {**DEFAULT, **TEST_BASE})
        target_user, target = register(api, "r2a")
        neighbor_b_user, neighbor_b = register(api, "r2b")
        neighbor_c_user, neighbor_c = register(api, "r2c")
        cold_user, cold_token = register(api, "r2d")

        # 合成种子：目标用户评 11 部；两个正相似邻居与目标偏好高度一致，
        # 且额外评价了目标未看过的候选（协同过滤才有可推荐的未看番剧）。
        target_scores = {1: 9.0, 4: 9.0, 7: 9.0, 9: 10.0, 10: 9.0, 12: 5.0, 14: 4.0,
                         17: 10.0, 18: 9.0, 19: 8.0, 23: 9.0}
        b_scores = {1: 10.0, 4: 9.0, 7: 8.0, 9: 10.0, 10: 9.0, 12: 4.0, 14: 5.0,
                    17: 10.0, 18: 9.0, 19: 8.0, 23: 10.0,
                    2: 9.5, 6: 9.0, 8: 9.5, 13: 9.0, 16: 8.8, 21: 9.5}
        c_scores = {1: 9.0, 4: 9.5, 7: 8.5, 9: 10.0, 10: 8.8, 12: 5.0, 14: 4.0,
                    17: 9.5, 18: 9.5, 19: 8.0, 23: 9.0,
                    3: 9.0, 5: 9.0, 6: 10.0, 8: 9.5, 11: 8.8, 16: 9.0, 21: 8.8, 24: 9.0}
        for uid, scores, token in (("目标", target_scores, target), ("邻居B", b_scores, neighbor_b), ("邻居C", c_scores, neighbor_c)):
            for anime_id, score in scores.items():
                api.call("POST", f"/action/rate/{anime_id}", params={"score": score}, token=token)
            me = api.call("GET", "/auth/me", token=token)
            print(f"种子用户 {uid} {me['username']} behaviorCount={me['behaviorCount']}")

        print("\n[R2-1] 冷启动/游客模式与有效权重归一化")
        guest = home(api, None)
        c.check("游客模式为 GUEST 且不使用画像/协同权重",
                guest.get("mode") == "GUEST" and float(guest["weights"]["profile"]) == 0 and float(guest["weights"]["cf"]) == 0,
                str(guest.get("weights")))
        cold = home(api, cold_token)
        c.check("0 行为新用户为 COLD_START 且 coldStart=true", cold.get("mode") == "COLD_START" and cold.get("coldStart") is True,
                f"mode={cold.get('mode')} behavior threshold={cold.get('coldThreshold')}")
        c.check("冷启动协同权重为 0、可用因子权重和仍为 1", float(cold["weights"]["cf"]) == 0 and abs(sum(float(v) for v in cold["weights"].values()) - 1) < 0.001,
                str(cold.get("weights")))
        c.check("冷启动返回口径说明与四因子原始分",
                "冷启动" in cold.get("explanation", "") and all(set(x.get("factors", {})) == {"profile", "cf", "hot", "random"} for x in cold["today"]),
                cold.get("modeLabel", ""))

        print("\n[R2-2] 行为达阈值且有正相似邻居 → HYBRID 四因子真实融合")
        base = home(api, target)
        c.check("目标用户行为数≥阈值后进入 HYBRID（协同可用）", base.get("mode") == "HYBRID" and base.get("coldStart") is False,
                f"mode={base.get('mode')} explanation={base.get('explanation')}")
        w = base["weights"]
        c.check("默认有效权重等于配置：画像.40/协同.30/热门.20/探索.10",
                all(abs(float(w[k]) - v) < 0.001 for k, v in {"profile": 0.4, "cf": 0.3, "hot": 0.2, "random": 0.1}.items()), str(w))
        cards = base["today"] + base["guess"]
        c.check("首页只返回未交互番剧", not (set(ids(cards)) & set(target_scores.keys())),
                f"interacted={sorted(target_scores)} today={ids(base['today'])} guess={ids(base['guess'])}")
        c.check("今日推荐与猜你喜欢不重复", not (set(ids(base["today"])) & set(ids(base["guess"]))),
                f"today={ids(base['today'])} guess={ids(base['guess'])}")
        cf_values = [float(x["factors"]["cf"]) for x in cards]
        c.check("协同因子真实产生非零预测（邻居高分未看番）", max(cf_values) > 0.8, f"cf={cf_values}")
        c.check("每张卡片 recommendScore 与四因子×权重一致（因子保留 4 位，误差≤0.02）",
                all(abs(float(x["recommendScore"]) - approx_score(w, x["factors"])) <= 0.02 for x in cards),
                str([(x["title"], x["recommendScore"], round(approx_score(w, x["factors"]), 2)) for x in base["today"][:2]]))
        c.check("返回推荐依据 reason", all(x.get("reason") for x in base["today"]), base["today"][0].get("reason", ""))
        c.check("返回当前生效权重与后台配置权重", "weights" in base and "configuredWeights" in base and float(base["configuredWeights"]["wRandom"] if "wRandom" in base["configuredWeights"] else base["configuredWeights"]["random"]) == 0.1,
                str(base.get("configuredWeights")))

        print("\n[R2-3] 换一批：目标栏目无重复且仍按四因子出结果")
        old_today = ids(base["today"])
        refreshed = api.call("POST", "/anime/refresh", params={"column": "today"}, token=target)
        new_today = ids(refreshed["today"])
        c.check("换一批后的今日推荐与上轮不重复", set(old_today).isdisjoint(new_today) and len(new_today) == 5,
                f"old={old_today} new={new_today}")
        c.check("换一批仍返回四因子/推荐分与 HYBRID 模式",
                refreshed.get("mode") == "HYBRID" and all("recommendScore" in x and "factors" in x for x in refreshed["today"]),
                refreshed.get("modeLabel", ""))
        c.check("猜你喜欢仍保持不重复", not (set(new_today) & set(ids(refreshed["guess"]))),
                f"today={new_today} guess={ids(refreshed['guess'])}")

        print("\n[R2-4] 后台改权重后首页排序实际改变（随机权重置 0 隔离噪声）")
        def run_weight(name: str, wp: float, wc: float, wh: float, wr: float = 0.0) -> dict[str, Any]:
            set_config(api, admin, {"wProfile": wp, "wCf": wc, "wHot": wh, "wRandom": wr, **TEST_BASE})
            result = home(api, target)
            print(f"  {name}: today={ids(result['today'])} scores={[x['recommendScore'] for x in result['today']]}")
            return result

        profile_first = run_weight("画像优先 .90/.05/.05/0", 0.90, 0.05, 0.05)
        cf_first = run_weight("协同优先 .05/.90/.05/0", 0.05, 0.90, 0.05)
        hot_first = run_weight("热门优先 .05/.05/.90/0", 0.05, 0.05, 0.90)
        c.check("画像优先与协同优先 Top5 顺序不同（权重真实影响排序）",
                ids(profile_first["today"]) != ids(cf_first["today"]),
                f"profile={ids(profile_first['today'])} cf={ids(cf_first['today'])}")
        c.check("热门优先与协同优先 Top5 顺序不同",
                ids(hot_first["today"]) != ids(cf_first["today"]),
                f"hot={ids(hot_first['today'])} cf={ids(cf_first['today'])}")
        c.check("协同优先配置返回的有效权重与配置一致",
                abs(float(cf_first["weights"]["cf"]) - 0.9) < 0.001 and abs(float(cf_first["weights"]["random"])) < 0.001,
                str(cf_first["weights"]))
        # 交叉检查：协同优先时 CF 强候选的排名/得分相对画像优先应上升。
        cf_champion = max(base["today"] + base["guess"], key=lambda x: float(x["factors"]["cf"]))
        champion_id = int(cf_champion["id"])
        def rank_of(result: dict[str, Any], anime_id: int) -> int:
            ordered = ids(result["today"]) + ids(result["guess"])
            return ordered.index(anime_id) + 1 if anime_id in ordered else 999
        c.check("CF 最强候选在协同优先配置下更靠前",
                rank_of(cf_first, champion_id) <= rank_of(profile_first, champion_id),
                f"《{cf_champion['title']}》 profile-rank={rank_of(profile_first, champion_id)} → cf-rank={rank_of(cf_first, champion_id)}")

        print("\n[R2-5] 边界与恢复")
        bad = {"wProfile": 0.50, "wCf": 0.50, "wHot": 0.20, "wRandom": 0.10, **TEST_BASE}
        c.expect_fail(api, "四权重和≠1 会拒绝保存", "POST", "/admin/rec-config", 1001, bad, token=admin)
        restored = api.call("GET", "/admin/rec-config", token=admin)
        # finally 恢复后再单独检查
        print(f"  当前 seed 用户：{target_user}, {neighbor_b_user}, {neighbor_c_user}, {cold_user}")
    finally:
        try:
            set_config(api, admin, DEFAULT)
        except Exception as e:
            print("恢复默认配置失败：", repr(e))
            c.check("恢复默认推荐配置与重算", False, repr(e))
        else:
            c.check("恢复默认推荐配置并重算（.40/.30/.20/.10，homeSize=10，threshold=20）", True)
    return c.summary()


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Failure as exc:
        print(f"\n第二轮接口验收中断：{exc.path} → code={exc.code} {exc.message}")
        sys.exit(2)
    except Exception as exc:
        print(f"\n第二轮验收脚本异常：{type(exc).__name__}: {exc}")
        sys.exit(2)
