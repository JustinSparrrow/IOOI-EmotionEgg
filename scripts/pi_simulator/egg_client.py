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
import base64
import http.client
import json
import os
import stat
import sys
import urllib.error
import urllib.parse
import urllib.request
import uuid
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Callable, Dict, Optional, Tuple

# 确保同级 hardware_hal 模块无论从哪个目录启动都能正常导入
_SCRIPT_DIR = str(Path(__file__).resolve().parent)
if _SCRIPT_DIR not in sys.path:
    sys.path.insert(0, _SCRIPT_DIR)

from hardware_hal import EggHardwareAdapter, RaspberryPiHardwareSkeleton, SimulatedEggHardware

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


def stream_sse_request(
    base_url: str,
    path: str,
    body_bytes: bytes,
    content_type: str,
    bearer_token: str,
    on_event: Callable[[str, Dict[str, Any]], None],
    timeout: float = 90.0,
) -> int:
    """
    零第三方依赖的 SSE 流式 HTTP 客户端（基于标准库 http.client）。
    边收边按 `\\n\\n` 帧边界解析并回调 `on_event(event_name, payload)`，实现真正的逐条实时响应。
    """
    parsed = urllib.parse.urlsplit(base_url.rstrip("/") + path)
    conn_cls = http.client.HTTPSConnection if parsed.scheme == "https" else http.client.HTTPConnection
    port = parsed.port or (443 if parsed.scheme == "https" else 80)
    target = parsed.path + (f"?{parsed.query}" if parsed.query else "")

    conn = conn_cls(parsed.hostname, port, timeout=timeout)
    try:
        headers = {
            "Accept": "text/event-stream",
            "Content-Type": content_type,
            "Content-Length": str(len(body_bytes)),
            "Authorization": f"Bearer {bearer_token}",
        }
        conn.request("POST", target, body=body_bytes, headers=headers)
        resp = conn.getresponse()
        if resp.status != 200:
            err_body = resp.read().decode("utf-8", errors="replace")
            print(f"[ERROR] SSE HTTP {resp.status}: {err_body}", file=sys.stderr)
            return resp.status

        event_name = "message"
        data_lines = []
        while True:
            raw_line = resp.readline()
            if not raw_line:
                break
            line = raw_line.decode("utf-8", errors="replace").rstrip("\r\n")
            if line == "":
                if data_lines:
                    raw_data = "\n".join(data_lines)
                    try:
                        payload = json.loads(raw_data)
                    except json.JSONDecodeError:
                        payload = {"raw": raw_data}
                    on_event(event_name, payload)
                event_name = "message"
                data_lines = []
            elif line.startswith("event:"):
                event_name = line[6:].strip()
            elif line.startswith("data:"):
                data_lines.append(line[5:].strip())
        return 200
    finally:
        conn.close()


def build_multipart_form(
    fields: Dict[str, str],
    file_field: str,
    filename: str,
    file_bytes: bytes,
    file_mime: str = "audio/wav",
) -> Tuple[bytes, str]:
    """用 Python 标准库拼装 multipart/form-data 请求体（专供树莓派上传短录音到 /api/agent/voice/stream）。"""
    boundary = f"----IOOIEdgeBoundary{uuid.uuid4().hex}"
    chunks = []
    for k, v in fields.items():
        chunks.append(
            f"--{boundary}\r\n"
            f'Content-Disposition: form-data; name="{k}"\r\n\r\n'
            f"{v}\r\n".encode("utf-8")
        )
    chunks.append(
        (
            f"--{boundary}\r\n"
            f'Content-Disposition: form-data; name="{file_field}"; filename="{filename}"\r\n'
            f"Content-Type: {file_mime}\r\n\r\n"
        ).encode("utf-8")
    )
    chunks.append(file_bytes)
    chunks.append(f"\r\n--{boundary}--\r\n".encode("utf-8"))
    return b"".join(chunks), f"multipart/form-data; boundary={boundary}"


