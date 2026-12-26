"""
Sidecar request-contract + guard tests (review F9/#108-followup). These deliberately do NOT use
TestClient as a context manager, so the lifespan (which loads the ONNX models) never runs — the
recognizer is stubbed, so the tests need no models and run fast in CI. They cover the request
validation, the decompression-bomb guard (F1), and the output length cap (F8).
"""
import io

from fastapi.testclient import TestClient
from PIL import Image

import app as app_module

client = TestClient(app_module.app)


def _png(width: int, height: int, color=(200, 200, 200)) -> bytes:
    buf = io.BytesIO()
    Image.new("RGB", (width, height), color).save(buf, format="PNG")
    return buf.getvalue()


def test_secondary_recognizer_keeps_only_confident_han_lines(monkeypatch):
    from types import SimpleNamespace
    monkeypatch.setattr(app_module, "_engine", lambda arr: SimpleNamespace(txts=["Улун"]))
    monkeypatch.setattr(app_module, "_ch_engine", lambda arr: SimpleNamespace(
        txts=["YnyH", "红茶", "滇紅茶", "滇紅茶"], scores=[.99, .61, .98, .99]))
    assert app_module._recognize(_png(500, 500)) == "Улун 滇紅茶"


def test_empty_file_returns_400():
    r = client.post("/ocr", files={"file": ("x.png", b"", "image/png")})
    assert r.status_code == 400


def test_oversized_bytes_returns_413(monkeypatch):
    monkeypatch.setattr(app_module, "MAX_IMAGE_BYTES", 10)
    r = client.post("/ocr", files={"file": ("x.png", b"x" * 64, "image/png")})
    assert r.status_code == 413


def test_pixel_bomb_returns_413(monkeypatch):
    # A small-in-bytes image whose decoded pixel count exceeds the budget must 413 before decode.
    monkeypatch.setattr(app_module, "MAX_IMAGE_PIXELS", 100)  # 50x50 = 2500 > 100
    r = client.post("/ocr", files={"file": ("x.png", _png(50, 50), "image/png")})
    assert r.status_code == 413


def test_valid_image_returns_recognized_and_corrected_text(monkeypatch):
    monkeypatch.setattr(app_module, "_recognize", lambda data: "Зелёный чай")
    r = client.post("/ocr", files={"file": ("x.png", _png(40, 20), "image/png")})
    assert r.status_code == 200
    # `corrected` is the dict-gated cleanup; clean input passes through unchanged (decision #125).
    assert r.json() == {"text": "Зелёный чай", "corrected": "Зелёный чай"}


def test_within_pixel_budget_passes_small_and_undecodable():
    assert app_module.within_pixel_budget(_png(40, 20)) is True
    # A non-image blob is not rejected here (the recognizer handles it) — guard is bomb-only.
    assert app_module.within_pixel_budget(b"not an image") is True


def test_undecodable_image_bytes_returns_422_not_500():
    # UX2-P1-7: an image the recognizer can't decode is the client's fault, not a sidecar/engine
    # failure — it must not collapse into the same 500 a real internal error gets (the Spring client
    # retries + reports 5xx-shaped failures as "try later", which is wrong advice for a bad photo).
    r = client.post("/ocr", files={"file": ("x.png", b"not an image", "image/png")})
    assert r.status_code == 422


def test_recognize_caps_text_length(monkeypatch):
    monkeypatch.setattr(app_module, "MAX_TEXT_CHARS", 10)

    class FakeResult:
        txts = ["a" * 100]

    monkeypatch.setattr(app_module, "_engine", lambda arr: FakeResult())
    assert app_module._recognize(_png(20, 20)) == "a" * 10


def test_health_ok_without_models():
    r = client.get("/health")
    assert r.status_code == 200
    assert r.json()["status"] in ("ok", "loading")


def test_maybe_upscale_enlarges_a_low_res_capture():
    # short side 100 < 500 -> scale to short=960 (RECONSIDER option C / decision #114).
    out = app_module._maybe_upscale(Image.new("RGB", (200, 100)))
    assert min(out.size) == 960
    assert out.size == (1920, 960)  # aspect ratio preserved


