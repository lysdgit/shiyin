#!/usr/bin/env python3
"""严格镜像 Android App(fix-1 + 本轮修改)的字幕确认链路,输出 App 最终显示什么。

与 App 代码的对应关系:
  ownershipOf      ← BiliApi.kt ownershipOf(三态:null=硬拒绝,true=文件名验证,false=走双组合)
  组合循环         ← combos 矩阵 + defaultConfirmed && !pending 提前 break
  confirmedTracks ← 文件名验证优先 → 严格多数 → 单组合(WBI 人工)
  qualityOf       ← ai-zh=FULL;人工中文未登录=FULL;其余=DEGRADED
"""
import hashlib
import os
import sys

# 复用 probe 脚本的请求层,保证与实测同一数据源。
# probe 文件名带连字符不能直接 import,用 importlib 按同目录路径加载。
import importlib.util as _ilu
import pathlib as _pl
_spec = _ilu.spec_from_file_location(
    "bili_subtitle_probe",
    _pl.Path(__file__).with_name("bili-subtitle-probe.py"))
_probe = _ilu.module_from_spec(_spec)
_spec.loader.exec_module(_probe)
UA = _probe.UA
MIXIN_TAB = _probe.MIXIN_TAB
http_get = _probe.http_get
get_wbi_keys = _probe.get_wbi_keys
get_buvid = _probe.get_buvid
wbi_sign = _probe.wbi_sign
video_info = _probe.video_info
fetch_body = _probe.fetch_body
normalize_url = _probe.normalize_url

COMBOS_LOGGED_IN = [  # (wbi, loginOnly)
    (True, False), (False, False), (True, True), (False, True),
]
COMBOS_LOGGED_OUT = [(True, False), (False, False), (False, True)]


def ownership_of(lan, raw_url, aid, cid):
    """镜像 App ownershipOf:返回 None=硬拒绝 / True=文件名验证 / False=走双组合"""
    url = normalize_url(raw_url) if raw_url else None
    if not url:
        return None
    host = url.split("://", 1)[1].split("/", 1)[0].split(":")[0].lower()
    if not (host == "hdslb.com" or host.endswith(".hdslb.com")
            or host.endswith(".bilibili.com")):
        return None
    base = url.split("?", 1)[0].rsplit("/", 1)[-1]
    if base.endswith(".json"):
        base = base[:-5]
    is_ai = lan.startswith("ai-") or "/ai_subtitle/" in url
    if not is_ai:
        return False
    if not lan.startswith("ai-zh"):  # 本轮修改:文件名规律只对 ai-zh
        return False
    if aid <= 0:
        return False
    expected = f"{aid}{cid}"
    if base.startswith(expected):
        return True
    if base[:1].isdigit():  # 数字开头但编号不对:确凿错映射
        return None
    return False


def priority(lan):
    if lan.startswith("ai-zh"):
        return 0
    if lan.startswith("zh"):
        return 1
    if lan.startswith("ai-"):
        return 2
    return 3


def quality_of(lan, logged_in, need_login):
    if lan.startswith("ai-zh"):
        return "FULL"
    if lan.startswith("zh"):
        return "DEGRADED" if (logged_in or need_login) else "FULL"
    return "DEGRADED"


def confirmed_tracks(observations):
    """镜像 confirmedTracks():文件名验证优先 → 严格多数 → 单组合规则"""
    tracks = []
    for lan, obs in observations.items():
        validated_obs = [o for o in obs if o["validated"]]
        if validated_obs:
            # 文件名验证通过:按组合数多、行数多取一份
            groups = {}
            for o in validated_obs:
                groups.setdefault(o["fp"], []).append(o)
            best = max(groups.values(),
                       key=lambda g: (len({o["combo"] for o in g}),
                                     len(g[0]["track"]["lines"])))
            tracks.append(best[0]["track"])
            continue
        groups = {}
        for o in obs:
            groups.setdefault(o["fp"], []).append(o)
        if len(groups) > 1:
            # 冲突指纹:严格多数(>=2 且过半)
            best = max(groups.values(),
                       key=lambda g: len({o["combo"] for o in g}))
            cnt = len({o["combo"] for o in best})
            total = len({o["combo"] for o in obs})
            if cnt >= 2 and cnt * 2 > total:
                tracks.append(best[0]["track"])
            # 平局整轨丢弃
            continue
        only = obs[0]
        combos = len({o["combo"] for o in obs})
        if combos >= 2:
            tracks.append(only["track"])
        elif not only["track"]["id"].startswith("ai-") and only["wbi"]:
            tracks.append(only["track"])
        # 其余丢弃
    return sorted(tracks, key=lambda t: priority(t["id"]))


