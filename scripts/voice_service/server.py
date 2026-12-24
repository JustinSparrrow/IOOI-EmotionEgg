#!/usr/bin/env python3
"""
IOOI 情绪蛋 — 本地 Python 语音微服务（SenseVoice-Small 声学情绪+ASR + CosyVoice 2 5秒情绪音色克隆 + Edge-TTS 兜底）

默认监听：http://127.0.0.1:18090（与 Spring Boot application.yml 的 SPEECH_BASE_URL 对齐）
日志文件：<项目根目录>/logs/iooi-voice.log（与 Java 的 logs/iooi-app.log 同目录，通过 X-Trace-Id 逐条关联）

本地模型路径（默认相对项目根 <IOOI>/models/，均可通过 .env 或环境变量覆盖，零盘符硬编码）：
- IOOI_MODELS_DIR      默认 <项目根目录>/models
- COSYVOICE_REPO_DIR   默认 <IOOI_MODELS_DIR>/CosyVoice
- COSYVOICE_MODEL_DIR  默认 <IOOI_MODELS_DIR>/CosyVoice2-0.5B
- SENSEVOICE_MODEL_DIR 默认 <IOOI_MODELS_DIR>/SenseVoiceSmall

显存与并发保护策略（面向 RTX 3060 6GB 笔记本）：
1. SenseVoice-Small 默认跑 CPU（~70ms，占 0 显存），把 6GB 显存全留给 CosyVoice 2-0.5B (FP16)；
2. CosyVoice 2 全局单例只加载一份权重，配合 asyncio.Semaphore(1) 串行排单推理，多 Agent / 多用户并发绝不 OOM；
3. 若尚未下载本地权重或某角色未上传 5 秒参考干声，自动温和降级到免费 edge-tts，零中断运行。
"""

import asyncio
from contextlib import asynccontextmanager
import io
import json
import logging
from logging.handlers import RotatingFileHandler
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import threading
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

@asynccontextmanager
async def lifespan(_app: FastAPI):
    """启动后后台静默预热本地模型（不阻塞端口就绪，避免首次点击试听等待冷加载超时）。"""
    def _preload():
        if (COSYVOICE_MODEL_DIR / "cosyvoice2.yaml").is_file():
            logger.info("[preload] Warming up CosyVoice2-0.5B into GPU...")
            get_cosyvoice_model()
        if SENSEVOICE_MODEL_DIR.is_dir():
            logger.info("[preload] Warming up SenseVoice-Small on CPU...")
            get_sensevoice_model()

    if os.environ.get("VOICE_PRELOAD", "1") != "0":
        threading.Thread(target=_preload, name="voice-model-preload", daemon=True).start()
    yield


app = FastAPI(title="IOOI EmotionEgg Voice Service", version="2.1.0", lifespan=lifespan)

# ---------------------------------------------------------------------------
# 模型路径与开关配置（自动兼容读取根目录 .env，默认使用相对路径 <项目根>/models）
# ---------------------------------------------------------------------------
def _load_root_dotenv():
    """轻量读取项目根 .env 中尚未在系统环境变量里定义的配置项（不引入额外依赖）。"""
    env_file = PROJECT_ROOT / ".env"
    if not env_file.is_file():
        return
    try:
        for raw_line in env_file.read_text(encoding="utf-8").splitlines():
            line = raw_line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            k, v = line.split("=", 1)
            k = k.strip()
            v = v.strip().strip('"').strip("'")
            if k and k not in os.environ:
                os.environ[k] = v
    except OSError:
        pass


_load_root_dotenv()


def _resolve_models_root() -> Path:
    raw = os.environ.get("IOOI_MODELS_DIR", "").strip()
    if not raw:
        return (PROJECT_ROOT / "models").resolve()
    p = Path(raw)
    return p if p.is_absolute() else (PROJECT_ROOT / p).resolve()


MODELS_ROOT = _resolve_models_root()
COSYVOICE_REPO_DIR = Path(os.environ.get("COSYVOICE_REPO_DIR", str(MODELS_ROOT / "CosyVoice")))
COSYVOICE_MODEL_DIR = Path(os.environ.get("COSYVOICE_MODEL_DIR", str(MODELS_ROOT / "CosyVoice2-0.5B")))
SENSEVOICE_MODEL_DIR = Path(os.environ.get("SENSEVOICE_MODEL_DIR", str(MODELS_ROOT / "SenseVoiceSmall")))
SENSEVOICE_MODEL_ID = os.environ.get("SENSEVOICE_MODEL_ID", "iic/SenseVoiceSmall")

