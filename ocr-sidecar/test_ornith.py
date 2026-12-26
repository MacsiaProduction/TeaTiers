import io
import unittest
from unittest.mock import patch

from PIL import Image

import ornith


class TestLabels(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        ornith._retry_after = 0
        ornith._last_success = 0
        self.result = {"text": "raw", "corrected": "100 г"}
        self.original = dict(self.result)
        buf = io.BytesIO()
        Image.new("RGB", (1600, 800)).save(buf, "JPEG", exif=b"Exif\0\0private")
        self.photo = buf.getvalue()

    def test_local_headings_preserve_ocr_and_ignore_uncertain_weights(self):
        text = "Black tea 红茶 金芽工夫红茶 净含量（NetWt）：150克"
        self.assertEqual(ornith.local_review(text), "金芽工夫红茶\n150克\n" + text)
        text = "滇紅茶 正宗凤庆滇红茶 净含量：80光"
        self.assertEqual(ornith.local_review(text), "滇紅茶\n" + text)
        self.assertEqual(ornith.local_review("净含量：50克"), "净含量：50克")
        text = "Листовой чай Сэнтя из Японии"
        self.assertEqual(ornith.local_review(text), "Сэнтя\n" + text)
        text = "20 пакетиков МАРКА ЧАЙ ЗЕЛЁНЫЙ БАЙХОВЫЙ Лимон"
        self.assertEqual(ornith.local_review(text), "МАРКА • Зелёный байховый Лимон\n" + text)
        text = "Чай «Купаж» жасминовый черный чай"
        self.assertEqual(ornith.local_review(text), "жасминовый черный чай\n" + text)
        self.assertEqual(ornith.local_review("подарок зеленый чай"), "подарок зеленый чай")

    @patch.object(ornith, "HOST", "100.64.0.1")
    async def test_prepare_skips_warm_and_unavailable_hosts(self):
        import asyncio
        with patch.object(asyncio.get_running_loop(), "run_in_executor") as submit:
            ornith.prepare()
            ornith._last_success = ornith.time.monotonic()
            ornith.prepare()
            ornith._last_success = 0
            ornith._retry_after = ornith.time.monotonic() + 10
            ornith.prepare()
            submit.assert_called_once_with(None, ornith._prepare)

    def test_strip_metadata(self):
        data = ornith._jpeg(self.photo)
        self.assertNotIn(b"private", data)
        self.assertEqual(Image.open(io.BytesIO(data)).size, (1280, 640))

    def test_review(self):
        def review(name, text):
            return ornith._review({"name": name}, text, text)
        self.assertEqual(review("滇紅茶", "100 г"), "滇紅茶\n100 г")
        self.assertEqual(review("Улун", "улун 100 г"), "улун 100 г")
        for value in (None, {}, "", "TEA", "чай", "null", "x" * 100, "100", "A\nB", "https://foo", "茶\u202e茶"):
            self.assertEqual(review(value, "text"), "text")

    def test_summary_preserves_ocr_and_only_printed_quantities(self):
        raw = "25 пакетиков 50 г 80-85 4-5 минут 1 г на 100 мл"
        fields = dict(name="Жасмин", brand="Garden", bags="25", weight="50 г",
                      temperature="80–85 ℃", time="4–5 минут", dose="1 г на 100 мл")
        self.assertEqual(ornith._review(fields, raw, raw),
                         "Garden • Жасмин\n50 г · 25 пакетиков · 80–85 °C · 4–5 минут · 1 г на 100 мл\n" + raw)
        self.assertEqual(ornith._review({"name": "金芽工夫红茶", "brand": "凤牌", "weight": "100克"},
                                        "tea", "凤牌红茶 (Net Wt) 100"), "凤牌 • 金芽工夫红茶\n100克\ntea")

    def test_origin_does_not_count_as_a_brand(self):
        fields = {"name": "滇紅茶", "brand": "凤庆"}
        self.assertEqual(ornith._review(fields, "OCR", "正宗凤庆滇红茶"), "滇紅茶\nOCR")
        self.assertEqual(ornith._review(fields, "OCR", "凤庆 滇紅茶"), "凤庆 • 滇紅茶\nOCR")

    def test_no_invented_units_or_advertising_counts(self):
        bad = dict(name="Жасмин", weight="100 кг", bags="40", temperature="100 °C",
                   time="40 мин", dose="40 чашек на 100 г")
        self.assertEqual(ornith._review(bad, "OCR", "100 г ≈40 чашек"), "Жасмин\nOCR")
        self.assertEqual(ornith._review({"name": None, "weight": "100 г"}, "OCR", "100 г"), "OCR")
        self.assertEqual(ornith._review([], "OCR", ""), "OCR")
        self.assertEqual(list(ornith._facts({"weight": "2 г"}, "2 г на 150 мл")), [])

    def test_conflicting_pack_and_listing(self):
        headline = "Листовой чай Сэнтя из Японии"
        self.assertEqual(ornith._review({"name": "Дарджилинг"}, headline, headline), headline)
        self.assertEqual(ornith._review({"name": "Сэнтя"}, headline, headline), "Сэнтя\n" + headline)

    @patch.object(ornith, "HOST", None)
    @patch.object(ornith, "_request")
    async def test_disabled(self, request):
        await ornith.enrich(self.photo, self.result, 10)
        request.assert_not_called()
        self.assertEqual(self.result, self.original)

    @patch.object(ornith, "HOST", "100.64.0.1")
    @patch.object(ornith, "_request", side_effect=TimeoutError)
    async def test_outage_and_cooldown(self, request):
        for _ in range(2):
            await ornith.enrich(self.photo, self.result, 10)
            self.assertEqual(self.result, self.original)
        request.assert_called_once()

    @patch.object(ornith, "HOST", "100.64.0.1")
    @patch.object(ornith, "_request", return_value={"name": "Молочный улун"})
    async def test_busy_deadline_and_success(self, request):
        async with ornith._busy:
            await ornith.enrich(self.photo, self.result, 10)
        await ornith.enrich(self.photo, self.result, .1)
        request.assert_not_called()
        await ornith.enrich(self.photo, self.result, 10)
        self.assertEqual(self.result, {"text": "raw", "corrected": "Молочный улун\n100 г"})

    def test_merge_and_split(self):
        raw = "КИТАЙСКИЙ ЧАЙ УЛУН МОЛОЧНЫЙ YJYH 100r"
        self.assertEqual(ornith.local_review(raw), "Молочный улун\n" + raw)
        fields = {"name": "Молочный улу", "weight": "100 г"}
        self.assertEqual(ornith._review(fields, raw, raw), "Молочный улун\n100 г\n" + raw)
        self.assertNotIn("100 г", ornith._review(fields, "OCR", "Чай цена 100r"))
        self.assertEqual(list(ornith._facts(fields, "Чай 100 rp")), ["100 г"])
        self.assertEqual(list(ornith._facts(fields, "Цена 100 rp")), [])
        self.assertEqual(list(ornith._facts(fields, "Чай 100F.")), ["100 г"])
        self.assertEqual(list(ornith._facts(fields, "Чай 100F на 150 мл")), [])
        self.assertEqual(list(ornith._facts(fields, "Чай 150F")), [])
        self.assertEqual(ornith._complete_title("Молочный улу", "Молочный чай"), "Молочный улу")
        raw = "凤牌红茶 凤牌金芽工夫红茶 净含量：100克"
        self.assertTrue(ornith.local_review(raw).startswith("凤牌 • 金芽工夫红茶\n100克\n"))
        self.assertTrue(ornith._review({"name": "凤牌金芽工夫红茶"}, raw, raw).startswith("凤牌 • 金芽工夫红茶\n"))
        self.assertEqual(ornith._mark("甲牌红茶 乙牌红茶"), "")

    @patch.object(ornith, "HOST", "100.64.0.1")
    @patch.object(ornith.ssl, "create_default_context")
    @patch.object(ornith.time, "sleep")
    @patch.object(ornith.http.client, "HTTPSConnection")
    def test_retry_connect_only(self, connection, sleep, context):
        con = connection.return_value
        con.connect.side_effect = [TimeoutError, None]
        con.getresponse.return_value.status = 200
        con.getresponse.return_value.read.return_value = b"{}"
        self.assertEqual(ornith._request(b"x", "", 10), {})
        self.assertEqual(con.connect.call_count, 2)
        con.request.assert_called_once()
        con.reset_mock()
        con.connect.side_effect = None
        con.getresponse.side_effect = TimeoutError
        with self.assertRaises(TimeoutError):
            ornith._request(b"x", "", 10)
        con.connect.assert_called_once()
        con.request.assert_called_once()
        con.reset_mock()
        con.connect.side_effect = ornith.ssl.SSLCertVerificationError
        with self.assertRaises(ornith.ssl.SSLCertVerificationError):
            ornith._request(b"x", "", 10)
        con.connect.assert_called_once()
        con.request.assert_not_called()
