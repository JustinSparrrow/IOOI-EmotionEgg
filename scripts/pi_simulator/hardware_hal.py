#!/usr/bin/env python3
"""
IOOI 情绪蛋 — 树莓派硬件抽象层（HAL）与本地桌面模拟器。

设计理念（软硬件解耦，方便硬件同学直接对接真机）：
- 上层 `egg_client.py` 只关心 SSE 协议、双认证与 Barge-In 打断状态机，不写任何 GPIO / 声卡底层细节；
- 硬件同学拿到树莓派真机后，只需实现 `EggHardwareAdapter` 的 5 个方法
  （灯效 / 屏幕表情动画 / 语音顺序播报 / Barge-In 秒停播 / 麦克风录音），即可无缝替换模拟器。
"""

from abc import ABC, abstractmethod
from pathlib import Path
import queue
import shutil
import subprocess
import tempfile
import threading
import time
from typing import Optional, Tuple


class EggHardwareAdapter(ABC):
    """情绪蛋边缘端硬件抽象接口（LED 灯环 + 屏幕表情 + 扬声器队列 + 麦克风采集）。"""

    @abstractmethod
    def set_led_color(self, hex_color: str, speaker_name: str = "") -> None:
        """切换情绪蛋呼吸灯颜色（如 #FFD166 乐乐黄 / #64B5F6 忧忧蓝）。"""

    @abstractmethod
    def play_animation(self, asset_id: str, speaker_name: str = "") -> None:
        """播放后端白名单校验后的安全表情动画（如 anim_happy_jump / anim_hug_warm）。"""

    @abstractmethod
    def enqueue_audio(self, audio_bytes: bytes, content_type: str, speaker_id: str, epoch: int) -> None:
        """将服务端下发的小人语音音频（WAV / MP3）压入顺序播放队列。"""

    @abstractmethod
    def stop_audio_immediately(self) -> None:
        """Barge-In 语音打断硬钩子：立刻静音并清空尚未播完的旧小人音频队列。"""

    @abstractmethod
    def wait_audio_drained(self, timeout_sec: float = 30.0) -> None:
        """等待当前播放队列全部播完（用于命令行单次调用退出前不截断声音）。"""

    @abstractmethod
    def record_voice_clip(self, duration_sec: float = 4.0) -> Tuple[bytes, str]:
        """采集一段用户语音（返回 (原始音频字节, 文件名)）。"""

    def close(self) -> None:
        """释放硬件资源与后台播放线程。"""


