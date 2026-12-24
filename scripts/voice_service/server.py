#!/usr/bin/env python3
"""
IOOI 情绪蛋 — 本地 Python 语音微服务（ASR 声学情绪识别 + 多音色/5秒克隆 TTS）

默认监听：http://127.0.0.1:18090（与 Spring Boot application.yml 的 SPEECH_BASE_URL 对齐）
日志文件：<项目根目录>/logs/iooi-voice.log（与 Java 的 logs/iooi-app.log 同目录，通过 X-Trace-Id 逐条关联）

设计亮点：
1. 开箱即用（零显卡）：内置免费高质量 edge-tts，5 个头脑特工队小人立刻拥有各自独立音色、语速与音调；
   若某个音色 ID 不在免费 Edge-TTS 列表里，会自动降级到默认音色 zh-CN-XiaoxiaoNeural 而不会直接 500 崩溃；
2. 零样本 5 秒音色克隆插槽：在管理界面为某角色上传 5~15 秒参考干声后，若配置了本地
   COSYVOICE_API_URL（对接 CosyVoice 2 / Fish-Speech / GPT-SoVITS），会自动切走克隆合成；
3. 语音转文字 + 声学情绪合一：若本机安装了 FunASR + SenseVoiceSmall，一次推理 ~50ms 同时输出
   中文文字与 7 类声学情绪标签，直接喂给 Java 后端。
"""

import io
import json
import logging
from logging.handlers import RotatingFileHandler
import os
from pathlib import Path
import re
import tempfile
import time
from typing import Optional
import urllib.request
import uuid

from fastapi import FastAPI, File, HTTPException, Request, UploadFile
from fastapi.responses import Response
from pydantic import BaseModel

# ---------------------------------------------------------------------------
# 统一日志配置：写到 <项目根>/logs/iooi-voice.log，格式与 Spring Boot 日志对齐
# ---------------------------------------------------------------------------
PROJECT_ROOT = Path(__file__).resolve().parents[2]
LOG_DIR = PROJECT_ROOT / "logs"
LOG_DIR.mkdir(parents=True, exist_ok=True)
LOG_FILE = LOG_DIR / "iooi-voice.log"

logger = logging.getLogger("iooi.voice")
logger.setLevel(logging.INFO)
if not logger.handlers:
    formatter = logging.Formatter(
        fmt="%(asctime)s  %(levelname)-5s --- [iooi-voice-service] %(message)s",
        datefmt="%Y-%m-%dT%H:%M:%S",
    )
    file_handler = RotatingFileHandler(
        LOG_FILE, maxBytes=10 * 1024 * 1024, backupCount=7, encoding="utf-8"
    )
    file_handler.setFormatter(formatter)
    console_handler = logging.StreamHandler()
    console_handler.setFormatter(formatter)
    logger.addHandler(file_handler)
    logger.addHandler(console_handler)

app = FastAPI(title="IOOI EmotionEgg Voice Service", version="1.1.0")

# 可选：本地 5 秒零样本音色克隆推理服务地址（例如 CosyVoice 2 / Fish-Speech HTTP 端口）
COSYVOICE_API_URL = os.environ.get("COSYVOICE_API_URL", "").strip().rstrip("/")
SENSEVOICE_MODEL_ID = os.environ.get("SENSEVOICE_MODEL_ID", "iic/SenseVoiceSmall")
DEFAULT_FALLBACK_VOICE = "zh-CN-XiaoxiaoNeural"

# 懒加载 SenseVoice 模型（避免未安装 funasr 时影响纯 TTS 零显卡启动）
_sensevoice_model = None
_sensevoice_load_error: Optional[str] = None


def resolve_trace_id(request: Request) -> str:
    """读取 Java 后端透传的 X-Trace-Id，方便在 iooi-app.log 与 iooi-voice.log 中双向关联排障。"""
    incoming = (request.headers.get("X-Trace-Id") or "").strip()
    return incoming if incoming else f"py-{uuid.uuid4().hex[:8]}"


def get_sensevoice_model():
    global _sensevoice_model, _sensevoice_load_error
    if _sensevoice_model is not None:
        return _sensevoice_model
    if _sensevoice_load_error is not None:
        return None
    try:
        from funasr import AutoModel  # type: ignore

        device = os.environ.get("ASR_DEVICE", "cpu")
        logger.info("Loading SenseVoice model=%s device=%s ...", SENSEVOICE_MODEL_ID, device)
        _sensevoice_model = AutoModel(model=SENSEVOICE_MODEL_ID, trust_remote_code=False, device=device)
        logger.info("SenseVoice model loaded successfully")
        return _sensevoice_model
    except Exception as exc:
        _sensevoice_load_error = str(exc)
        logger.warning("SenseVoice unavailable: %s", exc)
        return None


