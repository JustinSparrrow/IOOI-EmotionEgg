#!/usr/bin/env python3
"""
IOOI 情绪蛋 — 本地 Python 语音微服务启动入口。

模块化目录结构：
- config.py      ：读取 .env、相对路径 models/ 与双端对齐日志 logs/iooi-voice.log
- audio_utils.py ：ffmpeg 16kHz 单声道 WAV 转码、裁剪与缓存
- asr_engine.py  ：SenseVoice-Small（本地语音转文字 + 7类声学情绪识别，默认 CPU 0 显存）
- tts_engine.py  ：CosyVoice 2-0.5B（本地 5 秒音色克隆 + 情绪指令，GPU 单例串行锁）+ Edge-TTS 兜底
- routes.py      ：FastAPI HTTP 路由与 X-Trace-Id 链路关联
"""

from contextlib import asynccontextmanager
from pathlib import Path
import sys
import threading

# 确保无论从哪个工作目录启动 `python scripts/voice_service/server.py`，同级模块均可正常导入
_SERVICE_DIR = str(Path(__file__).resolve().parent)
if _SERVICE_DIR not in sys.path:
    sys.path.insert(0, _SERVICE_DIR)

from fastapi import FastAPI

from asr_engine import asr_engine
from config import LOG_FILE, MODELS_ROOT, VOICE_PRELOAD, VOICE_SERVICE_PORT, configure_logger, logger
from embedding_engine import embedding_engine
from routes import router
from tts_engine import tts_engine


@asynccontextmanager
async def lifespan(_app: FastAPI):
    """服务启动后重新挂载活跃文件日志流，并在后台线程静默预热本地模型。"""
    # 关键：在 uvicorn dictConfig 执行完之后重挂 FileHandler，彻底解决日志只打第一行就不落盘的问题
    configure_logger(reset_file=False)
    logger.info("Voice service ASGI lifespan ready (preload=%s)", VOICE_PRELOAD)
    if VOICE_PRELOAD:
        def _preload():
            tts_engine.warm_up()
            asr_engine.warm_up()
            embedding_engine.warm_up()

        threading.Thread(target=_preload, name="voice-model-preload", daemon=True).start()
    yield


app = FastAPI(title="IOOI EmotionEgg Voice Service", version="2.3.0", lifespan=lifespan)
app.include_router(router)


if __name__ == "__main__":
    import copy
    import uvicorn
    from uvicorn.config import LOGGING_CONFIG

    # 关键修复：uvicorn 默认 dictConfig 会把 disable_existing_loggers 设为 True，
    # 导致自定义 iooi.voice 日志在启动第一行之后被静默关闭；显式改为 False 即可全程正常写盘！
    uvicorn_log_config = copy.deepcopy(LOGGING_CONFIG)
    uvicorn_log_config["disable_existing_loggers"] = False

    logger.info(
        "Starting IOOI Voice Service on http://127.0.0.1:%d (models_root=%s, log=%s)",
        VOICE_SERVICE_PORT, MODELS_ROOT, LOG_FILE,
    )
    uvicorn.run(app, host="127.0.0.1", port=VOICE_SERVICE_PORT, log_config=uvicorn_log_config)
