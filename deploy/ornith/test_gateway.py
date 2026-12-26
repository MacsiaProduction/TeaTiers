import unittest
from unittest.mock import AsyncMock, Mock, patch


class TestGateway(unittest.IsolatedAsyncioTestCase):
    async def test_preparation_is_private_bodyless_and_reuses_one_process(self):
        with patch.dict("os.environ", VISION_HOST="127.0.0.1", VISION_PEER="127.0.0.1",
                        CREDENTIALS_DIRECTORY="/unused", RUNTIME_DIRECTORY="/unused"):
            import gateway

        writer = Mock()
        reader = AsyncMock()
        headers = b"POST /v1/prepare HTTP/1.1\r\nContent-Length: %d\r\n\r\n"
        reader.readuntil.return_value = headers % 0
        writer.get_extra_info.return_value = ("other", 123)
        self.assertEqual(await gateway.request(reader, writer), (403, {}))
        writer.get_extra_info.return_value = (gateway.PEER, 123)
        with patch.object(gateway, "process", None), patch.object(gateway, "KEY"), \
                patch.object(gateway.asyncio, "create_subprocess_exec", return_value=Mock(returncode=None)) as spawn:
            reader.readuntil.return_value = headers % 1
            self.assertEqual(await gateway.request(reader, writer), (400, {}))
            reader.readuntil.return_value = headers % 0
            async with gateway.busy:
                self.assertEqual(await gateway.request(reader, writer), (503, {}))
            spawn.assert_not_awaited()
            for _ in range(2):
                self.assertEqual(await gateway.request(reader, writer), (200, {}))
            spawn.assert_awaited_once()

    async def test_fallback_disconnect_closes_writer_without_retry(self):
        with patch.dict("os.environ", VISION_HOST="127.0.0.1", VISION_PEER="127.0.0.1",
                        CREDENTIALS_DIRECTORY="/unused", RUNTIME_DIRECTORY="/unused"):
            import gateway

        writer = Mock()
        writer.drain = AsyncMock(side_effect=ConnectionResetError("client timed out"))
        with patch.object(gateway, "request", return_value=(200, {})) as request:
            await gateway.handle(None, writer)
        request.assert_awaited_once()
        writer.close.assert_called_once()
