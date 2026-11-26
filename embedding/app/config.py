"""환경 변수 설정. 모델 id 는 models.py 레지스트리의 후보 중 하나여야 한다."""

from __future__ import annotations

import os
from dataclasses import dataclass

DEFAULT_TEXT_MODEL = "intfloat/multilingual-e5-small"
DEFAULT_CLIP_MODEL = "Bingsu/clip-vit-base-patch32-ko"


def _int_env(name: str, default: int) -> int:
    raw = os.environ.get(name)
    if raw is None or raw.strip() == "":
        return default
    value = int(raw)
    if value <= 0:
        raise ValueError(f"{name} must be positive, got {value}")
    return value


@dataclass(frozen=True)
class Settings:
    text_model: str = DEFAULT_TEXT_MODEL
    clip_model: str = DEFAULT_CLIP_MODEL
    device: str = "cpu"
    threads: int | None = None          # torch intra-op 스레드. None = torch 기본값(코어 수)
    max_batch: int = 64                 # 요청 1건의 texts / boxes 상한
    max_image_bytes: int = 5 * 1024 * 1024

    @classmethod
    def from_env(cls) -> "Settings":
        threads = os.environ.get("EMBED_THREADS")
        return cls(
            text_model=os.environ.get("EMBED_TEXT_MODEL", DEFAULT_TEXT_MODEL),
            clip_model=os.environ.get("EMBED_CLIP_MODEL", DEFAULT_CLIP_MODEL),
            device=os.environ.get("EMBED_DEVICE", "cpu"),
            threads=_int_env("EMBED_THREADS", 1) if threads else None,
            max_batch=_int_env("EMBED_MAX_BATCH", 64),
            max_image_bytes=_int_env("EMBED_MAX_IMAGE_BYTES", 5 * 1024 * 1024),
        )
