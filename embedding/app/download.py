"""이미지 빌드 시 가중치를 HF_HOME 에 받아 둔다: `python -m app.download`.

받기만 하지 않고 실제 백엔드로 한 번 로드·인코딩까지 한다 → 런타임에 필요한 파일만 받고(bge-m3 의 onnx/ 같은 여분 제외),
모델 id 오타·호환 문제가 컨테이너 기동이 아니라 빌드에서 드러난다.
"""

from __future__ import annotations

import sys

from PIL import Image

from . import models
from .config import Settings


def main() -> int:
    s = Settings.from_env()
    text = models.load_text(s.text_model)
    clip = models.load_clip(s.clip_model)
    t = text.embed(["warm up"], "query")
    c = clip.embed_images([Image.new("RGB", (64, 64))])
    print(f"baked text={s.text_model} dim={t.shape[1]} clip={s.clip_model} dim={c.shape[1]}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
