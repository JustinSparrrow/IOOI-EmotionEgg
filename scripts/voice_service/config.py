"""
IOOI 情绪蛋语音微服务 — 统一配置与日志模块。

职责：
1. 自动读取项目根目录 `.env`（无需引入 python-dotenv）；
2. 解析零盘符硬编码的模型路径（默认 `<项目根>/models/`）；
3. 初始化与 Java 端 `logs/iooi-app.log` 对齐的滚动日志文件 `logs/iooi-voice.log`。
"""

import logging
from logging.handlers import RotatingFileHandler
import os
from pathlib import Path

# 项目根目录：scripts/voice_service/config.py -> 上溯两层即项目根
PROJECT_ROOT = Path(__file__).resolve().parents[2]
LOG_DIR = PROJECT_ROOT / "logs"
LOG_DIR.mkdir(parents=True, exist_ok=True)
LOG_FILE = LOG_DIR / "iooi-voice.log"


def _load_root_dotenv() -> None:
    """轻量读取项目根 `.env` 中尚未在系统环境变量里定义的配置项。"""
    env_file = PROJECT_ROOT / ".env"
    if not env_file.is_file():
        return
    try:
        for raw_line in env_file.read_text(encoding="utf-8").splitlines():
            line = raw_line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            key, value = line.split("=", 1)
            key = key.strip()
            value = value.strip().strip('"').strip("'")
            if key and key not in os.environ:
                os.environ[key] = value
    except OSError:
        pass


_load_root_dotenv()


def _resolve_models_root() -> Path:
    """解析模型根目录：默认 `<项目根>/models`，支持 `.env` 或环境变量 `IOOI_MODELS_DIR` 覆盖。"""
    raw = os.environ.get("IOOI_MODELS_DIR", "").strip()
    if not raw:
        return (PROJECT_ROOT / "models").resolve()
    path = Path(raw)
    return path if path.is_absolute() else (PROJECT_ROOT / path).resolve()


def _init_logger() -> logging.Logger:
    """初始化控制台 + 日志文件双输出；本地开发默认每次启动覆盖旧日志（生产设 VOICE_LOG_OVERWRITE=0 切回滚动保留）。"""
    log = logging.getLogger("iooi.voice")
    log.setLevel(logging.INFO)
    if not log.handlers:
        formatter = logging.Formatter(
            fmt="%(asctime)s  %(levelname)-5s --- [iooi-voice-service] %(message)s",
            datefmt="%Y-%m-%dT%H:%M:%S",
        )
        overwrite = os.environ.get("VOICE_LOG_OVERWRITE", "1") != "0"
        if overwrite:
            file_handler: logging.Handler = logging.FileHandler(LOG_FILE, mode="w", encoding="utf-8")
        else:
            file_handler = RotatingFileHandler(
                LOG_FILE, maxBytes=10 * 1024 * 1024, backupCount=7, encoding="utf-8"
            )
        file_handler.setFormatter(formatter)
        console_handler = logging.StreamHandler()
        console_handler.setFormatter(formatter)
        log.addHandler(file_handler)
        log.addHandler(console_handler)
    return log


logger = _init_logger()

# ---------------------------------------------------------------------------
# 模型路径与服务端点配置
# ---------------------------------------------------------------------------
MODELS_ROOT = _resolve_models_root()
COSYVOICE_REPO_DIR = Path(os.environ.get("COSYVOICE_REPO_DIR", str(MODELS_ROOT / "CosyVoice")))
COSYVOICE_MODEL_DIR = Path(os.environ.get("COSYVOICE_MODEL_DIR", str(MODELS_ROOT / "CosyVoice2-0.5B")))
SENSEVOICE_MODEL_DIR = Path(os.environ.get("SENSEVOICE_MODEL_DIR", str(MODELS_ROOT / "SenseVoiceSmall")))
SENSEVOICE_MODEL_ID = os.environ.get("SENSEVOICE_MODEL_ID", "iic/SenseVoiceSmall")

# 可选：远程独立 GPU 克隆服务地址（分布式部署时使用）
COSYVOICE_API_URL = os.environ.get("COSYVOICE_API_URL", "").strip().rstrip("/")
DEFAULT_FALLBACK_VOICE = "zh-CN-XiaoxiaoNeural"
VOICE_SERVICE_PORT = int(os.environ.get("VOICE_SERVICE_PORT", "18090"))
VOICE_PRELOAD = os.environ.get("VOICE_PRELOAD", "1") != "0"
ASR_DEVICE = os.environ.get("ASR_DEVICE", "cpu")
