"""모델 백엔드와 후보 레지스트리.

모델별 규칙(e5 의 query:/passage: 접두어, CLS/mean pooling, CLIP 전처리, 텍스트·이미지 인코더 짝)은 전부 여기 숨긴다.
서버(Java)는 모델을 모르고 10절 API 만 안다. 백엔드는 정규화하지 않은 벡터를 돌려주고, 정규화는 service.py 한 곳에서 한다.

새 후보 추가 = 백엔드 클래스(필요하면) + TEXT_MODELS / CLIP_MODELS 에 한 줄.
"""

from __future__ import annotations

from dataclasses import dataclass
from typing import Callable, Literal, Protocol, Sequence

import numpy as np
from PIL import Image

Kind = Literal["query", "passage"]


class Encoder(Protocol):
    """sentence-transformers 의 encode 모양. 테스트에서 가짜로 바꿔 끼운다."""

    def encode(self, sentences: list, **kwargs) -> np.ndarray: ...


class TextBackend(Protocol):
    model_id: str
    dim: int

    def embed(self, texts: Sequence[str], kind: Kind) -> np.ndarray: ...


class ClipBackend(Protocol):
    model_id: str
    dim: int

    def embed_text(self, texts: Sequence[str]) -> np.ndarray: ...

    def embed_images(self, images: Sequence[Image.Image]) -> np.ndarray: ...


def _st_encode(encoder: Encoder, items: list, batch_size: int = 32) -> np.ndarray:
    out = encoder.encode(
        items,
        batch_size=batch_size,
        convert_to_numpy=True,
        normalize_embeddings=False,
        show_progress_bar=False,
    )
    return np.asarray(out, dtype=np.float32)


def _load_st(model_id: str, device: str, max_seq_length: int | None = None):
    from sentence_transformers import SentenceTransformer

    model = SentenceTransformer(model_id, device=device)
    if max_seq_length is not None:
        model.max_seq_length = max_seq_length
    return model


def _st_dim(model) -> int:
    getter = getattr(model, "get_embedding_dimension", None) or model.get_sentence_embedding_dimension
    return int(getter())


# ---------------------------------------------------------------- 텍스트


class E5TextBackend:
    """intfloat/multilingual-e5-*: 입력에 'query: ' / 'passage: ' 접두어가 필수(모델 카드). mean pooling 은 ST 설정이 처리."""

    PREFIX = {"query": "query: ", "passage": "passage: "}

    def __init__(self, model_id: str, encoder: Encoder, dim: int):
        self.model_id, self._encoder, self.dim = model_id, encoder, dim

    @classmethod
    def load(cls, model_id: str, device: str) -> "E5TextBackend":
        model = _load_st(model_id, device, max_seq_length=512)
        return cls(model_id, model, _st_dim(model))

    def embed(self, texts: Sequence[str], kind: Kind) -> np.ndarray:
        prefix = self.PREFIX[kind]
        return _st_encode(self._encoder, [prefix + t for t in texts])


class BgeM3TextBackend:
    """BAAI/bge-m3 dense: CLS pooling(ST 설정), 질의 instruction 불필요 → query/passage 동일 처리.
    max_seq_length 기본 8192 는 짧은 이벤트 문장에 불필요하고 지연만 키우므로 512 로 제한."""

    def __init__(self, model_id: str, encoder: Encoder, dim: int):
        self.model_id, self._encoder, self.dim = model_id, encoder, dim

    @classmethod
    def load(cls, model_id: str, device: str) -> "BgeM3TextBackend":
        model = _load_st(model_id, device, max_seq_length=512)
        return cls(model_id, model, _st_dim(model))

    def embed(self, texts: Sequence[str], kind: Kind) -> np.ndarray:
        return _st_encode(self._encoder, list(texts))


# ---------------------------------------------------------------- CLIP