def test_maybe_upscale_leaves_good_shots_untouched():
    img = Image.new("RGB", (800, 600))  # short 600 >= 500 -> unchanged (unconditional upscale regresses)
    out = app_module._maybe_upscale(img)
    assert out.size == (800, 600)


def test_maybe_upscale_skips_when_result_would_exceed_pixel_budget(monkeypatch):
    monkeypatch.setattr(app_module, "MAX_IMAGE_PIXELS", 1000)
    img = Image.new("RGB", (100, 60))  # would upscale to 1600x960 = 1.5M px > budget -> skip
    out = app_module._maybe_upscale(img)
    assert out.size == (100, 60)


def test_oversized_by_content_length_returns_413_before_reading(monkeypatch):
    # A body whose declared Content-Length exceeds MAX + multipart slack is rejected early.
    monkeypatch.setattr(app_module, "MAX_IMAGE_BYTES", 10)
    r = client.post("/ocr", files={"file": ("x.png", b"x" * 70_000, "image/png")})
    assert r.status_code == 413


def test_inference_deadline_returns_504(monkeypatch):
    import time as _time

    monkeypatch.setattr(app_module, "INFERENCE_DEADLINE_S", 0.05)
    monkeypatch.setattr(app_module, "_recognize", lambda data: _time.sleep(1.0) or "late")
    r = client.post("/ocr", files={"file": ("x.png", _png(40, 20), "image/png")})
    assert r.status_code == 504


def test_timeout_after_a_wedged_request_the_service_stays_responsive(monkeypatch):
    # Request-contract guard: a wedged first request 504s and the NEXT request still succeeds — the
    # timeout never wedges the endpoint. (Inference runs in a killable worker subprocess in prod, so
    # the wedged worker is SIGKILLed; these tests run without lifespan on the default in-process
    # executor, and the kill/respawn itself is verified by the sidecar's VM smoke + mechanism test.)
    import time as _time

    calls = {"n": 0}

    def recognize(data):
        calls["n"] += 1
        if calls["n"] == 1:
            _time.sleep(0.5)  # wedges the (now-abandoned) worker
            return "late"
        return "fast"

    monkeypatch.setattr(app_module, "_recognize", recognize)
    monkeypatch.setattr(app_module, "INFERENCE_DEADLINE_S", 0.05)

    r1 = client.post("/ocr", files={"file": ("x.png", _png(40, 20), "image/png")})
    assert r1.status_code == 504
    # The next request is served normally — the prior timeout left the endpoint healthy.
    r2 = client.post("/ocr", files={"file": ("x.png", _png(40, 20), "image/png")})
    assert r2.status_code == 200
    assert r2.json() == {"text": "fast", "corrected": "fast"}  # "fast" is Latin -> corrector leaves it


def test_health_reflects_readiness_flag(monkeypatch):
    # /health is honest: `loading` until the worker is ready, `ok` once it is (OCR-P2-1).
    monkeypatch.setattr(app_module, "_ready", False)
    assert client.get("/health").json()["status"] == "loading"
    monkeypatch.setattr(app_module, "_ready", True)
    assert client.get("/health").json()["status"] == "ok"


def test_swap_executor_marks_loading_and_replaces_the_pool(monkeypatch):
    # A wedged/broken worker pool is swapped out and the service reports `loading` until re-warmed
    # (OCR-P2-1) — instead of the stale `ok` left over from startup.
    monkeypatch.setattr(app_module, "_ready", True)
    sentinel = object()
    monkeypatch.setattr(app_module, "_new_executor", lambda: sentinel)

    class FakeStale:
        def __init__(self):
            self.shut = False

        def shutdown(self, wait=False):
            self.shut = True

    stale = FakeStale()
    monkeypatch.setattr(app_module, "_executor", stale)  # monkeypatch restores the real executor after
    app_module._swap_executor(app_module._executor, kill=False)

    assert app_module._ready is False
    assert app_module._executor is sentinel
    assert stale.shut is True
    assert client.get("/health").json()["status"] == "loading"


def test_swap_executor_is_a_noop_without_a_real_pool(monkeypatch):
    # In-process executor (None) -> nothing to replace; readiness untouched.
    monkeypatch.setattr(app_module, "_ready", True)
    app_module._swap_executor(None, kill=True)
    assert app_module._ready is True


