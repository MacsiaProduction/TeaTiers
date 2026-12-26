import unittest
from unittest.mock import AsyncMock, Mock, patch


class TestGateway(unittest.IsolatedAsyncioTestCase):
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
