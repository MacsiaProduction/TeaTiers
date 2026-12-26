"""Optionally prepend a tea name to the review field. Never replace raw OCR."""
import asyncio
import base64
import http.client
import io
import ipaddress
import json
import logging
import os
import re
import ssl
import time
import unicodedata

from PIL import Image, ImageOps

HOST = os.getenv("ORNITH_HOST")
log = logging.getLogger("ocr-sidecar")
_busy = asyncio.Lock()
_retry_after = 0.0
_last_success = 0.0


def _jpeg(data):
    with Image.open(io.BytesIO(data)) as img:
        if img.width * img.height > 6_000_000:
            return None
        img.thumbnail((1280, 1280))
        rgb = ImageOps.exif_transpose(img).convert("RGB")
        if max(rgb.size) < 900:
            scale = 960 / max(rgb.size)
            rgb = rgb.resize(tuple(round(x * scale) for x in rgb.size), Image.Resampling.LANCZOS)
        rgb.info.clear()
        buf = io.BytesIO()
        rgb.save(buf, format="JPEG", quality=86)
        return buf.getvalue() if buf.tell() <= 768 * 1024 else None


def _request(image, raw, timeout):
    address = ipaddress.IPv4Address(HOST)
    if address not in ipaddress.ip_network("100.64.0.0/10"):
        raise ValueError("private vision address required")
    ctx = ssl.create_default_context(cafile="/tls/server.crt")
    ctx.minimum_version = ssl.TLSVersion.TLSv1_3
    ctx.verify_flags |= ssl.VERIFY_X509_PARTIAL_CHAIN
    ctx.load_cert_chain("/tls/client.crt", "/tls/client.key")
    # Only retry a transient failure BEFORE the POST. Never replay a label, change
    # the peer, retry a bad certificate or extend the caller's deadline.
    deadline = time.monotonic() + timeout
    for attempt in range(2):
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise TimeoutError()
        con = http.client.HTTPSConnection(HOST, 18968, context=ctx, timeout=min(remaining, 1.5))
        try:
            con.connect()
            break
        except (TimeoutError, ConnectionError):
            con.close()
            if attempt or image is None or deadline - time.monotonic() < 1:
                raise
            time.sleep(.2)
        except OSError:
            con.close()
            raise
    try:
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise TimeoutError()
        con.sock.settimeout(remaining)
        if image is None:
            con.request("POST", "/v1/prepare", b"")
            return con.getresponse().status
        body = json.dumps({"jpeg": base64.b64encode(image).decode("ascii"), "ocr": raw[:512]}).encode()
        con.request("POST", "/v1/label", body, {"Content-Type": "application/json"})
        reply = con.getresponse()
        if reply.status != 200:
            raise OSError("vision unavailable")
        return json.loads(reply.read(4096))
    finally:
        con.close()


def _label(value):
    if not isinstance(value, str) or not 2 <= len(value) <= 96 or not any(c.isalpha() for c in value):
        return ""
    if any(not (c.isalnum() or c in " -–—«»’'·（）(),&") for c in value):
        return ""
    text = " ".join(unicodedata.normalize("NFC", value).split())
    return "" if text.casefold() in {"", "чай", "tea", "茶", "null", "none"} else text


_NUMBER = r"\d{1,4}(?:[.,]\d{1,2})?"
_RANGE = rf"{_NUMBER}(?:\s*[-–—]\s*{_NUMBER})?"
_UNITS = {
    "weight": rf"{_NUMBER}\s*(?:кг|гр?\.?|kg|g|克)",
    "bags": r"\d{1,3}(?:\s*(?:пакетик(?:а|ов)?|пак\.?|bags?|袋))?",
    "temperature": rf"{_RANGE}\s*°\s*[CС]",
    "time": rf"{_RANGE}\s*(?:мин(?:ут[ыау]?)?\.?|сек(?:унд[ыау]?)?\.?|min|sec|分钟|秒)",
    "dose": rf"{_RANGE}\s*(?:гр?|g|克)\s*(?:на|/|per)\s*{_NUMBER}\s*(?:мл|ml|毫升)",
}


# A clipped Cyrillic г often looks like r/F. Only consider an isolated trailing
# quantity on a tea label, corroborated by the vision model (reviewed in Android).
def _uncertain_grams(raw, number):
    if not re.search(r"\b(?:чай|улун|пуэр|tea)\b|茶", raw, re.I):
        return False
    if re.search(r"цен[аы]|скидк|руб|₽|price|°\s*$", raw, re.I):
        return False
    return bool(re.search(r"(?:^|\s)" + re.escape(number) + r"\s*(?:rp|гp|рп|r|f)\.?(?:\s+улун)?\s*$", raw, re.I))