def test_a_successful_inference_re_arms_readiness(monkeypatch):
    # After a respawn the service is `loading`; the next successful inference proves the worker warmed
    # and flips it back to `ok` (OCR-P2-1).
    monkeypatch.setattr(app_module, "_recognize", lambda data: "ok text")
    monkeypatch.setattr(app_module, "_ready", False)
    r = client.post("/ocr", files={"file": ("x.png", _png(20, 20), "image/png")})
    assert r.status_code == 200
    assert app_module._ready is True


def test_single_closeup_keeps_only_confident_extra_text(monkeypatch):
    from types import SimpleNamespace
    import numpy as np
    attempts = []

    def engine(arr):
        attempts.append(arr.shape)
        if len(attempts) == 1:
            return SimpleNamespace(txts=["ЧАЙ УЛУН", "YJYH"], boxes=np.array([
                [[0, 0], [80, 20]], [[25, 30], [100, 54]],
            ]))
        return SimpleNamespace(txts=["УЛУН", "УЛУН", "ЧАЙ", "ОЛОЧНЫ", "500 г"], scores=[.98, .5, .99, .98, .99])

    monkeypatch.setattr(app_module, "_engine", engine)
    monkeypatch.setattr(app_module, "_ch_engine", None)
    assert app_module._recognize(_png(600, 600)) == "ЧАЙ УЛУН YJYH УЛУН"
    assert len(attempts) == 2

    def fail_retry(arr):
        if arr.shape[0] != 600:
            raise OSError()
        return SimpleNamespace(txts=["100r"], boxes=np.array([[[5, 5], [100, 30]]]))

    monkeypatch.setattr(app_module, "_engine", fail_retry)
    assert app_module._recognize(_png(600, 600)) == "100r"


def test_net_closeup_requires_equal_digits_and_explicit_units(monkeypatch):
    from types import SimpleNamespace
    import numpy as np
    first = SimpleNamespace(txts=["净含量：80光"], scores=[.75], boxes=np.array([[[40, 50], [110, 75]]]))
    def read(text, score):
        monkeypatch.setattr(app_module, "_ch_engine", lambda a: SimpleNamespace(txts=[text], scores=[score]))
        return app_module._net_closeup(Image.new("RGB", (600, 600)), first)
    assert read("净含量：80克", .9) == ["净含量：80克?"]
    assert read("净含量：30克", .95) == []
    assert read("净含量：80元", .95) == []
    assert read("净含量：80克", .6) == []
    first.txts = ["售价：80元"]
    assert read("净含量：80克", .95) == []


def test_preview_is_opt_in(monkeypatch):
    monkeypatch.setattr(app_module, "HOST", "private")
    monkeypatch.setattr(app_module, "_recognize_and_correct", lambda data: {"text": "茶", "corrected": "茶"})
    monkeypatch.setattr(app_module, "prepare", lambda: None)
    calls = []
    async def enrich(data, result, budget):
        calls.append(True)
    monkeypatch.setattr(app_module, "enrich", enrich)
    for filename, preview in (("teatiers-preview-v1.jpg", True), ("scan.jpg", False)):
        response = client.post("/ocr", files={"file": (filename, _png(30, 30), "image/png")})
        assert response.status_code == 200 and response.json()["text"] == "茶"
        assert response.json()["corrected"].startswith("TT-PREVIEW/1\n") == preview
    assert calls == [True]


def test_preview_reuse_is_bounded_and_one_shot(monkeypatch):
    import asyncio
    monkeypatch.setattr(app_module, "_pending", None)
    async def run():
        original = {"text": "茶", "corrected": "茶"}
        app_module._remember(b"photo", original)
        original["corrected"] = "changed"
        assert app_module._reuse(b"other") is None
        assert app_module._reuse(b"photo")["corrected"] == "茶"
        assert app_module._reuse(b"photo") is None
        app_module._remember(b"photo", original)
        deadline = app_module._pending[0]
        app_module._pending = (deadline - 10, *app_module._pending[1:])
        assert app_module._reuse(b"photo") is None
        assert app_module._pending is None
    asyncio.run(run())
