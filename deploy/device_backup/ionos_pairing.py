def issue_teatiers(key):
    import base64
    import hmac
    import secrets
    import time
    if len(key) != 32:
        raise ValueError("TeaTiers pairing unavailable")
    body = int(time.time()).to_bytes(4, "big") + secrets.token_bytes(4)
    tag = hmac.digest(key, b"TeaTiers/pair/v1:" + body, "sha256")[:12]
    code = base64.b32encode(body + tag).decode()
    return "-".join(code[i:i + 4] for i in range(0, len(code), 4))
