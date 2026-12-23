#!/usr/bin/env python3
"""
IOOI 情绪蛋 — 树莓派（Linux）Python 硬件端模拟客户端

设计目标：
1. 零第三方依赖（仅使用 Python 3 标准库），树莓派 Raspberry Pi OS / Ubuntu / Windows 开箱即跑；
2. 真实复现边云协同双认证链路：
   - 用户态（App/配网端）用 JWT 注册、登录、绑定新情绪蛋、查询状态、撤销设备；
   - 硬件态（树莓派端）将绑定得到的一次性 `egg_...` 凭证落盘保存（Linux 自动收紧为 0600 权限），
     后续所有情绪上报与陪伴对话仅携带 `Authorization: Bearer egg_...`。
3. 预留 Step 1.5 的 `upload` 命令，可直接演练“断网重传幂等（相同 event_id）”与“篡改重传 409 冲突”。
"""

import argparse
import json
import os
import stat
import sys
import urllib.error
import urllib.request
import uuid
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Dict, Optional, Tuple

# 统一采用 Asia/Shanghai (+08:00) 时区，与后端 docs/API.md 契约保持一致
SHANGHAI_TZ = timezone(timedelta(hours=8))
DEFAULT_STATE_FILE = Path.home() / ".iooi_egg_state.json"


def load_state(state_path: Path) -> Dict[str, Any]:
    """读取本地保存的配网状态（后端地址、用户 JWT、设备 ID 与一次性设备凭证）。"""
    if not state_path.exists():
        return {}
    return json.loads(state_path.read_text(encoding="utf-8"))


def save_state(state_path: Path, state: Dict[str, Any]) -> None:
    """持久化配网状态；在树莓派/Linux 上自动设置 0600 权限，防止同机其他用户读取设备凭证。"""
    state_path.parent.mkdir(parents=True, exist_ok=True)
    state_path.write_text(json.dumps(state, ensure_ascii=False, indent=2), encoding="utf-8")
    if os.name == "posix":
        os.chmod(state_path, stat.S_IRUSR | stat.S_IWUSR)