# 兼容远程外部克隆端点（如果把 CosyVoice 单独部署到另一台 GPU 服务器时可配此项）
COSYVOICE_API_URL = os.environ.get("COSYVOICE_API_URL", "").strip().rstrip("/")
DEFAULT_FALLBACK_VOICE = "zh-CN-XiaoxiaoNeural"

# 全局单例模型、线程初始化锁与单卡 GPU 串行信号量（防止预热与请求并发加载或 OOM 爆显存）
_sensevoice_model = None
_sensevoice_load_error: Optional[str] = None
_sensevoice_init_lock = threading.Lock()
_cosyvoice_model = None
_cosyvoice_load_error: Optional[str] = None
_cosyvoice_init_lock = threading.Lock()
_gpu_semaphore = asyncio.Semaphore(1)

# 转换后的 16kHz 单声道参考音频缓存（避免每次说话重复转码）
_WAV_CACHE_DIR = Path(tempfile.gettempdir()) / "iooi_voice_wav_cache"
_WAV_CACHE_DIR.mkdir(parents=True, exist_ok=True)


def resolve_trace_id(request: Request) -> str:
    """读取 Java 后端透传的 X-Trace-Id，方便在 iooi-app.log 与 iooi-voice.log 中双向关联排障。"""
    incoming = (request.headers.get("X-Trace-Id") or "").strip()
    return incoming if incoming else f"py-{uuid.uuid4().hex[:8]}"


def resolve_ffmpeg_exe() -> Optional[str]:
    """优先使用 imageio-ffmpeg 内置静态二进制，回退系统 PATH 中的 ffmpeg。"""
    try:
        import imageio_ffmpeg  # type: ignore

        return imageio_ffmpeg.get_ffmpeg_exe()
    except Exception:
        return "ffmpeg"


def ensure_16k_mono_wav(src_path: str, cache_key: Optional[str] = None, max_seconds: Optional[int] = None) -> str:
    """
    将任意浏览器/硬件音频（webm/opus/mp3/m4a/高采样率 wav）转为 16kHz 单声道 PCM WAV。
    若提供 cache_key 且源文件未修改，直接复用缓存文件；若提供 max_seconds（如参考干声限 15 秒），自动截断避免超 30 秒报错。
    """
    src = Path(src_path)
    if cache_key:
        mtime_tag = int(src.stat().st_mtime) if src.exists() else 0
        out_path = _WAV_CACHE_DIR / f"{cache_key}_{mtime_tag}.wav"
        if out_path.is_file() and out_path.stat().st_size > 100:
            return str(out_path)
    else:
        out_path = _WAV_CACHE_DIR / f"tmp_{uuid.uuid4().hex[:10]}.wav"

    ffmpeg_exe = resolve_ffmpeg_exe()
    cmd = [
        ffmpeg_exe or "ffmpeg",
        "-y",
        "-i", str(src),
    ]
    if max_seconds and max_seconds > 0:
        cmd.extend(["-t", str(max_seconds)])
    cmd.extend([
        "-ac", "1",
        "-ar", "16000",
        "-sample_fmt", "s16",
        str(out_path),
    ])
    try:
        subprocess.run(cmd, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=15)
        return str(out_path)
    except Exception as exc:
        logger.warning("ffmpeg convert failed for %s (%s), using original path", src, exc)
        return str(src)


def get_sensevoice_model():
    """懒加载本地 SenseVoice-Small（默认跑 CPU，0 显存占用，兼顾转写与 7 类声学情绪识别）。"""
    global _sensevoice_model, _sensevoice_load_error
    if _sensevoice_model is not None:
        return _sensevoice_model
    with _sensevoice_init_lock:
        if _sensevoice_model is not None:
            return _sensevoice_model
        if _sensevoice_load_error is not None:
            return None
        try:
            from funasr import AutoModel  # type: ignore

            model_ref = str(SENSEVOICE_MODEL_DIR) if SENSEVOICE_MODEL_DIR.is_dir() else SENSEVOICE_MODEL_ID
            device = os.environ.get("ASR_DEVICE", "cpu")
            logger.info("Loading SenseVoice-Small from %s (device=%s) ...", model_ref, device)
            _sensevoice_model = AutoModel(model=model_ref, trust_remote_code=False, device=device)
            logger.info("SenseVoice-Small ready on %s", device)
            return _sensevoice_model
        except Exception as exc:
            _sensevoice_load_error = str(exc)
            logger.warning("SenseVoice-Small unavailable: %s", exc)
            return None