class TtsRequest(BaseModel):
    text: str
    voice_id: str = DEFAULT_FALLBACK_VOICE
    speed: float = 1.0
    pitch: str = "0st"
    emotion: str = "neutral"
    tone: str = "warm"
    reference_audio_path: str = ""


def speed_to_edge_rate(speed: float) -> str:
    """将 0.5~2.0 倍速转换为 edge-tts 的百分比格式（如 +8% / -8%）。"""
    pct = int(round((max(0.5, min(2.0, speed)) - 1.0) * 100))
    return f"{pct:+d}%"


def pitch_to_edge_hz(pitch: str) -> str:
    """将半音标记（如 +2st / -1st）近似映射为 edge-tts 支持的 Hz 偏移（如 +10Hz / -5Hz）。"""
    if not pitch:
        return "+0Hz"
    m = re.match(r"^\s*([+-]?\d+)\s*st\s*$", pitch, re.IGNORECASE)
    if m:
        hz = int(m.group(1)) * 5
        return f"{hz:+d}Hz"
    if pitch.lower().endswith("hz"):
        return pitch
    return "+0Hz"


def parse_sensevoice_output(raw: str):
    """
    解析 SenseVoice 输出的标签串，例如：
    '<|zh|><|SAD|><|Speech|><|woitn|>明天答辩好紧张'
    -> (text='明天答辩好紧张', emotion_label='sad')
    """
    emotion_map = {
        "HAPPY": "happy",
        "SAD": "sad",
        "ANGRY": "angry",
        "NEUTRAL": "neutral",
        "FEARFUL": "fear",
        "DISGUSTED": "disgust",
        "SURPRISED": "surprise",
    }
    detected_emotion = "neutral"
    for tag in re.findall(r"<\|([A-Za-z_]+)\|>", raw):
        upper = tag.upper()
        if upper in emotion_map:
            detected_emotion = emotion_map[upper]
            break
    clean_text = re.sub(r"<\|[^|]+\|>", "", raw).strip()
    return clean_text, detected_emotion


async def synthesize_with_edge_tts(text: str, voice_id: str, rate: str, pitch: str) -> bytes:
    """调用 edge-tts 异步流式拉取 MP3 音频字节。"""
    import edge_tts  # type: ignore

    communicate = edge_tts.Communicate(text=text, voice=voice_id, rate=rate, pitch=pitch)
    buf = io.BytesIO()
    async for chunk in communicate.stream():
        if chunk["type"] == "audio":
            buf.write(chunk["data"])
    return buf.getvalue()


@app.get("/")
async def root():
    return {
        "service": "IOOI EmotionEgg Voice Service",
        "status": "ok",
        "endpoints": ["/health", "/tts", "/asr"],
        "log_file": str(LOG_FILE),
    }


@app.get("/health")
async def health():
    return {
        "status": "ok",
        "tts_default": "edge-tts",
        "voice_cloning_endpoint": COSYVOICE_API_URL or None,
        "asr_sensevoice_ready": _sensevoice_model is not None,
        "log_file": str(LOG_FILE),
    }


