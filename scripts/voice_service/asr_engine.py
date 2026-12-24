"""
本地语音转文字 + 7 类声学情绪识别引擎（耳朵模块）。

底层直接调用阿里开源 `FunASR` 官方 `AutoModel` 推理接口加载 `SenseVoice-Small`：
- 默认跑 CPU（~70ms/句，占 0 显存），把 RTX 3060 6GB 显存全部让给 CosyVoice 2；
- 一次前向推理同时产出中文文本与 7 类声学情绪标签（happy/sad/angry/neutral/fear/disgust/surprise）。
"""

import asyncio
import os
from pathlib import Path
import re
import tempfile
import threading
from typing import Optional, Tuple

from audio_utils import ensure_16k_mono_wav
from config import ASR_DEVICE, SENSEVOICE_MODEL_DIR, SENSEVOICE_MODEL_ID, load_voice_prompts, logger


class SenseVoiceAsrEngine:
    """SenseVoice-Small 全局单例封装（带线程安全初始化锁）。"""

    def __init__(self) -> None:
        self._model = None
        self._load_error: Optional[str] = None
        self._init_lock = threading.Lock()

    @property
    def is_model_present(self) -> bool:
        return SENSEVOICE_MODEL_DIR.is_dir()

    @property
    def is_loaded(self) -> bool:
        return self._model is not None

    @property
    def load_error(self) -> Optional[str]:
        return self._load_error

    def get_model(self):
        """线程安全地懒加载 SenseVoice-Small 官方 AutoModel。"""
        if self._model is not None:
            return self._model
        with self._init_lock:
            if self._model is not None:
                return self._model
            if self._load_error is not None:
                return None
            try:
                from funasr import AutoModel  # type: ignore

                model_ref = str(SENSEVOICE_MODEL_DIR) if self.is_model_present else SENSEVOICE_MODEL_ID
                logger.info("Loading SenseVoice-Small from %s (device=%s) ...", model_ref, ASR_DEVICE)
                self._model = AutoModel(
                    model=model_ref, trust_remote_code=False, device=ASR_DEVICE, disable_update=True
                )
                logger.info("SenseVoice-Small ready on %s", ASR_DEVICE)
                return self._model
            except Exception as exc:
                self._load_error = str(exc)
                logger.warning("SenseVoice-Small unavailable: %s", exc)
                return None

    def warm_up(self) -> None:
        """供服务启动后台预热调用。"""
        if self.is_model_present:
            logger.info("[preload] Warming up SenseVoice-Small on %s...", ASR_DEVICE)
            self.get_model()

    @staticmethod
    def parse_sensevoice_output(raw: str) -> Tuple[str, str]:
        """
        按外置配置 `voice_prompts.json` 的 `asr.emotion_tag_map` 解析 SenseVoice 标签输出，例如：
        '<|zh|><|SAD|><|Speech|><|woitn|>明天答辩好紧张'
        -> ('明天答辩好紧张', 'sad')
        """
        asr_cfg = load_voice_prompts().get("asr", {})
        emotion_map = {str(k).upper(): str(v) for k, v in asr_cfg.get("emotion_tag_map", {}).items()}
        detected_emotion = str(asr_cfg.get("default_emotion", "neutral"))
        for tag in re.findall(r"<\|([A-Za-z_]+)\|>", raw):
            upper = tag.upper()
            if upper in emotion_map:
                detected_emotion = emotion_map[upper]
                break
        clean_text = re.sub(r"<\|[^|]+\|>", "", raw).strip()
        return clean_text, detected_emotion

    async def transcribe_bytes(self, audio_bytes: bytes, filename: Optional[str]) -> Tuple[str, str]:
        """将上传的音频字节转成 16kHz WAV 后放入工作线程执行识别，不阻塞 FastAPI 事件循环。"""
        model = self.get_model()
        if model is None:
            raise RuntimeError(
                "尚未安装本地 SenseVoice-Small 模型。请先按 scripts/voice_service/README.md "
                f"安装依赖并下载权重（当前状态: {self._load_error or 'not loaded'}）"
            )

        suffix = Path(filename or "audio.wav").suffix or ".wav"
        with tempfile.NamedTemporaryFile(delete=False, suffix=suffix) as tmp:
            tmp.write(audio_bytes)
            tmp_path = tmp.name

        wav_path: Optional[str] = None
        try:
            wav_path = ensure_16k_mono_wav(tmp_path)
            res = await asyncio.to_thread(
                model.generate, input=wav_path, cache={}, language="auto", use_itn=True
            )
            raw_text = res[0]["text"] if res and isinstance(res, list) else ""
            return self.parse_sensevoice_output(raw_text)
        finally:
            for path in {tmp_path, wav_path}:
                if path and os.path.exists(path):
                    try:
                        os.remove(path)
                    except OSError:
                        pass


# 全局单例实例
asr_engine = SenseVoiceAsrEngine()