def get_cosyvoice_model():
    """懒加载本地 CosyVoice 2-0.5B（全局单例 FP16，独占 GPU，避免重复加载炸显存）。"""
    global _cosyvoice_model, _cosyvoice_load_error
    if _cosyvoice_model is not None:
        return _cosyvoice_model
    with _cosyvoice_init_lock:
        if _cosyvoice_model is not None:
            return _cosyvoice_model
        if _cosyvoice_load_error is not None:
            return None
        if not COSYVOICE_REPO_DIR.is_dir() or not (COSYVOICE_MODEL_DIR / "cosyvoice2.yaml").is_file():
            return None

        try:
            # 注入 CosyVoice 源码与 Matcha-TTS 子模块路径
            repo_str = str(COSYVOICE_REPO_DIR)
            matcha_str = str(COSYVOICE_REPO_DIR / "third_party" / "Matcha-TTS")
            for p in (repo_str, matcha_str):
                if p not in sys.path:
                    sys.path.insert(0, p)

            import torch  # type: ignore
            from cosyvoice.cli.cosyvoice import CosyVoice2  # type: ignore

            use_fp16 = torch.cuda.is_available()
            logger.info("Loading CosyVoice2-0.5B from %s (fp16=%s) ...", COSYVOICE_MODEL_DIR, use_fp16)
            _cosyvoice_model = CosyVoice2(
                str(COSYVOICE_MODEL_DIR),
                load_jit=False,
                load_trt=False,
                load_vllm=False,
                fp16=use_fp16,
            )
            logger.info("CosyVoice2-0.5B loaded successfully (sample_rate=%d)", _cosyvoice_model.sample_rate)
            return _cosyvoice_model
        except Exception as exc:
            _cosyvoice_load_error = str(exc)
            logger.exception("CosyVoice2-0.5B failed to load: %s", exc)
            return None


def build_cosyvoice_instruct(emotion: str, tone: str) -> str:
    """把情绪标签与角色语气映射为 CosyVoice 2 原生自然语言情绪控制指令。"""
    tone_map = {
        "energetic": "用开心充满活力、语调上扬的语气说",
        "empathetic": "用温柔低落、细腻安慰的语气轻声说",
        "bold": "用激动直率、充满干劲的语气说",
        "cautious": "用略带紧张、小心翼翼的语气说",
        "sassy": "用微微嫌弃又傲娇吐槽的语气说",
        "warm": "用温和亲切自然的语气说",
    }
    emotion_map = {
        "happy": "用开心雀跃的语气说",
        "sad": "用温柔安慰、略带共情低落的语气说",
        "angry": "用坚定有力、替人打抱不平的语气说",
        "fear": "用谨慎关切的语气说",
        "disgust": "用嫌弃吐槽的语气说",
        "surprise": "用惊喜好奇的语气说",
    }
    t = (tone or "").strip().lower()
    e = (emotion or "").strip().lower()
    return tone_map.get(t) or emotion_map.get(e) or "用自然亲切的语气说"


def run_cosyvoice_sync(text: str, reference_audio_path: str, emotion: str, tone: str, speed: float) -> bytes:
    """在独立工作线程中执行 CosyVoice 2 推理并编码为 WAV 字节（避免阻塞 asyncio 主循环）。"""
    import soundfile as sf  # type: ignore
    import torch  # type: ignore

    model = get_cosyvoice_model()
    if model is None:
        raise RuntimeError("CosyVoice2 model not available")

    # 浏览器录制的 webm 等格式统一转成 16kHz 单声道 wav 并缓存（参考干声自动裁剪至 15 秒内，兼顾音质与速度）
    safe_key = re.sub(r"[^a-zA-Z0-9_-]", "_", Path(reference_audio_path).stem)
    prompt_wav = ensure_16k_mono_wav(reference_audio_path, cache_key=f"ref_{safe_key}", max_seconds=15)
    instruct = build_cosyvoice_instruct(emotion, tone)
    clamped_speed = max(0.7, min(1.5, float(speed or 1.0)))

    chunks = []
    with torch.inference_mode():
        for out in model.inference_instruct2(
            tts_text=text,
            instruct_text=instruct,
            prompt_wav=prompt_wav,
            stream=False,
            speed=clamped_speed,
        ):
            chunks.append(out["tts_speech"].cpu())

    if not chunks:
        raise RuntimeError("CosyVoice2 generated empty audio")

    waveform = torch.cat(chunks, dim=1).squeeze(0).numpy()
    buf = io.BytesIO()
    sf.write(buf, waveform, model.sample_rate, format="WAV", subtype="PCM_16")
    return buf.getvalue()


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
        "cosyvoice_model_present": (COSYVOICE_MODEL_DIR / "cosyvoice2.yaml").is_file(),
        "sensevoice_model_present": SENSEVOICE_MODEL_DIR.is_dir(),
        "log_file": str(LOG_FILE),
    }