def _facts(fields, raw):
    # A model may invent standard brewing instructions. Require the number(s)
    # together on the label, and reject promotional counts such as “40 cups”.
    for key, pattern in _UNITS.items():
        value = fields.get(key)
        if not isinstance(value, str) or len(value) > 48:
            continue
        value = " ".join(value.replace("℃", "°C").split())
        if not re.fullmatch(pattern, value, re.I):
            continue
        nums = re.findall(_NUMBER, value)
        evidence = r"[^\d]{0,10}".join(re.escape(n) for n in nums)
        if not re.search(r"(?<!\d)" + evidence + r"(?!\d)", raw):
            continue
        if key == "bags":
            match = re.search(r"(?<!\d)" + evidence + r"\s*([пн]акетик(?:а|ов)?|пак\.?|bags?|袋)", raw, re.I)
            if not match:
                continue
            value = nums[0] + " " + re.sub("^н", "п", match[1], flags=re.I)
        if key == "weight":
            kg = value.lower().endswith(("kg", "кг"))
            suffix = r"(?:кг|kg)" if kg else r"(?:гр?|g|克)"
            printed = re.search(
                r"(?<!\d)" + evidence + r"\s*" + suffix + r"(?![a-zа-я]|\s*(?:на|/|per)\s*\d)", raw, re.I
            )
            if not printed and (kg or not (
                _uncertain_grams(raw, nums[0]) or
                re.search(r"(?:net\s*wt|[净淨凈]含量)\W*" + evidence + r"(?!\d)", raw, re.I)
            )):
                continue
        if key == "temperature" and len(nums) == 1 and not re.search(
            r"(?<!\d)" + evidence + r"\s*(?:°|℃|[CС]\b)", raw, re.I
        ):
            continue
        if key == "time":
            seconds = re.search(r"сек|sec|秒", value, re.I)
            suffix = r"(?:сек|sec|秒)" if seconds else r"(?:мин|min|分钟)"
            if not re.search(r"(?<!\d)" + evidence + r"\s*" + suffix, raw, re.I):
                continue
        if key == "dose" and not re.search(r"(?<!\d)" + evidence + r"\s*(мл|ml|毫升)", raw, re.I):
            continue
        yield value


def _mark(text):
    # A repeated mark with 牌 (brand) before the tea type, not a geographical prefix.
    marks = set(re.findall(r"(?<![\u3400-\u9fff])([\u3400-\u9fff]{1,5}牌)(?:[红紅绿綠白黑黄黃]茶)(?![\u3400-\u9fff])", text))
    return next(iter(marks)) if len(marks) == 1 else ""


def _complete_title(name, raw):
    # Fix a clipped final word only if both it and the preceding words have evidence.
    head, _, tail = name.rpartition(" ")
    if head and len(tail) >= 2 and head.casefold() in raw.casefold():
        words = re.findall(r"[А-Яа-яЁё]+", raw)
        candidates = {w.lower() for w in words if w.lower() in {"улун", "пуэр", "чай"}
                      and w.lower().startswith(tail.lower()) and len(w) == len(tail) + 1}
        if len(candidates) == 1:
            return head + " " + candidates.pop()
    return name


def local_review(text):
    """Conservative heading for printed tea names when the GPU is unavailable."""
    titles = re.findall(r"(?<!\S)([\u3400-\u9fff]{2,15}茶)(?!\S)", text)
    if titles:
        # A category or a logo often precedes a more specific product name.
        candidates = [s for s in titles if not s.startswith(("正宗", "特级", "特級"))]
        if not candidates:
            return text
        title = max(candidates, key=len)
        mark = _mark(text)
        if mark:
            if title.startswith(mark):
                title = title[len(mark):]
            title = f"{mark} • {title}"
        weight = re.search(r"(?:净含量|淨含量)(?:[（(]Net\s*Wt[）)])?\s*[:：]?\s*(\d{1,4}\s*(?:克|g))\b", text, re.I)
        if not weight and text == title:
            return text
        return "\n".join(filter(None, (title, weight[1] if weight else "", text)))
    # A product headline can disagree with the smaller text on the pictured bag.
    headline = re.search(r"\b[Чч]ай\s+[«“]?([А-ЯЁ][а-яё-]{3,})[»”]?(?=\s+из\s+|\s+[Чч]айный\s+район\b)", text)
    if headline:
        return headline[1] + "\n" + text
    # A separated heading may repeat the category above a mixed-script OCR line.
    split_title = re.search(r"\bчай\s+(улун|пуэр)\s+([а-яё]{4,24})\s+([A-Za-zА-Яа-яЁё]{4})\b", text, re.I)
    if split_title:
        kind, adjective, damaged = split_title.groups()
        normalized = damaged.upper().translate(str.maketrans({"Y": "У", "J": "Л", "H": "Н"}))
        if normalized == kind.upper():
            return f"{adjective.capitalize()} {kind.lower()}\n{text}"
    # Tea bags often carry the variety first and a separate flavour at the end.
    pack = re.search(
        r"\b([А-ЯЁ]{3,24}) ЧАЙ ((?:ЗЕЛ[ЕЁ]НЫЙ|Ч[ЕЁ]РНЫЙ) БАЙХОВЫЙ) ([А-Яа-яЁё -]{3,42})$", text
    )
    if pack:
        return f"{pack[1]} • {pack[2].capitalize()} {pack[3]}\n{text}"
    variety = re.search(r"\b([А-ЯЁа-яё-]{3,25} (?:[Чч][её]рный чай|[Зз]ел[её]ный чай|улун))\b", text)
    if variety:
        title = variety[1]
        if text != title and (text.count(title) > 1 or f"» {title}" in text):
            return f"{title}\n{text}"
    return text


