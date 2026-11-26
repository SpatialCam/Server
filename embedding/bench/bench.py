"""후보 모델별 CPU 지연 측정 (rag_design 10절 / 14절, 6-0).

    python -m bench.bench                         # 후보 전부, torch 기본 스레드
    python -m bench.bench --threads 2,4           # EC2 vCPU 수를 흉내 (스레드 수별로 다시 측정)
    python -m bench.bench --text intfloat/multilingual-e5-small --clip none

측정 대상은 서비스와 같은 코드 경로(app.models 백엔드 + app.service 정규화)다. 모델마다 새 프로세스(spawn)에서
측정해 앞 모델의 메모리·캐시가 다음 측정에 섞이지 않게 한다. 결과는 마크다운 표로 출력한다.

- 질의 1건: 질의 경로(text 질의 / CLIP 텍스트)의 요청 1건 지연. p50 / p95.
- 배치 32: 인덱싱 워커 배치 크기(9.3절). 텍스트는 passage 32문장, 이미지는 640x360 대표 프레임 32장.
- 이미지 1장: 클립 1개 인덱싱(frame) 지연.
"""

from __future__ import annotations

import argparse
import multiprocessing as mp
import os
import platform
import statistics
import time
from datetime import datetime

from app import models

QUERIES = [
    "어제 엄마가 넘어진 영상",
    "빨간 옷 입은 사람",
    "강아지가 오래 머문 장면",
    "새벽에 모르는 사람이 지나간 거",
    "아빠가 소파에 앉아 있던 영상 찾아줘",
    "고양이",
    "지난주 저녁에 누가 화면 밖으로 나간 장면",
    "넘어짐",
]

SUBJECTS = ["엄마가", "아빠가", "등록되지 않은 사람이", "사람이", "강아지가", "고양이가", "민준이가", "물체가"]
PREDICATES = ["넘어졌다.", "한자리에 머물렀다.", "잠깐 머문 뒤 자리를 떠났다.", "이동해 화면 밖으로 나갔다."]
PASSAGES = [f"{s} {p}" for s in SUBJECTS for p in PREDICATES][:32]


def _rss_peak_mb() -> float | None:
    try:
        with open("/proc/self/status") as f:
            for line in f:
                if line.startswith("VmHWM:"):
                    return int(line.split()[1]) / 1024
    except OSError:
        pass
    return None


def _timed(fn, repeat: int, warmup: int) -> list[float]:
    for _ in range(warmup):
        fn(0)
    out = []
    for i in range(repeat):
        t0 = time.perf_counter()
        fn(i)
        out.append((time.perf_counter() - t0) * 1000)
    return out


def _p(samples: list[float], q: float) -> float:
    if len(samples) == 1:
        return samples[0]
    return statistics.quantiles(samples, n=100, method="inclusive")[int(q) - 1]


def _measure(kind: str, model_id: str, threads: int | None, repeat: int, batch_repeat: int, conn) -> None:
    try:
        import numpy as np
        import torch
        from PIL import Image

        from app.service import Embedder, l2_normalize

        if threads:
            torch.set_num_threads(threads)
        t0 = time.perf_counter()
        backend = models.load_text(model_id) if kind == "text" else models.load_clip(model_id)
        load_s = time.perf_counter() - t0
        rows = []

        if kind == "text":
            e = Embedder(backend, None)  # type: ignore[arg-type]
            single = _timed(lambda i: e.embed_text([QUERIES[i % len(QUERIES)]], "query"), repeat, 3)
            batch = _timed(lambda i: e.embed_text(PASSAGES, "passage"), batch_repeat, 1)
            rows.append(("텍스트", single, batch))
        else:
            e = Embedder(None, backend)  # type: ignore[arg-type]
            rng = np.random.default_rng(0)
            frames = [Image.fromarray(rng.integers(0, 255, (360, 640, 3), dtype=np.uint8)) for _ in range(32)]
            text = _timed(lambda i: e.embed_clip_text([QUERIES[i % len(QUERIES)]]), repeat, 3)
            image = _timed(lambda i: e.embed_image(frames[i % 32]), repeat, 3)
            batch = _timed(lambda i: l2_normalize(backend.embed_images(frames)), batch_repeat, 1)
            rows.append(("CLIP 텍스트", text, None))
            rows.append(("CLIP 이미지", image, batch))

        conn.send({"ok": True, "load_s": load_s, "dim": backend.dim, "rss_mb": _rss_peak_mb(),
                   "threads": torch.get_num_threads(), "rows": rows})
    except Exception as ex:  # 한 모델 실패가 나머지 측정을 막지 않게
        conn.send({"ok": False, "error": f"{type(ex).__name__}: {ex}"})
    finally:
        conn.close()


