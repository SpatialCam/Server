"""모델 백엔드 위의 얇은 층: L2 정규화, 이미지 디코딩·crop, 모델별 직렬화.

정규화를 여기 한 곳에서 하는 이유: 백엔드마다 정규화 여부가 달라(bge-m3 ST 설정은 Normalize 포함, CLIP 은 미포함)
"모든 벡터 L2 정규화" 계약을 백엔드 구현에 맡기면 새 후보를 넣을 때 빠뜨리기 쉽다. 이미 정규화된 벡터에는 무해하다.
"""

from __future__ import annotations

import io
import threading
from typing import Sequence

import numpy as np
from PIL import Image, UnidentifiedImageError

from .models import ClipBackend, Kind, TextBackend

Box = tuple[float, float, float, float]  # x, y, w, h (이미지 px)


class InvalidInput(ValueError):
    """요청 내용이 잘못됨 → 422."""


def l2_normalize(vectors: np.ndarray) -> np.ndarray:
    vectors = np.asarray(vectors, dtype=np.float32)
    norms = np.linalg.norm(vectors, axis=1, keepdims=True)
    return vectors / np.maximum(norms, 1e-12)


def decode_image(data: bytes) -> Image.Image:
    try:
        image = Image.open(io.BytesIO(data))
        image.load()
    except (UnidentifiedImageError, OSError) as e:
        raise InvalidInput("image is not a decodable image") from e
    return image.convert("RGB")


def crop_boxes(image: Image.Image, boxes: Sequence[Box]) -> list[Image.Image]:
    """박스를 경계 안으로 자르는 일은 서버 몫(rag_design 6절). 여기서 조용히 자르면 서버 좌표 변환 버그가 숨으므로 거부한다."""
    width, height = image.size
    crops = []
    for i, (x, y, w, h) in enumerate(boxes):
        left, top, right, bottom = round(x), round(y), round(x + w), round(y + h)
        if right - left < 1 or bottom - top < 1:
            raise InvalidInput(f"boxes[{i}] is empty")
        if left < 0 or top < 0 or right > width or bottom > height:
            raise InvalidInput(f"boxes[{i}] {[x, y, w, h]} is outside the {width}x{height} image")
        crops.append(image.crop((left, top, right, bottom)))
    return crops


class Embedder:
    """요청 스레드(FastAPI threadpool)에서 호출된다. torch 는 한 번의 호출 안에서 코어를 다 쓰므로
    같은 모델에 대한 동시 호출을 겹치면 스레드 경합만 늘어난다 → 모델별 lock 으로 직렬화.
    text 와 clip 은 서로 다른 lock 이라 질의 경로의 두 호출(text 질의 + CLIP 텍스트)은 병렬로 돈다."""

    def __init__(self, text: TextBackend, clip: ClipBackend):
        self.text_backend, self.clip_backend = text, clip
        self._text_lock, self._clip_lock = threading.Lock(), threading.Lock()

    def embed_text(self, texts: Sequence[str], kind: Kind) -> np.ndarray:
        with self._text_lock:
            return l2_normalize(self.text_backend.embed(list(texts), kind))

    def embed_clip_text(self, texts: Sequence[str]) -> np.ndarray:
        with self._clip_lock:
            return l2_normalize(self.clip_backend.embed_text(list(texts)))

    def embed_image(self, image: Image.Image, boxes: Sequence[Box] = ()) -> tuple[np.ndarray, np.ndarray]:
        """frame 과 crop 을 한 배치로 인코딩 → (frame (dim,), crops (len(boxes), dim))."""
        batch = [image, *crop_boxes(image, boxes)]
        with self._clip_lock:
            vectors = l2_normalize(self.clip_backend.embed_images(batch))
        return vectors[0], vectors[1:]
