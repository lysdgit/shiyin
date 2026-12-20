#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
拾音 CC/AI 字幕接口本地测试脚本（和 App 里 BiliApi.getSubtitles 同一套逻辑）

不用手写 Cookie：不传 --cookie 时自动走 B站扫码登录（和拾音 App 设置页
扫码登录相同的官方 passport 二维码接口），用 B站 App 扫码确认后自动拿到
登录 Cookie 并继续查字幕。Cookie 只在本机内存使用，不打印、不落盘。

原理：
  1. （可选）扫码登录：
     GET https://passport.bilibili.com/x/passport-login/web/qrcode/generate
       -> data.url（二维码内容）+ data.qrcode_key
     GET https://passport.bilibili.com/x/passport-login/web/qrcode/poll?qrcode_key=..
       -> data.code: 86101 未扫码 / 86090 已扫码待确认 / 86038 已过期 / 0 登录成功
       成功时响应 Set-Cookie 带 SESSDATA / bili_jct / DedeUserID 等
  2. 拿视频信息：GET https://api.bilibili.com/x/web-interface/view?bvid=BVxxx
     得到 aid 和每P的 cid
  3. 拿字幕列表：GET https://api.bilibili.com/x/player/v2?aid=..&cid=..
     返回 data.subtitle.subtitles[]，每条有 lan（语言）和 subtitle_url
     - lan = "ai-zh"  -> B站AI自动识别字幕（需要登录，未登录一般不下发）
     - lan = "zh-CN" 等 -> UP主上传的CC字幕（未登录也能拿）
  4. 请求 subtitle_url，得到 {"body":[{"from":秒,"to":秒,"content":"..."}]}

用法：
  pip install requests            # 必需
  pip install qrcode              # 可选：装了就在终端直接显示二维码
  python scripts/bili-cc-subtitle-test.py BV1xxxxxxxxx            # 自动扫码登录
  python scripts/bili-cc-subtitle-test.py BV1xxxxxxxxx --p 2      # 查第2P
  python scripts/bili-cc-subtitle-test.py BV1xxxxxxxxx --no-login # 不登录（只测CC）
  python scripts/bili-cc-subtitle-test.py BV1xxxxxxxxx --cookie "SESSDATA=..; bili_jct=..; DedeUserID=.."
  python scripts/bili-cc-subtitle-test.py BV1xxxxxxxxx --save-cookie cookie.txt
      # 扫码后把 Cookie 存到本地文件，下次 --cookie-file cookie.txt 复用
  python scripts/bili-cc-subtitle-test.py BV1xxxxxxxxx --cookie-file cookie.txt

