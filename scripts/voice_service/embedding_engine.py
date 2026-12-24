"""
本地轻量中文文本向量化引擎（记忆检索模块）。

默认在 CPU 上运行 `BAAI/bge-small-zh-v1.5`（约 95MB、输出 512 维 L2 归一化向量）：
- 零显存占用（绝不与 CosyVoice 2-0.5B 抢 RTX 3060 6GB 显存）；
- 单句推理耗时约 8~20ms，无需额外安装 sentence-transformers，直接复用 `transformers + torch`；
- 严格遵循 BGE 官方检索协议：查询语句（`mode="query"`）自动拼接外置配置中的检索前缀，
  文档记忆（`mode="document"`）直接编码，取 CLS 向量并做 L2 归一化，天然适配 pgvector 余弦相似度。
"""

import asyncio
import threading
from typing import List, Optional, Tuple

from config import (
    EMBEDDING_DEVICE,
    EMBEDDING_MODEL_DIR,
    EMBEDDING_MODEL_ID,
    load_voice_prompts,
    logger,
)


class LocalBgeEmbeddingEngine:
    """BGE 中文轻量向量模型全局单例封装（线程安全懒加载 + CPU 推理）。"""

    def __init__(self) -> None:
        self._tokenizer = None
        self._model = None
        self._load_error: Optional[str] = None
        self._init_lock = threading.Lock()
        self._infer_lock = threading.Lock()

    @property
    def is_model_present(self) -> bool:
        return (EMBEDDING_MODEL_DIR / "config.json").is_file()

    @property
    def is_loaded(self) -> bool:
        return self._model is not None and self._tokenizer is not None

    @property
    def load_error(self) -> Optional[str]:
        return self._load_error

    @property
    def model_name(self) -> str:
        return EMBEDDING_MODEL_DIR.name if self.is_model_present else EMBEDDING_MODEL_ID

    def _resolve_model_dir(self) -> str:
        """优先使用项目内 `models/bge-small-zh-v1.5`，若缺失则通过 ModelScope 自动拉取落盘。"""
        if self.is_model_present:
            return str(EMBEDDING_MODEL_DIR)

        try:
            from modelscope import snapshot_download  # type: ignore

            EMBEDDING_MODEL_DIR.mkdir(parents=True, exist_ok=True)
            logger.info("Downloading embedding model %s -> %s ...", EMBEDDING_MODEL_ID, EMBEDDING_MODEL_DIR)
            snapshot_download(EMBEDDING_MODEL_ID, local_dir=str(EMBEDDING_MODEL_DIR))
            return str(EMBEDDING_MODEL_DIR)
        except Exception as exc:
            logger.warning("ModelScope download failed (%s), falling back to HuggingFace ID %s", exc, EMBEDDING_MODEL_ID)
            return EMBEDDING_MODEL_ID

    def get_model(self):
        """线程安全地懒加载 BGE Tokenizer 与 Encoder（默认强制走 CPU 省显存）。"""
        if self.is_loaded:
            return self._tokenizer, self._model
        with self._init_lock:
            if self.is_loaded:
                return self._tokenizer, self._model
            if self._load_error is not None:
                return None, None

            try:
                import torch  # type: ignore
                from transformers import AutoModel, AutoTokenizer  # type: ignore

                model_ref = self._resolve_model_dir()
                logger.info("Loading local embedding model from %s (device=%s) ...", model_ref, EMBEDDING_DEVICE)
                tokenizer = AutoTokenizer.from_pretrained(model_ref)
                model = AutoModel.from_pretrained(model_ref)
                model.eval()
                if EMBEDDING_DEVICE != "cpu" and torch.cuda.is_available():
                    model = model.to(EMBEDDING_DEVICE)
                else:
                    model = model.to("cpu")

                self._tokenizer = tokenizer
                self._model = model
                logger.info("Local embedding model ready (model=%s, device=%s)", self.model_name, EMBEDDING_DEVICE)
                return self._tokenizer, self._model
            except Exception as exc:
                self._load_error = str(exc)
                logger.warning("Local embedding model unavailable: %s", exc)
                return None, None

    def warm_up(self) -> None:
        """供服务启动后台预热调用（仅当本地权重已下载时静默预热，不阻塞启动）。"""
        if self.is_model_present:
            logger.info("[preload] Warming up local embedding model on %s...", EMBEDDING_DEVICE)
            self.get_model()

    def _encode_sync(self, texts: List[str], mode: str) -> Tuple[List[List[float]], int]:
        """在工作线程执行批量文本编码并做 L2 归一化。"""
        import torch  # type: ignore
        import torch.nn.functional as F  # type: ignore

        tokenizer, model = self.get_model()
        if tokenizer is None or model is None:
            raise RuntimeError(
                f"本地向量模型 {EMBEDDING_MODEL_ID} 不可用（原因: {self._load_error or 'not loaded'}）"
            )

        emb_cfg = load_voice_prompts().get("embedding", {})
        max_length = int(emb_cfg.get("max_length", 512))
        query_instruction = str(emb_cfg.get("query_instruction", "")).strip()

        prepared: List[str] = []
        is_query = (mode or "document").strip().lower() == "query"
        for raw in texts:
            cleaned = (raw or "").strip()
            if is_query and query_instruction:
                prepared.append(f"{query_instruction}{cleaned}")
            else:
                prepared.append(cleaned)

        device = next(model.parameters()).device
        with self._infer_lock:
            encoded = tokenizer(
                prepared,
                padding=True,
                truncation=True,
                max_length=max_length,
                return_tensors="pt",
            )
            encoded = {k: v.to(device) for k, v in encoded.items()}
            with torch.inference_mode():
                outputs = model(**encoded)
                # BGE 官方约定：取第一个 token ([CLS]) 作为句向量并进行 L2 归一化
                cls_embeddings = outputs.last_hidden_state[:, 0]
                normalized = F.normalize(cls_embeddings, p=2, dim=1)
                vectors = normalized.cpu().tolist()

        dim = len(vectors[0]) if vectors else int(emb_cfg.get("dimension", 512))
        return vectors, dim

    async def embed_texts(self, texts: List[str], mode: str = "document") -> Tuple[List[List[float]], int]:
        """异步编码多条文本，避免阻塞 FastAPI 事件循环。"""
        return await asyncio.to_thread(self._encode_sync, texts, mode)


# 全局单例实例
embedding_engine = LocalBgeEmbeddingEngine()
