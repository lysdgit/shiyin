#!/usr/bin/env python3
"""B站 CC/AI 字幕链路实测脚本(fix-1 修复验证)

用法:
    SESSDATA='你的SESSDATA值' python3 scripts/bili-subtitle-probe.py BV1fUUWzqE33 BV1wgpy69Ekz
    # 也可以传完整 cookie 串: COOKIE='SESSDATA=xxx; bili_jct=yyy' python3 scripts/bili-subtitle-probe.py ...

验证目标:
  1. AI 字幕文件名是否真的以 <aid><cid> 开头(硬校验基石假设)
  2. 双组合(老接口 aid+cid / WBI 签名)返回的字幕轨道与正文是否一致
  3. 无字幕视频各组合是否干净地返回空
  4. 错映射场景下文件名校验能否拦截
"""
import hashlib
import json
import os
import re
import sys
import time
import urllib.parse
import urllib.request

UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/89.0.4389.90 Safari/537.36 Edg/89.0.774.63")

# bilibili wbi mixin 表(2023-11 标准版,与 App 内一致)
MIXIN_TAB = [46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 49, 19, 1, 3,
             24, 52, 13, 42, 27, 41, 25, 28, 12, 55, 34, 21, 44, 7, 9,
             40, 6, 26, 29, 33, 30, 45, 51, 22, 38, 39, 35, 54, 11,
             36, 48, 4, 14, 5, 37, 43, 16, 20]


def http_get(url, cookie=None, referer=None, extra_headers=None):
    headers = {
        "User-Agent": UA,
        "Accept": "application/json, text/plain, */*",
        "Referer": referer or "https://www.bilibili.com/",
    }
    if extra_headers:
        headers.update(extra_headers)
    req = urllib.request.Request(url, headers=headers)
    if cookie:
        req.add_header("Cookie", cookie)
    with urllib.request.urlopen(req, timeout=15) as resp:
        return json.loads(resp.read().decode("utf-8"))


def get_cookie_header():
    if os.environ.get("COOKIE"):
        return os.environ["COOKIE"]
    sess = os.environ.get("SESSDATA")
    return f"SESSDATA={sess}" if sess else None


def get_wbi_keys(cookie):
    nav = http_get("https://api.bilibili.com/x/web-interface/nav", cookie)
    w = nav["data"]["wbi_img"]
    img = w["img_url"].rsplit("/", 1)[-1].split(".")[0]
    sub = w["sub_url"].rsplit("/", 1)[-1].split(".")[0]
    combined = img + sub
    # 与 App 一致:按 MIXIN_TAB 重排后取前 32 位,不是直接截前 32
    mixin = "".join(combined[i] for i in MIXIN_TAB)[:32]
    return mixin


def get_buvid():
    """获取匿名 buvid cookie(App 搜索必带,字幕组合也带)"""
    try:
        d = http_get("https://api.bilibili.com/x/frontend/finger/spi",
                     extra_headers={"User-Agent": UA,
                                    "Referer": "https://www.bilibili.com/"})
        b3 = d["data"]["b_3"]
        b4 = d["data"].get("b_4", "")
        return f"buvid3={b3}; buvid4={b4}"
    except Exception:
        return ""


def wbi_sign(params, mixin_key):
    params = dict(params)
    params["wts"] = str(int(time.time()))
    qs = "&".join(
        f"{k}={urllib.parse.quote(str(v), safe='')}".replace("+", "%20")
        for k, v in sorted(params.items())
    )
    filtered = re.sub(r"[!'()*]", "", qs)
    w_rid = hashlib.md5((filtered + mixin_key).encode()).hexdigest()
    return f"{filtered}&w_rid={w_rid}"


def video_info(bvid, cookie):
    url = f"https://api.bilibili.com/x/web-interface/view?bvid={bvid}"
    d = http_get(url, cookie)["data"]
    pages = d.get("pages") or []
    return {
        "bvid": d["bvid"], "aid": d["aid"], "title": d["title"],
        "cid": d["cid"], "pages": pages,
        "owner": d["owner"]["name"],
    }


def fetch_body(url):
    req = urllib.request.Request(url, headers={
        "User-Agent": UA,
        "Referer": "https://www.bilibili.com/",
    })
    with urllib.request.urlopen(req, timeout=15) as resp:
        parsed = json.loads(resp.read().decode("utf-8"))
    # AI 字幕响应是 {"body": [{from,to,content}]},不是裸数组
    body = parsed.get("body", parsed) if isinstance(parsed, dict) else parsed
    lines = []
    for seg in body:
        text = (seg.get("content") or "").strip()
        if text:
            lines.append(((seg.get("from") or 0) * 1000,
                          (seg.get("to") or 0) * 1000, text))
    lines.sort()
    return lines


def normalize_url(u):
    """协议相对路径 //host/... 与 http:// 统一升级 https://"""
    if u.startswith("http://"):
        return "https://" + u[7:]
    if u.startswith("//"):
        return "https:" + u
    if u.startswith("/"):
        return "https://hdslb.com" + u
    return u


