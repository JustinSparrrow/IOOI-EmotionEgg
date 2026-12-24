#!/usr/bin/env python3
"""
一键从阿里魔搭社区（ModelScope）下载本地语音模型权重到 F:/iooi_local_models/
（可通过环境变量 IOOI_MODELS_DIR 修改存放目录）。

下载清单：
1. iic/SenseVoiceSmall   (~900 MB)  — 本地语音转文字 + 7类声学情绪识别
2. iic/CosyVoice2-0.5B   (~3.5 GB)  — 本地 5 秒零样本音色克隆 + 自然语言情绪指令合成
"""

import os
from pathlib import Path
from modelscope import snapshot_download


def main():
    models_root = Path(os.environ.get("IOOI_MODELS_DIR", "F:/iooi_local_models"))
    models_root.mkdir(parents=True, exist_ok=True)

    targets = [
        ("iic/SenseVoiceSmall", models_root / "SenseVoiceSmall"),
        ("iic/CosyVoice2-0.5B", models_root / "CosyVoice2-0.5B"),
    ]
    for model_id, local_dir in targets:
        print(f"\n>>> Downloading {model_id} -> {local_dir} ...")
        snapshot_download(model_id, local_dir=str(local_dir))
        print(f">>> Done: {local_dir}")

    print("\nAll local voice models are ready! Run `python server.py` inside `conda activate iooi-voice`.")


if __name__ == "__main__":
    main()
