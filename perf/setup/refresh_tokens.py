import argparse
import hashlib
import json
import sys
from pathlib import Path

import requests

try:
    from ecdsa import SigningKey, SECP256k1
    from ecdsa.util import sigencode_der
except ImportError:
    print("[ERROR] ecdsa 라이브러리 필요: pip install ecdsa requests")
    sys.exit(1)

def _sha256(data: bytes) -> bytes:
    return hashlib.sha256(data).digest()

def sign_message(message: str, private_key: bytes) -> bytes:
    msg_hash = _sha256(message.encode("utf-8"))
    sk = SigningKey.from_string(private_key, curve=SECP256k1)
    return sk.sign_digest(msg_hash, sigencode=sigencode_der)

def get_access_token(base_url: str, address: str, private_key: bytes, public_key: bytes) -> str | None:
    try:
        r = requests.post(
            f"{base_url}/v1/auth/challenge",
            json={"address": address},
            timeout=10,
        )
        if r.status_code != 200:
            print(f"  [WARN] challenge {r.status_code}: {r.text[:120]}")
            return None
        d = r.json()["data"]
        challenge_id, message = d["challengeId"], d["message"]
    except Exception as e:
        print(f"  [WARN] challenge error: {e}")
        return None

    try:
        sig = sign_message(message, private_key)
        r = requests.post(
            f"{base_url}/v1/auth/verify",
            json={
                "challengeId": challenge_id,
                "address": address,
                "publicKey": public_key.hex(),
                "signature": sig.hex(),
            },
            timeout=10,
        )
        if r.status_code != 200:
            print(f"  [WARN] verify {r.status_code}: {r.text[:120]}")
            return None
        return r.json()["data"]["accessToken"]
    except Exception as e:
        print(f"  [WARN] verify error: {e}")
        return None

def main():
    parser = argparse.ArgumentParser(description="성능 테스트용 기존 지갑 토큰 재발급")
    parser.add_argument("--base-url", default="http://localhost:8080", help="BE base URL")
    parser.add_argument("--fixture", default="perf/fixtures/test-wallets.json")
    args = parser.parse_args()

    fixture_path = Path(args.fixture)
    if not fixture_path.exists():
        print(f"[ERROR] 파일이 없습니다: {fixture_path}")
        sys.exit(1)
        
    wallets = json.loads(fixture_path.read_text())
    print(f"기존 지갑 {len(wallets)}개 토큰 재발급 시작 (base-url: {args.base_url})")

    success = 0
    fail = 0

    for i, w in enumerate(wallets):
        addr = w["address"]
        priv = bytes.fromhex(w["privateKeyHex"])
        pub = bytes.fromhex(w["publicKeyHex"])

        print(f"  [{i+1:>3d}/{len(wallets)}] {addr[:24]}...", end=" ", flush=True)

        new_token = get_access_token(args.base_url, addr, priv, pub)
        if new_token:
            w["accessToken"] = new_token
            success += 1
            print("OK")
        else:
            fail += 1
            print("FAIL")

    fixture_path.write_text(json.dumps(wallets, indent=2, ensure_ascii=False))

    print(f"\n완료: 성공 {success}개  실패 {fail}개")
    print(f"저장: {args.fixture}")

if __name__ == "__main__":
    main()