def create_hardware_adapter(args: argparse.Namespace) -> EggHardwareAdapter:
    """根据命令行参数创建桌面模拟器或树莓派真机硬件骨架适配器。"""
    save_dir = Path(args.save_audio_dir) if getattr(args, "save_audio_dir", None) else None
    play_audio = bool(getattr(args, "play_audio", False))
    if getattr(args, "pi_mode", False):
        return RaspberryPiHardwareSkeleton(play_audio=play_audio, save_audio_dir=save_dir)
    return SimulatedEggHardware(play_audio=play_audio, save_audio_dir=save_dir)


def make_sse_handler(hal: EggHardwareAdapter) -> Callable[[str, Dict[str, Any]], None]:
    """统一处理多小人 SSE 事件并联动硬件抽象层（灯效 + 动画 + 语音队列 + 记忆唤醒）。"""
    current_epoch = {"value": 0}

    def _on_event(event_name: str, payload: Dict[str, Any]) -> None:
        if event_name == "asr_result":
            print(
                f"\n🎙️ [ASR识别] \"{payload.get('text')}\" "
                f"(声学情绪={payload.get('emotion_label')}, 引擎={payload.get('engine')})"
            )
        elif event_name == "session_started":
            current_epoch["value"] = int(payload.get("epoch", 0))
            speakers = " -> ".join(payload.get("planned_speakers") or [])
            print(f"🎬 [开始接力] Epoch #{current_epoch['value']} | 上场顺序: {speakers}")
        elif event_name == "memories_recalled":
            memories = payload.get("memories") or []
            if memories:
                print(f"🧠 [唤醒长期记忆] 命中 {len(memories)} 条:")
                for m in memories:
                    score = f"sim={m.get('similarity', 0):.2f}" if m.get("strategy") == "vector" else "recent"
                    print(f"   - ({m.get('memory_type')} | {score}) {m.get('content')}")
        elif event_name == "speaker_turn":
            name = payload.get("speaker_name") or payload.get("speaker_id")
            text = payload.get("text") or ""
            color = payload.get("led_color") or "#7C8CFF"
            asset = payload.get("asset_id") or "anim_idle"
            tag = f"降级:{payload.get('reason')}" if payload.get("degraded") else f"第{int(payload.get('turn_index', 0)) + 1}棒"
            print(f"\n🥚 [{name}] ({tag} · tone={payload.get('tone')}): {text}")
            hal.set_led_color(color, str(name))
            hal.play_animation(asset, str(name))
        elif event_name == "speaker_audio":
            audio_b64 = payload.get("audio_base64") or ""
            if audio_b64 and int(payload.get("epoch", 0)) == current_epoch["value"]:
                audio_bytes = base64.b64decode(audio_b64)
                hal.enqueue_audio(
                    audio_bytes,
                    str(payload.get("content_type") or "audio/mpeg"),
                    str(payload.get("speaker_id") or "speaker"),
                    current_epoch["value"],
                )
        elif event_name == "discussion_done":
            tools = payload.get("tools") or []
            tool_str = ", ".join(f"{t.get('name')}({t.get('duration_ms')}ms)" for t in tools)
            extra = f" | 工具: {tool_str}" if tool_str else ""
            print(f"\n✅ [本轮结束] run_id={payload.get('run_id')} status={payload.get('status')}{extra}\n")
        elif event_name == "discussion_interrupted":
            hal.stop_audio_immediately()
            print(
                f"\n⚡ [Barge-In 打断] Epoch #{payload.get('epoch')} "
                f"已被新代次 #{payload.get('superseded_by')} 接管\n"
            )

    return _on_event


