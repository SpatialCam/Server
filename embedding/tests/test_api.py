"""API 모양·정규화·배치 (가짜 백엔드, 가중치 불필요)."""

from __future__ import annotations

import io
import json
import threading
import time

import numpy as np
import pytest
from fastapi.testclient import TestClient
from PIL import Image

from app.config import Settings
from app.main import create_app
from app.service import Embedder, l2_normalize
from fakes import CLIP_DIM, TEXT_DIM, FakeClip, FakeText

SETTINGS = Settings(text_model="fake-text", clip_model="fake-clip", max_batch=4, max_image_bytes=200_000)


def wait_ready(client: TestClient, timeout: float = 5.0) -> dict:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        body = client.get("/health").json()
        if body["ready"] or body.get("error"):
            return body
        time.sleep(0.01)
    raise AssertionError("service did not become ready")


@pytest.fixture
def backends():
    return FakeText(), FakeClip()


@pytest.fixture
def client(backends):
    text, clip = backends
    app = create_app(SETTINGS, loader=lambda s: Embedder(text, clip))
    with TestClient(app) as c:
        wait_ready(c)
        yield c


def jpeg(width: int = 64, height: int = 36) -> bytes:
    # 왼쪽 위 사분면만 빨강 — crop 결과가 frame 과 달라야 한다.
    image = Image.new("RGB", (width, height), (0, 0, 255))
    image.paste((255, 0, 0), (0, 0, width // 2, height // 2))
    buf = io.BytesIO()
    image.save(buf, format="JPEG", quality=95)
    return buf.getvalue()


def assert_unit_rows(vectors, n: int, dim: int):
    arr = np.asarray(vectors, dtype=np.float64)
    assert arr.shape == (n, dim)
    np.testing.assert_allclose(np.linalg.norm(arr, axis=1), 1.0, atol=1e-5)


# ---------------------------------------------------------------- health


def test_health_reports_models_and_dims(client):
    assert client.get("/health").json() == {
        "ready": True,
        "text": {"model": "fake-text", "dim": TEXT_DIM},
        "clip": {"model": "fake-clip", "dim": CLIP_DIM},
    }


def test_while_loading_health_is_not_ready_and_embed_is_503(backends):
    release = threading.Event()

    def slow_loader(_):
        release.wait(5)
        return Embedder(*backends)

    with TestClient(create_app(SETTINGS, loader=slow_loader)) as c:
        health = c.get("/health")
        assert health.status_code == 200
        assert health.json()["ready"] is False
        assert health.json()["text"] == {"model": "fake-text", "dim": None}
        assert c.post("/v1/embed/text", json={"texts": ["a"], "kind": "query"}).status_code == 503
        release.set()
        assert wait_ready(c)["ready"] is True
        assert c.post("/v1/embed/text", json={"texts": ["a"], "kind": "query"}).status_code == 200


def test_load_failure_makes_health_503():
    def broken(_):
        raise OSError("weights missing")

    with TestClient(create_app(SETTINGS, loader=broken)) as c:
        body = wait_ready(c)
        assert c.get("/health").status_code == 503
        assert body["ready"] is False and "weights missing" in body["error"]
        assert c.post("/v1/embed/clip-text", json={"texts": ["a"]}).status_code == 503


# ---------------------------------------------------------------- text


def test_text_shape_and_normalization(client):
    body = client.post("/v1/embed/text", json={"texts": ["사람이 넘어졌다.", "강아지가 머물렀다.", "x"],
                                               "kind": "passage"}).json()
    assert body["model"] == "fake-text" and body["dim"] == TEXT_DIM
    assert_unit_rows(body["vectors"], 3, TEXT_DIM)


def test_text_batch_matches_single_calls_in_order(client):
    texts = ["하나", "둘", "셋", "넷"]
    batch = client.post("/v1/embed/text", json={"texts": texts, "kind": "query"}).json()["vectors"]
    singles = [client.post("/v1/embed/text", json={"texts": [t], "kind": "query"}).json()["vectors"][0]
               for t in texts]
    np.testing.assert_allclose(batch, singles, atol=1e-6)


def test_kind_reaches_the_backend(client, backends):
    q = client.post("/v1/embed/text", json={"texts": ["같은 문장"], "kind": "query"}).json()["vectors"][0]
    p = client.post("/v1/embed/text", json={"texts": ["같은 문장"], "kind": "passage"}).json()["vectors"][0]
    assert [kind for _, kind in backends[0].calls] == ["query", "passage"]
    assert not np.allclose(q, p)


@pytest.mark.parametrize("payload", [
    {"texts": [], "kind": "query"},
    {"texts": ["  "], "kind": "query"},
    {"texts": ["a"], "kind": "document"},
    {"texts": ["a"]},
    {"texts": ["a", "b", "c", "d", "e"], "kind": "query"},   # max_batch=4
])
def test_text_rejects_bad_requests(client, payload):
    assert client.post("/v1/embed/text", json=payload).status_code == 422


# ---------------------------------------------------------------- clip text


def test_clip_text_shape_and_normalization(client):
    body = client.post("/v1/embed/clip-text", json={"texts": ["빨간 옷", "파란 옷"]}).json()
    assert body["model"] == "fake-clip" and body["dim"] == CLIP_DIM
    assert_unit_rows(body["vectors"], 2, CLIP_DIM)


def test_clip_text_rejects_blank_and_oversized(client):
    assert client.post("/v1/embed/clip-text", json={"texts": [""]}).status_code == 422
    assert client.post("/v1/embed/clip-text", json={"texts": ["a"] * 5}).status_code == 422


# ---------------------------------------------------------------- image


def post_image(client, data: bytes, boxes=None):
    form = {} if boxes is None else {"boxes": boxes if isinstance(boxes, str) else json.dumps(boxes)}
    return client.post("/v1/embed/image", files={"image": ("k.jpg", data, "image/jpeg")}, data=form)


def test_image_without_boxes_returns_frame_only(client):
    body = post_image(client, jpeg()).json()
    assert body["model"] == "fake-clip" and body["dim"] == CLIP_DIM
    assert_unit_rows([body["frame"]], 1, CLIP_DIM)
    assert body["crops"] == []


def test_image_crops_follow_box_order_and_size(client, backends):
    resp = post_image(client, jpeg(64, 36), [[0, 0, 32, 18], [10, 5, 20, 30], [0, 0, 64, 36]])
    assert resp.status_code == 200
    body = resp.json()
    assert_unit_rows(body["crops"], 3, CLIP_DIM)
    # frame + crop 3개가 한 배치로, 박스 순서대로 인코딩됐다.
    assert backends[1].image_sizes == [(64, 36), (32, 18), (20, 30), (64, 36)]
    assert not np.allclose(body["crops"][0], body["frame"])
    np.testing.assert_allclose(body["crops"][2], body["frame"], atol=1e-6)   # 전체 박스 = frame


def test_image_accepts_float_boxes(client, backends):
    assert post_image(client, jpeg(64, 36), [[0.4, 0.4, 31.6, 17.6]]).status_code == 200
    assert backends[1].image_sizes[-1] == (32, 18)


@pytest.mark.parametrize("boxes", [
    [[50, 0, 20, 10]],          # 오른쪽 경계 밖 (64 px)
    [[-1, 0, 10, 10]],          # 음수
    [[0, 0, 0, 10]],            # 빈 박스
    [[0, 0, 10]],               # 원소 3개
    [["0", 0, 10, 10]],         # 숫자 아님
    "not json",
    [[0, 0, 1, 1]] * 5,         # max_batch=4
])
def test_image_rejects_bad_boxes(client, boxes):
    assert post_image(client, jpeg(64, 36), boxes).status_code == 422


def test_image_rejects_undecodable_bytes(client):
    assert post_image(client, b"definitely not a jpeg").status_code == 422


def test_image_rejects_oversized_upload(client):
    assert post_image(client, b"\xff" * 200_001).status_code == 413


def test_image_requires_file(client):
    assert client.post("/v1/embed/image", data={"boxes": "[]"}).status_code == 422


# ---------------------------------------------------------------- 정규화 단위


def test_l2_normalize_keeps_zero_vector_finite():
    out = l2_normalize(np.array([[0.0, 0.0], [3.0, 4.0]]))
    assert np.isfinite(out).all()
    np.testing.assert_allclose(out[1], [0.6, 0.8])
