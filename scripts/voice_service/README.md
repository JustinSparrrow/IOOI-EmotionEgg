# IOOI 情绪蛋 — 本地 Python 语音微服务（ASR 声学情绪 + 自定义音色 TTS）

默认监听 `http://127.0.0.1:18090`，与 Java 后端 `SPEECH_BASE_URL` 自动对接。

## 30 秒极速启动（零显卡即可听见 5 个小人不同声音说话！）

```bash
cd scripts/voice_service
pip install -r requirements.txt
python server.py
```

启动后验证：`http://127.0.0.1:18090/health`，然后刷新 Java 剧场网页勾选 **「🔊 自动语音播报」** 或在 **Agent 管理页** 点「试听音色」，5 位情绪小人立刻用各自不同的神经语音开口说话！

## 进阶：接入 5 秒零样本音色克隆 & SenseVoice 声学情绪识别

1. **开启服务端 ASR + 声学情绪识别（SenseVoice-Small）**：
   ```bash
   pip install funasr modelscope torchaudio
   # 若有 NVIDIA 显卡，可设置 ASR_DEVICE=cuda
   python server.py
   ```
2. **开启 5 秒零样本音色克隆（CosyVoice 2 / Fish-Speech / GPT-SoVITS）**：
   - 在 Agent 管理页面（`http://127.0.0.1:18080/agent-admin.html`）为对应角色上传或现录 5~15 秒参考干声；
   - 设置环境变量 `COSYVOICE_API_URL=http://127.0.0.1:50000` 启动本服务，系统会自动把角色参考音频路径透传给克隆引擎，失败时自动无感降级回 `edge-tts`。