def cmd_discuss(args: argparse.Namespace, state: Dict[str, Any]) -> int:
    """（Stage 3/4）通过 SSE 流式接入多小人圆桌讨论，并联动硬件 HAL 灯效/动画/语音播放。"""
    device_token = state.get("device_token")
    if not device_token:
        print("[ERROR] 缺少 device_token，请先执行 bind。", file=sys.stderr)
        return 1

    hal = create_hardware_adapter(args)
    try:
        event_id = f"disc-{datetime.now(SHANGHAI_TZ).strftime('%Y%m%d%H%M%S')}-{uuid.uuid4().hex[:6]}"
        payload = {
            "session_key": args.session,
            "event_id": event_id,
            "occurred_at": datetime.now(SHANGHAI_TZ).isoformat(timespec="seconds"),
            "text": args.text,
            "emotion_label": args.emotion,
            "preferred_speaker": args.speaker or None,
            "max_speakers": args.max_speakers,
            "network_state": args.network_state,
            "enable_tts": not args.no_tts,
        }
        status = stream_sse_request(
            args.base_url,
            "/api/agent/discussions/stream",
            json.dumps(payload, ensure_ascii=False).encode("utf-8"),
            "application/json; charset=utf-8",
            device_token,
            make_sse_handler(hal),
        )
        hal.wait_audio_drained()
        return 0 if status == 200 else 1
    finally:
        hal.close()


def cmd_voice(args: argparse.Namespace, state: Dict[str, Any]) -> int:
    """（Stage 3/4）模拟树莓派全链路语音交互：录音/本地音频 -> /api/agent/voice/stream -> SSE 流式回放。"""
    device_token = state.get("device_token")
    if not device_token:
        print("[ERROR] 缺少 device_token，请先执行 bind。", file=sys.stderr)
        return 1

    hal = create_hardware_adapter(args)
    try:
        if args.wav:
            wav_path = Path(args.wav)
            if not wav_path.is_file():
                print(f"[ERROR] 指定的音频文件不存在: {wav_path}", file=sys.stderr)
                return 1
            audio_bytes = wav_path.read_bytes()
            filename = wav_path.name
            mime = "audio/webm" if filename.lower().endswith(".webm") else "audio/wav"
        else:
            audio_bytes, filename = hal.record_voice_clip(args.record_sec)
            mime = "audio/wav"

        fields = {
            "session_key": args.session,
            "max_speakers": str(args.max_speakers),
        }
        if args.speaker:
            fields["preferred_speaker"] = args.speaker
        body_bytes, content_type = build_multipart_form(fields, "file", filename, audio_bytes, mime)

        status = stream_sse_request(
            args.base_url,
            "/api/agent/voice/stream",
            body_bytes,
            content_type,
            device_token,
            make_sse_handler(hal),
            timeout=120.0,
        )
        hal.wait_audio_drained()
        return 0 if status == 200 else 1
    finally:
        hal.close()


