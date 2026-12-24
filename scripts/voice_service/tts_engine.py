"""
多引擎语音合成模块（嘴巴模块）。

合成路由优先级（自动温和降级）：
1. 本地 CosyVoice 2-0.5B（直接调用阿里开源 `CosyVoice2.inference_instruct2` 官方 API，
   需角色已上传 5~15 秒参考干声 + 本地权重已就绪；全局单例 FP16 + GPU 串行信号量锁防 OOM）；
2. 远程 CosyVoice 克隆服务（可选，配置了 `COSYVOICE_API_URL` 时启用）；
3. 零显卡免费 Edge-TTS 神经网络多音色合成（带无效音色自动回退默认音色兜底）。
"""

import asyncio
from dataclasses import dataclass
import io
import json
from pathlib import Path
import re
import sys
import threading
from typing import Optional
import urllib.request

from audio_utils import ensure_16k_mono_wav, safe_cache_stem
from config import (
    COSYVOICE_API_URL,
    COSYVOICE_MODEL_DIR,
    COSYVOICE_REPO_DIR,
    DEFAULT_FALLBACK_VOICE,
    logger,
)

_TONE_INSTRUCT_MAP = {
    "energetic": "用开心充满活力、语调上扬的语气说",
    "empathetic": "用温柔低落、细腻安慰的语气轻声说",
    "bold": "用激动直率、充满干劲的语气说",
    "cautious": "用略带紧张、小心翼翼的语气说",
    "sassy": "用微微嫌弃又傲娇吐槽的语气说",
    "warm": "用温和亲切自然的语气说",
}

_EMOTION_INSTRUCT_MAP = {
    "happy": "用开心雀跃的语气说",
    "sad": "用温柔安慰、略带共情低落的语气说",
    "angry": "用坚定有力、替人打抱不平的语气说",
    "fear": "用谨慎关切的语气说",
    "disgust": "用嫌弃吐槽的语气说",
    "surprise": "用惊喜好奇的语气说",
}


@dataclass(frozen=True)
class TtsAudioResult:
    """统一 TTS 合成返回结果。"""
    audio_bytes: bytes
    media_type: str
    engine: str


