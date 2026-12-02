"""평가 스크립트 공용: 서버 로그인과 JSON 요청(표준 라이브러리만).

자격 증명은 환경 변수 EVAL_USERNAME / EVAL_PASSWORD, 또는 --credentials 파일(첫 줄 사용자 이름, 둘째 줄 비밀번호), 둘 다 없으면 입력받는다.
비밀번호·토큰은 출력하지 않는다.
"""

from __future__ import annotations

import getpass
import json
import os
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path


class ApiError(Exception):
    def __init__(self, status: int, body: str):
        super().__init__(f"HTTP {status}")
        self.status = status
        self.body = body


class Client:
    def __init__(self, base_url: str, timeout: float = 30.0):
        self.base_url = base_url.rstrip("/")
        self.timeout = timeout
        self.token: str | None = None

    def _request(self, method: str, path: str, body: dict | None = None, query: dict | None = None):
        url = self.base_url + path
        if query:
            url += "?" + urllib.parse.urlencode({k: v for k, v in query.items() if v is not None})
        headers = {"Accept": "application/json"}
        data = None
        if body is not None:
            headers["Content-Type"] = "application/json"
            data = json.dumps(body, ensure_ascii=False).encode("utf-8")
        if self.token:
            headers["Authorization"] = "Bearer " + self.token
        req = urllib.request.Request(url, data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=self.timeout) as res:
                raw = res.read().decode("utf-8")
                return res.status, (json.loads(raw) if raw else None)
        except urllib.error.HTTPError as e:
            raise ApiError(e.code, e.read().decode("utf-8", "replace")) from None

    def login(self, username: str, password: str) -> None:
        _, body = self._request("POST", "/api/auth/login", {"username": username, "password": password})
        self.token = body["access_token"]

    def get(self, path: str, **query):
        return self._request("GET", path, query=query)[1]

    def post_timed(self, path: str, body: dict) -> tuple[int, dict | None, float]:
        """(상태, 본문, 지연 ms) — 4xx/5xx 도 예외 없이 돌려준다(평가는 실패도 기록한다)."""
        started = time.perf_counter()
        try:
            status, parsed = self._request("POST", path, body)
        except ApiError as e:
            status, parsed = e.status, None
        return status, parsed, (time.perf_counter() - started) * 1000


def credentials(path: Path | None) -> tuple[str, str]:
    if path is not None:
        lines = path.read_text(encoding="utf-8").splitlines()
        if len(lines) < 2:
            raise SystemExit(f"{path}: first line username, second line password")
        return lines[0].strip(), lines[1]
    user, password = os.environ.get("EVAL_USERNAME"), os.environ.get("EVAL_PASSWORD")
    if user and password:
        return user, password
    return input("evaluation username: ").strip(), getpass.getpass("password: ")


def add_connection_args(ap) -> None:
    ap.add_argument("--base-url", default="http://127.0.0.1:8080", help="server (default %(default)s)")
    ap.add_argument("--credentials", type=Path, help="file: username on line 1, password on line 2")


def connect(args) -> Client:
    client = Client(args.base_url)
    user, password = credentials(args.credentials)
    try:
        client.login(user, password)
    except ApiError as e:
        raise SystemExit(f"login failed: HTTP {e.status}") from None
    return client