def http_json(
    base_url: str,
    method: str,
    path: str,
    payload: Optional[Dict[str, Any]] = None,
    bearer_token: Optional[str] = None,
    timeout: float = 10.0,
) -> Tuple[int, Dict[str, str], Any]:
    """发送 HTTP JSON 请求，返回 (状态码, 响应头字典, 解析后的响应体)。"""
    url = base_url.rstrip("/") + path
    headers = {"Accept": "application/json"}
    data = None
    if payload is not None:
        headers["Content-Type"] = "application/json; charset=utf-8"
        data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    if bearer_token:
        headers["Authorization"] = f"Bearer {bearer_token}"

    req = urllib.request.Request(url=url, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8")
            body = json.loads(raw) if raw.strip() else None
            return resp.status, dict(resp.headers.items()), body
    except urllib.error.HTTPError as err:
        raw = err.read().decode("utf-8", errors="replace")
        try:
            body = json.loads(raw) if raw.strip() else None
        except json.JSONDecodeError:
            body = raw
        return err.code, dict(err.headers.items()), body


def print_result(title: str, status: int, body: Any, headers: Optional[Dict[str, str]] = None) -> None:
    """格式化打印接口响应，便于在树莓派终端直观观察状态码与返回 JSON。"""
    print(f"=== {title} ===")
    print(f"HTTP {status}")
    if headers and "Cache-Control" in headers:
        print(f"Cache-Control: {headers['Cache-Control']}")
    if body is not None:
        print(json.dumps(body, ensure_ascii=False, indent=2))
    print()


def cmd_health(args: argparse.Namespace, state: Dict[str, Any]) -> int:
    """探活后端 /healthz，检查 PostgreSQL 与 Redis 健康分级状态。"""
    status, _, body = http_json(args.base_url, "GET", "/healthz")
    print_result("健康探活 GET /healthz", status, body)
    return 0 if status == 200 else 1


def cmd_register(args: argparse.Namespace, state: Dict[str, Any]) -> int:
    """模拟 App 端注册用户账号。"""
    status, _, body = http_json(
        args.base_url,
        "POST",
        "/user/register",
        payload={"username": args.username, "email": args.email, "password": args.password},
    )
    print_result("用户注册 POST /user/register", status, body)
    return 0 if status in (200, 409) else 1


def cmd_login(args: argparse.Namespace, state: Dict[str, Any]) -> int:
    """模拟 App 端登录并保存用户 JWT 到本地状态文件。"""
    status, _, body = http_json(
        args.base_url,
        "POST",
        "/user/login",
        payload={"username": args.username, "password": args.password},
    )
    print_result("用户登录 POST /user/login", status, body)
    if status == 200 and isinstance(body, dict) and "token" in body:
        state["base_url"] = args.base_url
        state["user_jwt"] = body["token"]
        save_state(args.state_file, state)
        print(f"[OK] 已保存用户 JWT 至 {args.state_file}")
        return 0
    return 1


def cmd_bind(args: argparse.Namespace, state: Dict[str, Any]) -> int:
    """用用户 JWT 绑定一台新情绪蛋，保存服务端唯一一次返回的明文 egg_... 凭证。"""
    jwt = state.get("user_jwt")
    if not jwt:
        print("[ERROR] 尚未登录，请先运行 login 子命令获取用户 JWT。", file=sys.stderr)
        return 1

    status, headers, body = http_json(
        args.base_url,
        "POST",
        "/api/devices",
        payload={"name": args.name},
        bearer_token=jwt,
    )
    print_result("绑定情绪蛋 POST /api/devices", status, body, headers=headers)
    if status == 201 and isinstance(body, dict):
        state["base_url"] = args.base_url
        state["device_id"] = body["device_id"]
        state["device_token"] = body["device_token"]
        save_state(args.state_file, state)
        print(f"[OK] 已将设备 ID={body['device_id']} 及一次性 device_token 安全写入 {args.state_file}")
        return 0
    return 1


def cmd_status(args: argparse.Namespace, state: Dict[str, Any]) -> int:
    """用用户 JWT 查询指定设备的在线与撤销状态。"""
    jwt = state.get("user_jwt")
    device_id = args.device_id or state.get("device_id")
    if not jwt or not device_id:
        print("[ERROR] 缺少 user_jwt 或 device_id，请先执行 login 与 bind。", file=sys.stderr)
        return 1

    status, _, body = http_json(
        args.base_url,
        "GET",
        f"/api/devices/{device_id}/status",
        bearer_token=jwt,
    )
    print_result(f"设备状态 GET /api/devices/{device_id}/status", status, body)
    return 0 if status == 200 else 1


def cmd_verify_auth(args: argparse.Namespace, state: Dict[str, Any]) -> int:
    """
    验证双认证安全边界：
    用设备 egg_... 凭证请求用户专属接口 GET /api/devices/{id}/status：
    - 若设备未撤销：认证通过为 ROLE_DEVICE，但因无 ROLE_USER 权限返回 403 FORBIDDEN；
    - 若设备已撤销：认证直接失败，返回 401 UNAUTHORIZED。
    """
    device_token = state.get("device_token")
    device_id = args.device_id or state.get("device_id")
    if not device_token or not device_id:
        print("[ERROR] 缺少 device_token 或 device_id，请先执行 bind。", file=sys.stderr)
        return 1

    status, _, body = http_json(
        args.base_url,
        "GET",
        f"/api/devices/{device_id}/status",
        bearer_token=device_token,
    )
    print_result("双认证边界验证（设备 Token 访问用户路由）", status, body)
    if status == 403:
        print("[PASS] 设备 Token 有效（已识别为 ROLE_DEVICE），且已被正确拦截越权访问用户接口（403）！")
        return 0
    if status == 401:
        print("[INFO] 设备 Token 无效或已被撤销，已立即拒绝认证（401）。")
        return 0
    return 1


def cmd_revoke(args: argparse.Namespace, state: Dict[str, Any]) -> int:
    """用用户 JWT 撤销指定设备凭证（DELETE /api/devices/{id}），此后树莓派本地凭证立刻失效。"""
    jwt = state.get("user_jwt")
    device_id = args.device_id or state.get("device_id")
    if not jwt or not device_id:
        print("[ERROR] 缺少 user_jwt 或 device_id，请先执行 login 与 bind。", file=sys.stderr)
        return 1

    status, _, body = http_json(
        args.base_url,
        "DELETE",
        f"/api/devices/{device_id}",
        bearer_token=jwt,
    )
    print_result(f"撤销设备 DELETE /api/devices/{device_id}", status, body)
    return 0 if status == 204 else 1


def cmd_upload(args: argparse.Namespace, state: Dict[str, Any]) -> int:
    """
    （供 Step 1.5 联调）模拟树莓派使用设备 Token 上报情绪事件。
    支持手动指定 --event-id 来演练断网重传（幂等 duplicate=true）与篡改重传（409 Conflict）。
    """
    device_token = state.get("device_token")
    if not device_token:
        print("[ERROR] 缺少 device_token，请先执行 bind。", file=sys.stderr)
        return 1

    event_id = args.event_id or f"evt-{datetime.now(SHANGHAI_TZ).strftime('%Y%m%d%H%M%S')}-{uuid.uuid4().hex[:6]}"
    occurred_at = args.occurred_at or datetime.now(SHANGHAI_TZ).isoformat(timespec="seconds")
    payload = {
        "event_id": event_id,
        "occurred_at": occurred_at,
        "text": args.text,
        "emotion_label": args.emotion,
        "suggestion": "",
        "audio_path": "",
        "video_path": "",
        "network_state": args.network_state,
    }
    status, _, body = http_json(
        args.base_url,
        "POST",
        "/api/emotion/upload",
        payload=payload,
        bearer_token=device_token,
    )
    print_result(f"设备情绪上报 POST /api/emotion/upload (event_id={event_id})", status, body)
    return 0 if status == 200 else 1


def cmd_chat(args: argparse.Namespace, state: Dict[str, Any]) -> int:
    """
    模拟树莓派发起实时陪伴对话（POST /api/agent/turns），直观查看情绪蛋回复、动画指令与降级/工具审计状态。
    """
    device_token = state.get("device_token")
    if not device_token:
        print("[ERROR] 缺少 device_token，请先执行 bind。", file=sys.stderr)
        return 1

    event_id = args.event_id or f"turn-{datetime.now(SHANGHAI_TZ).strftime('%Y%m%d%H%M%S')}-{uuid.uuid4().hex[:6]}"
    occurred_at = args.occurred_at or datetime.now(SHANGHAI_TZ).isoformat(timespec="seconds")
    payload = {
        "session_key": args.session,
        "event_id": event_id,
        "occurred_at": occurred_at,
        "text": args.text,
        "emotion_label": args.emotion,
        "suggestion": "",
        "audio_path": "",
        "video_path": "",
        "network_state": args.network_state,
    }
    status, _, body = http_json(
        args.base_url,
        "POST",
        "/api/agent/turns",
        payload=payload,
        bearer_token=device_token,
        timeout=30.0,
    )
    print_result(f"情绪蛋陪伴对话 POST /api/agent/turns (session={args.session}, event_id={event_id})", status, body)
    if status == 200 and isinstance(body, dict):
        print(f"🥚 情绪蛋回复 [{body.get('persona')} / {body.get('tone')} / {body.get('asset_id')}]:")
        print(f"   {body.get('reply')}")
        if body.get("status") == "degraded":
            print(f"   (已触发降级模式: reason={body.get('reason')})")
        return 0
    return 1


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="IOOI 情绪蛋树莓派（Linux）Python 模拟器")
    parser.add_argument(
        "--base-url",
        default=os.environ.get("IOOI_BASE_URL", "http://127.0.0.1:18080"),
        help="Java 后端服务地址（默认 http://127.0.0.1:18080，也可通过 IOOI_BASE_URL 指定）",
    )
    parser.add_argument(
        "--state-file",
        type=Path,
        default=DEFAULT_STATE_FILE,
        help=f"本地凭证与状态缓存文件路径（默认 {DEFAULT_STATE_FILE}）",
    )

    sub = parser.add_subparsers(dest="command", required=True)

    sub.add_parser("health", help="探活 GET /healthz").set_defaults(func=cmd_health)

    p_reg = sub.add_parser("register", help="注册用户账号")
    p_reg.add_argument("--username", required=True)
    p_reg.add_argument("--password", required=True)
    p_reg.add_argument("--email", default="")
    p_reg.set_defaults(func=cmd_register)

    p_login = sub.add_parser("login", help="登录并缓存用户 JWT")
    p_login.add_argument("--username", required=True)
    p_login.add_argument("--password", required=True)
    p_login.set_defaults(func=cmd_login)

    p_bind = sub.add_parser("bind", help="绑定新情绪蛋并保存一次性 egg_... 凭证")
    p_bind.add_argument("--name", default="树莓派情绪蛋")
    p_bind.set_defaults(func=cmd_bind)

    p_status = sub.add_parser("status", help="查看设备状态")
    p_status.add_argument("--device-id", type=int, default=None)
    p_status.set_defaults(func=cmd_status)

    p_verify = sub.add_parser("verify-auth", help="验证设备 Token 的双认证权限边界与撤销即时失效")
    p_verify.add_argument("--device-id", type=int, default=None)
    p_verify.set_defaults(func=cmd_verify_auth)

    p_revoke = sub.add_parser("revoke", help="撤销设备凭证")
    p_revoke.add_argument("--device-id", type=int, default=None)
    p_revoke.set_defaults(func=cmd_revoke)

    p_upload = sub.add_parser("upload", help="（Step 1.5）使用设备 Token 上报一条情绪事件")
    p_upload.add_argument("--text", required=True, help="用户说的话")
    p_upload.add_argument("--emotion", default="happy", help="情绪标签，如 happy/sad/calm")
    p_upload.add_argument("--event-id", default=None, help="手动指定 event_id 以测试幂等重传或冲突")
    p_upload.add_argument("--occurred-at", default=None, help="ISO-8601 时间，默认当前东八区时间")
    p_upload.add_argument("--network-state", default="wifi", help="wifi / 4g / offline_sync")
    p_upload.set_defaults(func=cmd_upload)

    p_chat = sub.add_parser("chat", help="（Step 2.3）模拟树莓派与情绪蛋进行实时陪伴对话")
    p_chat.add_argument("--text", required=True, help="想对情绪蛋说的话")
    p_chat.add_argument("--emotion", default="neutral", help="当前识别到的情绪标签，如 happy/sad/angry/neutral")
    p_chat.add_argument("--session", default="sess-pi-default", help="多轮会话标识（同一 session 共享短期记忆）")
    p_chat.add_argument("--event-id", default=None, help="手动指定 event_id 以测试断网重传幂等")
    p_chat.add_argument("--occurred-at", default=None, help="ISO-8601 时间，默认当前东八区时间")
    p_chat.add_argument("--network-state", default="wifi", help="wifi / 4g / offline_sync")
    p_chat.set_defaults(func=cmd_chat)

    return parser


def main() -> int:
    parser = build_parser()
    args = parser.parse_args()
    state = load_state(args.state_file)
    if args.base_url == "http://127.0.0.1:18080" and state.get("base_url"):
        args.base_url = state["base_url"]
    return args.func(args, state)


if __name__ == "__main__":
    sys.exit(main())