@app.get("/health")
async def health():
    return {
        "status": "ok",
        "tts_default": "edge-tts",
        "cosyvoice_local_present": (COSYVOICE_MODEL_DIR / "cosyvoice2.yaml").is_file(),
        "cosyvoice_local_loaded": _cosyvoice_model is not None,
        "cosyvoice_remote_endpoint": COSYVOICE_API_URL or None,
        "sensevoice_local_present": SENSEVOICE_MODEL_DIR.is_dir(),
        "sensevoice_loaded": _sensevoice_model is not None,
        "log_file": str(LOG_FILE),
    }


@app.post("/tts")
async def synthesize_tts(req: TtsRequest, request: Request):
    trace_id = resolve_trace_id(request)
    start_ms = time.perf_counter()
    text = req.text.strip()
    if not text:
        raise HTTPException(status_code=400, detail="text must not be blank")

    has_ref = bool(req.reference_audio_path and Path(req.reference_audio_path).is_file())
    logger.info(
        "[trace=%s] TTS request voice=%s speed=%.2f pitch=%s emotion=%s tone=%s text_len=%d has_ref=%s",
        trace_id, req.voice_id, req.speed, req.pitch, req.emotion, req.tone, len(text), has_ref,
    )

    # 1. 若该角色已上传 5 秒参考干声且本机已就绪 CosyVoice2-0.5B，优先走本机 GPU 克隆 + 情绪指令合成
    if has_ref and (COSYVOICE_MODEL_DIR / "cosyvoice2.yaml").is_file() and _cosyvoice_load_error is None:
        try:
            async with _gpu_semaphore:
                audio_bytes = await asyncio.to_thread(
                    run_cosyvoice_sync,
                    text,
                    req.reference_audio_path,
                    req.emotion,
                    req.tone,
                    req.speed,
                )
            elapsed = int((time.perf_counter() - start_ms) * 1000)
            logger.info(
                "[trace=%s] TTS ok engine=cosyvoice2-local bytes=%d cost=%dms",
                trace_id, len(audio_bytes), elapsed,
            )
            return Response(
                content=audio_bytes,
                media_type="audio/wav",
                headers={"X-Speech-Engine": "cosyvoice2-local", "X-Trace-Id": trace_id},
            )
        except Exception as exc:
            logger.warning("[trace=%s] Local CosyVoice2 failed, falling back: %s", trace_id, exc)

    # 2. 若配置了外部远程克隆服务地址，走远程克隆转发
    if COSYVOICE_API_URL and has_ref:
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
                    "[trace=%s] TTS ok engine=cosyvoice-remote bytes=%d cost=%dms",
                    trace_id, len(audio_bytes), elapsed,
                )
                return Response(
                    content=audio_bytes,
                    media_type=content_type,
                    headers={"X-Speech-Engine": "cosyvoice-remote", "X-Trace-Id": trace_id},
                )
        except Exception as exc:
            logger.warning("[trace=%s] Remote CosyVoice failed, falling back to edge-tts: %s", trace_id, exc)

    # 3. 兜底使用零显卡免费 edge-tts 神经网络多音色合成（带无效音色自动降级）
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
                "尚未安装本地 SenseVoice-Small 模型。"
                "请先按 scripts/voice_service/README.md 安装依赖并下载权重；"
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

    wav_path = None
    try:
        wav_path = ensure_16k_mono_wav(tmp_path)
        res = await asyncio.to_thread(model.generate, input=wav_path, cache={}, language="auto", use_itn=True)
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
        for p in (tmp_path, wav_path):
            if p and p != tmp_path or (p == tmp_path):
                try:
                    if p and os.path.exists(p):
                        os.remove(p)
                except OSError:
                    pass


if __name__ == "__main__":
    import uvicorn

    port = int(os.environ.get("VOICE_SERVICE_PORT", "18090"))
    logger.info(
        "Starting IOOI Voice Service on http://127.0.0.1:%d (models_root=%s, log=%s)",
        port, MODELS_ROOT, LOG_FILE,
    )
    uvicorn.run(app, host="127.0.0.1", port=port)
