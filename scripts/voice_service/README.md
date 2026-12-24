# IOOI 情绪蛋 — 本地 Python 语音微服务

默认监听 `http://127.0.0.1:18090`，日志文件统一输出到 `<项目根>/logs/iooi-voice.log`，与 Java 日志 `logs/iooi-app.log` 通过 `X-Trace-Id` 逐条关联。

---

## 模式一：零显卡极速体验（Edge-TTS，无需下载大模型）

```powershell
cd D:\Desktop\IOOI\scripts\voice_service
pip install -r requirements.txt
python server.py
```

---

## 模式二：100% 全本地（SenseVoice-Small 声学情绪+ASR + CosyVoice 2-0.5B 5秒情绪克隆）

> 推荐环境：`Python 3.10`（已创建 `conda activate iooi-voice`）+ NVIDIA 6GB+ 显卡（SenseVoice 跑 CPU 占 0 显存，CosyVoice 2 跑 GPU FP16 且带单卡串行锁防爆显存）。

### 1. 仓库代码（已拉好）
- 存放路径：`F:\iooi_local_models\CosyVoice`
- 若换机器需重拉：
  ```powershell
  git clone --depth=1 --recursive https://github.com/FunAudioLLM/CosyVoice.git F:\iooi_local_models\CosyVoice
  ```

### 2. 安装 PyTorch CUDA 12.1 + 语音依赖
```powershell
conda activate iooi-voice
cd D:\Desktop\IOOI\scripts\voice_service

# 第一步：安装 PyTorch + torchaudio (CUDA 12.1，约 2.4GB；按自己最快的源二选一)
# 方式 A（官方源，开代理快）：
pip install torch==2.3.1+cu121 torchaudio==2.3.1+cu121 --index-url https://download.pytorch.org/whl/cu121
# 方式 B（南京大学国内直连镜像，关闭代理直连）：
# pip install torch==2.3.1+cu121 torchaudio==2.3.1+cu121 --index-url https://mirror.nju.edu.cn/pytorch/whl/cu121

# 第二步：安装 CosyVoice 2 + SenseVoice-Small + FastAPI + ffmpeg 解码依赖
pip install -r requirements-local.txt
```

### 3. 下载两个阿里魔搭（ModelScope）开源模型权重（总计约 4.4 GB）
直接运行本目录的一键脚本即可自动落到 `F:\iooi_local_models\`：
```powershell
python download_models.py
```
或者手动下载后放到对应目录：
- `iic/SenseVoiceSmall` → `F:\iooi_local_models\SenseVoiceSmall`（约 900 MB）
- `iic/CosyVoice2-0.5B` → `F:\iooi_local_models\CosyVoice2-0.5B`（约 3.5 GB）

### 4. 启动语音服务
```powershell
conda activate iooi-voice
cd D:\Desktop\IOOI\scripts\voice_service
python server.py
```
访问 `http://127.0.0.1:18090/health`，看到 `cosyvoice_local_present: true` 和 `sensevoice_local_present: true` 即全部接通！
- 在 `agent-admin.html` 给任意小人录制或上传 5 秒参考干声后，点击「🔊 试听小人合成声音」或回剧场聊天，就会自动切走 **本地 CosyVoice 2 克隆音色 + 情绪控制**！
- 在 `agent-playground.html` 点 🎙️ 录音说话，就会自动走 **本地 SenseVoice-Small 转文字 + 7类声学情绪识别**！