def run_one(kind, model_id, threads, repeat, batch_repeat) -> dict:
    ctx = mp.get_context("spawn")
    parent, child = ctx.Pipe(duplex=False)
    p = ctx.Process(target=_measure, args=(kind, model_id, threads, repeat, batch_repeat, child))
    p.start()
    child.close()
    try:
        result = parent.recv()
    except EOFError:
        result = {"ok": False, "error": f"process died (exit {p.exitcode})"}
    p.join()
    return result


def cpu_name() -> str:
    try:
        with open("/proc/cpuinfo") as f:
            for line in f:
                if line.startswith("model name"):
                    return line.split(":", 1)[1].strip()
    except OSError:
        pass
    return platform.processor() or "unknown"


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--text", default=",".join(models.TEXT_MODELS), help="쉼표 구분, none = 건너뜀")
    ap.add_argument("--clip", default=",".join(models.CLIP_MODELS), help="쉼표 구분, none = 건너뜀")
    ap.add_argument("--threads", default="", help="쉼표 구분 스레드 수 목록 (빈 값 = torch 기본)")
    ap.add_argument("--repeat", type=int, default=30, help="질의 1건 반복 횟수")
    ap.add_argument("--batch-repeat", type=int, default=5, help="배치 32 반복 횟수")
    args = ap.parse_args()

    def ids(raw):
        return [] if raw.strip().lower() == "none" else [m.strip() for m in raw.split(",") if m.strip()]

    jobs = [("text", m) for m in ids(args.text)] + [("clip", m) for m in ids(args.clip)]
    for kind, m in jobs:
        (models.text_spec if kind == "text" else models.clip_spec)(m)  # 오타면 측정 전에 실패
    thread_list = [int(t) for t in args.threads.split(",") if t.strip()] or [None]

    import torch

    print(f"# 임베딩 CPU 지연 · {datetime.now():%Y-%m-%d %H:%M}")
    print(f"- CPU: {cpu_name()} (os.cpu_count={os.cpu_count()}), {platform.system()} {platform.release()}")
    print(f"- torch {torch.__version__}, 질의 {args.repeat}회 / 배치 {args.batch_repeat}회 반복, warmup 제외\n")
    print("| 스레드 | 신호 | 모델 | dim | 로드 s | 최대 RSS MB | 질의 1건 p50 ms | p95 ms | 배치 32 p50 ms | 건당 ms |")
    print("|---|---|---|---|---|---|---|---|---|---|")
    for threads in thread_list:
        for kind, model_id in jobs:
            r = run_one(kind, model_id, threads, args.repeat, args.batch_repeat)
            if not r["ok"]:
                print(f"| {threads or '기본'} | {kind} | {model_id} | 실패: {r['error']} |||||||")
                continue
            rss = f"{r['rss_mb']:.0f}" if r["rss_mb"] else "-"
            for i, (signal, single, batch) in enumerate(r["rows"]):
                # 모델 단위 값(dim·로드·RSS)은 첫 행에만
                head = f"{r['dim']} | {r['load_s']:.1f} | {rss}" if i == 0 else "〃 | 〃 | 〃"
                b = f"{statistics.median(batch):.0f} | {statistics.median(batch) / 32:.1f}" if batch else "- | -"
                print(f"| {r['threads']} | {signal} | {model_id} | {head} | "
                      f"{_p(single, 50):.1f} | {_p(single, 95):.1f} | {b} |", flush=True)


if __name__ == "__main__":
    main()
