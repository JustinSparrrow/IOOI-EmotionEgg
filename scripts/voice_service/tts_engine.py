"""
多引擎语音合成模块（嘴巴模块）。

合成路由优先级（自动温和降级）：
1. 本地 CosyVoice 2-0.5B（直接调用阿里开源 `CosyVoice2.inference_instruct2` 官方 API，
   支持 **持久化声纹特征缓存 `.spk.pt`** —— 提取一次声纹后落盘复用，跳过重复 CPU ONNX 编码；
   支持自然语言情绪/方言指令控制；全局单例 FP16 + GPU 串行信号量锁防 OOM）；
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
import time
from typing import Dict, Optional, Tuple
import urllib.request

from audio_utils import ensure_16k_mono_wav, safe_cache_stem
from config import (
    COSYVOICE_API_URL,
    COSYVOICE_MODEL_DIR,
    COSYVOICE_REPO_DIR,
    DEFAULT_FALLBACK_VOICE,
    logger,
)

# 统一的情绪 / 语气 -> CosyVoice 2 高表现力自然语言情绪指令映射（中英文别名全覆盖）
_INSTRUCT_MAP = {
    "energetic": "用非常开心、元气满满、语调轻快上扬的语气说",
    "happy": "用非常开心、兴奋雀跃、带着笑意的语气说",
    "empathetic": "用温柔低落、细腻心疼、轻轻叹息的语气慢速说",
    "sad": "用非常悲伤、低落委屈、带着微微叹息和哽咽感的语气放慢语速说",
    "bold": "用激动直率、充满干劲、提高音量的语气说",
    "angry": "用明显生气、激动不满、加重语气的口吻快速说",
    "cautious": "用紧张慌张、小心翼翼、语速略急的语气说",
    "fear": "用害怕紧张、声音发紧、小心翼翼的语气说",
    "sassy": "用微微嫌弃、傲娇吐槽、略带挑眉感的语气说",
    "disgust": "用嫌弃无奈、撇嘴吐槽的语气说",
    "surprise": "用非常惊讶、眼前一亮、语调突然扬起的语气说",
    "warm": "用温和亲切自然的语气说",
}


@dataclass(frozen=True)
class TtsAudioResult:
    """统一 TTS 合成返回结果。"""
    audio_bytes: bytes
    media_type: str
    engine: str


class TtsOrchestrator:
    """多引擎 TTS 编排器（CosyVoice 2 全局单例 + 持久化声纹缓存 + GPU 串行锁 + Edge-TTS 兜底）。"""

    def __init__(self) -> None:
        self._cosyvoice_model = None
        self._cosyvoice_load_error: Optional[str] = None
        self._init_lock = threading.Lock()
        # 声纹特征内存缓存：key = "<audio_abs_path>:<mtime>" -> 声纹特征字典（仅 ~150KB）
        self._voiceprint_cache: Dict[str, dict] = {}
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
        """
        将语气/情绪转换为 CosyVoice 2 官方指令（必须以 `<|endofprompt|>` 结尾）。

        支持三种写法：
        1. 任意英文情绪/语气关键词（如 `sad` / `angry` / `happy` / `energetic` / `empathetic`）；
        2. 直接填写中文自然语言指令（如 `用悲伤哭腔慢速说`、`用四川话开心说`），原样透传给 CosyVoice 2；
        3. 未命中时按 `emotion` 兜底，默认自然亲切语气。
        """
        raw_tone = (tone or "").strip()
        raw_emotion = (emotion or "").strip()
        t_lower = raw_tone.lower()
        e_lower = raw_emotion.lower()

        # 优先匹配非默认泛化词（如用户明确把 tone 设成了 sad / angry 等，优先于 neutral）
        if t_lower in _INSTRUCT_MAP and t_lower != "warm":
            desc = _INSTRUCT_MAP[t_lower]
        elif raw_tone and any("\u4e00" <= ch <= "\u9fff" for ch in raw_tone):
            # 用户直接在管理台输入了中文语气指令（如“悲伤低落”或“用四川话说”），直接解锁 CosyVoice 2 原生指令控制！
            desc = raw_tone if raw_tone.startswith("用") or raw_tone.startswith("请") else f"用{raw_tone}的语气说"
        elif e_lower in _INSTRUCT_MAP:
            desc = _INSTRUCT_MAP[e_lower]
        elif t_lower in _INSTRUCT_MAP:
            desc = _INSTRUCT_MAP[t_lower]
        else:
            desc = "用自然亲切的语气说"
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

    def _get_or_extract_voiceprint(self, model, reference_audio_path: str) -> Tuple[dict, str]:
        """
        获取或首次提取参考干声的持久化声纹特征（`.spk.pt`，仅 ~150KB）。

        三级加速：内存缓存 -> 同目录 `.spk.pt` 磁盘缓存（重启不失效）-> 首次提取并落盘。
        跳过每次说话重复跑 CPU ONNX（campplus + speech_tokenizer_v2），每次合成立省 4~8 秒！
        """
        import torch  # type: ignore

        ref_path = Path(reference_audio_path).resolve()
        mtime = int(ref_path.stat().st_mtime) if ref_path.exists() else 0
        mem_key = f"{ref_path}:{mtime}"

        if mem_key in self._voiceprint_cache:
            return self._voiceprint_cache[mem_key], "RAM_HIT"

        spk_file = ref_path.with_suffix(ref_path.suffix + ".spk.pt")
        if spk_file.is_file() and int(spk_file.stat().st_mtime) >= mtime:
            try:
                saved = torch.load(str(spk_file), map_location=model.frontend.device, weights_only=True)
                if isinstance(saved, dict) and "flow_embedding" in saved and "prompt_speech_feat" in saved:
                    self._voiceprint_cache[mem_key] = saved
                    return saved, "DISK_HIT"
            except Exception as exc:
                logger.warning("Failed to load cached voiceprint %s, re-extracting: %s", spk_file, exc)

        # 首次提取：裁剪前 8 秒干声 -> 提取声纹向量 + 声学特征 -> 落盘为 .spk.pt 永久复用
        prompt_wav = ensure_16k_mono_wav(
            str(ref_path),
            cache_key=f"ref8s_{safe_cache_stem(str(ref_path))}",
            max_seconds=8,
        )
        extracted = model.frontend.frontend_zero_shot("", "", prompt_wav, model.sample_rate, "")
        # 只持久化与说话人音色相关的张量（不锁死 instruct 文本，保证每次都能自由切换情绪！）
        voiceprint = {
            "flow_prompt_speech_token": extracted["flow_prompt_speech_token"].detach().cpu(),
            "flow_prompt_speech_token_len": extracted["flow_prompt_speech_token_len"].detach().cpu(),
            "prompt_speech_feat": extracted["prompt_speech_feat"].detach().cpu(),
            "prompt_speech_feat_len": extracted["prompt_speech_feat_len"].detach().cpu(),
            "llm_embedding": extracted["llm_embedding"].detach().cpu(),
            "flow_embedding": extracted["flow_embedding"].detach().cpu(),
        }
        try:
            torch.save(voiceprint, str(spk_file))
            logger.info("Saved reusable voiceprint cache -> %s (%d bytes)", spk_file.name, spk_file.stat().st_size)
        except Exception as exc:
            logger.warning("Could not persist voiceprint cache %s: %s", spk_file, exc)

        # 转回推理设备后写入内存缓存
        device = model.frontend.device
        device_vp = {k: v.to(device) for k, v in voiceprint.items()}
        self._voiceprint_cache[mem_key] = device_vp
        return device_vp, "MISS_EXTRACTED"

    async def extract_voiceprint_file(self, reference_audio_path: str, trace_id: str) -> Tuple[str, str]:
        """
        对外预提取接口：在用户上传声纹入库时主动抽取 `.spk.pt` 声纹特征文件，
        让后续任意 Agent 绑定该声纹时 0ms 直接复用。
        """
        ref_path = Path(reference_audio_path).resolve()
        if not ref_path.is_file():
            raise FileNotFoundError(f"reference audio not found: {reference_audio_path}")
        if not self.is_cosyvoice_present:
            raise RuntimeError("CosyVoice2-0.5B model not present on this host")

        def _extract_sync() -> Tuple[str, str]:
            model = self.get_cosyvoice_model()
            if model is None:
                raise RuntimeError("CosyVoice2 model not available")
            _, status = self._get_or_extract_voiceprint(model, str(ref_path))
            spk_file = ref_path.with_suffix(ref_path.suffix + ".spk.pt")
            return str(spk_file), status

        async with self._gpu_semaphore:
            spk_path, status = await asyncio.to_thread(_extract_sync)
        logger.info("[trace=%s] Voiceprint pre-extract ok status=%s path=%s", trace_id, status, spk_path)
        return spk_path, status

    def _run_cosyvoice_sync(
        self,
        text: str,
        reference_audio_path: str,
        emotion: str,
        tone: str,
        speed: float,
        trace_id: str,
    ) -> bytes:
        """在工作线程中复用声纹缓存 + 注入动态情绪指令，调用 CosyVoice2 官方推理并编码 WAV。"""
        import soundfile as sf  # type: ignore
        import torch  # type: ignore

        model = self.get_cosyvoice_model()
        if model is None:
            raise RuntimeError("CosyVoice2 model not available")

        t0 = time.perf_counter()
        voiceprint, cache_status = self._get_or_extract_voiceprint(model, reference_audio_path)
        vp_ms = int((time.perf_counter() - t0) * 1000)

        instruct = self.build_instruct(emotion, tone)
        clamped_speed = max(0.7, min(1.5, float(speed or 1.0)))

        # 动态注入当前情绪指令 token + 复用已缓存声纹（既 0ms 复用声纹，又能逐句切换不同情绪！）
        instruct_token, instruct_token_len = model.frontend._extract_text_token(instruct)
        temp_spk_key = f"__iooi_cached_{trace_id}"
        model.frontend.spk2info[temp_spk_key] = {
            **voiceprint,
            "prompt_text": instruct_token,
            "prompt_text_len": instruct_token_len,
            # frontend_instruct2 会 pop 掉 llm_prompt_speech_token，放个空占位即可满足接口契约
            "llm_prompt_speech_token": voiceprint["flow_prompt_speech_token"],
            "llm_prompt_speech_token_len": voiceprint["flow_prompt_speech_token_len"],
        }

        logger.info(
            "[trace=%s] CosyVoice2 synth voiceprint=%s(%dms) instruct=%s speed=%.2f",
            trace_id, cache_status, vp_ms, instruct, clamped_speed,
        )

        chunks = []
        try:
            with torch.inference_mode():
                for out in model.inference_instruct2(
                    tts_text=text,
                    instruct_text=instruct,
                    prompt_wav="",
                    zero_shot_spk_id=temp_spk_key,
                    stream=False,
                    speed=clamped_speed,
                ):
                    chunks.append(out["tts_speech"].cpu())
        finally:
            model.frontend.spk2info.pop(temp_spk_key, None)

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

        # 1. 本地 CosyVoice 2-0.5B（GPU 单例串行排单 + .spk.pt 声纹缓存）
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
                        trace_id,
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