class TtsOrchestrator:
    """多引擎 TTS 编排器（CosyVoice 2 全局单例 + GPU 串行锁 + Edge-TTS 兜底）。"""

    def __init__(self) -> None:
        self._cosyvoice_model = None
        self._cosyvoice_load_error: Optional[str] = None
        self._init_lock = threading.Lock()
        # 单卡 GPU 并发信号量：保证多 Agent / 多用户同时请求时排队推理，绝不爆显存
        self._gpu_semaphore = asyncio.Semaphore(1)

    @property
    def is_cosyvoice_present(self) -> bool:
        return (COSYVOICE_MODEL_DIR / "cosyvoice2.yaml").is_file()

    @property
    def is_cosyvoice_loaded(self) -> bool:
        return self._cosyvoice_model is not None

    def get_cosyvoice_model(self):
        """线程安全地懒加载官方 `CosyVoice2` 实例（FP16 单例）。"""
        if self._cosyvoice_model is not None:
            return self._cosyvoice_model
        with self._init_lock:
            if self._cosyvoice_model is not None:
                return self._cosyvoice_model
            if self._cosyvoice_load_error is not None:
                return None
            if not COSYVOICE_REPO_DIR.is_dir() or not self.is_cosyvoice_present:
                return None

            try:
                # 注入官方 CosyVoice 与 Matcha-TTS 源码目录，直接调用其推理 API
                for path_str in (
                    str(COSYVOICE_REPO_DIR),
                    str(COSYVOICE_REPO_DIR / "third_party" / "Matcha-TTS"),
                ):
                    if path_str not in sys.path:
                        sys.path.insert(0, path_str)

                import torch  # type: ignore
                from cosyvoice.cli.cosyvoice import CosyVoice2  # type: ignore

                use_fp16 = torch.cuda.is_available()
                logger.info("Loading CosyVoice2-0.5B from %s (fp16=%s) ...", COSYVOICE_MODEL_DIR, use_fp16)
                self._cosyvoice_model = CosyVoice2(
                    str(COSYVOICE_MODEL_DIR),
                    load_jit=False,
                    load_trt=False,
                    load_vllm=False,
                    fp16=use_fp16,
                )
                logger.info(
                    "CosyVoice2-0.5B loaded successfully (sample_rate=%d)",
                    self._cosyvoice_model.sample_rate,
                )
                return self._cosyvoice_model
            except Exception as exc:
                self._cosyvoice_load_error = str(exc)
                logger.exception("CosyVoice2-0.5B failed to load: %s", exc)
                return None

    def warm_up(self) -> None:
        """供服务启动后台预热调用。"""
        if self.is_cosyvoice_present:
            logger.info("[preload] Warming up CosyVoice2-0.5B into GPU...")
            self.get_cosyvoice_model()

    @staticmethod
    def build_instruct(emotion: str, tone: str) -> str:
        """把情绪标签与角色语气转换为 CosyVoice 2 官方格式指令（必须以 <|endofprompt|> 结尾，防止把指令念出来）。"""
        t = (tone or "").strip().lower()
        e = (emotion or "").strip().lower()
        desc = _TONE_INSTRUCT_MAP.get(t) or _EMOTION_INSTRUCT_MAP.get(e) or "用自然亲切的语气说"
        return f"{desc}<|endofprompt|>"

    @staticmethod
    def speed_to_edge_rate(speed: float) -> str:
        pct = int(round((max(0.5, min(2.0, speed)) - 1.0) * 100))
        return f"{pct:+d}%"

    @staticmethod
    def pitch_to_edge_hz(pitch: str) -> str:
        if not pitch:
            return "+0Hz"
        m = re.match(r"^\s*([+-]?\d+)\s*st\s*$", pitch, re.IGNORECASE)
        if m:
            return f"{int(m.group(1)) * 5:+d}Hz"
        if pitch.lower().endswith("hz"):
            return pitch
        return "+0Hz"

    def _run_cosyvoice_sync(
        self,
        text: str,
        reference_audio_path: str,
        emotion: str,
        tone: str,
        speed: float,
    ) -> bytes:
        """在工作线程中调用 CosyVoice2 官方 `inference_instruct2` 推理并编码为 WAV。"""
        import soundfile as sf  # type: ignore
        import torch  # type: ignore

        model = self.get_cosyvoice_model()
        if model is None:
            raise RuntimeError("CosyVoice2 model not available")

        # 裁剪前 8 秒参考干声（CosyVoice 2 音色还原甜点区间，同时大幅加速特征提取）
        prompt_wav = ensure_16k_mono_wav(
            reference_audio_path,
            cache_key=f"ref8s_{safe_cache_stem(reference_audio_path)}",
            max_seconds=8,
        )
        instruct = self.build_instruct(emotion, tone)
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

    async def _synthesize_edge(self, text: str, voice_id: str, rate: str, pitch: str) -> bytes:
        """调用 edge-tts 异步流式拉取 MP3 音频字节。"""
        import edge_tts  # type: ignore

        communicate = edge_tts.Communicate(text=text, voice=voice_id, rate=rate, pitch=pitch)
        buf = io.BytesIO()
        async for chunk in communicate.stream():
            if chunk["type"] == "audio":
                buf.write(chunk["data"])
        return buf.getvalue()

    async def synthesize(
        self,
        *,
        text: str,
        voice_id: str,
        speed: float,
        pitch: str,
        emotion: str,
        tone: str,
        reference_audio_path: str,
        trace_id: str,
    ) -> TtsAudioResult:
        """按「本地 CosyVoice2 -> 远程克隆 -> Edge-TTS」顺序执行合成。"""
        has_ref = bool(reference_audio_path and Path(reference_audio_path).is_file())

        # 1. 本地 CosyVoice 2-0.5B（GPU 单例串行排单）
        if has_ref and self.is_cosyvoice_present and self._cosyvoice_load_error is None:
            try:
                async with self._gpu_semaphore:
                    audio_bytes = await asyncio.to_thread(
                        self._run_cosyvoice_sync,
                        text,
                        reference_audio_path,
                        emotion,
                        tone,
                        speed,
                    )
                return TtsAudioResult(audio_bytes=audio_bytes, media_type="audio/wav", engine="cosyvoice2-local")
            except Exception as exc:
                logger.warning("[trace=%s] Local CosyVoice2 failed, falling back: %s", trace_id, exc)

        # 2. 远程外部克隆端点（可选分布式部署）
        if COSYVOICE_API_URL and has_ref:
            try:
                payload = json.dumps({
                    "text": text,
                    "reference_audio_path": reference_audio_path,
                    "emotion": emotion,
                    "tone": tone,
                    "speed": speed,
                }).encode("utf-8")
                http_req = urllib.request.Request(
                    f"{COSYVOICE_API_URL}/clone_tts",
                    data=payload,
                    headers={"Content-Type": "application/json", "X-Trace-Id": trace_id},
                    method="POST",
                )
                with urllib.request.urlopen(http_req, timeout=20) as resp:
                    return TtsAudioResult(
                        audio_bytes=resp.read(),
                        media_type=resp.headers.get("Content-Type", "audio/wav"),
                        engine="cosyvoice-remote",
                    )
            except Exception as exc:
                logger.warning("[trace=%s] Remote CosyVoice failed, falling back to edge-tts: %s", trace_id, exc)

        # 3. 兜底免费 Edge-TTS（自动降级无效音色 ID）
        requested_voice = voice_id if voice_id and "Neural" in voice_id else DEFAULT_FALLBACK_VOICE
        rate = self.speed_to_edge_rate(speed)
        pitch_hz = self.pitch_to_edge_hz(pitch)
        used_voice = requested_voice

        try:
            audio_bytes = await self._synthesize_edge(text, requested_voice, rate, pitch_hz)
        except ImportError as exc:
            raise RuntimeError("未安装 edge-tts，请执行: pip install edge-tts") from exc
        except Exception as exc:
            logger.warning(
                "[trace=%s] edge-tts failed for voice=%s (%s); retrying with fallback=%s",
                trace_id, requested_voice, exc, DEFAULT_FALLBACK_VOICE,
            )
            if requested_voice == DEFAULT_FALLBACK_VOICE:
                raise
            used_voice = DEFAULT_FALLBACK_VOICE
            audio_bytes = await self._synthesize_edge(text, DEFAULT_FALLBACK_VOICE, rate, pitch_hz)

        if not audio_bytes:
            raise RuntimeError("edge-tts returned empty audio")

        return TtsAudioResult(
            audio_bytes=audio_bytes,
            media_type="audio/mpeg",
            engine=f"edge-tts:{used_voice}",
        )


# 全局单例编排器
tts_engine = TtsOrchestrator()
