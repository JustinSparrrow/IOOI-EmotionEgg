#!/usr/bin/env python3
"""
一键将本地语音模型与 CosyVoice 推理代码拉取到项目内的 models/ 目录（无任何盘符硬编码）。
可通过环境变量或根目录 .env 中的 IOOI_MODELS_DIR 自定义存放目录。

下载清单：
1. CosyVoice 官方推理代码 + Matcha-TTS 子模块 -> models/CosyVoice
2. iic/SenseVoiceSmall   (~0.9 GB) -> models/SenseVoiceSmall（本地 ASR + 7类声学情绪识别）
3. iic/CosyVoice2-0.5B   (~5.2 GB) -> models/CosyVoice2-0.5B（本地 5 秒零样本克隆 + 情绪指令控制）
"""

import os
from pathlib import Path
import subprocess
from modelscope import snapshot_download

PROJECT_ROOT = Path(__file__).resolve().parents[2]


def resolve_models_root() -> Path:
    raw = os.environ.get("IOOI_MODELS_DIR", "").strip()
    if not raw:
        return (PROJECT_ROOT / "models").resolve()
    p = Path(raw)
    return p if p.is_absolute() else (PROJECT_ROOT / p).resolve()


def main():
    models_root = resolve_models_root()
    models_root.mkdir(parents=True, exist_ok=True)

    cosy_repo = models_root / "CosyVoice"
    if not cosy_repo.is_dir():
        print(f"\n>>> Cloning CosyVoice repository -> {cosy_repo} ...")
        subprocess.run(
            [
                "git", "clone", "--depth=1", "--recursive",
                "https://github.com/FunAudioLLM/CosyVoice.git",
                str(cosy_repo),
            ],
            check=True,
        )

    targets = [
        ("iic/SenseVoiceSmall", models_root / "SenseVoiceSmall"),
        ("iic/CosyVoice2-0.5B", models_root / "CosyVoice2-0.5B"),
        ("BAAI/bge-small-zh-v1.5", models_root / "bge-small-zh-v1.5"),
    ]
    for model_id, local_dir in targets:
        print(f"\n>>> Downloading {model_id} -> {local_dir} ...")
        snapshot_download(model_id, local_dir=str(local_dir))
        print(f">>> Done: {local_dir}")

    print("\nAll local voice models are ready! Run `python server.py` inside `conda activate iooi-voice`.")


if __name__ == "__main__":
    main()