def cmd_interactive(args: argparse.Namespace, state: Dict[str, Any]) -> int:
    """
    桌面交互式树莓派模拟终端：
    - 直接输入中文回车即触发多小人 SSE 讨论；
    - 输入 `:wav 音频路径` 模拟树莓派语音直连 `/api/agent/voice/stream`；
    - 输入 `:stop` 模拟 Barge-In 物理拍蛋打断；输入 `:quit` 退出。
    """
    device_token = state.get("device_token")
    if not device_token:
        print("[ERROR] 缺少 device_token，请先执行 bind。", file=sys.stderr)
        return 1

    hal = create_hardware_adapter(args)
    print(f"🥚 IOOI 情绪蛋树莓派模拟器已就绪（session={args.session}, tts={'开' if not args.no_tts else '关'}）")
    print("   直接输入文字聊天 | `:wav 路径` 发送语音 | `:stop` 模拟打断停播 | `:quit` 退出\n")
    try:
        while True:
            try:
                user_line = input("你 > ").strip()
            except (EOFError, KeyboardInterrupt):
                print()
                break
            if not user_line:
                continue
            if user_line in (":quit", ":q", "exit"):
                break
            if user_line == ":stop":
                hal.stop_audio_immediately()
                continue

            # 每次新一轮发言前先执行 Barge-In 清空旧播放队列
            hal.stop_audio_immediately()

            if user_line.startswith(":wav "):
                wav_path = Path(user_line[5:].strip().strip('"'))
                if not wav_path.is_file():
                    print(f"[ERROR] 音频不存在: {wav_path}")
                    continue
                mime = "audio/webm" if wav_path.suffix.lower() == ".webm" else "audio/wav"
                body_bytes, ct = build_multipart_form(
                    {"session_key": args.session, "max_speakers": str(args.max_speakers)},
                    "file", wav_path.name, wav_path.read_bytes(), mime,
                )
                stream_sse_request(
                    args.base_url, "/api/agent/voice/stream", body_bytes, ct,
                    device_token, make_sse_handler(hal), timeout=120.0,
                )
            else:
                event_id = f"pi-{datetime.now(SHANGHAI_TZ).strftime('%Y%m%d%H%M%S')}-{uuid.uuid4().hex[:6]}"
                payload = {
                    "session_key": args.session,
                    "event_id": event_id,
                    "occurred_at": datetime.now(SHANGHAI_TZ).isoformat(timespec="seconds"),
                    "text": user_line,
                    "emotion_label": args.emotion,
                    "max_speakers": args.max_speakers,
                    "network_state": "wifi",
                    "enable_tts": not args.no_tts,
                }
                stream_sse_request(
                    args.base_url, "/api/agent/discussions/stream",
                    json.dumps(payload, ensure_ascii=False).encode("utf-8"),
                    "application/json; charset=utf-8",
                    device_token, make_sse_handler(hal),
                )
        return 0
    finally:
        hal.close()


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

    def _add_hal_flags(sp: argparse.ArgumentParser) -> None:
        sp.add_argument("--session", default="sess-pi-council", help="多轮会话标识")
        sp.add_argument("--max-speakers", type=int, default=2, help="每轮接力发言小人数（1~3）")
        sp.add_argument("--speaker", default="", help="可选点名先发言的角色 ID（如 joy/sadness/anger）")
        sp.add_argument("--play-audio", action="store_true", help="在本机扬声器实时播放小人合成语音")
        sp.add_argument("--save-audio-dir", default="", help="可选目录：将每句合成音频落盘便于检查")
        sp.add_argument("--pi-mode", action="store_true", help="启用树莓派硬件骨架适配器（供硬件联调替换）")

    p_disc = sub.add_parser("discuss", help="（Stage 3/4）流式接入多小人圆桌讨论 SSE + 硬件 HAL 模拟")
    p_disc.add_argument("--text", required=True, help="用户说的话")
    p_disc.add_argument("--emotion", default="neutral", help="情绪标签")
    p_disc.add_argument("--network-state", default="wifi")
    p_disc.add_argument("--no-tts", action="store_true", help="关闭语音合成，仅看文字/灯效/动画")
    _add_hal_flags(p_disc)
    p_disc.set_defaults(func=cmd_discuss)

    p_voice = sub.add_parser("voice", help="（Stage 3/4）树莓派全链路语音流：录音或 --wav -> /api/agent/voice/stream")
    p_voice.add_argument("--wav", default="", help="本地测试音频路径（WAV/WEBM，无麦克风时模拟树莓派录音）")
    p_voice.add_argument("--record-sec", type=float, default=4.0, help="Linux 树莓派 arecord 录音时长（秒）")
    _add_hal_flags(p_voice)
    p_voice.set_defaults(func=cmd_voice)

    p_inter = sub.add_parser("interactive", help="启动桌面交互式树莓派模拟器（持续多轮 SSE + 语音 + Barge-In）")
    p_inter.add_argument("--emotion", default="neutral", help="默认文本情绪标签")
    p_inter.add_argument("--no-tts", action="store_true", help="关闭语音合成")
    _add_hal_flags(p_inter)
    p_inter.set_defaults(func=cmd_interactive)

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
