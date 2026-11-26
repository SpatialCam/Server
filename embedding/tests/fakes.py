"""결정적 가짜 백엔드: 입력 해시로 벡터를 만든다. 일부러 정규화하지 않은 벡터를 돌려줘 서비스의 정규화를 검증한다."""

from __future__ import annotations

import hashlib

import numpy as np

TEXT_DIM = 8
CLIP_DIM = 6


def hash_vector(key: bytes, dim: int) -> np.ndarray:
    seed = int.from_bytes(hashlib.sha256(key).digest()[:8], "little")
    return np.random.default_rng(seed).normal(size=dim).astype(np.float32) * 7.0  # norm ≠ 1


class FakeText:
    model_id, dim = "fake-text", TEXT_DIM

    def __init__(self):
        self.calls: list[tuple[list[str], str]] = []

    def embed(self, texts, kind):
        self.calls.append((list(texts), kind))
        return np.stack([hash_vector(f"{kind}|{t}".encode(), self.dim) for t in texts])


class FakeClip:
    model_id, dim = "fake-clip", CLIP_DIM

    def __init__(self):
        self.image_sizes: list[tuple[int, int]] = []

    def embed_text(self, texts):
        return np.stack([hash_vector(f"clip|{t}".encode(), self.dim) for t in texts])

    def embed_images(self, images):
        self.image_sizes.extend(im.size for im in images)
        return np.stack([hash_vector(im.tobytes() + repr(im.size).encode(), self.dim) for im in images])