Cookie 只在自己电脑用，别外传、别发给任何人。
"""
import argparse
import sys
import time
import webbrowser
from urllib.parse import parse_qs, urlparse

import requests

UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
      "(KHTML, like Gecko) Chrome/120.0 Safari/537.36")
PASSPORT = "https://passport.bilibili.com/x/passport-login/web/qrcode"


def headers(cookie=""):
    h = {"User-Agent": UA, "Referer": "https://www.bilibili.com/"}
    if cookie:
        h["Cookie"] = cookie
    return h


def get_json(url, cookie=""):
    r = requests.get(url, headers=headers(cookie), timeout=10)
    r.raise_for_status()
    return r.json()


def show_qrcode(url):
    """终端显示二维码（qrcode 库可选）；没有就打印链接并尝试开浏览器。"""
    try:
        import qrcode
        qr = qrcode.QRCode(border=1)
        qr.add_data(url)
        qr.make()
        qr.print_ascii(invert=True)
        print("用 B站 App 扫上面的二维码登录（或打开链接扫码）。")
    except ImportError:
        print("未装 qrcode 库（pip install qrcode 可在终端显示二维码）。")
        print("登录链接:", url)
        print("正在尝试用浏览器打开，打开后用 B站 App 扫页面上的二维码；"
              "打不开就把链接复制到浏览器。")
        try:
            webbrowser.open(url)
        except Exception:
            pass


def qr_login(timeout=180):
    """扫码登录，成功返回 Cookie 字符串；失败返回空字符串。"""
    gen = get_json(f"{PASSPORT}/generate")
    if gen.get("code") != 0:
        print("生成登录二维码失败:", gen.get("message"))
        return ""
    data = gen.get("data") or {}
    url, key = data.get("url"), data.get("qrcode_key")
    if not url or not key:
        print("生成登录二维码失败：响应缺少 url/qrcode_key")
        return ""
    show_qrcode(url)

    session = requests.Session()
    deadline = time.time() + timeout
    scanned = False
    while time.time() < deadline:
        time.sleep(2)
        r = session.get(f"{PASSPORT}/poll", params={"qrcode_key": key},
                        headers=headers(), timeout=10)
        r.raise_for_status()
        body = r.json()
        code = (body.get("data") or {}).get("code")
        if code == 0:
            # 登录成功：Cookie 在 Set-Cookie 里，个别情况在 data.url 参数里
            jar = {c.name: c.value for c in session.cookies}
            cross = (body.get("data") or {}).get("url") or ""
            for name, values in parse_qs(urlparse(cross).query).items():
                if values and name not in jar:
                    jar[name] = values[0]
            keep = ["SESSDATA", "bili_jct", "DedeUserID",
                    "DedeUserID__ckMd5", "sid"]
            cookie = "; ".join(f"{k}={jar[k]}" for k in keep if jar.get(k))
            if cookie:
                print("扫码登录成功。")
                return cookie
            print("扫码已确认，但没拿到 Cookie，继续以未登录状态查。")
            return ""
        if code == 86090 and not scanned:
            scanned = True
            print("已扫码，请在 B站 App 里点确认登录…")
        elif code == 86038:
            print("二维码已过期，重新运行脚本再扫。")
            return ""
        elif code not in (86101, 86090):
            print("扫码登录异常:", (body.get("data") or {}).get("message"), code)
            return ""
    print("扫码超时，继续以未登录状态查。")
    return ""


def main():
    ap = argparse.ArgumentParser(description="B站CC/AI字幕接口测试（默认扫码登录）")
    ap.add_argument("bvid", help="视频BV号，如 BV1xxxxxxxxx")
    ap.add_argument("--cookie", default="",
                    help="手动登录Cookie；不传则自动扫码登录")
    ap.add_argument("--cookie-file", default="",
                    help="从本地文件读 Cookie（配合 --save-cookie 复用）")
    ap.add_argument("--save-cookie", default="",
                    help="扫码登录后把 Cookie 存到这个本地文件（默认不存）")
    ap.add_argument("--no-login", action="store_true",
                    help="不扫码登录，未登录查（AI字幕一般拿不到）")
    ap.add_argument("--p", type=int, default=1, help="分P序号，默认1")
    args = ap.parse_args()

    cookie = args.cookie.strip()
    if not cookie and args.cookie_file:
        try:
            with open(args.cookie_file, encoding="utf-8") as f:
                cookie = f.read().strip()
        except OSError as e:
            print("读 Cookie 文件失败:", e)
    if not cookie and not args.no_login:
        cookie = qr_login()
        if cookie and args.save_cookie:
            with open(args.save_cookie, "w", encoding="utf-8") as f:
                f.write(cookie)
            print(f"Cookie 已存到 {args.save_cookie}（自己保管，别外传）。")

    # 1. 视频信息 -> aid / cid（按BV号查，分P精确取cid）
    view = get_json(f"https://api.bilibili.com/x/web-interface/view?bvid={args.bvid}",
                    cookie)
    if view.get("code") != 0:
        print("拿视频信息失败:", view.get("message"))
        sys.exit(1)
    data = view["data"]
    aid = data["aid"]
    pages = data.get("pages") or []
    page = next((pg for pg in pages if pg.get("page") == args.p), None)
    if page is None and pages:
        print(f"这个视频共{len(pages)}P，没有第{args.p}P。")
        sys.exit(1)
    cid = page["cid"] if page else data["cid"]
    print(f"标题: {data['title']}\naid={aid} cid={cid} 共{len(pages)}P，查第{args.p}P")

    # 2. 字幕列表
    player = get_json(f"https://api.bilibili.com/x/player/v2?aid={aid}&cid={cid}",
                      cookie)
    if player.get("code") != 0:
        print("拿字幕列表失败:", player.get("message"),
              "（code=-101 是未登录，AI字幕需要扫码登录）")
        sys.exit(1)
    subs = ((player.get("data") or {}).get("subtitle") or {}).get("subtitles") or []
    subs = [s for s in subs if s.get("subtitle_url")]
    if not subs:
        print("这个视频没有下发任何字幕。")
        if not cookie:
            print("提示：未登录时 AI字幕(ai-zh)一般不下发；去掉 --no-login 扫码再试。")
        return
    print("可用字幕轨道:")
    for s in subs:
        print(f"  lan={s.get('lan')}  {s.get('lan_doc')}")

    # 优先 ai-zh，其次中文CC，再随便第一条（和App一致）
    pick = next((s for s in subs if s.get("lan") == "ai-zh"), None) \
        or next((s for s in subs if (s.get("lan") or "").startswith("zh")), None) \
        or subs[0]
    url = pick["subtitle_url"]
    if url.startswith("//"):
        url = "https:" + url
    print(f"\n选用: lan={pick.get('lan')}\n字幕地址: {url}")

    # 3. 字幕时间轴
    body = get_json(url, cookie).get("body") or []
    print(f"共 {len(body)} 句，前10句:")
    for line in body[:10]:
        print(f"  [{line['from']:7.2f}s -> {line['to']:7.2f}s] {line['content']}")


if __name__ == "__main__":
    main()