class HfClipBackend:
    """transformers CLIPModel 하나에 텍스트·이미지 인코더가 같이 있는 모델(Bingsu/clip-vit-base-patch32-ko)."""

    def __init__(self, model_id: str, model, processor, dim: int):
        self.model_id, self._model, self._processor, self.dim = model_id, model, processor, dim

    @classmethod
    def load(cls, model_id: str, device: str) -> "HfClipBackend":
        from transformers import AutoModel, AutoProcessor

        model = AutoModel.from_pretrained(model_id).to(device).eval()
        processor = AutoProcessor.from_pretrained(model_id)
        return cls(model_id, model, processor, int(model.config.projection_dim))

    @staticmethod
    def _features(out) -> np.ndarray:
        import torch

        # transformers 버전에 따라 get_*_features 가 Tensor 또는 ModelOutput 을 돌려준다.
        if not torch.is_tensor(out):
            out = out.pooler_output
        return out.detach().cpu().numpy().astype(np.float32)

    def embed_text(self, texts: Sequence[str]) -> np.ndarray:
        import torch

        inputs = self._processor(text=list(texts), padding=True, truncation=True, return_tensors="pt")
        inputs = {k: v.to(self._model.device) for k, v in inputs.items()}
        with torch.inference_mode():
            return self._features(self._model.get_text_features(**inputs))

    def embed_images(self, images: Sequence[Image.Image]) -> np.ndarray:
        import torch

        inputs = self._processor(images=list(images), return_tensors="pt")
        inputs = {k: v.to(self._model.device) for k, v in inputs.items()}
        with torch.inference_mode():
            return self._features(self._model.get_image_features(**inputs))


class StClipPairBackend:
    """다국어 텍스트 인코더(지식 증류) + 원본 CLIP 이미지 인코더 짝.
    sentence-transformers/clip-ViT-B-32-multilingual-v1 은 텍스트 전용이라 이미지는 clip-ViT-B-32 로 인코딩해야 같은 공간이다."""

    def __init__(self, model_id: str, text_encoder: Encoder, image_encoder: Encoder, dim: int):
        self.model_id, self._text, self._image, self.dim = model_id, text_encoder, image_encoder, dim

    @classmethod
    def load(cls, model_id: str, device: str, image_model_id: str) -> "StClipPairBackend":
        text = _load_st(model_id, device)
        image = _load_st(image_model_id, device)
        dim = _st_dim(text)
        if dim != _st_dim(image):
            raise RuntimeError(f"{model_id} ({dim}) and {image_model_id} ({_st_dim(image)}) dims differ")
        return cls(model_id, text, image, dim)

    def embed_text(self, texts: Sequence[str]) -> np.ndarray:
        return _st_encode(self._text, list(texts))

    def embed_images(self, images: Sequence[Image.Image]) -> np.ndarray:
        return _st_encode(self._image, list(images))


# ---------------------------------------------------------------- 레지스트리 (rag_design 10절 후보)


@dataclass(frozen=True)
class ModelSpec:
    load: Callable[[str], object]   # device -> backend
    repos: tuple[str, ...]          # 이미지에 구워 넣을 HF 저장소


ST_CLIP_IMAGE = "sentence-transformers/clip-ViT-B-32"

TEXT_MODELS: dict[str, ModelSpec] = {
    "intfloat/multilingual-e5-small": ModelSpec(
        lambda d: E5TextBackend.load("intfloat/multilingual-e5-small", d), ("intfloat/multilingual-e5-small",)),
    "intfloat/multilingual-e5-base": ModelSpec(
        lambda d: E5TextBackend.load("intfloat/multilingual-e5-base", d), ("intfloat/multilingual-e5-base",)),
    "BAAI/bge-m3": ModelSpec(
        lambda d: BgeM3TextBackend.load("BAAI/bge-m3", d), ("BAAI/bge-m3",)),
}

CLIP_MODELS: dict[str, ModelSpec] = {
    "Bingsu/clip-vit-base-patch32-ko": ModelSpec(
        lambda d: HfClipBackend.load("Bingsu/clip-vit-base-patch32-ko", d), ("Bingsu/clip-vit-base-patch32-ko",)),
    "sentence-transformers/clip-ViT-B-32-multilingual-v1": ModelSpec(
        lambda d: StClipPairBackend.load("sentence-transformers/clip-ViT-B-32-multilingual-v1", d, ST_CLIP_IMAGE),
        ("sentence-transformers/clip-ViT-B-32-multilingual-v1", ST_CLIP_IMAGE)),
}


def _spec(registry: dict[str, ModelSpec], model_id: str, what: str) -> ModelSpec:
    try:
        return registry[model_id]
    except KeyError:
        raise ValueError(f"unsupported {what} model {model_id!r}; candidates: {sorted(registry)}") from None


def text_spec(model_id: str) -> ModelSpec:
    return _spec(TEXT_MODELS, model_id, "text")


def clip_spec(model_id: str) -> ModelSpec:
    return _spec(CLIP_MODELS, model_id, "clip")


def load_text(model_id: str, device: str = "cpu") -> TextBackend:
    return text_spec(model_id).load(device)  # type: ignore[return-value]


def load_clip(model_id: str, device: str = "cpu") -> ClipBackend:
    return clip_spec(model_id).load(device)  # type: ignore[return-value]
