"""
音频格式预处理工具模块。

职责：
- 统一将浏览器 MediaRecorder（webm/opus）或树莓派/手机上传的音频（mp3/m4a/高采样率 wav）
  转换为 CosyVoice 2 与 SenseVoice-Small 标准要求的 16kHz 单声道 16-bit PCM WAV；
- 支持按文件修改时间缓存参考干声，避免每次说话重复转码；
- 支持自动裁剪参考干声至 15 秒内，兼顾音色克隆还原度与推理速度（规避 30 秒硬上限）。
"""

from pathlib import Path
import re
import subprocess
import tempfile
from typing import Optional
import uuid

from config import logger

# 临时转码缓存目录
WAV_CACHE_DIR = Path(tempfile.gettempdir()) / "iooi_voice_wav_cache"
WAV_CACHE_DIR.mkdir(parents=True, exist_ok=True)


def resolve_ffmpeg_exe() -> str:
    """优先使用 imageio-ffmpeg 内置静态二进制，回退到系统 PATH 中的 ffmpeg。"""
    try:
        import imageio_ffmpeg  # type: ignore

        return imageio_ffmpeg.get_ffmpeg_exe()
    except Exception:
        return "ffmpeg"


def ensure_16k_mono_wav(
    src_path: str,
    cache_key: Optional[str] = None,
    max_seconds: Optional[int] = None,
) -> str:
    """
    将任意格式音频转换为 16kHz 单声道 PCM WAV。

    :param src_path: 原始音频文件路径
    :param cache_key: 缓存键（传入后若源文件未变化则直接复用已转码 WAV）
    :param max_seconds: 可选最大截断时长（秒），用于限制音色克隆参考音频长度
    :return: 可直接送入模型推理的 WAV 路径
    """
    src = Path(src_path)
    if cache_key:
        mtime_tag = int(src.stat().st_mtime) if src.exists() else 0
        out_path = WAV_CACHE_DIR / f"{cache_key}_{mtime_tag}.wav"
        if out_path.is_file() and out_path.stat().st_size > 100:
            return str(out_path)
    else:
        out_path = WAV_CACHE_DIR / f"tmp_{uuid.uuid4().hex[:10]}.wav"

    cmd = [resolve_ffmpeg_exe(), "-y", "-i", str(src)]
    if max_seconds and max_seconds > 0:
        cmd.extend(["-t", str(max_seconds)])
    cmd.extend(["-ac", "1", "-ar", "16000", "-sample_fmt", "s16", str(out_path)])

    try:
        subprocess.run(cmd, check=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=15)
        return str(out_path)
    except Exception as exc:
        logger.warning("ffmpeg convert failed for %s (%s), using original path", src, exc)
        return str(src)


def safe_cache_stem(file_path: str) -> str:
    """从文件路径提取安全的缓存前缀。"""
    return re.sub(r"[^a-zA-Z0-9_-]", "_", Path(file_path).stem)
