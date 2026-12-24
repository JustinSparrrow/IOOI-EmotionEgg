# IOOI 情绪蛋 — 本地 Python 语音微服务

默认监听 `http://127.0.0.1:18090`，日志文件统一输出到 `<项目根>/logs/iooi-voice.log`，与 Java 日志 `logs/iooi-app.log` 通过 `X-Trace-Id` 逐条关联。

---

## 模式一：零显卡极速体验（Edge-TTS，无需下载大模型）

```powershell
cd scripts/voice_service
pip install -r requirements.txt
python server.py
```

---

## 模式二：100% 全本地（SenseVoice-Small 声学情绪+ASR + CosyVoice 2-0.5B 5秒情绪克隆）

> 推荐环境：`Python 3.10`（`conda create -n iooi-voice python=3.10 -y`）+ NVIDIA 6GB+ 显卡（SenseVoice 跑 CPU 占 0 显存，CosyVoice 2 跑 GPU FP16 且带单卡串行锁防爆显存）。

### 1. 安装 PyTorch CUDA 12.1 + 语音依赖
```powershell
conda activate iooi-voice
cd scripts/voice_service

# 第一步：安装 PyTorch + torchaudio (CUDA 12.1)
pip install torch==2.3.1+cu121 torchaudio==2.3.1+cu121 --index-url https://download.pytorch.org/whl/cu121

# 第二步：安装 CosyVoice 2 + SenseVoice-Small + FastAPI + ffmpeg 解码依赖
pip install -r requirements-local.txt
```

### 2. 一键拉取模型代码与权重到项目内 `models/` 目录
```powershell
python download_models.py
```
拉取完成后目录结构为（权重文件已自动被 `.gitignore` 排除，不会触发 GitHub 100MB 限制）：
- `models/CosyVoice`
- `models/SenseVoiceSmall`（~0.9 GB）
- `models/CosyVoice2-0.5B`（~5.2 GB）

> 如需把模型放到其他磁盘，在项目根目录 `.env` 中增加一行 `IOOI_MODELS_DIR=你的路径` 即可，代码零盘符硬编码。

### 3. 启动语音服务
```powershell
conda activate iooi-voice
cd scripts/voice_service
python server.py
```
启动后会自动在后台预热模型；看到 `CosyVoice2-0.5B loaded successfully` 后：
- 打开 `http://127.0.0.1:18080/agent-admin.html` 给任意小人录/传 5 秒干声并点「🔊 试听小人合成声音」即可体验本地 CosyVoice 2 克隆与情绪控制；
- 打开 `http://127.0.0.1:18080/agent-playground.html` 点 🎙️ 录音提问即可体验本地 SenseVoice-Small 转文字 + 声学情绪识别。