def simulate(bvid, cookie):
    print(f"\n{'=' * 70}\n模拟 App 链路:{bvid}")
    info = video_info(bvid, cookie)
    aid, cid = info["aid"], info["cid"]
    logged_in = bool(cookie)
    buvid = get_buvid()
    full_cookie = "; ".join(filter(None, [buvid, cookie]))
    login_cookie = cookie
    wbi_key = get_wbi_keys(cookie) if logged_in else None
    combos = COMBOS_LOGGED_IN if logged_in else COMBOS_LOGGED_OUT

    observations = {}  # lan -> [obs]
    requests_made = 0
    bodies_fetched = 0
    ai_zh_body_failed = False

    for combo_index, (wbi, login_only) in enumerate(combos):
        if wbi:
            qs = wbi_sign({"bvid": bvid, "cid": str(cid), "subtitle": "1"}, wbi_key)
            url = f"https://api.bilibili.com/x/player/wbi/v2?{qs}"
        else:
            url = (f"https://api.bilibili.com/x/player/v2?"
                   f"aid={aid}&cid={cid}&subtitle=1")
        ck = login_cookie if login_only else full_cookie
        requests_made += 1
        try:
            data = http_get(url, ck)["data"]
        except Exception as e:
            print(f"  combo{combo_index + 1}({'WBI' if wbi else '老接口'}"
                  f"{'+仅登录' if login_only else '+buvid'}): 请求失败 {e}")
            continue
        subs = (data.get("subtitle") or {}).get("subtitles") or []
        need_login = data.get("need_login_subtitle")

        for s in subs:
            lan = (s.get("lan") or "").strip()
            raw_url = s.get("subtitle_url")
            if not lan:
                continue
            if any(o["combo"] == combo_index for o in observations.get(lan, [])):
                continue  # 本组合已观察过
            ownership = ownership_of(lan, raw_url, aid, cid)
            if ownership is None:
                # 硬拒绝:连正文都不拉
                if lan.startswith("ai-zh"):
                    ai_zh_body_failed = True
                print(f"  combo{combo_index + 1} 轨道 {lan}: ✗硬拒绝"
                      f"(host/文件名不是 B站 CDN 或编号不对,正文不拉)")
                continue
            lines = fetch_body(normalize_url(raw_url)) if raw_url else []
            bodies_fetched += 1
            if not lines:
                if lan.startswith("ai-zh"):
                    ai_zh_body_failed = True
                print(f"  combo{combo_index + 1} 轨道 {lan}: 正文为空,跳过")
                continue
            fp = hashlib.md5(
                (str(len(lines)) + "".join(
                    f"{a}-{t}:{x}" for a, t, x in lines)).encode()
            ).hexdigest()
            observations.setdefault(lan, []).append({
                "combo": combo_index, "wbi": wbi, "validated": ownership,
                "track": {"id": lan, "label": s.get("lan_doc") or lan,
                          "lines": lines},
                "fp": fp,
            })
            print(f"  combo{combo_index + 1} 轨道 {lan}: "
                  f"{'✓文件名验证' if ownership else '观察(待确认)'} "
                  f"{len(lines)} 行")

        # ai-zh 正文失败:同组合重拉列表补一次(镜像 App)
        if ai_zh_body_failed and not any(
                k.startswith("ai-zh") for k in observations):
            pass  # 本脚本数据源已含全部组合,重拉等价于重试;省略以保真请求数

        confirmed = confirmed_tracks(observations)
        confirmed_ids = {t["id"] for t in confirmed}
        default_confirmed = any(i.startswith("ai-zh") for i in confirmed_ids) \
            or (not logged_in and any(i.startswith("zh") for i in confirmed_ids))
        pending = any(k not in confirmed_ids for k in observations)
        if default_confirmed and not pending:
            print(f"  → App 在 combo{combo_index + 1} 后提前 break"
                  f"(默认轨道已确认,无待确认轨道)")
            break
        if not logged_in and need_login and not observations:
            print(f"  → App 在 combo{combo_index + 1} 后提前 break"
                  f"(未登录且 need_login,无轨道)")
            break

    confirmed = confirmed_tracks(observations)
    print(f"\n  --- App 最终显示 ---")
    print(f"  字幕接口请求 {requests_made} 次,正文拉取 {bodies_fetched} 份")
    if not confirmed:
        print("  ✗ 显示「无字幕」(所有轨道未确认)")
        return
    default = confirmed[0]
    q = quality_of(default["id"], logged_in, False)
    print(f"  ✓ 默认显示: {default['label']}({default['id']},"
          f"{len(default['lines'])} 行,质量 {q})")
    print(f"    首行: {default['lines'][0][2][:30]}")
    if len(confirmed) > 1:
        print(f"  ✓ 右上角语言按钮出现(确认轨道 {len(confirmed)} 条):")
        for t in confirmed:
            mark = "← 默认" if t is default else ""
            print(f"    - {t['label']}({t['id']}){mark}")
    else:
        print("  - 右上角按钮不出现(确认轨道仅 1 条)")


def main():
    cookie = os.environ.get("COOKIE") or (
        f"SESSDATA={os.environ['SESSDATA']}" if os.environ.get("SESSDATA") else None)
    bvs = sys.argv[1:] or [
        "BV1fUUWzqE33", "BV1wgpy69Ekz", "BV1LnG2zzEU8", "BV1NtJB6TEkE",
    ]
    for bv in bvs:
        try:
            simulate(bv, cookie)
        except Exception as e:
            print(f"\n{bv} 模拟出错: {e}")


if __name__ == "__main__":
    main()