@app.post("/tts")
async def synthesize_tts(req: TtsRequest, request: Request):
    trace_id = resolve_trace_id(request)
    start_ms = time.perf_counter()
    text = req.text.strip()
    if not text:
        raise HTTPException(status_code=400, detail="text must not be blank")

    logger.info(
        "[trace=%s] TTS request voice=%s speed=%.2f pitch=%s emotion=%s text_len=%d ref=%s",
        trace_id, req.voice_id, req.speed, req.pitch, req.emotion, len(text),
        bool(req.reference_audio_path),
    )

    # 1. 若配置了本地 5 秒零样本音色克隆服务且该角色已上传参考干声，优先走克隆引擎
    if COSYVOICE_API_URL and req.reference_audio_path and Path(req.reference_audio_path).is_file():
        try:
            payload = json.dumps({
                "text": text,
                "reference_audio_path": req.reference_audio_path,
                "emotion": req.emotion,
                "tone": req.tone,
                "speed": req.speed,
            }).encode("utf-8")
            http_req = urllib.request.Request(
                f"{COSYVOICE_API_URL}/clone_tts",
                data=payload,
                headers={"Content-Type": "application/json", "X-Trace-Id": trace_id},
                method="POST",
            )
            with urllib.request.urlopen(http_req, timeout=20) as resp:
                audio_bytes = resp.read()
                content_type = resp.headers.get("Content-Type", "audio/wav")
                elapsed = int((time.perf_counter() - start_ms) * 1000)
                logger.info(
                    "[trace=%s] TTS ok engine=cosyvoice-clone bytes=%d cost=%dms",
                    trace_id, len(audio_bytes), elapsed,
                )
                return Response(
                    content=audio_bytes,
                    media_type=content_type,
                    headers={"X-Speech-Engine": "cosyvoice-clone", "X-Trace-Id": trace_id},
                )
        except Exception as exc:
            logger.warning("[trace=%s] CosyVoice clone failed, falling back to edge-tts: %s", trace_id, exc)

    # 2. 默认使用零显卡 edge-tts 神经网络多音色合成（带无效音色自动降级兜底）
    try:
        import edge_tts  # noqa: F401
    except ImportError as exc:
        logger.error("[trace=%s] edge-tts not installed", trace_id)
        raise HTTPException(
            status_code=503,
            detail="未安装 edge-tts，请执行: pip install edge-tts",
        ) from exc

    requested_voice = req.voice_id if req.voice_id and "Neural" in req.voice_id else DEFAULT_FALLBACK_VOICE
    rate = speed_to_edge_rate(req.speed)
    pitch = pitch_to_edge_hz(req.pitch)

    used_voice = requested_voice
    try:
        audio_bytes = await synthesize_with_edge_tts(text, requested_voice, rate, pitch)
    except Exception as exc:
        # 微软免费 Edge-TTS 不支持部分 Azure 付费音色（会报 close code 1007），自动回退到默认可用音色
        logger.warning(
            "[trace=%s] edge-tts failed for voice=%s (%s); retrying with fallback voice=%s",
            trace_id, requested_voice, exc, DEFAULT_FALLBACK_VOICE,
        )
        if requested_voice != DEFAULT_FALLBACK_VOICE:
            try:
                used_voice = DEFAULT_FALLBACK_VOICE
                audio_bytes = await synthesize_with_edge_tts(text, DEFAULT_FALLBACK_VOICE, rate, pitch)
            except Exception as fallback_exc:
                logger.exception("[trace=%s] edge-tts fallback also failed: %s", trace_id, fallback_exc)
                raise HTTPException(status_code=502, detail=f"edge-tts synthesis failed: {fallback_exc}") from fallback_exc
        else:
            logger.exception("[trace=%s] edge-tts failed on default voice: %s", trace_id, exc)
            raise HTTPException(status_code=502, detail=f"edge-tts synthesis failed: {exc}") from exc

    if not audio_bytes:
        logger.error("[trace=%s] edge-tts returned empty audio for voice=%s", trace_id, used_voice)
        raise HTTPException(status_code=502, detail="edge-tts returned empty audio")

    elapsed = int((time.perf_counter() - start_ms) * 1000)
    logger.info(
        "[trace=%s] TTS ok engine=edge-tts:%s bytes=%d cost=%dms",
        trace_id, used_voice, len(audio_bytes), elapsed,
    )
    return Response(
        content=audio_bytes,
        media_type="audio/mpeg",
        headers={"X-Speech-Engine": f"edge-tts:{used_voice}", "X-Trace-Id": trace_id},
    )


@app.post("/asr")
async def transcribe_and_emotion(request: Request, file: UploadFile = File(...)):
    trace_id = resolve_trace_id(request)
    start_ms = time.perf_counter()
    logger.info("[trace=%s] ASR request filename=%s", trace_id, file.filename)

    model = get_sensevoice_model()
    if model is None:
        logger.warning("[trace=%s] ASR rejected: SenseVoice not installed/loaded", trace_id)
        raise HTTPException(
            status_code=503,
            detail=(
                "尚未安装本地 SenseVoice ASR+情绪识别模型。"
                "如需服务端音频识别，请安装: pip install funasr torchaudio modelscope；"
                f"（当前状态: {_sensevoice_load_error or 'not loaded'}）"
            ),
        )

    suffix = Path(file.filename or "audio.wav").suffix or ".wav"
    audio_bytes = await file.read()
    if not audio_bytes:
        raise HTTPException(status_code=400, detail="empty audio file")

    with tempfile.NamedTemporaryFile(delete=False, suffix=suffix) as tmp:
        tmp.write(audio_bytes)
        tmp_path = tmp.name

    try:
        res = model.generate(input=tmp_path, cache={}, language="auto", use_itn=True)
        raw_text = res[0]["text"] if res and isinstance(res, list) else ""
        clean_text, emotion_label = parse_sensevoice_output(raw_text)
        elapsed = int((time.perf_counter() - start_ms) * 1000)
        logger.info(
            "[trace=%s] ASR ok emotion=%s text_len=%d cost=%dms",
            trace_id, emotion_label, len(clean_text), elapsed,
        )
        return {
            "text": clean_text,
            "emotion_label": emotion_label,
            "confidence": 0.9,
            "engine": "sensevoice-small",
            "trace_id": trace_id,
        }
    finally:
        try:
            os.remove(tmp_path)
        except OSError:
            pass


if __name__ == "__main__":
    import uvicorn

    port = int(os.environ.get("VOICE_SERVICE_PORT", "18090"))
    logger.info("Starting IOOI Voice Service on http://127.0.0.1:%d (log=%s)", port, LOG_FILE)
    uvicorn.run(app, host="127.0.0.1", port=port)
