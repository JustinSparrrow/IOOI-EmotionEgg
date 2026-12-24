"""
FastAPI HTTP 路由层。

职责：只处理 HTTP 协议、请求校验、X-Trace-Id 关联日志与响应封装，
不包含任何模型加载或音视频处理细节（完全委托给 `asr_engine` 与 `tts_engine`）。
"""

import time
from typing import List
import uuid

from fastapi import APIRouter, File, HTTPException, Request, UploadFile
from fastapi.responses import Response
from pydantic import BaseModel

from asr_engine import asr_engine
from config import COSYVOICE_API_URL, DEFAULT_FALLBACK_VOICE, EMBEDDING_DEVICE, LOG_FILE, VOICE_PROMPTS_FILE, logger
from embedding_engine import embedding_engine
from tts_engine import tts_engine

router = APIRouter()


class TtsRequest(BaseModel):
    """Java 后端 `HttpSpeechServiceGateway` 发来的语音合成请求体。"""
    text: str
    voice_id: str = DEFAULT_FALLBACK_VOICE
    speed: float = 1.0
    pitch: str = "0st"
    emotion: str = "neutral"
    tone: str = "warm"
    reference_audio_path: str = ""


class VoiceprintExtractRequest(BaseModel):
    """声纹入库时请求预提取 `.spk.pt` 声纹特征的请求体。"""
    reference_audio_path: str


class EmbedRequest(BaseModel):
    """Java 后端 `HttpEmbeddingGateway` 发来的文本向量化请求体（支持批量编码）。"""
    texts: List[str]
    mode: str = "document"


def _resolve_trace_id(request: Request) -> str:
    """读取 Java 后端透传的 X-Trace-Id，方便在 iooi-app.log 与 iooi-voice.log 中双向关联排障。"""
    incoming = (request.headers.get("X-Trace-Id") or "").strip()
    return incoming if incoming else f"py-{uuid.uuid4().hex[:8]}"


@router.get("/")
async def root():
    return {
        "service": "IOOI EmotionEgg Voice Service",
        "status": "ok",
        "endpoints": ["/health", "/tts", "/asr", "/embed", "/voiceprint/extract"],
        "cosyvoice_model_present": tts_engine.is_cosyvoice_present,
        "sensevoice_model_present": asr_engine.is_model_present,
        "embedding_model_present": embedding_engine.is_model_present,
        "log_file": str(LOG_FILE),
    }


@router.get("/health")
async def health():
    return {
        "status": "ok",
        "tts_default": "edge-tts",
        "cosyvoice_local_present": tts_engine.is_cosyvoice_present,
        "cosyvoice_local_loaded": tts_engine.is_cosyvoice_loaded,
        "cosyvoice_remote_endpoint": COSYVOICE_API_URL or None,
        "sensevoice_local_present": asr_engine.is_model_present,
        "sensevoice_loaded": asr_engine.is_loaded,
        "embedding_local_present": embedding_engine.is_model_present,
        "embedding_loaded": embedding_engine.is_loaded,
        "embedding_model": embedding_engine.model_name,
        "voice_prompts_file": str(VOICE_PROMPTS_FILE),
        "log_file": str(LOG_FILE),
    }


@router.post("/tts")
async def synthesize_tts(req: TtsRequest, request: Request):
    trace_id = _resolve_trace_id(request)
    start_ms = time.perf_counter()
    text = req.text.strip()
    if not text:
        raise HTTPException(status_code=400, detail="text must not be blank")

    logger.info(
        "[trace=%s] TTS request voice=%s speed=%.2f pitch=%s emotion=%s tone=%s text_len=%d has_ref=%s",
        trace_id, req.voice_id, req.speed, req.pitch, req.emotion, req.tone,
        len(text), bool(req.reference_audio_path),
    )

    try:
        result = await tts_engine.synthesize(
            text=text,
            voice_id=req.voice_id,
            speed=req.speed,
            pitch=req.pitch,
            emotion=req.emotion,
            tone=req.tone,
            reference_audio_path=req.reference_audio_path,
            trace_id=trace_id,
        )
    except RuntimeError as exc:
        logger.error("[trace=%s] TTS unavailable: %s", trace_id, exc)
        raise HTTPException(status_code=503, detail=str(exc)) from exc
    except Exception as exc:
        logger.exception("[trace=%s] TTS failed: %s", trace_id, exc)
        raise HTTPException(status_code=502, detail=f"TTS synthesis failed: {exc}") from exc

    elapsed = int((time.perf_counter() - start_ms) * 1000)
    logger.info(
        "[trace=%s] TTS ok engine=%s bytes=%d cost=%dms",
        trace_id, result.engine, len(result.audio_bytes), elapsed,
    )
    return Response(
        content=result.audio_bytes,
        media_type=result.media_type,
        headers={"X-Speech-Engine": result.engine, "X-Trace-Id": trace_id},
    )


