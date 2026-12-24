#!/usr/bin/env python3
"""
IOOI 情绪蛋 — 本地 Python 语音微服务（ASR 声学情绪识别 + 多音色/5秒克隆 TTS）

默认监听：http://127.0.0.1:18090（与 Spring Boot application.yml 的 SPEECH_BASE_URL 对齐）

设计亮点：
1. 开箱即用（零显卡）：内置免费高质量 edge-tts，5 个头脑特工队小人立刻拥有各自独立音色、语速与音调；
2. 零样本 5 秒音色克隆插槽：在管理界面为某角色上传 5~15 秒参考干声后，若配置了本地
   COSYVOICE_API_URL（对接 CosyVoice 2 / Fish-Speech / GPT-SoVITS），会自动切走克隆合成；
3. 语音转文字 + 声学情绪合一：若本机安装了 FunASR + SenseVoiceSmall，一次推理 ~50ms 同时输出
   中文文字与 7 类声学情绪标签，直接喂给 Java 后端。
"""

import io
import os
import re
import tempfile
import urllib.request
import json
from pathlib import Path
from typing import Optional

from fastapi import FastAPI, File, HTTPException, UploadFile
from fastapi.responses import Response
from pydantic import BaseModel

app = FastAPI(title="IOOI EmotionEgg Voice Service", version="1.0.0")

# 可选：本地 5 秒零样本音色克隆推理服务地址（例如 CosyVoice 2 / Fish-Speech HTTP 端口）
COSYVOICE_API_URL = os.environ.get("COSYVOICE_API_URL", "").strip().rstrip("/")
SENSEVOICE_MODEL_ID = os.environ.get("SENSEVOICE_MODEL_ID", "iic/SenseVoiceSmall")

# 懒加载 SenseVoice 模型（避免未安装 funasr 时影响纯 TTS 零显卡启动）
_sensevoice_model = None
_sensevoice_load_error: Optional[str] = None


def get_sensevoice_model():
    global _sensevoice_model, _sensevoice_load_error
    if _sensevoice_model is not None:
        return _sensevoice_model
    if _sensevoice_load_error is not None:
        return None
    try:
        from funasr import AutoModel  # type: ignore

        device = os.environ.get("ASR_DEVICE", "cpu")
        _sensevoice_model = AutoModel(model=SENSEVOICE_MODEL_ID, trust_remote_code=False, device=device)
        return _sensevoice_model
    except Exception as exc:
        _sensevoice_load_error = str(exc)
        return None


class TtsRequest(BaseModel):
    text: str
    voice_id: str = "zh-CN-XiaoxiaoNeural"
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


@app.get("/health")
async def health():
    return {
        "status": "ok",
        "tts_default": "edge-tts",
        "voice_cloning_endpoint": COSYVOICE_API_URL or None,
        "asr_sensevoice_ready": _sensevoice_model is not None,
    }


@app.post("/tts")
async def synthesize_tts(req: TtsRequest):
    text = req.text.strip()
    if not text:
        raise HTTPException(status_code=400, detail="text must not be blank")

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
                headers={"Content-Type": "application/json"},
                method="POST",
            )
            with urllib.request.urlopen(http_req, timeout=20) as resp:
                audio_bytes = resp.read()
                content_type = resp.headers.get("Content-Type", "audio/wav")
                return Response(
                    content=audio_bytes,
                    media_type=content_type,
                    headers={"X-Speech-Engine": "cosyvoice-clone"},
                )
        except Exception as exc:
            print(f"[WARN] CosyVoice clone endpoint failed, falling back to edge-tts: {exc}")

    # 2. 默认使用零显卡 edge-tts 神经网络多音色合成
    try:
        import edge_tts  # type: ignore
    except ImportError as exc:
        raise HTTPException(
            status_code=503,
            detail="未安装 edge-tts，请执行: pip install edge-tts",
        ) from exc

    voice_id = req.voice_id if req.voice_id and "Neural" in req.voice_id else "zh-CN-XiaoxiaoNeural"
    rate = speed_to_edge_rate(req.speed)
    pitch = pitch_to_edge_hz(req.pitch)

    communicate = edge_tts.Communicate(text=text, voice=voice_id, rate=rate, pitch=pitch)
    buf = io.BytesIO()
    async for chunk in communicate.stream():
        if chunk["type"] == "audio":
            buf.write(chunk["data"])

    audio_bytes = buf.getvalue()
    if not audio_bytes:
        raise HTTPException(status_code=502, detail="edge-tts returned empty audio")

    return Response(
        content=audio_bytes,
        media_type="audio/mpeg",
        headers={"X-Speech-Engine": f"edge-tts:{voice_id}"},
    )


@app.post("/asr")
async def transcribe_and_emotion(file: UploadFile = File(...)):
    model = get_sensevoice_model()
    if model is None:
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
        return {
            "text": clean_text,
            "emotion_label": emotion_label,
            "confidence": 0.9,
            "engine": "sensevoice-small",
        }
    finally:
        try:
            os.remove(tmp_path)
        except OSError:
            pass


if __name__ == "__main__":
    import uvicorn

    port = int(os.environ.get("VOICE_SERVICE_PORT", "18090"))
    uvicorn.run(app, host="127.0.0.1", port=port)