def _review(fields, corrected, raw):
    if not isinstance(fields, dict):
        return corrected
    name = _label(fields.get("name"))
    if not name:
        return corrected
    # A marketplace headline and the photographed bag can name different teas.
    # Do not silently promote a conflicting name above the visible headline.
    title = re.match(r"^(?:[\w-]+\s+){0,2}[Чч]ай\s+[«“]?([А-ЯЁ][а-яё-]{3,})[»”]?\s+из\s+", raw)
    if title and title[1].casefold() not in name.casefold():
        return corrected
    name = _complete_title(name, raw)
    mark = _mark(raw)
    brand = _label(fields.get("brand")) or mark
    if mark and name.startswith(mark) and len(name) > len(mark) + 1:
        name = name[len(mark):].strip()
        brand = mark
    if brand and re.search(r"[\u3400-\u9fff]", brand):
        # A region inside a longer origin claim is not evidence of a brand.
        # Accept a separate mark, including a logo followed by a tea category.
        mark = r"(?<![\u3400-\u9fff])" + re.escape(brand) + r"(?:[红紅绿綠白黑黄黃]茶)?(?![\u3400-\u9fff])"
        if not re.search(mark, raw):
            brand = ""
    if brand and brand.casefold() not in name.casefold():
        # A bullet separates the brand from the title in the editable review.
        # Neither label can itself contain a bullet (see _label).
        name = f"{brand} • {name}"
    facts = " · ".join(_facts(fields, raw))
    duplicate = corrected.casefold() == name.casefold()
    prefix = corrected.casefold().startswith(name.casefold()) and not re.search(r"[\u3400-\u9fff]", name)
    if not facts and (duplicate or prefix):
        return corrected
    return "\n".join(filter(None, (name, facts, corrected)))


def _prepare():
    try:
        _request(None, "", 1)
    except Exception:
        # Optional optimization. An older gateway or a transient error must
        # never suppress the actual label request.
        pass


def prepare():
    now = time.monotonic()
    if HOST and not _busy.locked() and now >= _retry_after and (not _last_success or now - _last_success > 80):
        asyncio.get_running_loop().run_in_executor(None, _prepare)


async def enrich(data, result, budget):
    global _retry_after, _last_success
    if not HOST or budget < 1 or _busy.locked() or time.monotonic() < _retry_after:
        return
    async with _busy:
        try:
            async with asyncio.timeout(budget):
                jpeg = await asyncio.to_thread(_jpeg, data)
                if not jpeg:
                    return
                fields = await asyncio.to_thread(_request, jpeg, result["text"], budget)
                _last_success = time.monotonic()
                review = _review(fields, result["corrected"], result["text"])
                log.info("label engine=%s", "ornith+rapidocr" if review != result["corrected"] else "rapidocr")
                result["corrected"] = review
        except Exception as exc:
            # A slow cold start can finish after the review has fallen back to OCR.
            _retry_after = time.monotonic() + (5 if isinstance(exc, TimeoutError) else 30)
            log.warning("label fallback=rapidocr cause=%s", type(exc).__name__)


def probe():
    """Exercise the same mTLS and vision path as a real label without user material."""
    from PIL import ImageDraw, ImageFont
    label = Image.new("RGB", (880, 480), "white")
    draw = ImageDraw.Draw(label)
    for i, text in enumerate(("GREEN TEA", "Jasmine tea", "Net weight: 100 g")):
        draw.text((64, 34 + i * 126), text, fill="black", font=ImageFont.load_default(size=66))
    buf = io.BytesIO()
    label.save(buf, format="JPEG", quality=90)
    result = _request(buf.getvalue(), "", 20)
    if not isinstance(result, dict) or not _label(result.get("name")):
        raise RuntimeError("no title on synthetic tea label")
    print("synthetic label recognized")


if __name__ == "__main__":
    probe()