@router.post("/asr")
async def transcribe_and_emotion(request: Request, file: UploadFile = File(...)):
    trace_id = _resolve_trace_id(request)
    start_ms = time.perf_counter()
    logger.info("[trace=%s] ASR request filename=%s", trace_id, file.filename)

    audio_bytes = await file.read()
    if not audio_bytes:
        raise HTTPException(status_code=400, detail="empty audio file")

    try:
        clean_text, emotion_label = await asr_engine.transcribe_bytes(audio_bytes, file.filename)
    except RuntimeError as exc:
        logger.warning("[trace=%s] ASR unavailable: %s", trace_id, exc)
        raise HTTPException(status_code=503, detail=str(exc)) from exc
    except Exception as exc:
        logger.exception("[trace=%s] ASR failed: %s", trace_id, exc)
        raise HTTPException(status_code=500, detail=f"ASR failed: {exc}") from exc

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


@router.post("/voiceprint/extract")
async def extract_voiceprint(req: VoiceprintExtractRequest, request: Request):
    """预提取参考干声的 CosyVoice 2 声纹向量（`.spk.pt`），存入磁盘供声纹库长期复用。"""
    trace_id = _resolve_trace_id(request)
    start_ms = time.perf_counter()
    ref_path = req.reference_audio_path.strip()
    if not ref_path:
        raise HTTPException(status_code=400, detail="reference_audio_path must not be blank")

    logger.info("[trace=%s] Voiceprint extract request path=%s", trace_id, ref_path)
    try:
        spk_path, status = await tts_engine.extract_voiceprint_file(ref_path, trace_id)
    except FileNotFoundError as exc:
        raise HTTPException(status_code=404, detail=str(exc)) from exc
    except RuntimeError as exc:
        logger.warning("[trace=%s] Voiceprint extract unavailable: %s", trace_id, exc)
        raise HTTPException(status_code=503, detail=str(exc)) from exc
    except Exception as exc:
        logger.exception("[trace=%s] Voiceprint extract failed: %s", trace_id, exc)
        raise HTTPException(status_code=500, detail=f"Voiceprint extract failed: {exc}") from exc

    elapsed = int((time.perf_counter() - start_ms) * 1000)
    return {
        "voiceprint_path": spk_path,
        "cache_status": status,
        "cost_ms": elapsed,
        "trace_id": trace_id,
    }


@router.post("/embed")
async def embed_texts(req: EmbedRequest, request: Request):
    """本地 CPU 中文文本向量化接口（默认 BAAI/bge-small-zh-v1.5，512 维，供 pgvector 语义检索使用）。"""
    trace_id = _resolve_trace_id(request)
    start_ms = time.perf_counter()
    cleaned = [t.strip() for t in (req.texts or []) if t and t.strip()]
    if not cleaned:
        raise HTTPException(status_code=400, detail="texts must contain at least one non-blank item")
    if len(cleaned) > 64:
        raise HTTPException(status_code=400, detail="texts batch size must not exceed 64")

    mode = (req.mode or "document").strip().lower()
    if mode not in {"document", "query"}:
        raise HTTPException(status_code=400, detail="mode must be 'document' or 'query'")

    try:
        vectors, dim = await embedding_engine.embed_texts(cleaned, mode=mode)
    except RuntimeError as exc:
        logger.warning("[trace=%s] Embedding unavailable: %s", trace_id, exc)
        raise HTTPException(status_code=503, detail=str(exc)) from exc
    except Exception as exc:
        logger.exception("[trace=%s] Embedding failed: %s", trace_id, exc)
        raise HTTPException(status_code=500, detail=f"Embedding failed: {exc}") from exc

    elapsed = int((time.perf_counter() - start_ms) * 1000)
    logger.info(
        "[trace=%s] Embed ok mode=%s count=%d dim=%d device=%s cost=%dms",
        trace_id, mode, len(vectors), dim, EMBEDDING_DEVICE, elapsed,
    )
    return {
        "embeddings": vectors,
        "dimension": dim,
        "model": embedding_engine.model_name,
        "device": EMBEDDING_DEVICE,
        "cost_ms": elapsed,
        "trace_id": trace_id,
    }
