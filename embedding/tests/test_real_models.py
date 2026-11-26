"""실제 가중치로 모양·정규화·배치 일관성 확인. 느리고 내려받기가 필요해서 EMBED_TEST_REAL=1 일 때만 돈다.

    EMBED_TEST_REAL=1 pytest -m real                      # 기본 모델(config.py)
    EMBED_TEST_REAL=1 EMBED_TEXT_MODEL=BAAI/bge-m3 pytest -m real
"""

from __future__ import annotations

import os

import numpy as np
import pytest
from PIL import Image

from app import models
from app.config import Settings
from app.service import Embedder

pytestmark = [
    pytest.mark.real,
    pytest.mark.skipif(os.environ.get("EMBED_TEST_REAL") != "1", reason="set EMBED_TEST_REAL=1"),
]

EXPECTED_DIM = {
    "intfloat/multilingual-e5-small": 384,
    "intfloat/multilingual-e5-base": 768,
    "BAAI/bge-m3": 1024,
    "Bingsu/clip-vit-base-patch32-ko": 512,
    "sentence-transformers/clip-ViT-B-32-multilingual-v1": 512,
}


@pytest.fixture(scope="module")
def embedder() -> Embedder:
    s = Settings.from_env()
    return Embedder(models.load_text(s.text_model), models.load_clip(s.clip_model))


def unit(arr):
    np.testing.assert_allclose(np.linalg.norm(arr, axis=-1), 1.0, atol=1e-5)


def test_dims_match_model_cards(embedder):
    assert embedder.text_backend.dim == EXPECTED_DIM[embedder.text_backend.model_id]
    assert embedder.clip_backend.dim == EXPECTED_DIM[embedder.clip_backend.model_id]


def test_text_batch_equals_single_despite_padding(embedder):
    texts = ["사람이 넘어졌다.", "등록되지 않은 사람이 한동안 머문 뒤 자리를 떠났다."]   # 길이가 달라 padding 발생
    batch = embedder.embed_text(texts, "passage")
    unit(batch)
    for i, t in enumerate(texts):
        single = embedder.embed_text([t], "passage")[0]
        assert float(batch[i] @ single) > 0.999


def test_query_is_closer_to_matching_passage(embedder):
    q = embedder.embed_text(["넘어진 사람"], "query")[0]
    fall, stay = embedder.embed_text(["사람이 넘어졌다.", "강아지가 한자리에 머물렀다."], "passage")
    assert q @ fall > q @ stay


def test_clip_image_frame_and_crops(embedder):
    image = Image.new("RGB", (640, 360), (20, 20, 200))
    image.paste((220, 20, 20), (100, 50, 300, 350))
    frame, crops = embedder.embed_image(image, [(100, 50, 200, 300), (0, 0, 640, 360)])
    unit(frame)
    unit(crops)
    assert crops.shape == (2, embedder.clip_backend.dim)
    assert float(crops[1] @ frame) > 0.999                 # 전체 박스 crop = frame


def test_clip_text_matches_color(embedder):
    red, blue = Image.new("RGB", (224, 224), (220, 20, 20)), Image.new("RGB", (224, 224), (20, 20, 220))
    frames = np.stack([embedder.embed_image(red)[0], embedder.embed_image(blue)[0]])
    texts = embedder.embed_clip_text(["빨간색 사진", "파란색 사진"])
    unit(texts)
    sims = texts @ frames.T
    assert sims[0, 0] > sims[0, 1] and sims[1, 1] > sims[1, 0]
