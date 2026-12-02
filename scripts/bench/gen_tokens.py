#!/usr/bin/env python3
"""
bench 프로필 전용 JWT 토큰 생성기 (user_id 1..60)
application-bench.properties의 jwt.secret과 동일한 키로 HS256 서명한다.
"""

from __future__ import annotations

import argparse
import base64
import hashlib
import hmac
import json
import time

BENCH_SECRET = "bench-only-secret-key-at-least-32-bytes-long"


def b64url(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def create_jwt(user_id: int, secret: str = BENCH_SECRET, exp_seconds: int = 7200) -> str:
    now = int(time.time())
    header = b64url(json.dumps({"alg": "HS256"}, separators=(",", ":")).encode("utf-8"))
    payload = b64url(
        json.dumps(
            {"sub": str(user_id), "iat": now, "exp": now + exp_seconds},
            separators=(",", ":"),
        ).encode("utf-8")
    )
    signing_input = f"{header}.{payload}".encode("ascii")
    sig = hmac.new(secret.encode("utf-8"), signing_input, hashlib.sha256).digest()
    return f"{header}.{payload}.{b64url(sig)}"


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--count", type=int, default=60)
    parser.add_argument("--out", required=True)
    args = parser.parse_args()

    tokens = {str(uid): create_jwt(uid) for uid in range(1, args.count + 1)}
    with open(args.out, "w", encoding="utf-8") as f:
        json.dump({"tokens": tokens}, f)
    print(f"Generated {len(tokens)} bench JWTs -> {args.out}")


if __name__ == "__main__":
    main()