def check_filename(subtitle_url, aid, cid):
    """返回 (host, 文件名, 是否以 aid+cid 开头, 是否数字开头)"""
    u = normalize_url(subtitle_url)
    host = u.split("://", 1)[1].split("/", 1)[0].split(":")[0].lower()
    base = u.split("?", 1)[0].rsplit("/", 1)[-1]
    if base.endswith(".json"):
        base = base[:-5]
    expected = f"{aid}{cid}"
    return (host, base, base.startswith(expected),
            base[:1].isdigit())


def test_bv(bvid, cookie):
    print(f"\n{'=' * 70}\n测试 {bvid}")
    info = video_info(bvid, cookie)
    aid, cid = info["aid"], info["cid"]
    print(f"  视频: {info['title']}  UP: {info['owner']}")
    print(f"  aid={aid} cid(P1)={cid} 分P数={len(info['pages'])}")
    logged_in = bool(cookie)
    print(f"  登录态: {'有' if logged_in else '无'}")

    # 与 App 一致:已登录四组合(WBI优先),未登录三组合
    combos = []
    if logged_in:
        combos = [
            ("WBI+buvid", True, False),
            ("老接口+buvid", False, False),
            ("WBI+仅登录Cookie", True, True),
            ("老接口+仅登录Cookie", False, True),
        ]
    else:
        combos = [
            ("WBI+buvid", True, False),
            ("老接口+buvid", False, False),
            ("老接口+无cookie", False, True),
        ]

    wbi_key = get_wbi_keys(cookie) if logged_in else None
    buvid = get_buvid()
    login_cookie = cookie
    full_cookie = "; ".join(filter(None, [buvid, cookie]))
    all_tracks = {}  # lan -> {combo: (url, body_lines)}

    for name, use_wbi, use_login_only in combos:
        if use_wbi:
            qs = wbi_sign({"bvid": bvid, "cid": str(cid), "subtitle": "1"}, wbi_key)
            url = f"https://api.bilibili.com/x/player/wbi/v2?{qs}"
        else:
            url = (f"https://api.bilibili.com/x/player/v2?"
                   f"aid={aid}&cid={cid}&subtitle=1")
        ck = login_cookie if use_login_only else full_cookie
        try:
            data = http_get(url, ck)["data"]
        except Exception as e:
            print(f"  [{name}] 请求失败: {e}")
            continue
        resp_bvid = data.get("bvid")
        resp_cid = data.get("cid")
        mismatch = (resp_bvid and resp_bvid != bvid) or \
                   (resp_cid and resp_cid != cid)
        subs = (data.get("subtitle") or {}).get("subtitles") or []
        need_login = data.get("need_login_subtitle")
        print(f"  [{name}] code=0 响应归属={'一致' if not mismatch else '不一致!'} "
              f"字幕轨道数={len(subs)} need_login={need_login}")
        for s in subs:
            lan = s.get("lan", "")
            if not s.get("subtitle_url"):
                print(f"    [{name}] 轨道 {lan}: 无 URL(占位,跳过)")
                continue
            if not s["subtitle_url"]:
                print(f"    [{name}] 轨道 {lan}: 空 URL(占位,跳过)")
                continue
            host, fname, prefix_ok, digit_start = check_filename(
                s["subtitle_url"], aid, cid)
            tag = "✓文件名归属正确" if prefix_ok else \
                  ("✗文件名带别的编号(错映射!)" if digit_start else "?文件名异常(非数字开头)")
            print(f"    [{name}] 轨道 {lan} ({s.get('lan_doc', '')}) "
                  f"host={host} 文件名={fname[:40]}... {tag}")
            body = []
            try:
                body = fetch_body(normalize_url(s["subtitle_url"]))
                span = (f"{body[0][0] / 1000:.1f}s ~ {max(l[1] for l in body) / 1000:.1f}s"
                        if body else "空")
                print(f"           正文 {len(body)} 行,时间跨度 {span}, "
                      f"首行: {body[0][2][:30] if body else '-'}")
            except Exception as e:
                print(f"           正文拉取失败: {e}")
            all_tracks.setdefault(lan, {})[name] = (s["subtitle_url"], body)

    # 跨组合一致性
    print(f"  --- 跨组合一致性 ---")
    for lan, per_combo in all_tracks.items():
        bodies = {c: b for c, (_, b) in per_combo.items()}
        fps = {c: hashlib.md5(
            (str(len(b)) + "".join(f"{a}-{t}:{x}" for a, t, x in b)).encode()
        ).hexdigest()[:10] for c, b in bodies.items()}
        same = len(set(fps.values())) == 1
        print(f"    {lan}: 指纹 {fps} {'一致' if same else '冲突!'}")

    if not all_tracks:
        print("  结论: 所有组合均无可用字幕轨道")


def main():
    bvs = sys.argv[1:] or ["BV1fUUWzqE33", "BV1wgpy69Ekz"]
    cookie = get_cookie_header()
    for bv in bvs:
        try:
            test_bv(bv, cookie)
        except Exception as e:
            print(f"\n{bv} 测试出错: {e}")


if __name__ == "__main__":
    main()
