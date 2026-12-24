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
import gc
import io
import json
import os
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
    load_voice_prompts,
    logger,
)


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

                # 防止 6GB 笔记本显卡 CUDA 显存碎片化
                os.environ.setdefault("PYTORCH_CUDA_ALLOC_CONF", "max_split_size_mb:128")

                import onnxruntime  # type: ignore
                import torch  # type: ignore
                from cosyvoice.cli.cosyvoice import CosyVoice2  # type: ignore

                use_fp16 = torch.cuda.is_available()
                logger.info("Loading CosyVoice2-0.5B from %s (fp16=%s) ...", COSYVOICE_MODEL_DIR, use_fp16)

                # 关键显存优化（面向 6GB 显卡）：
                # CosyVoiceFrontEnd 默认会把 speech_tokenizer_v2.onnx 挂在 CUDAExecutionProvider 上，
                # 常驻吃掉 ~1.5~2GB 显存且从不归还 PyTorch，而合成阶段复用 `.spk.pt` 缓存时根本不会调它！
                # 初始化阶段强制 ONNX 走 CPU，彻底释放 ~1.5~2GB 显存留给 LLM + Flow + HiFT！
                orig_ort_session = onnxruntime.InferenceSession

                def _cpu_only_ort_session(*args, **kwargs):
                    kwargs["providers"] = ["CPUExecutionProvider"]
                    return orig_ort_session(*args, **kwargs)

                onnxruntime.InferenceSession = _cpu_only_ort_session
                try:
                    self._cosyvoice_model = CosyVoice2(
                        str(COSYVOICE_MODEL_DIR),
                        load_jit=False,
                        load_trt=False,
                        load_vllm=False,
                        fp16=use_fp16,
                    )
                finally:
                    onnxruntime.InferenceSession = orig_ort_session

                if use_fp16:
                    torch.cuda.empty_cache()
                    alloc_mb = torch.cuda.memory_allocated() / (1024 * 1024)
                    resv_mb = torch.cuda.memory_reserved() / (1024 * 1024)
                    logger.info(
                        "CosyVoice2-0.5B loaded successfully (sample_rate=%d, vram_alloc=%.0fMB, vram_reserved=%.0fMB)",
                        self._cosyvoice_model.sample_rate, alloc_mb, resv_mb,
                    )
                else:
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
        从外置配置 `voice_prompts.json` 动态解析语气/情绪对应的 CosyVoice 指令（支持保存即热更新）。

        支持三种写法：
        1. 任意配置文件中定义的英文情绪/语气键（如 `sad` / `angry` / `happy` / `energetic` / `empathetic`）；
        2. 直接填写中文自然语言指令（如 `用悲伤哭腔慢速说`、`用四川话开心说`），按配置模板透传给 CosyVoice；
        3. 未命中时按 `emotion` 兜底，最后回落到外置 `tts.default_instruct`。
        """
        tts_cfg = load_voice_prompts().get("tts", {})
        instruct_map = {str(k).lower(): str(v) for k, v in tts_cfg.get("instruct_map", {}).items()}
        low_priority = {str(item).lower() for item in tts_cfg.get("low_priority_tones", [])}
        default_instruct = str(tts_cfg.get("default_instruct", "")).strip()
        suffix = str(tts_cfg.get("instruct_suffix", "<|endofprompt|>"))
        zh_prefixes = tuple(str(p) for p in tts_cfg.get("zh_passthrough_prefixes", []) if p)
        zh_template = str(tts_cfg.get("zh_tone_template", "{tone}"))

        raw_tone = (tone or "").strip()
        raw_emotion = (emotion or "").strip()
        t_lower = raw_tone.lower()
        e_lower = raw_emotion.lower()

        # 优先匹配非低优先级默认词（如用户明确把 tone 设成了 sad / angry，或检测到了明确 emotion）
        if t_lower in instruct_map and t_lower not in low_priority:
            desc = instruct_map[t_lower]
        elif raw_tone and any("\u4e00" <= ch <= "\u9fff" for ch in raw_tone):
            # 用户直接在管理台输入了中文语气指令（如“悲伤低落”或“用四川话说”），直接解锁 CosyVoice 原生指令控制
            if zh_prefixes and raw_tone.startswith(zh_prefixes):
                desc = raw_tone
            else:
                desc = zh_template.format(tone=raw_tone)
        elif e_lower in instruct_map and e_lower not in low_priority:
            desc = instruct_map[e_lower]
        elif t_lower in instruct_map:
            desc = instruct_map[t_lower]
        elif e_lower in instruct_map:
            desc = instruct_map[e_lower]
        else:
            desc = default_instruct

        if suffix and desc.endswith(suffix):
            return desc
        return f"{desc}{suffix}"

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
                # 声纹缓存常驻 CPU 内存（仅 ~150KB），推理时按需拷贝到 GPU，避免多声纹累积占显存
                saved = torch.load(str(spk_file), map_location="cpu", weights_only=True)
                if isinstance(saved, dict) and "flow_embedding" in saved and "prompt_speech_feat" in saved:
                    self._voiceprint_cache[mem_key] = saved
                    return saved, "DISK_HIT"
            except Exception as exc:
                logger.warning("Failed to load cached voiceprint %s, re-extracting: %s", spk_file, exc)

        # 首次提取：按外置配置裁剪参考干声 -> 提取声纹向量 + 声学特征 -> 落盘为 .spk.pt 永久复用
        max_seconds = int(load_voice_prompts().get("tts", {}).get("reference_max_seconds", 8))
        prompt_wav = ensure_16k_mono_wav(
            str(ref_path),
            cache_key=f"ref{max_seconds}s_{safe_cache_stem(str(ref_path))}",
            max_seconds=max_seconds,
        )
        extracted = model.frontend.frontend_zero_shot("", "", prompt_wav, model.sample_rate, "")
        # 只持久化与说话人音色相关的 CPU 张量（不锁死 instruct 文本，保证每次都能自由切换情绪！）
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

        self._voiceprint_cache[mem_key] = voiceprint
        return voiceprint, "MISS_EXTRACTED"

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
        tts_cfg = load_voice_prompts().get("tts", {})
        speed_min = float(tts_cfg.get("speed_min", 0.7))
        speed_max = float(tts_cfg.get("speed_max", 1.5))
        clamped_speed = max(speed_min, min(speed_max, float(speed or 1.0)))

        # 动态注入当前情绪指令 token + 按需将 CPU 声纹拷贝到推理设备（既 0ms 复用声纹，又不长期占显存！）
        device = model.frontend.device
        device_vp = {k: v.to(device) for k, v in voiceprint.items()}
        instruct_token, instruct_token_len = model.frontend._extract_text_token(instruct)
        temp_spk_key = f"__iooi_cached_{trace_id}"
        model.frontend.spk2info[temp_spk_key] = {
            **device_vp,
            "prompt_text": instruct_token,
            "prompt_text_len": instruct_token_len,
            # frontend_instruct2 会 pop 掉 llm_prompt_speech_token，放个空占位即可满足接口契约
            "llm_prompt_speech_token": device_vp["flow_prompt_speech_token"],
            "llm_prompt_speech_token_len": device_vp["flow_prompt_speech_token_len"],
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
            del device_vp
            if torch.cuda.is_available():
                gc.collect()
                torch.cuda.empty_cache()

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

        # 3. 兜底免费 Edge-TTS（自动降级无效音色 ID，默认兜底音色从外置配置热读取）
        fallback_voice = str(
            load_voice_prompts().get("tts", {}).get("default_fallback_voice") or DEFAULT_FALLBACK_VOICE
        )
        requested_voice = voice_id if voice_id and "Neural" in voice_id else fallback_voice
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
                trace_id, requested_voice, exc, fallback_voice,
            )
            if requested_voice == fallback_voice:
                raise
            used_voice = fallback_voice
            audio_bytes = await self._synthesize_edge(text, fallback_voice, rate, pitch_hz)

        if not audio_bytes:
            raise RuntimeError("edge-tts returned empty audio")

        return TtsAudioResult(
            audio_bytes=audio_bytes,
            media_type="audio/mpeg",
            engine=f"edge-tts:{used_voice}",
        )


# 全局单例编排器
tts_engine = TtsOrchestrator()
