# 本地语音大模型存放目录（`models/`）

本目录用于存放 IOOI 情绪蛋本地语音微服务（`scripts/voice_service/server.py`）依赖的大模型权重与推理仓库：

```text
models/
├── README.md           # 本说明文件（纳入 Git 追踪）
├── CosyVoice/          # CosyVoice 官方推理代码 + Matcha-TTS（已加入 .gitignore）
├── CosyVoice2-0.5B/    # 5 秒零样本音色克隆 + 情绪指令模型，~5.2 GB（已加入 .gitignore）
└── SenseVoiceSmall/    # 语音转文字 + 7 类声学情绪模型，~0.9 GB（已加入 .gitignore）
```

> **为什么权重不直接提交到 GitHub？**
> GitHub 强制限制单文件上限为 **100 MB**（CosyVoice 2 单个权重文件超过 2 GB，无法直接 `git push`，也会导致仓库体积暴涨至 6GB+）。
> 因此本仓库采用标准工程规范：只提交目录约定与一键拉取脚本，新环境 clone 仓库后执行一次即可还原全部本地模型：
>
> ```powershell
> conda activate iooi-voice
> cd scripts/voice_service
> python download_models.py
> ```
>
> 如果磁盘空间紧张想把模型放在别的盘，只需在根目录 `.env` 中配置 `IOOI_MODELS_DIR=你的目标路径`，无需改任何代码。