class SimulatedEggHardware(EggHardwareAdapter):
    """
    本地桌面模拟器实现（Windows / Linux / macOS 零额外依赖即开即跑）。

    - 在终端以直观日志模拟 LED 灯色、屏幕动画、语音播放与 Barge-In 秒停播；
    - 可选 `--play-audio` 在本机扬声器播放 WAV（Windows 原生 winsound / Linux aplay / ffplay）；
    - 可选 `--save-audio-dir` 将每句合成音频落盘，方便离线核验音色与情绪表现。
    """

    def __init__(self, *, play_audio: bool = False, save_audio_dir: Optional[Path] = None) -> None:
        self._play_audio = play_audio
        self._save_audio_dir = save_audio_dir
        if self._save_audio_dir:
            self._save_audio_dir.mkdir(parents=True, exist_ok=True)

        self._audio_queue: "queue.Queue[Optional[Tuple[bytes, str, str, int]]]" = queue.Queue()
        self._cancel_event = threading.Event()
        self._active_proc: Optional[subprocess.Popen] = None
        self._proc_lock = threading.Lock()
        self._counter = 0
        self._worker = threading.Thread(target=self._playback_loop, name="egg-sim-audio", daemon=True)
        self._worker.start()

    def set_led_color(self, hex_color: str, speaker_name: str = "") -> None:
        who = f" ({speaker_name})" if speaker_name else ""
        print(f"  💡 [HAL-LED]   切换呼吸灯 -> {hex_color}{who}")

    def play_animation(self, asset_id: str, speaker_name: str = "") -> None:
        who = f" ({speaker_name})" if speaker_name else ""
        print(f"  🎬 [HAL-LCD]   播放白名单动画 -> {asset_id}{who}")

    def enqueue_audio(self, audio_bytes: bytes, content_type: str, speaker_id: str, epoch: int) -> None:
        self._cancel_event.clear()
        self._counter += 1
        ext = ".wav" if "wav" in (content_type or "").lower() else ".mp3"
        saved_hint = ""
        if self._save_audio_dir:
            out_file = self._save_audio_dir / f"epoch{epoch}_{self._counter:02d}_{speaker_id}{ext}"
            out_file.write_bytes(audio_bytes)
            saved_hint = f" (已存 {out_file.name})"
        print(
            f"  🔊 [HAL-SPK]   入队语音 speaker={speaker_id} mime={content_type} "
            f"bytes={len(audio_bytes)}{saved_hint}"
        )
        if self._play_audio:
            self._audio_queue.put((audio_bytes, content_type, speaker_id, epoch))

    def stop_audio_immediately(self) -> None:
        """清空待播队列并强制中止正在播放的音频进程（毫秒级 Barge-In 响应）。"""
        self._cancel_event.set()
        dropped = 0
        while True:
            try:
                item = self._audio_queue.get_nowait()
                if item is not None:
                    dropped += 1
                self._audio_queue.task_done()
            except queue.Empty:
                break
        with self._proc_lock:
            if self._active_proc and self._active_proc.poll() is None:
                try:
                    self._active_proc.terminate()
                except OSError:
                    pass
                self._active_proc = None
        if dropped > 0:
            print(f"  ⚡ [HAL-SPK]   Barge-In 秒停播，已丢弃 {dropped} 段旧音频")

    def wait_audio_drained(self, timeout_sec: float = 30.0) -> None:
        if not self._play_audio:
            return
        deadline = time.monotonic() + timeout_sec
        while self._audio_queue.unfinished_tasks > 0 and time.monotonic() < deadline:
            time.sleep(0.05)

    def record_voice_clip(self, duration_sec: float = 4.0) -> Tuple[bytes, str]:
        """
        尝试调用系统录音工具（Linux 树莓派 `arecord`）录制 16kHz 单声道 WAV。
        Windows 开发机若无麦克风命令行工具，推荐使用 `voice --wav <音频文件>` 模拟输入。
        """
        arecord = shutil.which("arecord")
        if not arecord:
            raise RuntimeError(
                "当前环境未检测到 Linux `arecord` 录音命令。开发机本地模拟请改用 `voice --wav <样本文件>`。"
            )
        with tempfile.NamedTemporaryFile(suffix=".wav", delete=False) as tmp:
            wav_path = Path(tmp.name)
        try:
            print(f"  🎙️ [HAL-MIC]   正在录音 {duration_sec:.1f} 秒（16kHz 单声道 PCM）...")
            subprocess.run(
                [
                    arecord, "-q", "-f", "S16_LE", "-r", "16000", "-c", "1",
                    "-d", str(max(1, int(round(duration_sec)))), str(wav_path),
                ],
                check=True,
            )
            return wav_path.read_bytes(), "pi_mic.wav"
        finally:
            if wav_path.exists():
                wav_path.unlink(missing_ok=True)

    def close(self) -> None:
        self.stop_audio_immediately()
        self._audio_queue.put(None)

    def _playback_loop(self) -> None:
        while True:
            item = self._audio_queue.get()
            if item is None:
                self._audio_queue.task_done()
                return
            audio_bytes, content_type, _, _ = item
            try:
                if not self._cancel_event.is_set():
                    self._play_once(audio_bytes, content_type)
            finally:
                self._audio_queue.task_done()

    def _play_once(self, audio_bytes: bytes, content_type: str) -> None:
        is_wav = "wav" in (content_type or "").lower()
        suffix = ".wav" if is_wav else ".mp3"
        with tempfile.NamedTemporaryFile(suffix=suffix, delete=False) as tmp:
            tmp.write(audio_bytes)
            tmp_path = Path(tmp.name)
        try:
            # 1. Windows 原生播放 WAV（零外部依赖）
            if is_wav and hasattr(subprocess, "CREATE_NO_WINDOW"):
                try:
                    import winsound  # type: ignore

                    winsound.PlaySound(str(tmp_path), winsound.SND_FILENAME)
                    return
                except Exception:
                    pass
            # 2. 跨平台回退：ffplay / aplay
            player = shutil.which("ffplay")
            cmd = [player, "-nodisp", "-autoexit", "-loglevel", "quiet", str(tmp_path)] if player else None
            if cmd is None and is_wav and shutil.which("aplay"):
                cmd = ["aplay", "-q", str(tmp_path)]
            if cmd:
                proc = subprocess.Popen(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
                with self._proc_lock:
                    self._active_proc = proc
                proc.wait()
                with self._proc_lock:
                    self._active_proc = None
        finally:
            tmp_path.unlink(missing_ok=True)


class RaspberryPiHardwareSkeleton(SimulatedEggHardware):
    """
    树莓派真机硬件对接骨架（伪代码 / 参考实现，供硬件端同学按外设型号直接填充）。

    推荐外设与驱动清单（Raspberry Pi 4B / 5 + Raspberry Pi OS 64-bit）：
    -----------------------------------------------------------------------
    1. 呼吸灯环（WS2812B / NeoPixel，接 GPIO 18 PWM）：
       `pip install rpi_ws281x adafruit-circuitpython-neopixel`
       >>> pixels = neopixel.NeoPixel(board.D18, 12, brightness=0.35)
       >>> r, g, b = int(hex_color[1:3], 16), int(hex_color[3:5], 16), int(hex_color[5:7], 16)
       >>> pixels.fill((r, g, b))

    2. 圆形表情屏（GC9A01 SPI LCD 或 SSD1306 OLED）：
       `pip install luma.lcd` 或 `pygame`
       >>> 将 7 个白名单动画编号映射到树莓派本地预置的 GIF/帧序列目录：
       >>> /opt/iooi/assets/{asset_id}/*.png
       >>> 后端 HardwareAssetWhitelist 保证永远只会下发这 7 个编号之一，绝不触发越界文件读取。

    3. 音频输入/输出（ReSpeaker 2-Mic HAT 或 USB 免驱麦克风 + 3.5mm/I2S 功放）：
       - 录音：使用 `arecord -f S16_LE -r 16000 -c 1` 或 `webrtcvad`（检测到静音 0.8s 自动截断）；
       - 播放：WAV 直接 `aplay -q`，MP3 用 `mpg123 -q` 或 `ffplay`；
       - Barge-In 物理打断：在独立线程监听语音唤醒词（`openWakeWord`）或外壳电容触摸中断引脚，
         一旦触发立即调用 `stop_audio_immediately()` 并向后端发新一轮 `/api/agent/voice/stream`
         （后端自动递增 Epoch 抢占中止旧流，无需额外取消接口）。
    -----------------------------------------------------------------------
    """

    def set_led_color(self, hex_color: str, speaker_name: str = "") -> None:
        # TODO(hardware): 在此处替换为 neopixel.fill((r, g, b)) 呼吸灯驱动调用
        super().set_led_color(hex_color, speaker_name)

    def play_animation(self, asset_id: str, speaker_name: str = "") -> None:
        # TODO(hardware): 在此处切换本地 /opt/iooi/assets/{asset_id} 屏幕表情帧循环
        super().play_animation(asset_id, speaker_name)
