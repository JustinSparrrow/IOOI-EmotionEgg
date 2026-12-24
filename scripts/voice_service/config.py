"""
IOOI 情绪蛋语音微服务 — 统一配置与日志模块。

职责：
1. 自动读取项目根目录 `.env`（无需引入 python-dotenv）；
2. 解析零盘符硬编码的模型路径（默认 `<项目根>/models/`）；
3. 初始化与 Java 端 `logs/iooi-app.log` 对齐的滚动日志文件 `logs/iooi-voice.log`。
"""

import json
import logging
from logging.handlers import RotatingFileHandler
import os
from pathlib import Path
import threading
from typing import Any, Dict, Optional

# 项目根目录：scripts/voice_service/config.py -> 上溯两层即项目根
SERVICE_DIR = Path(__file__).resolve().parent
PROJECT_ROOT = SERVICE_DIR.parents[1]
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


def _resolve_voice_prompts_file() -> Path:
    """解析外置语音情绪/指令配置文件路径（默认同目录 `voice_prompts.json`，可用 `VOICE_PROMPTS_CONFIG` 覆盖）。"""
    raw = os.environ.get("VOICE_PROMPTS_CONFIG", "").strip()
    if not raw:
        return (SERVICE_DIR / "voice_prompts.json").resolve()
    path = Path(raw)
    return path if path.is_absolute() else (PROJECT_ROOT / path).resolve()


def configure_logger(*, reset_file: bool = False) -> logging.Logger:
    """
    初始化或重挂 `iooi.voice` 日志器（支持控制台 + 文件双输出）。

    注意：uvicorn 启动时会调用 `logging.config.dictConfig`，即使 `disable_existing_loggers=False`
    也可能关闭既有 FileHandler 的文件流；因此在 FastAPI `lifespan` 启动后需调用一次
    `configure_logger(reset_file=False)` 重新挂载活跃的 FileHandler，确保全程可靠落盘。
    """
    log = logging.getLogger("iooi.voice")
    log.setLevel(logging.INFO)
    log.propagate = False
    log.disabled = False

    # 清理旧 handler（避免重复输出或使用已被 uvicorn dictConfig 关闭的失效流）
    for h in list(log.handlers):
        log.removeHandler(h)
        try:
            h.close()
        except Exception:
            pass

    formatter = logging.Formatter(
        fmt="%(asctime)s  %(levelname)-5s --- [iooi-voice-service] %(message)s",
        datefmt="%Y-%m-%dT%H:%M:%S",
    )
    overwrite = os.environ.get("VOICE_LOG_OVERWRITE", "1") != "0"
    if overwrite:
        mode = "w" if reset_file else "a"
        file_handler: logging.Handler = logging.FileHandler(LOG_FILE, mode=mode, encoding="utf-8")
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


logger = configure_logger(reset_file=True)

# ---------------------------------------------------------------------------
# 外置情绪指令与 ASR 映射配置（支持 mtime 变更自动热更新，零代码硬编码）
# ---------------------------------------------------------------------------
VOICE_PROMPTS_FILE = _resolve_voice_prompts_file()
_prompts_lock = threading.Lock()
_prompts_cache: Optional[Dict[str, Any]] = None
_prompts_mtime: float = -1.0


def load_voice_prompts() -> Dict[str, Any]:
    """
    读取外置 `voice_prompts.json` 配置并按文件修改时间（mtime）自动热更新。

    - 正常情况下每次仅做一次微秒级 `stat()` 检查，命中内存快照；
    - 用户在线编辑保存后，下一次 `/tts` 或 `/asr` 请求立刻生效，无需重启模型；
    - 若编辑中途出现 JSON 语法错误，保留上一次有效快照并打警告日志，不中断服务。
    """
    global _prompts_cache, _prompts_mtime
    with _prompts_lock:
        try:
            current_mtime = VOICE_PROMPTS_FILE.stat().st_mtime
        except OSError as exc:
            if _prompts_cache is not None:
                return _prompts_cache
            logger.error("Voice prompts config file missing (%s): %s", VOICE_PROMPTS_FILE, exc)
            return {}

        if _prompts_cache is not None and current_mtime == _prompts_mtime:
            return _prompts_cache

        try:
            data = json.loads(VOICE_PROMPTS_FILE.read_text(encoding="utf-8"))
            if not isinstance(data, dict):
                raise ValueError("voice_prompts root must be a JSON object")
            first_load = _prompts_cache is None
            _prompts_cache = data
            _prompts_mtime = current_mtime
            if first_load:
                logger.info("Loaded external voice prompts config from %s", VOICE_PROMPTS_FILE)
            else:
                logger.info("Hot-reloaded external voice prompts config from %s", VOICE_PROMPTS_FILE)
            return _prompts_cache
        except Exception as exc:
            logger.warning(
                "Failed to parse voice prompts config %s (%s); keeping previous snapshot",
                VOICE_PROMPTS_FILE, exc,
            )
            return _prompts_cache if _prompts_cache is not None else {}


# ---------------------------------------------------------------------------
# 模型路径与服务端点配置
# ---------------------------------------------------------------------------
MODELS_ROOT = _resolve_models_root()
COSYVOICE_REPO_DIR = Path(os.environ.get("COSYVOICE_REPO_DIR", str(MODELS_ROOT / "CosyVoice")))
COSYVOICE_MODEL_DIR = Path(os.environ.get("COSYVOICE_MODEL_DIR", str(MODELS_ROOT / "CosyVoice2-0.5B")))
SENSEVOICE_MODEL_DIR = Path(os.environ.get("SENSEVOICE_MODEL_DIR", str(MODELS_ROOT / "SenseVoiceSmall")))
SENSEVOICE_MODEL_ID = os.environ.get("SENSEVOICE_MODEL_ID", "iic/SenseVoiceSmall")
EMBEDDING_MODEL_DIR = Path(os.environ.get("EMBEDDING_MODEL_DIR", str(MODELS_ROOT / "bge-small-zh-v1.5")))
EMBEDDING_MODEL_ID = os.environ.get("EMBEDDING_MODEL_ID", "BAAI/bge-small-zh-v1.5")

# 可选：远程独立 GPU 克隆服务地址（分布式部署时使用）
COSYVOICE_API_URL = os.environ.get("COSYVOICE_API_URL", "").strip().rstrip("/")
DEFAULT_FALLBACK_VOICE = os.environ.get(
    "DEFAULT_FALLBACK_VOICE",
    str(load_voice_prompts().get("tts", {}).get("default_fallback_voice", "zh-CN-XiaoxiaoNeural")),
)
VOICE_SERVICE_PORT = int(os.environ.get("VOICE_SERVICE_PORT", "18090"))
VOICE_PRELOAD = os.environ.get("VOICE_PRELOAD", "1") != "0"
ASR_DEVICE = os.environ.get("ASR_DEVICE", "cpu")
EMBEDDING_DEVICE = os.environ.get("EMBEDDING_DEVICE", "cpu")
