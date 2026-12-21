#!/usr/bin/env python3
"""Agito 第一轮验收冒烟脚本（仅依赖 Python 3 标准库）。

用法：
    python scripts/acceptance_smoke.py --base http://127.0.0.1:8080

脚本通过真实 HTTP 接口验收，不直接改库；会注册带时间戳的临时账号，
因此请针对可丢弃的验收数据库运行（参见 docs/验收指南-第一轮.md）。
"""
from __future__ import annotations

import argparse
import json
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from dataclasses import dataclass
from typing import Any


@dataclass
class Failure(Exception):
    path: str
    code: Any
    message: str


class Api:
    def __init__(self, base: str, timeout: int = 30) -> None:
        self.base = base.rstrip("/") + "/api"
        self.timeout = timeout

    def call(self, method: str, path: str, data: Any = None, token: str | None = None,
             params: dict[str, Any] | None = None, expect: int = 0) -> Any:
        if params:
            path += ("&" if "?" in path else "?") + urllib.parse.urlencode(params)
        headers = {"Content-Type": "application/json"}
        if token:
            headers["Authorization"] = token
        raw = None if data is None else json.dumps(data, ensure_ascii=False).encode("utf-8")
        req = urllib.request.Request(self.base + path, data=raw, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as resp:
                body = json.loads(resp.read().decode("utf-8"))
        except urllib.error.HTTPError as e:
            raise Failure(path, e.code, e.read().decode("utf-8", "replace")) from e
        if body.get("code") != expect:
            raise Failure(path, body.get("code"), body.get("message") or str(body))
        return body.get("data")

    def login(self, username: str, password: str, expect: int = 0) -> dict[str, Any]:
        return self.call("POST", "/auth/login", {"username": username, "password": password}, expect=expect)


class Checker:
    def __init__(self) -> None:
        self.rows: list[tuple[bool, str, str]] = []

    def check(self, name: str, condition: bool, detail: str = "") -> None:
        self.rows.append((bool(condition), name, detail))
        print(("  PASS  " if condition else "  FAIL  ") + name + (f" — {detail}" if detail else ""))

    def expect_fail(self, api: Api, name: str, method: str, path: str, code: int,
                    data: Any = None, token: str | None = None, params: dict[str, Any] | None = None) -> None:
        try:
            api.call(method, path, data, token=token, params=params)
            self.check(name, False, "预期失败但返回了成功")
        except Failure as f:
            self.check(name, f.code == code, f"code={f.code}, message={f.message}")

    def summary(self) -> int:
        passed = sum(1 for ok, _, _ in self.rows if ok)
        print(f"\n结果：{passed}/{len(self.rows)} 项通过")
        if passed != len(self.rows):
            print("失败项：")
            for ok, name, detail in self.rows:
                if not ok:
                    print(" -", name, detail)
            return 1
        return 0


def register(api: Api, prefix: str) -> tuple[str, str]:
    username = prefix + str(int(time.time() * 1000))[-8:]
    data = api.call("POST", "/auth/register", {
        "username": username,
        "password": "Acceptance123",
        "nickname": "验收用户",
        "interestCodes": ["REXUE", "QIHUAN", "ZHIYU"],
    })
    return username, data["token"]


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--base", default="http://127.0.0.1:8080")
    parser.add_argument("--include-link-check", action="store_true", help="额外调用真实外链巡检（较慢）")
    args = parser.parse_args()
    api = Api(args.base, timeout=180 if args.include_link_check else 30)
    c = Checker()
    stamp = str(int(time.time()))

    print("\n[1] 游客只读链路与基础契约")
    interests = api.call("GET", "/auth/interests")
    c.check("游客可读取 12 类兴趣标签", len(interests) == 12, f"count={len(interests)}")
    home = api.call("GET", "/home/recommend")
    c.check("游客首页三栏目均有数据", all(home.get(k) for k in ("today", "guess", "newAnime")),
            f"today={len(home['today'])}, guess={len(home['guess'])}, newAnime={len(home['newAnime'])}")
    c.check("推荐卡片返回类型标签与评分", bool(home["today"][0].get("tag")) and home["today"][0].get("score") is not None,
            str({k: home["today"][0].get(k) for k in ("title", "tag", "score")}))
    suggestions = api.call("GET", "/anime/search", params={"keyword": "芙"})
    c.check("搜索联想返回芙莉莲", any("芙莉莲" in s for s in suggestions), str(suggestions))
    refreshed = api.call("POST", "/anime/refresh", params={"column": "today"})
    c.check("游客也可以使用换一批", bool(refreshed.get("today")), f"today={len(refreshed.get('today', []))}")
    detail_before = api.call("GET", "/anime/detail/1")
    sources = [x["sourceName"] for x in detail_before.get("scoreBoard", [])]
    c.check("详情保留四联评分卡（综合+三源，SITE 不单列）",
            sources.count("综合加权") == 1 and len([s for s in sources if s in ("DOUBAN", "BILI", "MAL")]) == 3 and "SITE" not in sources,
            str(sources))
    jump = api.call("POST", "/jump/1", params={"platform": "哔哩哔哩"})
    c.check("游客可经白名单跳转平台并拿到外链", str(jump.get("url", "")).startswith("https://"), jump.get("platformName", ""))

    print("\n[2] 筛选条件、关键词字段与补番候选")
    completed = api.call("GET", "/anime/list", params={"airStatus": 2, "pageSize": 100})
    narrowed = api.call("GET", "/anime/list", params={"airStatus": 2, "scoreFrom": 9, "episodeTo": 24, "pageSize": 100})
    c.check("评分≥9 且集数≤24 的结果全部满足条件",
            bool(narrowed["list"]) and all(float(x["totalScore"]) >= 9 and x["episodeCount"] <= 24 for x in narrowed["list"]),
            f"全量完结 {len(completed['list'])} 部 → 筛选后 {len(narrowed['list'])} 部")
    c.check("评分/集数筛选确实缩小结果集", len(narrowed["list"]) < len(completed["list"]))
    studio_hits = api.call("GET", "/anime/list", params={"keyword": "ufotable", "pageSize": 100})
    c.check("关键词可命中制作公司字段", {"鬼灭之刃", "Fate/Zero"} <= {x["title"] for x in studio_hits["list"]},
            str([x["title"] for x in studio_hits["list"]]))
    c.check("列表记录带类型标签可被卡片展示", all(x.get("tag") for x in narrowed["list"]),
            str([x.get("tag") for x in narrowed["list"][:3]]))

    print("\n[3] 注册校验、登录锁定与冷启动/缓存闭环")
    c.expect_fail(api, "弱密码（6 位）注册被拒", "POST", "/auth/register", 1001,
                  {"username": "weak" + stamp[-6:], "password": "123456", "interestCodes": ["REXUE", "QIHUAN", "ZHIYU"]})
    c.expect_fail(api, "不足 3 个兴趣标签注册被拒", "POST", "/auth/register", 1001,
                  {"username": "few" + stamp[-6:], "password": "Acceptance123", "interestCodes": ["REXUE"]})
    _, locked_user = register(api, "lock")
    for i in range(1, 5):
        try:
            api.login(locked_user, "WrongPass123")
            c.check(f"第 {i} 次密码错误提示剩余次数", False, "错误密码却登录成功")
        except Failure as f:
            c.check(f"第 {i} 次密码错误提示剩余次数", f.code == 2006 and str(i) in f.message, f.message)
    try:
        api.login(locked_user, "WrongPass123")
        c.check("第 5 次错误触发 30 分钟锁定", False, "第 5 次错误未被锁定")
    except Failure as f:
        c.check("第 5 次错误触发 30 分钟锁定", f.code == 2004 and "30" in f.message, f.message)
    api.login(locked_user, "Acceptance123", expect=2004)
    c.check("锁定期内即使密码正确也拒绝登录", True)

    admin_token = api.login("boss", "admin123")["token"]
    me_admin = api.call("GET", "/auth/me", token=admin_token)
    c.check("种子管理员可用文档密码登录且角色为 ADMIN", me_admin.get("isAdmin") is True, me_admin.get("username", ""))
    cfg = api.call("GET", "/admin/rec-config", token=admin_token)
    c.check("可读取空白/默认推荐配置", cfg and cfg.get("coldThreshold") is not None, str({k: cfg.get(k) for k in ("coldThreshold", "homeSize", "cacheMinutes")}))
    api.call("POST", "/admin/rec-config", {"coldThreshold": 1}, token=admin_token)
    _, tk = register(api, "main")
    cold1 = api.call("GET", "/home/recommend", token=tk)
    c.check("新用户行为为 0 时为冷启动", cold1.get("coldStart") is True)
    c.check("冷启动「猜你喜欢」命中注册兴趣标签",
            any(x.get("tag") in ("热血", "奇幻", "治愈") for x in cold1.get("guess", [])),
            str([x.get("tag") for x in cold1.get("guess", [])[:5]]))
    c.check("冷启动结果缓存可用", api.call("GET", "/home/recommend", token=tk).get("coldStart") is True)
    api.call("POST", "/action/follow/1", token=tk)
    warm = api.call("GET", "/home/recommend", token=tk)
    c.check("追番后推荐缓存即时失效并按新阈值升级（coldStart=false）", warm.get("coldStart") is False,
            f"coldStart={warm.get('coldStart')}")
    api.call("POST", "/admin/rec-config", {"coldThreshold": 20}, token=admin_token)
    restored = api.call("GET", "/admin/rec-config", token=admin_token)
    c.check("coldThreshold 配置真实持久化", restored.get("coldThreshold") == 20, str(restored.get("coldThreshold")))
    c.expect_fail(api, "四权重之和≠1 时保存被拒绝", "POST", "/admin/rec-config", 1001,
                  {"wProfile": 0.9, "wCf": 0.3, "wHot": 0.2, "wRandom": 0.1}, token=admin_token)

    print("\n[4] 追番日历与一键进度")
    follows = api.call("GET", "/action/follows", token=tk)
    row = next((x for x in follows["list"] if x["animeId"] == 1), None)
    c.check("追番列表返回 followStatus，周历可渲染", bool(row) and row.get("followStatus") == 1,
            str({k: row.get(k) for k in ("title", "followStatus", "weekday")}) if row else "missing")
    c.check("追番卡片带封面字段与周五更新日", row is not None and "coverUrl" in row and row.get("weekday") == 5)
    api.call("POST", "/action/follow/1/progress", params={"episode": 10}, token=tk)
    row = next(x for x in api.call("GET", "/action/follows", token=tk)["list"] if x["animeId"] == 1)
    c.check("一键确认进度 10/28 计算为 36%", row.get("currentEpisode") == 10 and row.get("progress") == 36,
            f"ep={row.get('currentEpisode')}, progress={row.get('progress')}%, followStatus={row.get('followStatus')}")
    c.expect_fail(api, "进度超过总集数被拒绝", "POST", "/action/follow/1/progress", 1001,
                  params={"episode": 999}, token=tk)
    api.call("POST", "/action/follow/1/progress", params={"episode": 28}, token=tk)
    row = next(x for x in api.call("GET", "/action/follows", token=tk)["list"] if x["animeId"] == 1)
    c.check("确认末集自动标记已看完", row.get("progress") == 100 and row.get("followStatus") == 2 and row.get("isNew") is False)
    api.call("POST", "/action/follow/1/progress", params={"episode": 10}, token=tk)
    row = next(x for x in api.call("GET", "/action/follows", token=tk)["list"] if x["animeId"] == 1)
    c.check("回退进度后恢复追番中", row.get("followStatus") == 1 and row.get("progress") == 36)

    print("\n[5] 评分回流、防重复计数与补番清单")
    before_rating = api.call("GET", "/anime/detail/1")
    api.call("POST", "/action/rate/1", params={"score": 7.5}, token=tk)
    after_rating = api.call("GET", "/anime/detail/1")
    c.check("首次评分参与综合分重算（7.5 分 → 9.3）",
            str(before_rating["totalScore"]) == "9.5" and str(after_rating["totalScore"]) == "9.3",
            f"{before_rating['totalScore']} → {after_rating['totalScore']}")
    c.check("首次评分人数 +1", after_rating["ratingCount"] == before_rating["ratingCount"] + 1,
            f"{before_rating['ratingCount']} → {after_rating['ratingCount']}")
    my_rating = next(x for x in api.call("GET", "/action/ratings", token=tk)["list"] if x["animeId"] == 1)
    c.check("我的评分记录为 7.5", str(my_rating["myScore"]) == "7.5", str(my_rating["myScore"]))
    api.call("POST", "/action/rate/1", params={"score": 8.5}, token=tk)
    updated = api.call("GET", "/anime/detail/1")
    c.check("修改评分重算综合分且人数不重复累加",
            str(updated["totalScore"]) == "9.4" and updated["ratingCount"] == after_rating["ratingCount"],
            f"score={updated['totalScore']}, count={updated['ratingCount']}")
    me = api.call("GET", "/auth/me", token=tk)
    c.check("评分/追番行为计数回写（2 条）", me.get("behaviorCount") == 2, str(me.get("behaviorCount")))

    after_seen = api.call("GET", "/anime/list", token=tk, params={
        "airStatus": 2, "scoreFrom": 8, "excludeSeen": True, "pageSize": 100
    })
    c.check("补番候选在后端排除已评分作品", 1 not in {x["id"] for x in after_seen["list"]},
            f"候选 {len(after_seen['list'])} 部")
    filtered = api.call("GET", "/anime/list", token=tk, params={
        "airStatus": 2, "scoreFrom": 9, "episodeTo": 24, "excludeSeen": True, "pageSize": 100
    })
    c.check("已评分/集数/评分可组合过滤", all(x["id"] != 1 and float(x["totalScore"]) >= 9 and x["episodeCount"] <= 24 for x in filtered["list"]))
    api.call("POST", "/action/catchup/6", token=tk)
    catchup = api.call("GET", "/action/catchup", token=tk)
    c.check("加入补番清单后横幅统计待补 1 部", catchup["banner"]["total"] == 1 and catchup["banner"]["done"] == 0,
            str(catchup["banner"]))
    api.call("POST", "/action/catchup/6/done", params={"dropped": False}, token=tk)
    catchup = api.call("GET", "/action/catchup", token=tk)
    c.check("标记完成：完成 1/1、100%、时长按 12集×24min=4.8小时",
            catchup["banner"]["done"] == 1 and catchup["banner"]["percent"] == 100 and catchup["banner"]["minutes"] == 288,
            str(catchup["banner"]))
    after_done = api.call("GET", "/anime/list", token=tk, params={
        "airStatus": 2, "scoreFrom": 8, "excludeSeen": True, "pageSize": 100
    })
    c.check("补完作品从候选自动排除", 6 not in {x["id"] for x in after_done["list"]})
    api.call("POST", "/action/catchup/9", token=tk)
    api.call("POST", "/action/catchup/9/done", params={"dropped": True}, token=tk)
    catchup = api.call("GET", "/action/catchup", token=tk)
    c.check("弃番不计入进度：仍 1/1、弃番 1 部", catchup["banner"]["done"] == 1 and catchup["banner"]["total"] == 1 and catchup["banner"]["dropped"] == 1,
            str(catchup["banner"]))
    c.expect_fail(api, "评分越界返回 1001", "POST", "/action/rate/1", 1001, params={"score": 11}, token=tk)

    print("\n[6] 后台编辑、平台修复与巡检注入")
    title = "验收测试番剧" + stamp[-5:]
    api.call("POST", "/admin/anime", {
        "title": title, "alias": "smoke test", "year": 2026, "region": "中国",
        "airStatus": 2, "state": 0, "episodeCount": 12, "duration": "24min", "studio": "验收工作室"
    }, token=admin_token)
    listed = api.call("GET", "/admin/anime", token=admin_token, params={"keyword": title, "pageSize": 10})
    created = next(x for x in listed["list"] if x["title"] == title)
    c.check("后台新增待审核番剧成功", created["state"] == 0 and created["id"] > 0, f"id={created['id']}")
    hidden = None
    try:
        hidden = api.call("GET", f"/anime/detail/{created['id']}")
    except Failure as f:
        hidden = {"code": f.code}
    c.check("待审核番剧不对外公开", hidden.get("code") == 3001, str(hidden))
    edit_data = api.call("GET", f"/admin/anime/{created['id']}", token=admin_token)
    c.check("管理端可回显待审核番剧", edit_data.get("title") == title and edit_data.get("state") == 0)
    api.call("POST", "/admin/platform", params={"animeId": created["id"], "platformName": "哔哩哔哩",
              "url": "https://search.bilibili.com/all?keyword=smoke"}, token=admin_token)
    edit_data = api.call("GET", f"/admin/anime/{created['id']}", token=admin_token)
    platform = edit_data["platforms"][0]
    c.check("新增平台成功后获得真实 id", bool(platform.get("id")) and platform.get("platformName") == "哔哩哔哩", str(platform.get("id")))
    api.call("POST", f"/admin/platform/{platform['id']}/fix", params={"platformName": "腾讯视频", "url": "https://v.qq.com/"}, token=admin_token)
    edit_data = api.call("GET", f"/admin/anime/{created['id']}", token=admin_token)
    c.check("修复链接同时更新平台名与 URL", edit_data["platforms"][0]["platformName"] == "腾讯视频" and edit_data["platforms"][0]["url"] == "https://v.qq.com/")
    c.expect_fail(api, "修复链接拒绝非白名单平台", "POST", f"/admin/platform/{platform['id']}/fix", 1001,
                  params={"platformName": "盗版站", "url": "https://evil.example/"}, token=admin_token)
    c.expect_fail(api, "普通用户访问管理端被拒（2003）", "GET", "/admin/overview", 2003, token=tk)
    suggest_title = "验收求上架" + stamp[-5:]
    api.call("POST", "/action/suggest", {
        "title": suggest_title, "alias": "smoke suggestion", "platformName": "哔哩哔哩",
        "platformUrl": "https://www.bilibili.com/video/BV1smoke" + stamp[-5:], "note": "验收脚本提交"
    }, token=tk)
    reviews = api.call("GET", "/admin/review", token=admin_token)["list"]
    c.check("用户求上架进入人工审核队列并带提交人", any(x.get("platformName") == "哔哩哔哩" and x.get("submitter", {}).get("username") == me.get("username") for x in reviews))
    overview = api.call("GET", "/admin/overview", token=admin_token)
    c.check("运营概览返回失效链接与待审核统计", overview.get("invalidLinks", 0) >= 1 and overview.get("pendingReview", 0) >= 1, str(overview))
    if args.include_link_check:
        result = api.call("POST", "/admin/platform/check", token=admin_token)
        c.check("后台链接巡检接口可注入执行并返回失效数", result.get("invalid") == result.get("invalidCount"), str(result))

    print("\n[7] 可选真实巡检未启用" if not args.include_link_check else "\n[7] 真实巡检已完成")
    return c.summary()


if __name__ == "__main__":
    try:
        sys.exit(main())
    except Failure as exc:
        print(f"\n接口验收中断：{exc.path} → code={exc.code} {exc.message}")
        sys.exit(2)
    except Exception as exc:
        print(f"\n验收脚本异常：{type(exc).__name__}: {exc}")
        sys.exit(2)
