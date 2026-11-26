"""모델별 규칙과 레지스트리 (가중치 불필요)."""

from __future__ import annotations

import numpy as np
import pytest

from app import models
from app.config import DEFAULT_CLIP_MODEL, DEFAULT_TEXT_MODEL


class RecordingEncoder:
    def __init__(self, dim: int = 4):
        self.dim, self.seen = dim, []

    def encode(self, sentences, **kwargs):
        assert kwargs.get("normalize_embeddings") is False   # 정규화는 service 한 곳에서
        self.seen.extend(sentences)
        return np.ones((len(sentences), self.dim), dtype=np.float32)


def test_e5_adds_query_and_passage_prefixes():
    enc = RecordingEncoder()
    backend = models.E5TextBackend("intfloat/multilingual-e5-small", enc, 4)
    backend.embed(["엄마가 넘어진 영상"], "query")
    backend.embed(["엄마가 넘어졌다."], "passage")
    assert enc.seen == ["query: 엄마가 넘어진 영상", "passage: 엄마가 넘어졌다."]


def test_bge_m3_uses_raw_text_for_both_kinds():
    enc = RecordingEncoder()
    backend = models.BgeM3TextBackend("BAAI/bge-m3", enc, 4)
    backend.embed(["질의"], "query")
    backend.embed(["문서"], "passage")
    assert enc.seen == ["질의", "문서"]


def test_st_clip_pair_routes_text_and_images_to_their_encoders():
    text, image = RecordingEncoder(), RecordingEncoder()
    backend = models.StClipPairBackend("m", text, image, 4)
    backend.embed_text(["빨간 옷"])
    backend.embed_images(["<image>"])
    assert text.seen == ["빨간 옷"] and image.seen == ["<image>"]


def test_registry_has_every_rag_design_candidate():
    assert set(models.TEXT_MODELS) == {
        "intfloat/multilingual-e5-small", "intfloat/multilingual-e5-base", "BAAI/bge-m3"}
    assert set(models.CLIP_MODELS) == {
        "Bingsu/clip-vit-base-patch32-ko", "sentence-transformers/clip-ViT-B-32-multilingual-v1"}
    assert DEFAULT_TEXT_MODEL in models.TEXT_MODELS and DEFAULT_CLIP_MODEL in models.CLIP_MODELS


def test_multilingual_clip_bakes_its_image_encoder_too():
    repos = models.clip_spec("sentence-transformers/clip-ViT-B-32-multilingual-v1").repos
    assert repos == ("sentence-transformers/clip-ViT-B-32-multilingual-v1", "sentence-transformers/clip-ViT-B-32")


def test_unknown_model_fails_fast_with_candidates():
    with pytest.raises(ValueError, match="candidates"):
        models.text_spec("openai/text-embedding-3-small")
    with pytest.raises(ValueError, match="candidates"):
        models.clip_spec("openai/clip-vit-base-patch32")
