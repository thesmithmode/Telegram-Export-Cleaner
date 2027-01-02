
import pytest
import redis.asyncio as redis
from types import SimpleNamespace
from unittest.mock import AsyncMock, MagicMock, patch
from datetime import datetime, timezone
from pyrogram.errors import (
    Unauthorized, BadRequest, PeerIdInvalid, FloodWait,
    UserDeactivated, AuthKeyUnregistered, SessionExpired, SessionRevoked,
)
from pyrogram.types import Message

from pyrogram_client import TelegramClient
from models import ExportedMessage
from .redis_fixture import redis_client

class TestTelegramClientConnection:

    @pytest.mark.asyncio
    async def test_connect_success(self):
        client = TelegramClient()

        # Mock Pyrogram client
        mock_pyrogram = AsyncMock()
        mock_pyrogram.start = AsyncMock()
        mock_pyrogram.get_me = AsyncMock(
            return_value=MagicMock(first_name="TestUser", username="testuser")
        )
        client.client = mock_pyrogram

        result = await client.connect()

        assert result is True
        assert client.is_connected is True
        mock_pyrogram.start.assert_called_once()
        mock_pyrogram.get_me.assert_called_once()

    @pytest.mark.asyncio
    async def test_connect_already_connected(self):
        client = TelegramClient()
        client.is_connected = True
        mock_pyrogram = AsyncMock()
        client.client = mock_pyrogram

        result = await client.connect()

        assert result is True
        mock_pyrogram.start.assert_not_called()

    @pytest.mark.asyncio
    async def test_connect_invalid_session_is_distinct_from_network_failure(self):
        from pyrogram_client import InvalidTelegramSession

        client = TelegramClient()
        mock_pyrogram = AsyncMock()
        mock_pyrogram.start = AsyncMock(side_effect=Unauthorized("Auth failed"))
        client.client = mock_pyrogram

        with pytest.raises(InvalidTelegramSession, match="authorization is invalid"):
            await client.connect()

        assert client.is_connected is False

    @pytest.mark.asyncio
    @pytest.mark.parametrize("error_type", [
        Unauthorized,
        UserDeactivated,
        AuthKeyUnregistered,
        SessionExpired,
    ])
    async def test_revoked_authorization_errors_raise_invalid_session(self, error_type):
        from pyrogram_client import InvalidTelegramSession

        client = TelegramClient()
        client.client = AsyncMock()
        client.client.start.side_effect = error_type("invalid")
        with pytest.raises(InvalidTelegramSession):
            await client.connect()
        assert client.is_connected is False

    @pytest.mark.asyncio
    async def test_invalid_session_factory_stops_partially_connected_client(self):
        import pyrogram_client

        fake = SimpleNamespace(
            connect=AsyncMock(side_effect=pyrogram_client.InvalidTelegramSession("invalid")),
            client=SimpleNamespace(is_connected=True, stop=AsyncMock()),
        )
        with patch.object(pyrogram_client, "TelegramClient", return_value=fake):
            with pytest.raises(pyrogram_client.InvalidTelegramSession):
                await pyrogram_client.create_client()
        fake.client.stop.assert_awaited_once()

    @pytest.mark.asyncio
    async def test_connect_other_error(self):
        client = TelegramClient()
        mock_pyrogram = AsyncMock()
        mock_pyrogram.start = AsyncMock(side_effect=Exception("Connection error"))
        client.client = mock_pyrogram

        result = await client.connect()

        assert result is False
        assert client.is_connected is False

    @pytest.mark.asyncio
    async def test_disconnect(self):
        client = TelegramClient()
        client.is_connected = True
        mock_pyrogram = AsyncMock()
        mock_pyrogram.is_connected = True
        mock_pyrogram.stop = AsyncMock()
        client.client = mock_pyrogram

        await client.disconnect()

        assert client.is_connected is False
        mock_pyrogram.stop.assert_called_once()

    @pytest.mark.asyncio
    async def test_disconnect_not_connected(self, caplog):
        client = TelegramClient()
        assert client.is_connected is False
        assert client.client.is_connected is False

        with caplog.at_level("ERROR", logger="pyrogram_client"):
            await client.disconnect()

        assert client.is_connected is False
        assert client.client.is_connected is False
        assert not caplog.records

class TestTelegramClientVerifyAccess:

    @pytest.mark.asyncio
    @pytest.mark.parametrize("error_type", [AuthKeyUnregistered, SessionRevoked, Unauthorized])
    async def test_verify_maps_real_session_errors_to_session_invalid(self, error_type):
        client = TelegramClient()
        client.is_connected = True
        client.client = AsyncMock()
        client.client.get_chat.side_effect = error_type("revoked")

        assert await client.verify_and_get_info(123) == (False, None, "SESSION_INVALID")

    @pytest.mark.asyncio
    async def test_verify_and_get_info_success(self):
        client = TelegramClient()
        client.is_connected = True  # верификация требует активного соединения
        mock_pyrogram = AsyncMock()
        mock_pyrogram.get_chat = AsyncMock(
            return_value=MagicMock(
                title="Test Chat",
                type="channel",
                members_count=100,
            )
        )
        client.client = mock_pyrogram

        accessible, info, error_reason = await client.verify_and_get_info(123)

        assert accessible is True
        assert info is not None
        assert info["title"] == "Test Chat"
        assert info["type"] == "channel"
        assert error_reason is None

    @pytest.mark.asyncio
    async def test_verify_and_get_info_private_chat_blocked(self):
        """Sentinel: приватный чат должен быть заблокирован в точке get_chat."""
        client = TelegramClient()
        client.is_connected = True
        mock_pyrogram = AsyncMock()
        mock_pyrogram.get_chat = AsyncMock(
            return_value=MagicMock(
                title="Some User",
                type="private",
                members_count=None,
            )
        )
        client.client = mock_pyrogram

        accessible, info, error_reason = await client.verify_and_get_info(123456789)

        assert accessible is False
        assert info is None
        assert error_reason == "PRIVATE_CHAT_FORBIDDEN"

    @pytest.mark.asyncio
    async def test_verify_and_get_info_chat_not_found(self):
        client = TelegramClient()
        mock_pyrogram = AsyncMock()
        mock_pyrogram.get_chat = AsyncMock(side_effect=BadRequest("Chat not found"))
        client.client = mock_pyrogram

        accessible, info, error_reason = await client.verify_and_get_info(999)

        assert accessible is False
        assert info is None
        assert error_reason is not None

    @pytest.mark.asyncio
    async def test_verify_and_get_info_no_access(self):
        client = TelegramClient()
        mock_pyrogram = AsyncMock()
        mock_pyrogram.get_chat = AsyncMock(
            side_effect=Exception("ChannelPrivate")
        )
        client.client = mock_pyrogram

        accessible, info, error_reason = await client.verify_and_get_info(456)

        assert accessible is False
        assert error_reason == "UNKNOWN"

    @pytest.mark.asyncio
    async def test_verify_and_get_info_channel_without_is_bot(self):
        client = TelegramClient()
        client.is_connected = True  # верификация требует активного соединения
        mock_pyrogram = AsyncMock()

        # Simulate real Pyrogram Chat object for a channel — no is_bot/is_self/is_contact
        class FakeChatChannel:
            id = 1001234567890
            title = "Some Channel"
            username = "somechannel"
            type = "channel"
            members_count = 5000
            description = "Test channel"
            # intentionally missing: is_bot, is_self, is_contact

        mock_pyrogram.get_chat = AsyncMock(return_value=FakeChatChannel())
        client.client = mock_pyrogram

        accessible, info, error_reason = await client.verify_and_get_info("somechannel")

        assert accessible is True
        assert info is not None
        assert info["title"] == "Some Channel"
        assert info["is_bot"] is False
        assert info["is_self"] is False
        assert info["is_contact"] is False
        assert error_reason is None

    @pytest.mark.asyncio
    async def test_verify_and_get_info_public_channel_by_numeric_id_via_raw_mtproto(self):
        client = TelegramClient()
        mock_pyrogram = AsyncMock()

        # Первый get_chat — PeerIdInvalid (нет в кэше)
        class FakePublicChannel:
            id = -1002087367320
            title = "Public Channel"
            username = "publicchannel"
            type = "channel"
            members_count = 1000
            description = ""

        get_chat_results = [
            PeerIdInvalid(),  # первый вызов — нет в кэше
            PeerIdInvalid(),  # после get_dialogs() — всё ещё не в кэше
            FakePublicChannel(),                            # после invoke()
        ]

        async def get_chat_side_effect(*args, **kwargs):
            result = get_chat_results.pop(0)
            if isinstance(result, Exception):
                raise result
            return result

        mock_pyrogram.get_chat = get_chat_side_effect
        dialog_kwargs = {}
        async def _empty_dialog_gen(*args, **kwargs):
            dialog_kwargs.update(kwargs)
            return
            yield  # noqa: make it an async generator
        mock_pyrogram.get_dialogs = _empty_dialog_gen
        mock_pyrogram.invoke = AsyncMock(return_value=MagicMock())
        client.client = mock_pyrogram
        client.is_connected = True

        accessible, info, error_reason = await client.verify_and_get_info(-1002087367320)

        assert accessible is True
        assert info is not None
        assert info["title"] == "Public Channel"
        assert error_reason is None
        assert dialog_kwargs["limit"] == 1_000
        mock_pyrogram.invoke.assert_called_once()

    @pytest.mark.asyncio
    async def test_verify_and_get_info_value_error_peer_id_triggers_fallback(self):
        client = TelegramClient()
        mock_pyrogram = AsyncMock()

        class FakePublicChannel:
            id = -1002477958568
            title = "Test Supergroup"
            username = "testgroup"
            type = "supergroup"
            members_count = 500
            description = ""

        get_chat_results = [
            ValueError("Peer id invalid: -1002477958568"),  # нет в кэше
            ValueError("Peer id invalid: -1002477958568"),  # после get_dialogs()
            FakePublicChannel(),                             # после invoke()
        ]

        async def get_chat_side_effect(*args, **kwargs):
            result = get_chat_results.pop(0)
            if isinstance(result, Exception):
                raise result
            return result

        mock_pyrogram.get_chat = get_chat_side_effect

        async def _empty_dialog_gen(*args, **kwargs):
            return
            yield  # noqa: make it an async generator

        mock_pyrogram.get_dialogs = _empty_dialog_gen
        mock_pyrogram.invoke = AsyncMock(return_value=MagicMock())
        client.client = mock_pyrogram
        client.is_connected = True

        accessible, info, error_reason = await client.verify_and_get_info(-1002477958568)

        assert accessible is True
        assert info is not None
        assert info["title"] == "Test Supergroup"
        assert error_reason is None
        mock_pyrogram.invoke.assert_called_once()

    @pytest.mark.asyncio
    async def test_resolve_numeric_chat_id_honors_full_floodwait(self):
        client = TelegramClient()
        cancel_checker = AsyncMock(return_value=False)

        with patch("pyrogram_client.cancellable_floodwait_sleep", new=AsyncMock()) as sleep_mock:
            await client._sleep_for_resolve_floodwait(
                "fallback 1 (get_dialogs)",
                -1001234567890,
                FloodWait(1234),
                cancel_checker,
            )

        sleep_mock.assert_awaited_once_with(
            1235,
            is_cancelled_fn=cancel_checker,
        )

    @pytest.mark.asyncio
    async def test_resolve_floodwait_below_cap_keeps_requested_wait(self):
        """FloodWait below RETRY_MAX_DELAY is not inflated; cancel check preserved."""
        from config import settings

        client = TelegramClient()
        cancel_checker = AsyncMock(return_value=False)
        fw_seconds = max(1, int(settings.RETRY_MAX_DELAY) // 2)

        with patch("pyrogram_client.cancellable_floodwait_sleep", new=AsyncMock()) as sleep_mock:
            await client._sleep_for_resolve_floodwait(
                "fallback 2 (GetChannels)",
                -1001234567890,
                FloodWait(fw_seconds),
                cancel_checker,
            )

        sleep_mock.assert_awaited_once_with(
            fw_seconds + 1,
            is_cancelled_fn=cancel_checker,
        )

    @pytest.mark.asyncio
    async def test_verify_and_get_info_value_error_non_peer_propagates(self):
        client = TelegramClient()
        mock_pyrogram = AsyncMock()
        mock_pyrogram.get_chat = AsyncMock(
            side_effect=ValueError("some other error")
        )
        client.client = mock_pyrogram
        client.is_connected = True

        accessible, info, error_reason = await client.verify_and_get_info(-1002477958568)

        assert accessible is False
        assert error_reason == "UNKNOWN"

class TestTelegramClientHistoryExport:

    def _make_msg(self, msg_id: int, text: str = ""):
        return Message(
            id=msg_id,
            text=text or f"Message {msg_id}",
            date=datetime(2025, 1, 1, 0, 0, msg_id % 60),
        )

    @pytest.mark.asyncio
    async def test_real_history_batch_converts_messages_in_order(self):
        client = TelegramClient()
        messages = [self._make_msg(3, "third"), self._make_msg(2, "second")]
        budget = [0]

        outcomes = await client._convert_history_batch_with_refetch(123, messages, budget, None)

        assert [(message.id, message.text, error) for message, error in outcomes] == [
            (3, "third", None), (2, "second", None),
        ]
        assert budget == [0]

    @pytest.mark.asyncio
    async def test_get_chat_history_success(self):
        client = TelegramClient()
        client.is_connected = True
        mock_pyrogram = AsyncMock()

        raw = [self._make_msg(2), self._make_msg(1)]

        async def mock_get_chat_history(*args, **kwargs):
            for msg in raw:
                yield msg

        mock_pyrogram.get_chat_history = mock_get_chat_history
        client.client = mock_pyrogram

        messages = []
        async for msg in client.get_chat_history(123, limit=0, offset_id=0):
            messages.append(msg)

        assert len(messages) == 2
        assert messages[0].id == 2
        assert messages[1].id == 1

    @pytest.mark.asyncio
    @patch("pyrogram_client.MessageConverter")
    async def test_get_chat_history_refetches_after_conversion_failure(self, mock_converter):
        client = TelegramClient()
        client.is_connected = True
        mock_pyrogram = AsyncMock()
        original = self._make_msg(7, "original")
        refreshed = self._make_msg(7, "reloaded")
        refreshed.chat = SimpleNamespace(id=123)

        async def history(**kwargs):
            yield original

        mock_pyrogram.get_chat_history = history
        mock_pyrogram.get_messages = AsyncMock(return_value=refreshed)
        client.client = mock_pyrogram
        recovered = ExportedMessage(id=7, date="2025-01-01", text="recovered")
        mock_converter.convert_message.side_effect = [ValueError("bad object"), recovered]

        messages = [msg async for msg in client.get_chat_history(123, require_complete=True)]

        assert messages == [recovered]
        mock_pyrogram.get_messages.assert_awaited_once_with(123, [7])
        assert mock_converter.convert_message.call_count == 2

    @pytest.mark.asyncio
    async def test_get_chat_history_batches_conversion_recovery_in_original_order(self):
        client = TelegramClient()
        client.is_connected = True
        mock_pyrogram = AsyncMock()
        originals = [
            SimpleNamespace(id=5, text="bad", date=datetime(2025, 1, 1), empty=False),
            SimpleNamespace(id=4, text="ok", date=datetime(2025, 1, 1), empty=False),
            SimpleNamespace(id=3, text="bad", date=datetime(2025, 1, 1), empty=False),
        ]
        refreshed = [
            SimpleNamespace(id=5, text="fixed-5", chat=SimpleNamespace(id=123)),
            SimpleNamespace(id=3, text="fixed-3", chat=SimpleNamespace(id=123)),
        ]

        async def history(**kwargs):
            for message in originals:
                yield message

        async def convert(message):
            if message.text == "bad":
                raise ValueError("incomplete object")
            return ExportedMessage(id=message.id, date="2025-01-01", text=message.text)

        mock_pyrogram.get_chat_history = history
        mock_pyrogram.get_messages = AsyncMock(return_value=refreshed)
        client.client = mock_pyrogram
        client._convert_message = convert

        result = [
            message async for message in client.get_chat_history(
                123, require_complete=True,
            )
        ]

        assert [message.id for message in result] == [5, 4, 3]
        assert [message.text for message in result] == ["fixed-5", "ok", "fixed-3"]
        mock_pyrogram.get_messages.assert_awaited_once_with(123, [5, 3])

    @pytest.mark.asyncio
    async def test_get_chat_history_refetches_at_most_100_failed_ids_per_rpc(self):
        client = TelegramClient()
        client.is_connected = True
        mock_pyrogram = AsyncMock()
        originals = [
            SimpleNamespace(id=message_id, text="bad", date=datetime(2025, 1, 1))
            for message_id in range(300, 199, -1)
        ]
        refreshed = {
            message.id: SimpleNamespace(
                id=message.id, text="fixed", chat=SimpleNamespace(id=123)
            )
            for message in originals
        }

        async def history(**kwargs):
            for message in originals:
                yield message

        async def get_messages(_chat_id, message_ids):
            return [refreshed[message_id] for message_id in message_ids]

        async def convert(message):
            if message.text == "bad":
                raise ValueError("bad object")
            return ExportedMessage(id=message.id, date="2025-01-01", text=message.text)

        mock_pyrogram.get_chat_history = history
        mock_pyrogram.get_messages = AsyncMock(side_effect=get_messages)
        client.client = mock_pyrogram
        client._convert_message = convert

        result = [
            message async for message in client.get_chat_history(
                123, require_complete=True,
            )
        ]

        assert [message.id for message in result] == list(range(300, 199, -1))
        calls = mock_pyrogram.get_messages.await_args_list
        assert [len(call.args[1]) for call in calls] == [100, 1]
        assert calls[0].args[1] == list(range(300, 200, -1))
        assert calls[1].args[1] == [200]

    @pytest.mark.asyncio
    async def test_history_refetch_rejects_mismatched_replacement_and_honors_budget(self):
        client = TelegramClient()
        original_error = ValueError("original conversion failure")

        async def convert(message):
            if getattr(message, "text", None) == "fixed":
                return "recovered"
            raise original_error

        client._convert_message = convert
        client.client = AsyncMock()
        client.client.get_messages.return_value = [
            SimpleNamespace(id=5, text="fixed", chat=SimpleNamespace(id=123)),
            SimpleNamespace(id=99, chat=SimpleNamespace(id=123))
        ]

        outcomes = await client._convert_history_batch_with_refetch(
            123,
            [SimpleNamespace(id=5, text="bad"), SimpleNamespace(id=4, text="bad")],
            [0],
            None,
        )

        assert outcomes == [("recovered", None), (None, original_error)]
        client.client.get_messages.assert_awaited_once_with(123, [5, 4])

        client.client.get_messages.reset_mock()
        outcomes = await client._convert_history_batch_with_refetch(
            123,
            [SimpleNamespace(id=5, text="bad")],
            [TelegramClient._MAX_HISTORY_REFETCH_BATCHES],
            None,
        )
        assert outcomes == [(None, original_error)]
        client.client.get_messages.assert_not_awaited()

    @pytest.mark.asyncio
    async def test_get_chat_history_uses_upper_date_as_server_offset(self):
        client = TelegramClient()
        client.is_connected = True
        mock_pyrogram = AsyncMock()
        captured = {}

        async def history(**kwargs):
            captured.update(kwargs)
            yield self._make_msg(1)

        mock_pyrogram.get_chat_history = history
        client.client = mock_pyrogram
        upper = datetime(2025, 1, 31, 23, 59, 59, tzinfo=timezone.utc)

        [message async for message in client.get_chat_history(123, to_date=upper)]

        assert captured["offset_date"] == datetime(2025, 2, 1, 0, 0, 0, tzinfo=timezone.utc)

    @pytest.mark.asyncio
    async def test_get_chat_history_with_limit(self):
        client = TelegramClient()
        client.is_connected = True
        mock_pyrogram = AsyncMock()

        async def mock_get_chat_history(*args, **kwargs):
            assert kwargs.get("limit") == 100
            for i in range(100, 0, -1):
                yield self._make_msg(i)

        mock_pyrogram.get_chat_history = mock_get_chat_history
        client.client = mock_pyrogram

        count = 0
        async for msg in client.get_chat_history(123, limit=100):
            count += 1

        assert count == 100

    @pytest.mark.asyncio
    async def test_get_chat_history_error(self):
        client = TelegramClient()
        client.is_connected = True
        mock_pyrogram = AsyncMock()

        async def mock_get_chat_history_error(*args, **kwargs):
            yield self._make_msg(1)
            raise Exception("Export error")

        mock_pyrogram.get_chat_history = mock_get_chat_history_error
        client.client = mock_pyrogram

        messages = []
        with pytest.raises(Exception, match="Export error"):
            async for msg in client.get_chat_history(123):
                messages.append(msg)

        # Should have exported one message before error
        assert len(messages) == 1

class TestTelegramClientIncrementalExport:

    @pytest.mark.asyncio
    async def test_get_chat_history_stops_at_min_id(self):
        client = TelegramClient()
        client.is_connected = True
        mock_pyrogram = AsyncMock()

        # Pyrogram yields newest→oldest: ids 10, 7, 5, 3
        raw_messages = [MagicMock(id=mid) for mid in (10, 7, 5, 3)]

        async def mock_get_chat_history(*args, **kwargs):
            for msg in raw_messages:
                yield msg

        mock_pyrogram.get_chat_history = mock_get_chat_history
        client.client = mock_pyrogram

        # MessageConverter ожидает реальный Pyrogram message; мокаем его так,
        # чтобы получать ExportedMessage с id из MagicMock'а. Без мока конвертер
        # ловит AttributeError на MagicMock'е, попадает в except в реализации
        # get_chat_history (line ~265) и молча скипает каждое сообщение.
        def fake_convert(m):
            return ExportedMessage(id=m.id, date="2025-01-01T00:00:00", text="x")

        with patch(
            "pyrogram_client.MessageConverter.convert_message",
            side_effect=fake_convert,
        ):
            # With min_id=5: should yield ids 10 and 7, stop at 5
            collected_ids = []
            async for msg in client.get_chat_history(123, min_id=5):
                collected_ids.append(msg.id)

        assert collected_ids == [10, 7]

    @pytest.mark.asyncio
    async def test_get_chat_history_min_id_zero_returns_all(self):
        client = TelegramClient()
        client.is_connected = True
        mock_pyrogram = AsyncMock()

        raw_messages = [MagicMock(id=mid) for mid in (3, 1)]

        async def mock_get_chat_history(*args, **kwargs):
            for msg in raw_messages:
                yield msg

        mock_pyrogram.get_chat_history = mock_get_chat_history
        client.client = mock_pyrogram

        def fake_convert(m):
            return ExportedMessage(id=m.id, date="2025-01-01T00:00:00", text="x")

        with patch(
            "pyrogram_client.MessageConverter.convert_message",
            side_effect=fake_convert,
        ):
            collected_ids = []
            async for msg in client.get_chat_history(123):  # min_id defaults to 0
                collected_ids.append(msg.id)

        assert collected_ids == [3, 1]

class TestTelegramClientDateFiltering:

    @pytest.mark.asyncio
    async def test_from_date_stops_iteration_early(self):

        client = TelegramClient()
        client.is_connected = True

        # Create async generator directly (avoid function reference issues)
        async def mock_generator(chat_id=None, limit=None, offset_id=None, **kwargs):
            yield MagicMock(id=3, date=datetime(2025, 1, 3), entities=None, media=None,
                          from_user=None, forward_from=None, forward_sender_name=None,
                          forward_date=None, edit_date=None, reply_to_message_id=None,
                          caption=None, caption_entities=None, text="m3")
            yield MagicMock(id=2, date=datetime(2025, 1, 2), entities=None, media=None,
                          from_user=None, forward_from=None, forward_sender_name=None,
                          forward_date=None, edit_date=None, reply_to_message_id=None,
                          caption=None, caption_entities=None, text="m2")
            yield MagicMock(id=1, date=datetime(2025, 1, 1), entities=None, media=None,
                          from_user=None, forward_from=None, forward_sender_name=None,
                          forward_date=None, edit_date=None, reply_to_message_id=None,
                          caption=None, caption_entities=None, text="m1")

        client.client = AsyncMock()
        client.client.get_chat_history = mock_generator

        collected = []
        async for msg in client.get_chat_history(123, from_date=datetime(2025, 1, 2)):
            collected.append(msg.id)

        assert collected == [3, 2]

    @pytest.mark.asyncio
    async def test_to_date_skips_newer_messages(self):
        client = TelegramClient()
        client.is_connected = True

        async def mock_generator(chat_id=None, limit=None, offset_id=None, **kwargs):
            yield MagicMock(id=3, date=datetime(2025, 1, 3), entities=None, media=None,
                          from_user=None, forward_from=None, forward_sender_name=None,
                          forward_date=None, edit_date=None, reply_to_message_id=None,
                          caption=None, caption_entities=None, text="m3")
            yield MagicMock(id=2, date=datetime(2025, 1, 2), entities=None, media=None,
                          from_user=None, forward_from=None, forward_sender_name=None,
                          forward_date=None, edit_date=None, reply_to_message_id=None,
                          caption=None, caption_entities=None, text="m2")
            yield MagicMock(id=1, date=datetime(2025, 1, 1), entities=None, media=None,
                          from_user=None, forward_from=None, forward_sender_name=None,
                          forward_date=None, edit_date=None, reply_to_message_id=None,
                          caption=None, caption_entities=None, text="m1")

        client.client = AsyncMock()
        client.client.get_chat_history = mock_generator

        collected = []
        async for msg in client.get_chat_history(123, to_date=datetime(2025, 1, 2)):
            collected.append(msg.id)

        assert collected == [2, 1]

    @pytest.mark.asyncio
    async def test_mixed_naive_aware_datetimes_are_handled(self):
        client = TelegramClient()
        client.is_connected = True

        async def mock_generator(chat_id=None, limit=None, **kwargs):
            # aware datetime
            yield MagicMock(id=3, date=datetime(2025, 1, 3, tzinfo=timezone.utc), entities=None, media=None,
                          from_user=None, forward_from=None, forward_sender_name=None,
                          forward_date=None, edit_date=None, reply_to_message_id=None,
                          caption=None, caption_entities=None, text="m3")
            # naive datetime
            yield MagicMock(id=2, date=datetime(2025, 1, 2), entities=None, media=None,
                          from_user=None, forward_from=None, forward_sender_name=None,
                          forward_date=None, edit_date=None, reply_to_message_id=None,
                          caption=None, caption_entities=None, text="m2")
            # aware datetime (older than from_date)
            yield MagicMock(id=1, date=datetime(2025, 1, 1, tzinfo=timezone.utc), entities=None, media=None,
                          from_user=None, forward_from=None, forward_sender_name=None,
                          forward_date=None, edit_date=None, reply_to_message_id=None,
                          caption=None, caption_entities=None, text="m1")

        client.client = AsyncMock()
        client.client.get_chat_history = mock_generator

        collected = []
        async for msg in client.get_chat_history(123, from_date=datetime(2025, 1, 2)):
            collected.append(msg.id)

        assert collected == [3, 2]

class TestTelegramClientFloodWait:

    @pytest.mark.asyncio
    async def test_invoke_publishes_global_floodwait_and_disables_auto_sleep(self):
        client = TelegramClient.__new__(TelegramClient)
        client.client = AsyncMock()
        client.redis_client = AsyncMock()
        client._invoke_wrapped = False
        TelegramClient._global_flood_until = 0
        client.client.invoke.side_effect = FloodWait(value=17)
        original_invoke = client.client.invoke
        client._install_global_floodwait_guard()

        with pytest.raises(FloodWait):
            await client.client.invoke("query", sleep_threshold=60)

        assert original_invoke.await_args.kwargs["sleep_threshold"] == 0
        client.redis_client.eval.assert_awaited_once()
        args = client.redis_client.eval.await_args.args
        assert args[1] == 1
        assert args[2] == "tg:flood_until"
        assert int(args[3]) > int(datetime.now(timezone.utc).timestamp() * 1000)
        TelegramClient._global_flood_until = 0

    @pytest.mark.asyncio
    async def test_premium_flood_respects_the_server_seconds(self, monkeypatch):
        import pyrogram_client

        class PremiumWaitFixture(Exception):
            seconds = 123

        premium_wait = pyrogram_client.FloodPremiumWait
        if premium_wait is FloodWait:
            premium_wait = PremiumWaitFixture
            monkeypatch.setattr(pyrogram_client, "_FLOOD_WAIT_ERRORS", (FloodWait, premium_wait))
            error = premium_wait()
        else:
            error = premium_wait(123)
        client = TelegramClient.__new__(TelegramClient)
        client.client = AsyncMock()
        client._invoke_wrapped = False
        client._wait_for_global_floodwait = AsyncMock()
        client._record_global_floodwait = AsyncMock()
        client.client.invoke.side_effect = error
        client._install_global_floodwait_guard()

        with pytest.raises(premium_wait):
            await client.client.invoke("query")

        client._record_global_floodwait.assert_awaited_once_with(123)

    @pytest.mark.asyncio
    async def test_global_floodwait_deadline_delays_next_rpc(self):
        client = TelegramClient.__new__(TelegramClient)
        client.redis_client = None
        TelegramClient._global_flood_until = 101

        with (
            patch("pyrogram_client.time.monotonic", side_effect=[100, 102]),
            patch("pyrogram_client.cancellable_floodwait_sleep", new=AsyncMock()) as sleep_mock,
        ):
            await client._wait_for_global_floodwait()

        sleep_mock.assert_awaited_once_with(1)
        TelegramClient._global_flood_until = 0

    def _make_msg(self, msg_id: int):
        return MagicMock(
            id=msg_id,
            text=f"Message {msg_id}",
            date=datetime(2025, 1, 1, 0, 0, msg_id % 60),
            from_user=None,
            entities=None,
            media=None,
            forward_from=None,
            forward_sender_name=None,
            forward_date=None,
            edit_date=None,
            reply_to_message_id=None,
        )

    @pytest.mark.asyncio
    async def test_flood_after_oldest_message_does_not_restart_history(self):
        from pyrogram.errors import FloodWait

        client = TelegramClient()
        client.is_connected = True
        calls = 0

        async def history(*args, **kwargs):
            nonlocal calls
            calls += 1
            if calls == 1:
                for i in range(100, 0, -1):
                    yield self._make_msg(i)
                raise FloodWait(value=1)
            yield self._make_msg(105)

        client.client = MagicMock(get_chat_history=history)
        with patch("pyrogram_client.asyncio.sleep", new_callable=AsyncMock):
            ids = [msg.id async for msg in client.get_chat_history(123)]
        assert ids == list(range(100, 0, -1))
        assert calls == 1

    @pytest.mark.asyncio
    async def test_flood_wait_retries_and_resumes(self):
        from pyrogram.errors import FloodWait

        client = TelegramClient()
        client.is_connected = True
        mock_pyrogram = AsyncMock()

        call_count = 0

        async def mock_get_chat_history(*args, **kwargs):
            nonlocal call_count
            call_count += 1
            if call_count == 1:
                yield self._make_msg(2)
                raise FloodWait(value=1)
            else:
                # Second call: Pyrogram returns from beginning again
                yield self._make_msg(2)  # duplicate — should be skipped
                yield self._make_msg(1)

        mock_pyrogram.get_chat_history = mock_get_chat_history
        client.client = mock_pyrogram

        with patch("pyrogram_client.asyncio.sleep", new_callable=AsyncMock):
            messages = []
            async for msg in client.get_chat_history(123):
                messages.append(msg.id)

        assert messages == [2, 1], "Should yield msg 2 once (deduplicated) and msg 1"
        assert call_count == 2, "Should retry exactly once after FloodWait"

    @pytest.mark.asyncio
    async def test_history_waits_full_telegram_floodwait(self):
        client = TelegramClient()
        client.is_connected = True
        mock_pyrogram = AsyncMock()
        calls = 0

        async def history(*args, **kwargs):
            nonlocal calls
            calls += 1
            if calls == 1:
                raise FloodWait(value=1234)
                yield  # make this an async generator

        # A generator without further messages completes after the retry.
        mock_pyrogram.get_chat_history = history
        client.client = mock_pyrogram
        with patch("pyrogram_client.cancellable_floodwait_sleep", new=AsyncMock()) as sleep_mock:
            assert [msg async for msg in client.get_chat_history(123)] == []

        sleep_mock.assert_awaited_once_with(
            1234, on_floodwait=None, is_cancelled_fn=None
        )

    @pytest.mark.asyncio
    async def test_flood_wait_max_retries_exceeded_raises(self):
        from pyrogram.errors import FloodWait

        client = TelegramClient()
        client.is_connected = True
        mock_pyrogram = AsyncMock()

        async def mock_get_chat_history(*args, **kwargs):
            raise FloodWait(value=1)
            yield  # make it an async generator

        mock_pyrogram.get_chat_history = mock_get_chat_history
        client.client = mock_pyrogram

        with patch("pyrogram_client.asyncio.sleep", new_callable=AsyncMock):
            with pytest.raises(FloodWait):
                async for _ in client.get_chat_history(123):
                    pass

    @pytest.mark.asyncio
    async def test_on_floodwait_callback_called_with_wait_time_countdown(self):
        from pyrogram.errors import FloodWait

        client = TelegramClient()
        client.is_connected = True
        mock_pyrogram = AsyncMock()

        call_count = 0

        async def mock_get_chat_history(*args, **kwargs):
            nonlocal call_count
            call_count += 1
            if call_count == 1:
                yield self._make_msg(1)
                raise FloodWait(value=30)
            else:
                yield self._make_msg(1)  # duplicate

        mock_pyrogram.get_chat_history = mock_get_chat_history
        client.client = mock_pyrogram

        floodwait_calls = []

        async def on_floodwait(wait_seconds):
            floodwait_calls.append(wait_seconds)

        with patch("pyrogram_client.asyncio.sleep", new_callable=AsyncMock):
            messages = []
            async for msg in client.get_chat_history(123, on_floodwait=on_floodwait):
                messages.append(msg.id)

        # cancellable_floodwait_sleep зовёт callback периодически (countdown).
        # Было "ровно 1 раз", стало — хотя бы один раз, начальное значение >= wait_time,
        # а последующие значения монотонно убывают.
        assert len(floodwait_calls) >= 1, "on_floodwait должен быть вызван хотя бы раз"
        assert floodwait_calls[0] >= 30, "wait_time должен быть >= значению FloodWait"
        for earlier, later in zip(floodwait_calls, floodwait_calls[1:]):
            assert later <= earlier

    @pytest.mark.asyncio
    async def test_no_on_floodwait_none_does_not_crash(self):
        from pyrogram.errors import FloodWait

        client = TelegramClient()
        client.is_connected = True
        mock_pyrogram = AsyncMock()

        call_count = 0

        async def mock_get_chat_history(*args, **kwargs):
            nonlocal call_count
            call_count += 1
            if call_count == 1:
                raise FloodWait(value=1)
                yield  # make it async generator
            else:
                yield self._make_msg(1)

        mock_pyrogram.get_chat_history = mock_get_chat_history
        client.client = mock_pyrogram

        with patch("pyrogram_client.asyncio.sleep", new_callable=AsyncMock):
            messages = []
            async for msg in client.get_chat_history(123, on_floodwait=None):
                messages.append(msg.id)

        assert messages == [1]

    @pytest.mark.asyncio
    async def test_on_floodwait_callback_called_with_wait_time(self):
        """on_floodwait callback вызывается с временем ожидания при FloodWait."""
        from pyrogram.errors import FloodWait

        client = TelegramClient()
        client.is_connected = True
        mock_pyrogram = AsyncMock()

        call_count = 0

        async def mock_get_chat_history(*args, **kwargs):
            nonlocal call_count
            call_count += 1
            if call_count == 1:
                yield self._make_msg(1)
                raise FloodWait(value=30)
            else:
                yield self._make_msg(1)  # duplicate

        mock_pyrogram.get_chat_history = mock_get_chat_history
        client.client = mock_pyrogram

        floodwait_calls = []

        async def on_floodwait(wait_seconds):
            floodwait_calls.append(wait_seconds)

        with patch("pyrogram_client.asyncio.sleep", new_callable=AsyncMock):
            messages = []
            async for msg in client.get_chat_history(123, on_floodwait=on_floodwait):
                messages.append(msg.id)

        # cancellable_floodwait_sleep зовёт callback периодически (countdown).
        # Было "ровно 1 раз", стало — хотя бы один раз, начальное значение >= wait_time,
        # а последующие значения монотонно убывают.
        assert len(floodwait_calls) >= 1, "on_floodwait должен быть вызван хотя бы раз"
        assert floodwait_calls[0] >= 30, "wait_time должен быть >= значению FloodWait"
        for earlier, later in zip(floodwait_calls, floodwait_calls[1:]):
            assert later <= earlier

    @pytest.mark.asyncio
    async def test_no_on_floodwait_does_not_crash(self):
        """Если on_floodwait=None — FloodWait обрабатывается без ошибок."""
        from pyrogram.errors import FloodWait

        client = TelegramClient()
        client.is_connected = True
        mock_pyrogram = AsyncMock()

        call_count = 0

        async def mock_get_chat_history(*args, **kwargs):
            nonlocal call_count
            call_count += 1
            if call_count == 1:
                raise FloodWait(value=1)
                yield  # make it async generator
            else:
                yield self._make_msg(1)

        mock_pyrogram.get_chat_history = mock_get_chat_history
        client.client = mock_pyrogram

        with patch("pyrogram_client.asyncio.sleep", new_callable=AsyncMock):
            messages = []
            async for msg in client.get_chat_history(123, on_floodwait=None):
                messages.append(msg.id)

        assert messages == [1]


class TestTelegramClientMessageCount:

    @pytest.mark.asyncio
    async def test_get_chat_messages_count_success(self):
        client = TelegramClient()
        client.is_connected = True
        mock_pyrogram = AsyncMock()
        mock_pyrogram.get_chat_history_count = AsyncMock(return_value=5000)
        client.client = mock_pyrogram

        result = await client.get_chat_messages_count(123)

        assert result == 5000

    @pytest.mark.asyncio
    async def test_get_chat_messages_count_zero_returns_none(self):
        client = TelegramClient()
        mock_pyrogram = AsyncMock()
        mock_pyrogram.get_chat_history_count = AsyncMock(return_value=0)
        client.client = mock_pyrogram

        result = await client.get_chat_messages_count(123)

        assert result is None

    @pytest.mark.asyncio
    async def test_get_chat_messages_count_error_returns_none(self):
        client = TelegramClient()
        mock_pyrogram = AsyncMock()
        mock_pyrogram.get_chat_history_count = AsyncMock(side_effect=Exception("API error"))
        client.client = mock_pyrogram

        result = await client.get_chat_messages_count(123)

        assert result is None

    @pytest.mark.asyncio
    async def test_get_date_range_count_success(self):
        client = TelegramClient()
        client.is_connected = True
        mock_pyrogram = AsyncMock()
        mock_pyrogram.resolve_peer = AsyncMock(return_value=MagicMock())

        # First call (offset_date = to_date+1): 1500 total messages before end date
        result_to = MagicMock()
        result_to.count = 1500
        # Second call (offset_date = from_date): 1456 total messages before start date
        result_from = MagicMock()
        result_from.count = 1456
        mock_pyrogram.invoke = AsyncMock(side_effect=[result_to, result_from])
        client.client = mock_pyrogram

        result = await client.get_date_range_count(
            123, datetime(2025, 1, 1), datetime(2025, 1, 31)
        )

        # 1500 - 1456 = 44 messages in the date range
        assert result == 44
        assert mock_pyrogram.invoke.call_count == 2

    @pytest.mark.asyncio
    async def test_get_date_range_count_no_count_attr_returns_none(self):
        client = TelegramClient()
        client.is_connected = True
        mock_pyrogram = AsyncMock()
        mock_pyrogram.resolve_peer = AsyncMock(return_value=MagicMock())

        result_no_count = MagicMock(spec=[])  # no count attr
        mock_pyrogram.invoke = AsyncMock(return_value=result_no_count)
        client.client = mock_pyrogram

        result = await client.get_date_range_count(
            123, datetime(2025, 1, 1), datetime(2025, 1, 31)
        )

        assert result is None

    @pytest.mark.asyncio
    async def test_get_date_range_count_error_returns_none(self):
        client = TelegramClient()
        client.is_connected = True
        mock_pyrogram = AsyncMock()
        mock_pyrogram.resolve_peer = AsyncMock(side_effect=Exception("API error"))
        client.client = mock_pyrogram

        result = await client.get_date_range_count(
            123, datetime(2025, 1, 1), datetime(2025, 1, 31)
        )

        assert result is None

    @pytest.mark.asyncio
    async def test_get_messages_count_without_dates_uses_fast_path(self):
        client = TelegramClient()
        mock_pyrogram = AsyncMock()
        mock_pyrogram.get_chat_history_count = AsyncMock(return_value=10000)
        client.client = mock_pyrogram

        result = await client.get_messages_count(123)

        assert result == 10000
        mock_pyrogram.get_chat_history_count.assert_called_once()

    @pytest.mark.asyncio
    async def test_get_messages_count_with_dates_uses_raw_api(self):
        client = TelegramClient()
        client.is_connected = True
        mock_pyrogram = AsyncMock()
        mock_pyrogram.resolve_peer = AsyncMock(return_value=MagicMock())

        result_to = MagicMock()
        result_to.count = 500
        result_from = MagicMock()
        result_from.count = 0
        mock_pyrogram.invoke = AsyncMock(side_effect=[result_to, result_from])
        client.client = mock_pyrogram

        result = await client.get_messages_count(
            123, datetime(2025, 1, 1), datetime(2025, 1, 31)
        )

        assert result == 500
        # Two GetHistory calls: один для верхней границы, один для нижней
        assert mock_pyrogram.invoke.call_count == 2
        mock_pyrogram.get_chat_history_count.assert_not_called()

    @pytest.mark.asyncio
    async def test_get_topic_messages_count_success(self):
        client = TelegramClient()
        mock_pyrogram = AsyncMock()
        mock_pyrogram.resolve_peer = AsyncMock(return_value=MagicMock())

        result = MagicMock()
        result.count = 350
        mock_pyrogram.invoke = AsyncMock(return_value=result)
        client.client = mock_pyrogram

        count = await client.get_topic_messages_count(123, topic_id=42)

        assert count == 350
        mock_pyrogram.invoke.assert_called_once()

    @pytest.mark.asyncio
    async def test_get_topic_messages_count_with_dates(self):
        client = TelegramClient()
        mock_pyrogram = AsyncMock()
        mock_pyrogram.resolve_peer = AsyncMock(return_value=MagicMock())

        result = MagicMock()
        result.count = 30
        mock_pyrogram.invoke = AsyncMock(return_value=result)
        client.client = mock_pyrogram

        count = await client.get_topic_messages_count(
            123, topic_id=42,
            from_date=datetime(2025, 1, 1, tzinfo=timezone.utc),
            to_date=datetime(2025, 1, 31, tzinfo=timezone.utc),
        )

        assert count == 30
        # Date bounds and topic are passed to Telegram's server-side search.
        call_args = mock_pyrogram.invoke.call_args[0][0]
        assert call_args.top_msg_id == 42
        assert call_args.min_date == int(datetime(2025, 1, 1, tzinfo=timezone.utc).timestamp())
        assert call_args.max_date == int(datetime(2025, 1, 31, tzinfo=timezone.utc).timestamp())

    @pytest.mark.asyncio
    async def test_get_topic_messages_count_no_count_attr(self):
        client = TelegramClient()
        mock_pyrogram = AsyncMock()
        mock_pyrogram.resolve_peer = AsyncMock(return_value=MagicMock())

        result = MagicMock(spec=[])
        result.messages = [MagicMock(), MagicMock()]
        mock_pyrogram.invoke = AsyncMock(return_value=result)
        client.client = mock_pyrogram

        count = await client.get_topic_messages_count(123, topic_id=42)

        assert count == 2

    @pytest.mark.asyncio
    async def test_get_topic_messages_count_error_returns_none(self):
        client = TelegramClient()
        mock_pyrogram = AsyncMock()
        mock_pyrogram.resolve_peer = AsyncMock(side_effect=Exception("API error"))
        client.client = mock_pyrogram

        result = await client.get_topic_messages_count(123, topic_id=42)

        assert result is None

    @pytest.mark.asyncio
    async def test_get_messages_count_with_topic_id_delegates_to_topic(self):
        client = TelegramClient()
        mock_pyrogram = AsyncMock()
        mock_pyrogram.resolve_peer = AsyncMock(return_value=MagicMock())

        result = MagicMock()
        result.count = 200
        mock_pyrogram.invoke = AsyncMock(return_value=result)
        client.client = mock_pyrogram

        count = await client.get_messages_count(123, topic_id=42)

        assert count == 200
        # Должен использовать messages.GetReplies (invoke), а не get_chat_history_count
        mock_pyrogram.invoke.assert_called_once()
        mock_pyrogram.get_chat_history_count.assert_not_called()

    @pytest.mark.asyncio
    async def test_get_messages_count_with_topic_and_dates(self):
        client = TelegramClient()
        mock_pyrogram = AsyncMock()
        mock_pyrogram.resolve_peer = AsyncMock(return_value=MagicMock())

        result = MagicMock()
        result.count = 50
        mock_pyrogram.invoke = AsyncMock(return_value=result)
        client.client = mock_pyrogram

        count = await client.get_messages_count(
            123, datetime(2025, 1, 1), datetime(2025, 1, 31), topic_id=42
        )

        assert count == 50
        # Один вызов GetReplies (не два GetHistory как для date_range_count)
        assert mock_pyrogram.invoke.call_count == 1

    @pytest.mark.asyncio
    async def test_get_topic_name_success(self):
        client = TelegramClient()
        mock_pyrogram = AsyncMock()
        mock_pyrogram.resolve_peer = AsyncMock(return_value=MagicMock())

        topic = MagicMock()
        topic.title = "Обход блокировок"
        result = MagicMock()
        result.topics = [topic]
        mock_pyrogram.invoke = AsyncMock(return_value=result)
        client.client = mock_pyrogram

        name = await client.get_topic_name(123, topic_id=42)

        assert name == "Обход блокировок"

    @pytest.mark.asyncio
    async def test_get_topic_name_not_found(self):
        client = TelegramClient()
        mock_pyrogram = AsyncMock()
        mock_pyrogram.resolve_peer = AsyncMock(return_value=MagicMock())

        result = MagicMock()
        result.topics = []
        mock_pyrogram.invoke = AsyncMock(return_value=result)
        client.client = mock_pyrogram

        name = await client.get_topic_name(123, topic_id=99999)

        assert name is None

    @pytest.mark.asyncio
    async def test_get_topic_name_error_returns_none(self):
        client = TelegramClient()
        mock_pyrogram = AsyncMock()
        mock_pyrogram.resolve_peer = AsyncMock(side_effect=Exception("API error"))
        client.client = mock_pyrogram

        name = await client.get_topic_name(123, topic_id=42)

        assert name is None


class TestTelegramClientContextManager:

    @pytest.mark.asyncio
    async def test_async_context_manager(self):
        client = TelegramClient()
        mock_pyrogram = AsyncMock()
        mock_pyrogram.start = AsyncMock()
        mock_pyrogram.stop = AsyncMock()
        mock_pyrogram.get_me = AsyncMock(
            return_value=MagicMock(first_name="Test", username="test")
        )
        client.client = mock_pyrogram

        async with client as connected_client:
            assert connected_client is client
            assert client.is_connected is True

        assert client.is_connected is False
        mock_pyrogram.stop.assert_called_once()

@pytest.mark.asyncio
class TestResolveNumericChatIdWithCanonicalMapping:

    async def test_fallback_1_saves_canonical_mapping_with_username(self):
        client = TelegramClient()
        mock_pyrogram = AsyncMock()
        mock_redis = AsyncMock()

        # Mock get_dialogs (fallback 1) — должен быть async generator function,
        # потому что реализация делает `async for _ in self.client.get_dialogs():`.
        # AsyncMock возвращает coroutine, что НЕ работает с async for и даёт
        # RuntimeWarning (coroutine never awaited).
        async def fake_get_dialogs(*args, **kwargs):
            return
            yield  # makes this an async generator function

        mock_pyrogram.get_dialogs = fake_get_dialogs

        # Mock get_chat — returns a chat with username
        mock_chat = MagicMock()
        mock_chat.id = -1001234567890
        mock_chat.username = "testchannel"
        mock_chat.type = "supergroup"
        mock_pyrogram.get_chat = AsyncMock(return_value=mock_chat)

        client.client = mock_pyrogram
        client.redis_client = mock_redis

        # Call _resolve_numeric_chat_id
        is_accessible, chat_info, error = await client._resolve_numeric_chat_id(-1001234567890)

        # Verify resolve succeeded
        assert is_accessible is True
        assert error is None
        assert chat_info is not None

        # Verify canonical mapping was saved
        mock_redis.set.assert_called_once()
        call_args = mock_redis.set.call_args
        assert call_args[0][0] == "canonical:-1001234567890"
        assert call_args[0][1] == "testchannel"
        assert call_args[1]["ex"] == 86400 * 30

    async def test_fallback_2_saves_canonical_mapping_with_username(self):
        from unittest.mock import AsyncMock

        client = TelegramClient()
        mock_pyrogram = AsyncMock()
        mock_redis = AsyncMock()

        # Mock get_dialogs to fail (fallback 1 fails). Реализация делает
        # `async for _ in self.client.get_dialogs():` — нужно async generator
        # function, который бросает при первой итерации, а не AsyncMock
        # (последний вернул бы coroutine, не итерируемую через async for).
        async def failing_get_dialogs(*args, **kwargs):
            raise Exception("Not in dialogs")
            yield  # makes this an async generator function

        mock_pyrogram.get_dialogs = failing_get_dialogs

        # Mock invoke for raw MTProto (fallback 2)
        mock_pyrogram.invoke = AsyncMock()

        # Mock get_chat — returns a chat with username
        mock_chat = MagicMock()
        mock_chat.id = -1001234567899
        mock_chat.username = "publicchannel"
        mock_chat.type = "channel"
        mock_pyrogram.get_chat = AsyncMock(return_value=mock_chat)

        client.client = mock_pyrogram
        client.redis_client = mock_redis

        # Call _resolve_numeric_chat_id with a channel ID (< -1000000000000)
        is_accessible, chat_info, error = await client._resolve_numeric_chat_id(-1001234567899)

        # Verify resolve succeeded
        assert is_accessible is True
        assert error is None

        # Verify canonical mapping was saved
        mock_redis.set.assert_called_once()
        call_args = mock_redis.set.call_args
        assert call_args[0][0] == "canonical:-1001234567899"
        assert call_args[0][1] == "publicchannel"

    async def test_fallback_1_no_redis_client_does_not_crash(self):
        client = TelegramClient()
        mock_pyrogram = AsyncMock()

        # Mock get_dialogs (fallback 1) — должен быть async generator function,
        # потому что реализация делает `async for _ in self.client.get_dialogs():`.
        # AsyncMock возвращает coroutine, что НЕ работает с async for и даёт
        # RuntimeWarning (coroutine never awaited).
        async def fake_get_dialogs(*args, **kwargs):
            return
            yield  # makes this an async generator function

        mock_pyrogram.get_dialogs = fake_get_dialogs

        # Mock get_chat
        mock_chat = MagicMock()
        mock_chat.id = -1001234567890
        mock_chat.username = "testchannel"
        mock_chat.type = "supergroup"
        mock_pyrogram.get_chat = AsyncMock(return_value=mock_chat)

        client.client = mock_pyrogram
        client.redis_client = None  # No Redis

        # Should not crash
        is_accessible, chat_info, error = await client._resolve_numeric_chat_id(-1001234567890)

        assert is_accessible is True
        assert error is None


class TestTelegramClientTopicExport:
    """Тесты экспорта из forum topics через raw MTProto."""

    def _make_msg(self, msg_id: int, text: str = ""):
        return MagicMock(
            id=msg_id,
            text=text or f"Message {msg_id}",
            date=datetime(2025, 1, 1, 0, 0, msg_id % 60),
            from_user=None,
            entities=None,
            media=None,
            forward_from=None,
            forward_sender_name=None,
            forward_date=None,
            edit_date=None,
            reply_to_message_id=None,
        )

    @pytest.mark.asyncio
    async def test_get_chat_history_with_topic_id_delegates_to_topic_method(self):
        """topic_id задан — вызывается _get_topic_history вместо обычного get_chat_history"""
        client = TelegramClient()
        client.is_connected = True
        mock_pyrogram = AsyncMock()
        client.client = mock_pyrogram

        # Mock _get_topic_history
        async def mock_topic_history(**kwargs):
            yield MagicMock(id=100, text="Topic msg", date=datetime(2025, 1, 1))
            return
        client._get_topic_history = mock_topic_history

        messages = []
        async for msg in client.get_chat_history(123, topic_id=42):
            messages.append(msg)

        assert len(messages) == 1
        # Обычный get_chat_history Pyrogram НЕ должен вызываться
        mock_pyrogram.get_chat_history.assert_not_called()

    @pytest.mark.asyncio
    async def test_get_chat_history_without_topic_uses_standard_path(self):
        """topic_id=None — стандартный путь через Pyrogram get_chat_history"""
        client = TelegramClient()
        client.is_connected = True
        mock_pyrogram = AsyncMock()

        raw = [self._make_msg(2), self._make_msg(1)]

        async def mock_get_chat_history(*args, **kwargs):
            for msg in raw:
                yield msg

        mock_pyrogram.get_chat_history = mock_get_chat_history
        client.client = mock_pyrogram

        messages = []
        async for msg in client.get_chat_history(123, topic_id=None):
            messages.append(msg)

        assert len(messages) == 2

    @pytest.mark.asyncio
    async def test_get_chat_history_topic_id_none_by_default(self):
        """Без передачи topic_id — стандартный путь (backward compat)"""
        client = TelegramClient()
        client.is_connected = True
        mock_pyrogram = AsyncMock()

        async def mock_get_chat_history(*args, **kwargs):
            yield self._make_msg(1)

        mock_pyrogram.get_chat_history = mock_get_chat_history
        client.client = mock_pyrogram

        messages = []
        async for msg in client.get_chat_history(123):
            messages.append(msg)

        assert len(messages) == 1


class TestGetTopicHistoryDirect:
    """Тесты _get_topic_history напрямую: пагинация, лимит, дедупликация, FloodWait."""

    def _make_raw_msg(self, msg_id: int):
        msg = MagicMock()
        msg.id = msg_id
        return msg

    def _make_search_result(self, msg_ids: list[int]):
        result = MagicMock()
        result.messages = [self._make_raw_msg(mid) for mid in msg_ids]
        result.users = []
        result.chats = []
        return result

    def _setup_client(self):
        client = TelegramClient()
        client.is_connected = True
        mock_pyrogram = AsyncMock()
        mock_pyrogram.resolve_peer = AsyncMock(return_value=MagicMock())
        client.client = mock_pyrogram
        return client, mock_pyrogram

    @pytest.mark.asyncio
    @patch("pyrogram_client.MessageConverter")
    @patch("pyrogram_client.pyrogram_types.Message._parse")
    async def test_single_batch(self, mock_parse, mock_converter):
        """Один батч < batch_size — цикл завершается."""
        client, mock_pyrogram = self._setup_client()

        mock_pyrogram.invoke = AsyncMock(side_effect=[
            self._make_search_result([10, 9, 8]), self._make_search_result([])
        ])

        async def parse_side_effect(cli, raw, users, chats, *, replies):
            m = MagicMock()
            m.id = raw.id
            return m
        mock_parse.side_effect = parse_side_effect
        mock_converter.convert_message.return_value = ExportedMessage(id=1, date="2025-01-01", text="msg")

        messages = []
        async for msg in client._get_topic_history(chat_id=123, topic_id=42):
            messages.append(msg)

        assert len(messages) == 3
        assert all(c.kwargs["replies"] == 0 for c in mock_parse.await_args_list)
        # A final empty page confirms there are no older messages.
        assert mock_pyrogram.invoke.call_count == 2

    @pytest.mark.asyncio
    @patch("pyrogram_client.MessageConverter")
    @patch("pyrogram_client.pyrogram_types.Message._parse")
    async def test_limit_stops_early(self, mock_parse, mock_converter):
        """limit=2 — останавливается после 2 сообщений."""
        client, mock_pyrogram = self._setup_client()

        mock_pyrogram.invoke = AsyncMock(side_effect=[
            self._make_search_result([10, 9, 8]), self._make_search_result([])
        ])

        async def parse_side_effect(cli, raw, users, chats, *, replies):
            m = MagicMock()
            m.id = raw.id
            return m
        mock_parse.side_effect = parse_side_effect
        mock_converter.convert_message.return_value = ExportedMessage(id=1, date="2025-01-01", text="msg")

        messages = []
        async for msg in client._get_topic_history(chat_id=123, topic_id=42, limit=2):
            messages.append(msg)

        assert len(messages) == 2

    @pytest.mark.asyncio
    @patch("pyrogram_client.MessageConverter")
    @patch("pyrogram_client.pyrogram_types.Message._parse")
    async def test_pagination_two_batches(self, mock_parse, mock_converter):
        """Два батча: первый полный (100 сообщений), второй неполный."""
        client, mock_pyrogram = self._setup_client()

        batch1 = self._make_search_result(list(range(200, 100, -1)))  # 100 msgs
        batch2 = self._make_search_result(list(range(100, 90, -1)))   # 10 msgs
        empty = self._make_search_result([])

        mock_pyrogram.invoke = AsyncMock(side_effect=[batch1, batch2, empty])

        async def parse_side_effect(cli, raw, users, chats, *, replies):
            m = MagicMock()
            m.id = raw.id
            return m
        mock_parse.side_effect = parse_side_effect
        mock_converter.convert_message.return_value = ExportedMessage(id=1, date="2025-01-01", text="msg")

        messages = []
        async for msg in client._get_topic_history(chat_id=123, topic_id=42):
            messages.append(msg)

        assert len(messages) == 110
        assert mock_pyrogram.invoke.call_count == 3

    @pytest.mark.asyncio
    @patch("pyrogram_client.pyrogram_types.Message._parse", new_callable=AsyncMock)
    async def test_skipped_topic_page_advances_offset_until_empty(self, mock_parse):
        """Unparseable pages advance the cursor and pagination ends on empty."""
        from pyrogram.raw import functions

        client, mock_pyrogram = self._setup_client()
        client._MAX_SKIPPED_MESSAGE_RATIO = 1.0
        full_page = self._make_search_result(list(range(500, 400, -1)))
        empty_page = self._make_search_result([])
        # All unparseable records on a raw page share one bounded refetch.
        refetch_empty = []
        mock_pyrogram.invoke = AsyncMock(
            side_effect=[full_page, empty_page]
        )
        mock_pyrogram.get_messages = AsyncMock(return_value=refetch_empty)
        mock_parse.side_effect = ValueError("unparseable")

        messages = [msg async for msg in client._get_topic_history(
            chat_id=123, topic_id=42, require_complete=False
        )]

        assert messages == []
        mock_pyrogram.get_messages.assert_awaited_once_with(
            123, list(range(500, 400, -1))
        )
        requests = [
            call.args[0]
            for call in mock_pyrogram.invoke.await_args_list
            if isinstance(call.args[0], functions.messages.GetReplies)
        ]
        assert [request.offset_id for request in requests] == [0, 401]

    @pytest.mark.asyncio
    @patch("pyrogram_client.MessageConverter")
    @patch("pyrogram_client.pyrogram_types.Message._parse")
    async def test_dedup_skips_repeated_ids(self, mock_parse, mock_converter):
        """Дубликаты msg_id пропускаются."""
        client, mock_pyrogram = self._setup_client()

        mock_pyrogram.invoke = AsyncMock(side_effect=[
            self._make_search_result([10, 10, 9]), self._make_search_result([])
        ])

        async def parse_side_effect(cli, raw, users, chats, *, replies):
            m = MagicMock()
            m.id = raw.id
            return m
        mock_parse.side_effect = parse_side_effect
        mock_converter.convert_message.return_value = ExportedMessage(id=1, date="2025-01-01", text="msg")

        messages = []
        async for msg in client._get_topic_history(chat_id=123, topic_id=42):
            messages.append(msg)

        assert len(messages) == 2  # 10 и 9, дубликат 10 пропущен

    @pytest.mark.asyncio
    @patch("pyrogram_client.asyncio.sleep", new_callable=AsyncMock)
    @patch("pyrogram_client.MessageConverter")
    @patch("pyrogram_client.pyrogram_types.Message._parse")
    async def test_floodwait_retry(self, mock_parse, mock_converter, mock_sleep):
        """FloodWait — retry и продолжение."""
        client, mock_pyrogram = self._setup_client()

        flood_error = FloodWait(value=5)
        ok_result = self._make_search_result([10, 9])

        mock_pyrogram.invoke = AsyncMock(side_effect=[
            flood_error, ok_result, self._make_search_result([])
        ])

        async def parse_side_effect(cli, raw, users, chats, *, replies):
            m = MagicMock()
            m.id = raw.id
            return m
        mock_parse.side_effect = parse_side_effect
        mock_converter.convert_message.return_value = ExportedMessage(id=1, date="2025-01-01", text="msg")

        messages = []
        async for msg in client._get_topic_history(chat_id=123, topic_id=42):
            messages.append(msg)

        assert len(messages) == 2
        # cancellable_floodwait_sleep тикает по секунде — для FloodWait=5
        # получаем 5 вызовов sleep вместо одного длинного.
        assert mock_sleep.called

    @pytest.mark.asyncio
    @patch("pyrogram_client.MessageConverter")
    @patch("pyrogram_client.pyrogram_types.Message._parse")
    async def test_min_id_boundary_stops(self, mock_parse, mock_converter):
        """msg_id <= min_id — генератор останавливается."""
        client, mock_pyrogram = self._setup_client()

        mock_pyrogram.invoke = AsyncMock(return_value=self._make_search_result([15, 10, 5]))

        async def parse_side_effect(cli, raw, users, chats, *, replies):
            m = MagicMock()
            m.id = raw.id
            return m
        mock_parse.side_effect = parse_side_effect
        mock_converter.convert_message.return_value = ExportedMessage(id=1, date="2025-01-01", text="msg")

        messages = []
        async for msg in client._get_topic_history(chat_id=123, topic_id=42, min_id=10):
            messages.append(msg)

        assert len(messages) == 1  # только id=15, id=10 <= min_id → return

    @pytest.mark.asyncio
    @patch("pyrogram_client.MessageConverter")
    @patch("pyrogram_client.pyrogram_types.Message._parse")
    async def test_parse_failure_skips_message(self, mock_parse, mock_converter, caplog):
        """Ошибка парсинга одного сообщения — пропускается, остальные yield'ятся."""
        client, mock_pyrogram = self._setup_client()
        client._MAX_SKIPPED_MESSAGE_RATIO = 0.5

        mock_pyrogram.invoke = AsyncMock(side_effect=[
            self._make_search_result([10, 9, 8]),
            MagicMock(messages=[], users=[], chats=[]),
            self._make_search_result([]),
        ])

        call_count = 0
        async def parse_side_effect(cli, raw, users, chats, *, replies):
            nonlocal call_count
            call_count += 1
            if call_count == 2:  # второе сообщение (id=9) фейлит парсинг
                raise ValueError("parse error")
            m = MagicMock()
            m.id = raw.id
            return m
        mock_parse.side_effect = parse_side_effect
        mock_converter.convert_message.return_value = ExportedMessage(id=1, date="2025-01-01", text="msg")

        messages = []
        async for msg in client._get_topic_history(
            chat_id=123, topic_id=42, require_complete=False
        ):
            messages.append(msg)

        assert len(messages) == 2  # id=10 и id=8, id=9 пропущен
        assert "1 skipped messages" in caplog.text

    @pytest.mark.asyncio
    @patch("pyrogram_client.MessageConverter")
    @patch("pyrogram_client.pyrogram_types.Message._parse")
    async def test_topic_parse_failure_refetches_message_once(
        self, mock_parse, mock_converter
    ):
        """A targeted message reload can recover a transient raw parse failure."""
        client, mock_pyrogram = self._setup_client()
        original = self._make_raw_msg(10)
        refreshed = self._make_raw_msg(10)
        refreshed.chat = SimpleNamespace(id=123)
        page = MagicMock(messages=[original], users=[], chats=[])
        empty_page = MagicMock(messages=[], users=[], chats=[])
        mock_pyrogram.invoke = AsyncMock(side_effect=[page, empty_page])
        mock_pyrogram.get_messages = AsyncMock(return_value=refreshed)

        parsed = MagicMock(id=10, date=datetime(2025, 1, 1, tzinfo=timezone.utc))
        mock_parse.side_effect = [ValueError("partial raw message"), parsed]
        mock_converter.convert_message.return_value = ExportedMessage(
            id=10, date="2025-01-01", text="recovered"
        )

        messages = [msg async for msg in client._get_topic_history(
            chat_id=123, topic_id=42, require_complete=True
        )]

        assert [msg.text for msg in messages] == ["recovered"]
        assert mock_parse.await_count == 1
        mock_pyrogram.get_messages.assert_awaited_once_with(123, [10])
        assert mock_pyrogram.invoke.await_count == 2

    @pytest.mark.asyncio
    @patch("pyrogram_client.MessageConverter")
    @patch("pyrogram_client.pyrogram_types.Message._parse", new_callable=AsyncMock)
    async def test_topic_page_parse_failures_share_refetch_and_keep_page_order(
        self, mock_parse, mock_converter
    ):
        client, mock_pyrogram = self._setup_client()
        raw = [self._make_raw_msg(mid) for mid in (10, 9, 8)]
        page = MagicMock(messages=raw, users=[], chats=[])
        mock_pyrogram.invoke = AsyncMock(side_effect=[page, self._make_search_result([])])
        bad = ValueError("unparseable")
        parsed_nine = SimpleNamespace(id=9, date=datetime(2025, 1, 1, tzinfo=timezone.utc))
        mock_parse.side_effect = [bad, parsed_nine, TypeError("partial")]
        replacements = [
            SimpleNamespace(id=8, empty=False, chat=SimpleNamespace(id=123),
                            date=datetime(2025, 1, 1, tzinfo=timezone.utc)),
            SimpleNamespace(id=10, empty=False, chat=SimpleNamespace(id=123),
                            date=datetime(2025, 1, 1, tzinfo=timezone.utc)),
        ]
        mock_pyrogram.get_messages = AsyncMock(return_value=replacements)
        mock_converter.convert_message.side_effect = lambda message: ExportedMessage(
            id=message.id, date="2025-01-01", text=str(message.id)
        )

        messages = [msg async for msg in client._get_topic_history(
            chat_id=123, topic_id=42, require_complete=True
        )]

        assert [msg.id for msg in messages] == [10, 9, 8]
        mock_pyrogram.get_messages.assert_awaited_once_with(123, [10, 8])

    @pytest.mark.asyncio
    @patch("pyrogram_client.MessageConverter")
    @patch("pyrogram_client.pyrogram_types.Message._parse", new_callable=AsyncMock)
    async def test_topic_parse_recovery_batches_300_ids_over_three_pages(
        self, mock_parse, mock_converter
    ):
        client, mock_pyrogram = self._setup_client()
        ids = list(range(300, 0, -1))
        pages = [
            self._make_search_result(ids[start:start + 100])
            for start in range(0, len(ids), 100)
        ]
        mock_pyrogram.invoke = AsyncMock(
            side_effect=[*pages, self._make_search_result([])]
        )
        mock_parse.side_effect = ValueError("partial raw message")

        async def get_messages(_chat_id, message_ids):
            return [
                SimpleNamespace(
                    id=message_id,
                    date=datetime(2025, 1, 1, tzinfo=timezone.utc),
                    chat=SimpleNamespace(id=123),
                )
                for message_id in message_ids
            ]

        mock_pyrogram.get_messages = AsyncMock(side_effect=get_messages)
        mock_converter.convert_message.side_effect = lambda message: ExportedMessage(
            id=message.id, date="2025-01-01", text="ok"
        )

        result = [
            message async for message in client._get_topic_history(
                chat_id=123, topic_id=42, require_complete=True,
            )
        ]

        assert len(result) == 300
        calls = mock_pyrogram.get_messages.await_args_list
        assert [len(call.args[1]) for call in calls] == [100, 100, 100]
        assert calls[0].args[1] == list(range(300, 200, -1))
        assert calls[2].args[1] == list(range(100, 0, -1))

    @pytest.mark.asyncio
    @patch("pyrogram_client.pyrogram_types.Message._parse", new_callable=AsyncMock)
    async def test_topic_parse_recovery_respects_batch_budget(self, mock_parse):
        client, mock_pyrogram = self._setup_client()
        client._MAX_TOPIC_REFETCH_BATCHES = 0
        mock_pyrogram.invoke = AsyncMock(
            side_effect=[self._make_search_result([10]), self._make_search_result([])]
        )
        mock_parse.side_effect = ValueError("unparseable")

        with pytest.raises(ValueError, match="unparseable"):
            _ = [message async for message in client._get_topic_history(
                chat_id=123, topic_id=42, require_complete=True,
            )]

        mock_pyrogram.get_messages.assert_not_awaited()

    @pytest.mark.asyncio
    @patch("pyrogram_client.pyrogram_types.Message._parse", new_callable=AsyncMock)
    async def test_topic_parse_failure_after_refetch_fails_strict_export(self, mock_parse):
        """A failed recovery never turns a strict export into successful exhaustion."""
        client, mock_pyrogram = self._setup_client()
        mock_pyrogram.invoke = AsyncMock(side_effect=[
            MagicMock(messages=[self._make_raw_msg(10)], users=[], chats=[]),
        ])
        mock_pyrogram.get_messages = AsyncMock(return_value=None)
        mock_parse.side_effect = ValueError("unparseable")

        with pytest.raises(ValueError, match="unparseable"):
            _ = [msg async for msg in client._get_topic_history(
                chat_id=123, topic_id=42, require_complete=True
            )]

        assert mock_parse.await_count == 1
        assert mock_pyrogram.invoke.await_count == 1
        mock_pyrogram.get_messages.assert_awaited_once_with(123, [10])

    @pytest.mark.asyncio
    @pytest.mark.parametrize("replacement_id, replacement_chat", [(11, 123), (10, 456)])
    async def test_topic_refetch_rejects_wrong_message_or_peer(
        self, replacement_id, replacement_chat
    ):
        client, mock_pyrogram = self._setup_client()
        mock_pyrogram.invoke = AsyncMock(return_value=MagicMock(
            messages=[self._make_raw_msg(10)], users=[], chats=[]
        ))
        replacement = MagicMock(
            id=replacement_id,
            empty=False,
            chat=SimpleNamespace(id=replacement_chat),
        )
        mock_pyrogram.get_messages = AsyncMock(return_value=replacement)
        mock_parse = AsyncMock(side_effect=ValueError("unparseable"))

        with patch("pyrogram_client.pyrogram_types.Message._parse", mock_parse):
            with pytest.raises(ValueError, match="unparseable"):
                _ = [msg async for msg in client._get_topic_history(
                    chat_id=123, topic_id=42, require_complete=True
                )]

        mock_pyrogram.get_messages.assert_awaited_once_with(123, [10])
        assert mock_parse.await_count == 1

    @pytest.mark.asyncio
    @patch("pyrogram_client.MessageConverter")
    @patch("pyrogram_client.pyrogram_types.Message._parse", new_callable=AsyncMock)
    async def test_export_cancelled_during_recovered_conversion_propagates(
        self, mock_parse, mock_converter
    ):
        from pyrogram_client import ExportCancelled

        client, mock_pyrogram = self._setup_client()
        mock_pyrogram.invoke = AsyncMock(return_value=MagicMock(
            messages=[self._make_raw_msg(10)], users=[], chats=[]
        ))
        refreshed = MagicMock(
            id=10,
            empty=False,
            text="message",
            chat=SimpleNamespace(id=123),
        )
        mock_pyrogram.get_messages = AsyncMock(return_value=refreshed)
        mock_parse.side_effect = ValueError("unparseable original")
        mock_converter.convert_message.side_effect = ExportCancelled("cancelled")

        with pytest.raises(ExportCancelled, match="cancelled"):
            _ = [msg async for msg in client._get_topic_history(
                chat_id=123, topic_id=42, require_complete=True
            )]

        mock_pyrogram.get_messages.assert_awaited_once_with(123, [10])
        mock_converter.convert_message.assert_called_once()

    @pytest.mark.asyncio
    @patch("pyrogram_client.pyrogram_types.Message._parse", new_callable=AsyncMock)
    async def test_topic_conversion_recovery_batches_failures_without_reordering(self, mock_parse):
        client, transport = self._setup_client()
        transport.invoke.side_effect = [
            self._make_search_result([10, 9, 8]), self._make_search_result([]),
        ]
        date = datetime(2025, 1, 1, tzinfo=timezone.utc)
        mock_parse.side_effect = [
            SimpleNamespace(id=mid, date=date, complete=(mid == 9)) for mid in (10, 9, 8)
        ]
        transport.get_messages = AsyncMock(return_value=[
            SimpleNamespace(id=mid, date=date, complete=True, empty=False, chat=SimpleNamespace(id=123))
            for mid in (8, 10)
        ])

        async def convert(message):
            if not message.complete:
                raise ValueError("unparseable fixture")
            return ExportedMessage(id=message.id, date=date.isoformat(), text=str(message.id))

        client._convert_message = convert
        result = [message.id async for message in client._get_topic_history(123, 42)]

        assert result == [10, 9, 8]
        transport.get_messages.assert_awaited_once_with(123, [10, 8])

    def test_skip_ratio_threshold_rejects_high_loss(self):
        client = TelegramClient.__new__(TelegramClient)
        client._MAX_SKIPPED_MESSAGE_RATIO = 0.05

        client._check_skipped_message_ratio(1, 99, "chat 123")
        with pytest.raises(RuntimeError, match="skipped 1 of 1"):
            client._check_skipped_message_ratio(1, 0, "chat 123")

    @pytest.mark.asyncio
    @patch("pyrogram_client.MessageConverter")
    @patch("pyrogram_client.pyrogram_types.Message._parse")
    async def test_from_date_stops_iteration_early(self, mock_parse, mock_converter):
        """Сообщение старше from_date — итерация останавливается."""
        client, mock_pyrogram = self._setup_client()

        mock_pyrogram.invoke = AsyncMock(return_value=self._make_search_result([10, 9, 8]))

        async def parse_side_effect(cli, raw, users, chats, *, replies):
            m = MagicMock()
            m.id = raw.id
            dates = {10: datetime(2025, 1, 3), 9: datetime(2025, 1, 2), 8: datetime(2025, 1, 1)}
            m.date = dates[raw.id]
            return m
        mock_parse.side_effect = parse_side_effect
        mock_converter.convert_message.side_effect = lambda m: ExportedMessage(
            id=m.id, date=str(m.date.date()), text="msg"
        )

        messages = []
        async for msg in client._get_topic_history(
            chat_id=123, topic_id=42, from_date=datetime(2025, 1, 2, tzinfo=timezone.utc)
        ):
            messages.append(msg)

        assert len(messages) == 2
        assert [m.id for m in messages] == [10, 9]

    @pytest.mark.asyncio
    @patch("pyrogram_client.MessageConverter")
    @patch("pyrogram_client.pyrogram_types.Message._parse")
    async def test_to_date_skips_newer_messages(self, mock_parse, mock_converter):
        """Сообщения новее to_date — пропускаются, старые yield'ятся."""
        client, mock_pyrogram = self._setup_client()

        mock_pyrogram.invoke = AsyncMock(side_effect=[
            self._make_search_result([10, 9, 8]), self._make_search_result([])
        ])

        async def parse_side_effect(cli, raw, users, chats, *, replies):
            m = MagicMock()
            m.id = raw.id
            dates = {10: datetime(2025, 1, 3), 9: datetime(2025, 1, 2), 8: datetime(2025, 1, 1)}
            m.date = dates[raw.id]
            return m
        mock_parse.side_effect = parse_side_effect
        mock_converter.convert_message.side_effect = lambda m: ExportedMessage(
            id=m.id, date=str(m.date.date()), text="msg"
        )

        messages = []
        async for msg in client._get_topic_history(
            chat_id=123, topic_id=42, to_date=datetime(2025, 1, 2, tzinfo=timezone.utc)
        ):
            messages.append(msg)

        assert len(messages) == 2
        assert [m.id for m in messages] == [9, 8]

    @pytest.mark.asyncio
    @patch("pyrogram_client.MessageConverter")
    @patch("pyrogram_client.pyrogram_types.Message._parse")
    async def test_date_range_filters_both_sides(self, mock_parse, mock_converter):
        """from_date + to_date — только сообщения в диапазоне."""
        client, mock_pyrogram = self._setup_client()

        mock_pyrogram.invoke = AsyncMock(return_value=self._make_search_result([10, 9, 8, 7]))

        async def parse_side_effect(cli, raw, users, chats, *, replies):
            m = MagicMock()
            m.id = raw.id
            dates = {
                10: datetime(2025, 1, 4),
                9: datetime(2025, 1, 3),
                8: datetime(2025, 1, 2),
                7: datetime(2025, 1, 1),
            }
            m.date = dates[raw.id]
            return m
        mock_parse.side_effect = parse_side_effect
        mock_converter.convert_message.side_effect = lambda m: ExportedMessage(
            id=m.id, date=str(m.date.date()), text="msg"
        )

        messages = []
        async for msg in client._get_topic_history(
            chat_id=123, topic_id=42,
            from_date=datetime(2025, 1, 2, tzinfo=timezone.utc),
            to_date=datetime(2025, 1, 3, tzinfo=timezone.utc),
        ):
            messages.append(msg)

        assert len(messages) == 2
        assert [m.id for m in messages] == [9, 8]

    @pytest.mark.asyncio
    @patch("pyrogram_client.MessageConverter")
    @patch("pyrogram_client.pyrogram_types.Message._parse")
    async def test_no_dates_returns_all_messages(self, mock_parse, mock_converter):
        """Без from_date/to_date — все сообщения возвращаются."""
        client, mock_pyrogram = self._setup_client()

        mock_pyrogram.invoke = AsyncMock(side_effect=[
            self._make_search_result([10, 9, 8]), self._make_search_result([])
        ])

        async def parse_side_effect(cli, raw, users, chats, *, replies):
            m = MagicMock()
            m.id = raw.id
            m.date = datetime(2025, 1, 1)
            return m
        mock_parse.side_effect = parse_side_effect
        mock_converter.convert_message.return_value = ExportedMessage(id=1, date="2025-01-01", text="msg")

        messages = []
        async for msg in client._get_topic_history(
            chat_id=123, topic_id=42, require_complete=False
        ):
            messages.append(msg)

        assert len(messages) == 3


# ======================================================================
# Hotfix @durov / @aeza: отмена и прогресс во время FloodWait
# ======================================================================
# Эти тесты гарантируют, что:
#   1. cancellable_floodwait_sleep выходит быстро при отмене (не ждёт 20+ сек)
#   2. on_floodwait зовётся периодически (прогресс-бар не замирает)
#   3. get_chat_history прерывается в середине стрима через is_cancelled_fn
#   4. ExportCancelled корректно пропагируется наружу из FloodWait-ветки


class TestCancellableFloodwaitSleep:

    @pytest.mark.asyncio
    async def test_no_cancel_no_callback_just_sleeps(self):
        from pyrogram_client import cancellable_floodwait_sleep

        sleeps = []

        async def fake_sleep(d):
            sleeps.append(d)

        with patch("pyrogram_client.asyncio.sleep", side_effect=fake_sleep):
            await cancellable_floodwait_sleep(3.0)

        # Tick=1.0s → три итерации по 1 секунде
        assert sum(sleeps) == pytest.approx(3.0)

    @pytest.mark.asyncio
    async def test_exits_immediately_on_cancel(self):
        from pyrogram_client import cancellable_floodwait_sleep, ExportCancelled

        async def is_cancelled():
            return True

        with patch("pyrogram_client.asyncio.sleep", new_callable=AsyncMock):
            with pytest.raises(ExportCancelled):
                await cancellable_floodwait_sleep(30.0, is_cancelled_fn=is_cancelled)

    @pytest.mark.asyncio
    async def test_exits_mid_wait_when_cancel_becomes_true(self):
        """FloodWait 20 сек, юзер нажал /cancel на 3-й секунде — выходим через ~3 сек,
        а не ждём 20. Это ядро фикса @aeza."""
        from pyrogram_client import cancellable_floodwait_sleep, ExportCancelled

        tick_count = {"n": 0}

        async def is_cancelled():
            tick_count["n"] += 1
            return tick_count["n"] >= 3  # отменяем на 3-й проверке

        with patch("pyrogram_client.asyncio.sleep", new_callable=AsyncMock):
            with pytest.raises(ExportCancelled):
                await cancellable_floodwait_sleep(20.0, is_cancelled_fn=is_cancelled)

        # Выход должен произойти до окончания 20 сек
        assert tick_count["n"] == 3

    @pytest.mark.asyncio
    async def test_on_floodwait_called_initially_and_periodically(self):
        """Прогресс не должен замирать: on_floodwait зовётся (1) сразу и
        (2) каждые progress_interval секунд. Ядро фикса 'прогресс во время FloodWait'."""
        from pyrogram_client import cancellable_floodwait_sleep

        calls = []

        async def on_floodwait(remaining):
            calls.append(remaining)

        with patch("pyrogram_client.asyncio.sleep", new_callable=AsyncMock):
            await cancellable_floodwait_sleep(
                11.0,
                on_floodwait=on_floodwait,
                tick_seconds=1.0,
                progress_interval=5.0,
            )

        # Инициальный callback + ~2 периодических за 11 секунд (на 5-й и 10-й)
        assert len(calls) >= 3
        # Первый callback — начальное значение (~11)
        assert calls[0] >= 10
        # Значения должны монотонно убывать
        for earlier, later in zip(calls, calls[1:]):
            assert later <= earlier

    @pytest.mark.asyncio
    async def test_on_floodwait_exception_does_not_break_sleep(self):
        """Ошибка в UI-callback-е не должна ломать sleep — экспорт продолжается."""
        from pyrogram_client import cancellable_floodwait_sleep

        async def broken_callback(remaining):
            raise RuntimeError("UI failed")

        with patch("pyrogram_client.asyncio.sleep", new_callable=AsyncMock):
            # Must not raise — sleep finishes cleanly despite callback errors
            await cancellable_floodwait_sleep(2.0, on_floodwait=broken_callback)

    @pytest.mark.asyncio
    async def test_is_cancelled_redis_error_does_not_break_sleep(self):
        """Redis упал → is_cancelled_fn бросил — sleep продолжается, а не падает."""
        from pyrogram_client import cancellable_floodwait_sleep

        async def broken_check():
            raise ConnectionError("Redis down")

        with patch("pyrogram_client.asyncio.sleep", new_callable=AsyncMock):
            await cancellable_floodwait_sleep(2.0, is_cancelled_fn=broken_check)


class TestGetChatHistoryCancel:

    def _make_msg(self, i):
        return MagicMock(
            id=i,
            date=datetime(2025, 1, 1, tzinfo=timezone.utc),
            text=f"m{i}",
            entities=None, media=None, from_user=None, forward_from=None,
            forward_sender_name=None, forward_date=None, edit_date=None,
            reply_to_message_id=None, caption=None, caption_entities=None,
        )

    @pytest.mark.asyncio
    async def test_floodwait_cancel_keeps_finalized_batch_but_discards_pending_message(self):
        """Cancel during FloodWait must not convert the pending, partial window."""
        from pyrogram.errors import FloodWait

        client = TelegramClient()
        client.is_connected = True

        async def mock_generator(*a, **kw):
            for mid in range(105, 4, -1):
                yield self._make_msg(mid)
            raise FloodWait(value=1)

        client.client = AsyncMock()
        client.client.get_chat_history = mock_generator

        async def is_cancelled():
            # Возвращаем True при первой же проверке внутри cancellable sleep
            return True

        with patch("pyrogram_client.asyncio.sleep", new_callable=AsyncMock):
            collected = []
            async for msg in client.get_chat_history(
                123, is_cancelled_fn=is_cancelled
            ):
                collected.append(msg.id)

        assert collected == list(range(105, 5, -1))

    @pytest.mark.asyncio
    async def test_cancel_check_redis_error_is_swallowed(self):
        """Если Redis упал во время FloodWait — не должны бросать ExportCancelled
        и должны продолжить retry."""
        from pyrogram.errors import FloodWait

        client = TelegramClient()
        client.is_connected = True

        call_count = {"n": 0}

        async def mock_generator(*a, **kw):
            call_count["n"] += 1
            if call_count["n"] == 1:
                yield self._make_msg(1)
                raise FloodWait(value=1)
            else:
                yield self._make_msg(1)  # дубль, будет скипнут

        client.client = AsyncMock()
        client.client.get_chat_history = mock_generator

        async def broken_check():
            raise ConnectionError("Redis down")

        with patch("pyrogram_client.asyncio.sleep", new_callable=AsyncMock):
            collected = []
            async for msg in client.get_chat_history(
                123, is_cancelled_fn=broken_check
            ):
                collected.append(msg.id)

        # Экспорт прошёл до конца несмотря на сломанный Redis check
        assert collected == [1]
        assert call_count["n"] == 2


@pytest.mark.asyncio
class TestFallbackTypeGuard:
    """Sentinel: fallback resolve paths must also block non-group/channel types."""

    async def test_resolve_numeric_fallback1_blocks_private(self):
        client = TelegramClient()
        client.is_connected = True
        client.redis_client = None

        async def _empty_dialogs(*args, **kwargs):
            return
            yield

        mock_pyrogram = AsyncMock()
        mock_pyrogram.get_dialogs = MagicMock(side_effect=lambda *args, **kwargs: _empty_dialogs())
        mock_pyrogram.get_chat = AsyncMock(
            return_value=MagicMock(title="Private Person", type="private", members_count=None)
        )
        client.client = mock_pyrogram

        with patch("pyrogram_client.asyncio.sleep", new_callable=AsyncMock):
            result = await client._resolve_numeric_chat_id(123456789)

        assert result == (False, None, "PRIVATE_CHAT_FORBIDDEN")

    async def test_resolve_numeric_fallback2_blocks_private(self):
        # chat_id < -1000000000000 triggers Fallback 2 (raw MTProto)
        chat_id = -1001234567890
        client = TelegramClient()
        client.is_connected = True
        client.redis_client = None

        async def _empty_dialogs(*args, **kwargs):
            return
            yield

        mock_pyrogram = AsyncMock()
        mock_pyrogram.get_dialogs = MagicMock(side_effect=lambda *args, **kwargs: _empty_dialogs())
        mock_pyrogram.get_chat = AsyncMock(
            side_effect=[
                RuntimeError("not in entity cache"),
                MagicMock(title="Some User", type="private", members_count=None),
            ]
        )
        mock_invoke_result = MagicMock()
        mock_invoke_result.chats = [MagicMock(username="somechannel")]
        mock_pyrogram.invoke = AsyncMock(return_value=mock_invoke_result)
        client.client = mock_pyrogram

        with patch("pyrogram_client.asyncio.sleep", new_callable=AsyncMock):
            result = await client._resolve_numeric_chat_id(chat_id)

        assert result == (False, None, "PRIVATE_CHAT_FORBIDDEN")

    async def test_resolve_via_canonical_mapping_blocks_private(self):
        client = TelegramClient()
        client.is_connected = True

        mock_redis = AsyncMock()
        mock_redis.get = AsyncMock(return_value="someuser")
        client.redis_client = mock_redis

        mock_pyrogram = AsyncMock()
        mock_pyrogram.get_chat = AsyncMock(
            return_value=MagicMock(title="Some User", type="private", members_count=None)
        )
        client.client = mock_pyrogram

        result = await client._resolve_via_canonical_mapping(-100123456789)
        assert result == (False, None, "PRIVATE_CHAT_FORBIDDEN")

    async def test_resolve_via_canonical_mapping_allows_supergroup(self):
        client = TelegramClient()
        client.is_connected = True

        mock_redis = AsyncMock()
        mock_redis.get = AsyncMock(return_value="mychat")
        client.redis_client = mock_redis

        mock_pyrogram = AsyncMock()
        mock_pyrogram.get_chat = AsyncMock(
            return_value=SimpleNamespace(id=-100123456789, title="My Group", username="mychat", type="supergroup", members_count=50)
        )
        client.client = mock_pyrogram

        result = await client._resolve_via_canonical_mapping(-100123456789)
        assert result is not None
        accessible, info, error = result
        assert accessible is True
        assert info["type"] == "supergroup"
        assert error is None


class TestRichPageFallback:

    @pytest.mark.asyncio
    async def test_fetches_cached_page_only_for_otherwise_empty_message(self):
        client = TelegramClient.__new__(TelegramClient)
        client.client = AsyncMock()
        plain = type("TextPlain", (), {"text": "Article body"})()
        paragraph = type("PageBlockParagraph", (), {"text": plain})()
        raw_page = SimpleNamespace(cached_page=MagicMock(blocks=[paragraph]))
        client.client.invoke.return_value = raw_page
        message = MagicMock(
            id=42,
            text=None,
            caption=None,
            web_page=MagicMock(url="https://example.test/article"),
        )

        result = await client._get_rich_page_text(message)

        assert result == "Article body"
        client.client.invoke.assert_awaited_once()
        assert client.client.invoke.await_args.kwargs["sleep_threshold"] == 0

    @pytest.mark.asyncio
    async def test_fetches_cached_page_from_wrapped_rpc_response(self):
        client = TelegramClient.__new__(TelegramClient)
        client.client = AsyncMock()
        plain = type("TextPlain", (), {"text": "Wrapped article"})()
        paragraph = type("PageBlockParagraph", (), {"text": plain})()
        page = MagicMock(cached_page=MagicMock(blocks=[paragraph]))
        client.client.invoke.return_value = MagicMock(webpage=page)
        message = MagicMock(
            id=43,
            text=None,
            caption=None,
            web_page=MagicMock(url="https://example.test/wrapped"),
        )

        assert await client._get_rich_page_text(message) == "Wrapped article"

    @pytest.mark.asyncio
    async def test_does_not_expand_normal_link_preview(self):
        client = TelegramClient.__new__(TelegramClient)
        client.client = AsyncMock()
        message = MagicMock(
            id=42,
            text="https://example.test/article",
            caption=None,
            web_page=MagicMock(url="https://example.test/article"),
        )

        result = await client._get_rich_page_text(message)

        assert result is None
        client.client.invoke.assert_not_awaited()

    @pytest.mark.asyncio
    async def test_rpc_failure_keeps_export_alive(self):
        client = TelegramClient.__new__(TelegramClient)
        client.client = AsyncMock()
        client.client.invoke.side_effect = RuntimeError("unavailable")
        message = MagicMock(
            id=42,
            text=None,
            caption=None,
            web_page=MagicMock(url="https://example.test/article"),
        )

        assert await client._get_rich_page_text(message) is None

    @pytest.mark.asyncio
    async def test_preview_metadata_without_cached_page_is_not_exported(self):
        client = TelegramClient.__new__(TelegramClient)
        client.client = AsyncMock()
        client.client.invoke.return_value = MagicMock(
            cached_page=None,
            title="Preview title",
            description="Preview description",
        )
        message = MagicMock(
            id=42,
            text=None,
            caption=None,
            web_page=MagicMock(url="https://example.test/article"),
        )

        assert await client._get_rich_page_text(message) is None

    @pytest.mark.asyncio
    async def test_rich_page_lookup_caches_empty_results_by_url(self):
        client = TelegramClient.__new__(TelegramClient)
        client.client = AsyncMock()
        client.client.invoke.return_value = MagicMock(
            webpage=MagicMock(cached_page=None)
        )
        message = MagicMock(
            id=42,
            text=None,
            caption=None,
            web_page=MagicMock(url="https://example.test/empty"),
        )

        assert await client._get_rich_page_text(message) is None
        assert await client._get_rich_page_text(message) is None
        client.client.invoke.assert_awaited_once()

    @pytest.mark.asyncio
    async def test_floodwait_is_rethrown_for_cancellable_history_retry(self):
        client = TelegramClient.__new__(TelegramClient)
        client.client = AsyncMock()
        client.client.invoke.side_effect = FloodWait(value=5)
        message = MagicMock(
            id=42,
            text=None,
            caption=None,
            web_page=MagicMock(url="https://example.test/article"),
        )

        with pytest.raises(FloodWait):
            await client._get_rich_page_text(message)

    @pytest.mark.asyncio
    async def test_rich_page_floodwait_retries_same_message_instead_of_skipping(self):
        client = TelegramClient.__new__(TelegramClient)
        client.is_connected = True
        client._SEEN_IDS_MAX = 20_000
        client.client = AsyncMock()

        messages = [MagicMock(id=2, date=datetime(2025, 1, 2)), MagicMock(id=1, date=datetime(2025, 1, 1))]

        async def history(**_kwargs):
            for message in messages:
                yield message

        client.client.get_chat_history = history
        client._get_rich_page_text = AsyncMock(
            side_effect=[FloodWait(value=1), "Rich article", None]
        )

        def convert(message, rich_page_text=None):
            return ExportedMessage(
                id=message.id,
                date=message.date.isoformat(),
                text=rich_page_text or "normal",
            )

        with (
            patch("pyrogram_client.MessageConverter.convert_message", side_effect=convert),
            patch("pyrogram_client.cancellable_floodwait_sleep", new=AsyncMock()),
        ):
            result = [message async for message in client.get_chat_history(123)]

        assert [(message.id, message.text) for message in result] == [
            (2, "Rich article"),
            (1, "normal"),
        ]


class TestPublicExportBoundary:
    """Use real resolution/validation with fresh Telegram metadata, not a mocked verdict."""

    CHAT_ID = -1001234567890
    CHANNEL_ID = 1234567890

    def make_client(self, username=None, aliases=()):
        from pyrogram.raw import types as raw_types

        client = TelegramClient.__new__(TelegramClient)
        client.is_connected = True
        client.redis_client = None
        client.client = AsyncMock()
        client.client.get_chat.return_value = SimpleNamespace(
            id=self.CHAT_ID, title="Channel", type="channel", username=username,
            is_bot=False, is_self=False,
        )
        client.client.resolve_peer.return_value = raw_types.InputPeerChannel(
            channel_id=self.CHANNEL_ID, access_hash=42,
        )
        client.client.invoke.return_value = SimpleNamespace(chats=[SimpleNamespace(
            id=self.CHANNEL_ID, username=username, usernames=list(aliases),
        )])
        return client

    @pytest.mark.asyncio
    @pytest.mark.parametrize("path", ["direct", "dialogs", "raw", "canonical"])
    async def test_newly_private_channel_denied_on_every_resolution_path(self, path):
        # An old username can still resolve to this ID in Pyrogram's 8-hour cache.
        client = self.make_client(aliases=[SimpleNamespace(username="old_public", active=False)])

        async def dialogs():
            if path == "raw":
                raise RuntimeError("dialog sync unavailable")
            if False:
                yield

        client.client.get_dialogs = dialogs
        with patch("pyrogram_client.asyncio.sleep", new=AsyncMock()):
            if path == "direct":
                result = await client.verify_and_get_info("old_public")
            elif path == "canonical":
                client.redis_client = AsyncMock()
                client.redis_client.get.return_value = "old_public"
                result = await client._resolve_via_canonical_mapping(self.CHAT_ID)
            else:
                result = await client._resolve_numeric_chat_id(self.CHAT_ID)

        assert result == (False, None, "PUBLIC_CHAT_REQUIRED")
        client.client.get_chat_history.assert_not_called()
        if client.redis_client:
            client.redis_client.set.assert_not_awaited()

    @pytest.mark.asyncio
    @pytest.mark.parametrize("chat_type", ["private", "bot", "group"])
    async def test_personal_chats_and_non_public_basic_groups_remain_denied(self, chat_type):
        client = self.make_client()
        client.client.get_chat.return_value.type = chat_type
        ok, info, reason = await client.verify_and_get_info(self.CHAT_ID)
        assert not ok and info is None
        assert reason == ("PUBLIC_CHAT_REQUIRED" if chat_type == "group" else "PRIVATE_CHAT_FORBIDDEN")
        client.client.invoke.assert_not_awaited()

    @pytest.mark.asyncio
    @pytest.mark.parametrize("chat_id", [CHAT_ID, "public_channel"])
    async def test_public_primary_username_remains_fast_and_accessible(self, chat_id):
        client = self.make_client(username="public_channel")
        ok, info, reason = await client.verify_and_get_info(chat_id)
        assert ok and reason is None
        assert info["id"] == self.CHAT_ID
        client.client.invoke.assert_not_awaited()
        client.client.resolve_peer.assert_not_awaited()

    @pytest.mark.asyncio
    @pytest.mark.parametrize("same_channel", [True, False])
    async def test_recheck_mismatched_public_username(self, same_channel):
        from pyrogram.raw import types as raw_types

        client = self.make_client(username="new_primary")
        resolved = self.CHANNEL_ID if same_channel else 777
        client.client.invoke.return_value = SimpleNamespace(
            peer=raw_types.PeerChannel(channel_id=resolved)
        )
        ok, info, reason = await client.verify_and_get_info("@old_name")
        if same_channel:
            assert ok and info["id"] == self.CHAT_ID
        else:
            assert not ok and info is None and reason == "USERNAME_NOT_FOUND"
        assert client.client.invoke.await_args.args[0].username == "old_name"

    @pytest.mark.asyncio
    async def test_recheck_username_retries_short_floodwait(self):
        from pyrogram.errors import FloodWait
        from pyrogram.raw import types as raw_types

        client = self.make_client(username="new_primary")
        client.client.invoke.side_effect = [
            FloodWait(value=1),
            SimpleNamespace(peer=raw_types.PeerChannel(channel_id=self.CHANNEL_ID)),
        ]
        ok, _, reason = await client.verify_and_get_info("old_name")
        assert ok and reason is None
        assert client.client.invoke.await_count == 2
        calls = client.client.invoke.await_args_list
        assert calls[0].args[0] is calls[1].args[0]

    @pytest.mark.asyncio
    async def test_recheck_username_propagates_long_floodwait(self):
        from pyrogram.errors import FloodWait

        client = self.make_client(username="new_primary")
        client.client.invoke.side_effect = FloodWait(value=11)
        with pytest.raises(FloodWait):
            await client.verify_and_get_info("old_name")
        assert client.client.invoke.await_count == 1

    @pytest.mark.asyncio
    async def test_active_additional_username_preserves_public_channel_access(self):
        client = self.make_client(aliases=[
            SimpleNamespace(username="retired_name", active=False),
            SimpleNamespace(username="collectible_name", active=True),
        ])
        ok, info, reason = await client.verify_and_get_info("collectible_name")
        assert ok and reason is None
        assert info["username"] == "collectible_name"
        request = client.client.invoke.await_args.args[0]
        assert request.id[0].channel_id == self.CHANNEL_ID
        assert request.id[0].access_hash == 42

    @pytest.mark.asyncio
    async def test_primary_username_from_raw_metadata_is_accepted(self):
        client = self.make_client()
        client.client.invoke.return_value.chats[0].username = "public_channel"
        ok, info, reason = await client.verify_and_get_info(self.CHAT_ID)
        assert ok and reason is None
        assert info["username"] == "public_channel"

    @pytest.mark.asyncio
    @pytest.mark.parametrize("response", ["empty", "wrong_id", "missing_aliases", "wrong_peer"])
    async def test_unconfirmed_public_identity_fails_closed(self, response):
        from pyrogram.raw import types as raw_types

        client = self.make_client(aliases=[SimpleNamespace(username="public_channel", active=True)])
        if response == "empty":
            client.client.invoke.return_value.chats = []
        elif response == "wrong_id":
            client.client.invoke.return_value.chats[0].id += 1
        elif response == "missing_aliases":
            del client.client.invoke.return_value.chats[0].usernames
        else:
            client.client.resolve_peer.return_value = raw_types.InputPeerUser(user_id=1, access_hash=42)
        assert await client.verify_and_get_info(self.CHAT_ID) == (False, None, "PUBLIC_CHAT_REQUIRED")

    @pytest.mark.asyncio
    async def test_extra_metadata_rpc_failure_returns_error_instead_of_crashing(self):
        client = self.make_client()
        client.client.invoke.side_effect = RuntimeError("Telegram unavailable")
        assert await client.verify_and_get_info(self.CHAT_ID) == (False, None, "UNKNOWN")

    @pytest.mark.asyncio
    async def test_raw_fallback_keeps_public_channel_with_only_additional_username(self):
        client = self.make_client(aliases=[SimpleNamespace(username="collectible_name", active=True)])

        async def dialogs():
            raise RuntimeError("dialog sync unavailable")
            yield

        client.client.get_dialogs = dialogs
        with patch("pyrogram_client.asyncio.sleep", new=AsyncMock()):
            ok, info, reason = await client._resolve_numeric_chat_id(self.CHAT_ID)
        assert ok and reason is None
        assert info["username"] == "collectible_name"


class TestPersistentPeerStorageAdapter:
    @staticmethod
    def session_string(fill: bytes = b"A"):
        import base64
        import struct

        from pyrogram.storage.storage import Storage

        payload = struct.pack(
            Storage.SESSION_STRING_FORMAT,
            2,
            12345,
            False,
            fill * 256,
            123456,
            False,
        )
        return base64.urlsafe_b64encode(payload).decode("ascii").rstrip("=")

    @classmethod
    def make_adapter(cls, cache_db, fill: bytes = b"A"):
        from pyrogram import Client
        from pyrogram_client import PersistentPeerStorageAdapter

        session = cls.session_string(fill)
        library_storage = Client(
            name="worker",
            api_id=12345,
            api_hash="a" * 32,
            session_string=session,
        ).storage
        return PersistentPeerStorageAdapter(library_storage, session, str(cache_db))

    @staticmethod
    async def store_channel(storage, peer_id, username, access_hash=99):
        if hasattr(storage._storage, "update_usernames"):
            # Kurigram 2.2.28: peer records and usernames are separate calls.
            await storage.update_peers([(peer_id, access_hash, "channel", None)])
            await storage.update_usernames(
                [(peer_id, [username] if username else [])]
            )
        else:
            # Pyrogram 2.0.106: username remains in the five-field peer tuple.
            await storage.update_peers([
                (peer_id, access_hash, "channel", username, None)
            ])

    @pytest.mark.asyncio
    async def test_reopens_only_group_and_channel_peers_with_secure_permissions(self, tmp_path):
        import sqlite3
        import stat

        from pyrogram import utils
        from pyrogram.raw.types import InputPeerChannel

        cache_db = tmp_path / "messages.db"
        string = self.session_string()
        first = self.make_adapter(cache_db)
        await first.open()
        await self.store_channel(first, 100, "public_name")
        if hasattr(first._storage, "update_usernames"):
            await first.update_peers([(200, 0, "group", None)])
            await first.update_peers([(300, 555, "user", "+19990000000")])
            await first.update_usernames([(300, ["private_user"])])
        else:
            await first.update_peers([
                (200, 0, "group", None, None),
                (300, 555, "user", "private_user", "+19990000000"),
            ])
        assert await first.auth_key() == b"A" * 256
        await first.close()

        from pyrogram_client import PersistentPeerStorageAdapter

        sidecar = tmp_path / PersistentPeerStorageAdapter.PEER_CACHE_FILENAME
        assert stat.S_IMODE(sidecar.stat().st_mode) == 0o600
        sidecar_bytes = sidecar.read_bytes()
        assert string.encode("ascii") not in sidecar_bytes
        assert b"A" * 256 not in sidecar_bytes
        assert b"+19990000000" not in sidecar_bytes
        connection = sqlite3.connect(sidecar)
        columns = {row[1] for row in connection.execute("PRAGMA table_info(chat_peers)")}
        persisted = connection.execute(
            "SELECT id, type, username FROM chat_peers ORDER BY id"
        ).fetchall()
        persisted_names = connection.execute(
            "SELECT id, username FROM chat_peer_usernames ORDER BY id"
        ).fetchall()
        connection.close()
        assert columns == {"id", "access_hash", "type", "username", "updated_at"}
        assert persisted == [(100, "channel", "public_name")]
        assert persisted_names == [(100, "public_name")]

        reopened = self.make_adapter(cache_db)
        await reopened.open()
        peer = await reopened.get_peer_by_id(100)
        assert isinstance(peer, InputPeerChannel)
        assert peer.channel_id == utils.get_channel_id(100)
        assert peer.access_hash == 99
        assert isinstance(await reopened.get_peer_by_username("public_name"), InputPeerChannel)
        with pytest.raises(KeyError):
            await reopened.get_peer_by_id(300)
        with pytest.raises(KeyError):
            await reopened.get_peer_by_username("private_user")
        await reopened.close()

    @pytest.mark.asyncio
    async def test_session_rotation_invalidates_persisted_peers(self, tmp_path):
        cache_db = tmp_path / "messages.db"
        first = self.make_adapter(cache_db, b"A")
        await first.open()
        await self.store_channel(first, 100, "public_name")
        await first.close()

        rotated = self.make_adapter(cache_db, b"B")
        await rotated.open()
        with pytest.raises(KeyError):
            await rotated.get_peer_by_id(100)
        await rotated.close()

    @pytest.mark.asyncio
    async def test_expired_persisted_username_is_not_resolvable(self, tmp_path):
        import time

        cache_db = tmp_path / "messages.db"
        storage = self.make_adapter(cache_db)
        await storage.open()
        await self.store_channel(storage, 100, "expired_name")
        await storage._run_peer_cache(lambda: (
            storage._peer_cache.execute(
                "UPDATE chat_peer_usernames SET updated_at = ? WHERE id = 100",
                (int(time.time()) - 8 * 60 * 60 - 1,),
            ),
            storage._peer_cache.commit(),
        ))
        await storage.close()

        reopened = self.make_adapter(cache_db)
        await reopened.open()
        with pytest.raises(KeyError):
            await reopened.get_peer_by_username("expired_name")
        await reopened.close()

    @pytest.mark.asyncio
    async def test_peer_cache_is_bounded(self, tmp_path):
        storage = self.make_adapter(tmp_path / "messages.db")
        storage.MAX_PERSISTED_PEERS = 2
        await storage.open()
        await self.store_channel(storage, 10, "peer10", 10)
        await self.store_channel(storage, 11, "peer11", 11)
        await self.store_channel(storage, 12, "peer12", 12)
        rows = await storage._run_peer_cache(lambda: storage._peer_cache.execute(
            "SELECT id FROM chat_peers ORDER BY id"
        ).fetchall())
        assert rows == [(11,), (12,)]
        await self.store_channel(storage, 12, None, 12)
        assert await storage._run_peer_cache(lambda: storage._peer_cache.execute(
            "SELECT id FROM chat_peers ORDER BY id"
        ).fetchall()) == [(11,)]
        await storage.close()

    @pytest.mark.asyncio
    async def test_sqlite_lock_does_not_block_event_loop(self, tmp_path):
        import sqlite3
        import asyncio

        storage = self.make_adapter(tmp_path / "messages.db")
        await storage.open()
        lock = sqlite3.connect(tmp_path / storage.PEER_CACHE_FILENAME, timeout=1)
        lock.execute("BEGIN EXCLUSIVE")
        lock.execute("UPDATE chat_peers SET updated_at = updated_at")
        write = asyncio.create_task(self.store_channel(storage, 500, "locked_name"))
        ticks = 0

        async def heartbeat():
            nonlocal ticks
            while not write.done():
                ticks += 1
                await asyncio.sleep(0.01)

        beat = asyncio.create_task(heartbeat())
        await asyncio.sleep(0.12)
        lock.rollback()
        lock.close()
        await write
        await beat
        assert ticks >= 5
        assert (await storage.get_peer_by_username("locked_name")).access_hash == 99
        await storage.close()

    @pytest.mark.asyncio
    async def test_peer_cache_io_failure_keeps_memory_session_working(self, tmp_path):
        storage = self.make_adapter(tmp_path / "messages.db")
        storage._open_peer_cache = lambda: (_ for _ in ()).throw(OSError("unavailable"))
        await storage.open()
        assert storage._peer_cache is None
        await self.store_channel(storage, 100, "fresh_name")
        assert (await storage.get_peer_by_username("fresh_name")).access_hash == 99
        await storage.close()

    def test_string_session_client_installs_persistent_peer_storage(self, tmp_path):
        from pyrogram_client import PersistentPeerStorageAdapter

        with (
            patch("pyrogram_client.settings.TELEGRAM_SESSION_STRING", self.session_string()),
            patch("pyrogram_client.settings.CACHE_DB_PATH", str(tmp_path / "messages.db")),
        ):
            telegram = TelegramClient()
        assert isinstance(telegram.client.storage, PersistentPeerStorageAdapter)

    @pytest.mark.asyncio
    async def test_kurigram_four_field_peer_tuple_and_separate_usernames(self, tmp_path):
        from pyrogram import utils
        from pyrogram.raw.types import InputPeerChannel
        from pyrogram.storage.sqlite_storage import get_input_peer
        from pyrogram_client import PersistentPeerStorageAdapter

        class KurigramStorageStub:
            async def open(self):
                pass

            async def close(self):
                pass

            async def update_peers(self, peers):
                assert all(len(peer) == 4 for peer in peers)

            async def update_usernames(self, usernames):
                self.usernames = list(usernames)

            async def get_peer_by_id(self, peer_id):
                return None

            async def get_peer_by_username(self, username):
                return None

        cache_db = tmp_path / "messages.db"
        string = self.session_string()
        first = PersistentPeerStorageAdapter(
            KurigramStorageStub(), string, str(cache_db)
        )
        await first.open()
        await first.update_peers([(777, 888, "channel", "+15550000000")])
        await first.update_usernames([(777, ["public_alias", "active_alias"])])
        await first.close()

        # The lower-level helper used by both libraries has the same signature
        # and produces the same Telegram InputPeer for the persisted row.
        expected = get_input_peer(777, 888, "channel")
        assert isinstance(expected, InputPeerChannel)
        assert expected.channel_id == utils.get_channel_id(777)
        reopened = PersistentPeerStorageAdapter(
            KurigramStorageStub(), string, str(cache_db)
        )
        await reopened.open()
        assert await reopened.get_peer_by_id(777) == expected
        assert await reopened.get_peer_by_username("public_alias") == expected
        assert await reopened.get_peer_by_username("active_alias") == expected
        await reopened.close()


class TestGlobalCooldownCoverage:
    @pytest.mark.asyncio
    async def test_global_cooldown_reads_epoch_milliseconds_from_redis_bytes(self):
        client = TelegramClient.__new__(TelegramClient)
        client.redis_client = AsyncMock()
        client.redis_client.get.side_effect = [b"105000", None]
        TelegramClient._global_flood_until = 0
        with (
            patch("pyrogram_client.time.monotonic", side_effect=[10.0, 20.0]),
            patch("pyrogram_client.time.time", side_effect=[100.0, 110.0]),
            patch("pyrogram_client.cancellable_floodwait_sleep", new=AsyncMock()) as sleep,
        ):
            await client._wait_for_global_floodwait()
        sleep.assert_awaited_once_with(5.0)
        TelegramClient._global_flood_until = 0

    @pytest.mark.asyncio
    async def test_global_cooldown_redis_read_failure_falls_back_to_local_deadline(self):
        client = TelegramClient.__new__(TelegramClient)
        client.redis_client = AsyncMock()
        client.redis_client.get.side_effect = RuntimeError("redis unavailable")
        TelegramClient._global_flood_until = 0
        with patch("pyrogram_client.time.monotonic", return_value=10.0):
            await client._wait_for_global_floodwait()
        client.redis_client.get.assert_awaited_once()
        TelegramClient._global_flood_until = 0

    @pytest.mark.asyncio
    async def test_record_global_cooldown_survives_redis_publish_failure(self):
        client = TelegramClient.__new__(TelegramClient)
        client.redis_client = AsyncMock()
        client.redis_client.eval.side_effect = RuntimeError("redis unavailable")
        TelegramClient._global_flood_until = 0
        with (
            patch("pyrogram_client.time.monotonic", return_value=10.0),
            patch("pyrogram_client.time.time", return_value=100.0),
        ):
            await client._record_global_floodwait(-5)
        assert TelegramClient._global_flood_until == 11.0
        client.redis_client.eval.assert_awaited_once()
        TelegramClient._global_flood_until = 0

    @pytest.mark.asyncio
    async def test_invoke_guard_sets_no_autosleep_and_is_idempotent(self):
        client = TelegramClient.__new__(TelegramClient)
        client.client = AsyncMock()
        client.client.invoke.return_value = "ok"
        original_invoke = client.client.invoke
        client._invoke_wrapped = False
        client._wait_for_global_floodwait = AsyncMock()
        client._install_global_floodwait_guard()
        wrapped = client.client.invoke
        client._install_global_floodwait_guard()
        assert client.client.invoke is wrapped
        assert await client.client.invoke("request") == "ok"
        client._wait_for_global_floodwait.assert_awaited_once()
        original_invoke.assert_awaited_once_with("request", sleep_threshold=0)

    @pytest.mark.asyncio
    @pytest.mark.parametrize("error_type", [
        Unauthorized, UserDeactivated, AuthKeyUnregistered, SessionExpired, SessionRevoked,
    ])
    async def test_invoke_guard_converts_real_kurigram_session_errors(self, error_type):
        from pyrogram_client import InvalidTelegramSession

        client = TelegramClient.__new__(TelegramClient)
        client.client = AsyncMock()
        client.client.invoke.side_effect = error_type("revoked")
        client.router = None
        client._invoke_wrapped = False
        client._wait_for_global_floodwait = AsyncMock()
        client._install_global_floodwait_guard()

        with pytest.raises(InvalidTelegramSession, match="authorization is invalid"):
            await client.client.invoke("request")


class TestCoverageEdges:
    @pytest.mark.asyncio
    async def test_rich_page_cache_is_bounded_and_evicts_oldest_entry(self):
        from collections import OrderedDict

        client = TelegramClient.__new__(TelegramClient)
        client.client = AsyncMock()
        client._RICH_PAGE_CACHE_MAX = 1
        client._rich_page_text_cache = OrderedDict()
        client.client.invoke.side_effect = [
            MagicMock(webpage=MagicMock(cached_page=None)),
            MagicMock(webpage=MagicMock(cached_page=None)),
            MagicMock(webpage=MagicMock(cached_page=None)),
        ]

        def message(url):
            return SimpleNamespace(text=None, caption=None, web_page=SimpleNamespace(url=url))

        await client._get_rich_page_text(message("https://example.test/one"))
        await client._get_rich_page_text(message("https://example.test/two"))
        assert list(client._rich_page_text_cache) == ["https://example.test/two"]
        await client._get_rich_page_text(message("https://example.test/one"))
        assert client.client.invoke.await_count == 3

    @pytest.mark.asyncio
    async def test_rich_page_cache_does_not_store_oversized_url_or_render(self):
        from collections import OrderedDict
        client = TelegramClient.__new__(TelegramClient)
        client.client = AsyncMock(return_value=None)
        client._RICH_PAGE_CACHE_MAX = 10
        client._rich_page_text_cache = OrderedDict()
        client.client.invoke.return_value = MagicMock(webpage=MagicMock(cached_page=object()))
        with patch("pyrogram_client.render_cached_page", return_value="x" * 8193):
            message = SimpleNamespace(text=None, caption=None,
                                      web_page=SimpleNamespace(url="https://e.test/a"))
            assert len(await client._get_rich_page_text(message)) == 8193
            assert not client._rich_page_text_cache
        message.web_page.url = "https://e.test/" + "x" * 2049
        with patch("pyrogram_client.render_cached_page", return_value="small"):
            assert await client._get_rich_page_text(message) == "small"
        assert not client._rich_page_text_cache

    @pytest.mark.asyncio
    async def test_date_bounded_topic_count_falls_back_to_message_length(self):
        client = TelegramClient.__new__(TelegramClient)
        client.client = AsyncMock()
        client.client.resolve_peer.return_value = MagicMock()
        client.client.invoke.return_value = SimpleNamespace(messages=[1, 2, 3])
        value = await client.get_topic_messages_count(
            123, 42, from_date=datetime(2025, 1, 1, tzinfo=timezone.utc)
        )
        assert value == 3

    @pytest.mark.asyncio
    async def test_no_date_topic_count_handles_empty_messages_without_count(self):
        client = TelegramClient.__new__(TelegramClient)
        client.client = AsyncMock()
        client.client.resolve_peer.return_value = MagicMock()
        client.client.invoke.return_value = SimpleNamespace(messages=[])
        assert await client.get_topic_messages_count(123, 42) == 0

    @pytest.mark.asyncio
    async def test_create_client_cleans_up_partially_connected_client(self):
        import pyrogram_client

        fake = SimpleNamespace(
            connect=AsyncMock(return_value=False),
            client=SimpleNamespace(is_connected=True, stop=AsyncMock()),
        )
        with patch.object(pyrogram_client, "TelegramClient", return_value=fake):
            with pytest.raises(RuntimeError, match="Failed to connect"):
                await pyrogram_client.create_client()
        fake.client.stop.assert_awaited_once()

    @pytest.mark.asyncio
    async def test_create_client_preserves_connect_error_when_cleanup_fails(self):
        import pyrogram_client

        fake = SimpleNamespace(
            connect=AsyncMock(side_effect=RuntimeError("connect failed")),
            client=SimpleNamespace(is_connected=True, stop=AsyncMock(side_effect=OSError("stop failed"))),
        )
        with patch.object(pyrogram_client, "TelegramClient", return_value=fake):
            with pytest.raises(RuntimeError, match="connect failed"):
                await pyrogram_client.create_client()


@pytest.mark.asyncio
@pytest.mark.parametrize("outcome", ["wrong_id", "no_id", "rpc_failure", "flood", "second_parse_failure", "list"])
async def test_history_conversion_recovery_keeps_integrity_and_flood_semantics(outcome):
    client = TelegramClient()
    original_error = ValueError("unparseable fixture")
    replacement = SimpleNamespace(id=12, empty=False, chat=SimpleNamespace(id=101))
    original = SimpleNamespace(id=12)
    client.client = AsyncMock()
    client._convert_message = AsyncMock(side_effect=[original_error, "converted"])
    if outcome == "wrong_id":
        client.client.get_messages.return_value = SimpleNamespace(id=13)
    elif outcome == "no_id":
        original.id = None
    elif outcome == "rpc_failure":
        client.client.get_messages.side_effect = RuntimeError("fixture")
    elif outcome == "flood":
        client.client.get_messages.side_effect = FloodWait(5)
        with pytest.raises(FloodWait):
            await client._convert_history_batch_with_refetch(101, [original], [0], None)
        client.client.get_messages.assert_awaited_once_with(101, [12])
        return
    elif outcome == "second_parse_failure":
        client.client.get_messages.return_value = replacement
        client._convert_message.side_effect = [original_error, TypeError("fixture")]
    else:
        client.client.get_messages.return_value = [SimpleNamespace(id=13), replacement]
        assert await client._convert_history_batch_with_refetch(101, [original], [0], None) == [
            ("converted", None),
        ]
        client.client.get_messages.assert_awaited_once_with(101, [12])
        return

    outcomes = await client._convert_history_batch_with_refetch(101, [original], [0], None)
    assert outcomes == [(None, original_error)]
    if outcome == "no_id":
        client.client.get_messages.assert_not_awaited()
    else:
        client.client.get_messages.assert_awaited_once_with(101, [12])


class TestNumericDialogBudget:
    @staticmethod
    def worker(redis_client):
        from pyrogram.errors import PeerIdInvalid

        worker = TelegramClient()
        worker.is_connected = True
        worker.redis_client = redis.Redis(unix_socket_path=str(redis_client.socket_path))
        worker.client = MagicMock()
        worker.client.get_chat = AsyncMock(side_effect=PeerIdInvalid("fixture"))

        async def dialogs(**_kwargs):
            if False:
                yield

        worker.client.get_dialogs.side_effect = dialogs
        worker._RESOLVE_FALLBACK_DELAY_SECONDS = 0
        return worker

    @pytest.mark.asyncio
    async def test_only_final_miss_is_cached_and_scoped_to_session(self, monkeypatch, redis_client):
        worker = self.worker(redis_client)
        monkeypatch.setattr("pyrogram_client.settings.TELEGRAM_SESSION_STRING", "fixture-session")
        try:
            for _ in range(5):
                assert await worker._resolve_numeric_chat_id(141) == (False, None, "CHAT_NOT_ACCESSIBLE")
            assert worker.client.get_dialogs.call_count == 1
            keys = await worker.redis_client.keys("tg:numeric_miss:*")
            assert len(keys) == 1
            assert await worker.redis_client.ttl(keys[0]) in (599, 600)
            assert b"fixture-session" not in keys[0]
            monkeypatch.setattr("pyrogram_client.settings.TELEGRAM_SESSION_STRING", "rotated-fixture")
            await worker._resolve_numeric_chat_id(141)
            assert worker.client.get_dialogs.call_count == 2
        finally:
            await worker.redis_client.aclose()

    @pytest.mark.asyncio
    async def test_scan_budget_does_not_label_unknown_peer_as_inaccessible(self, monkeypatch, redis_client):
        worker = self.worker(redis_client)
        now = [1000.0]
        monkeypatch.setattr("pyrogram_client.time.monotonic", lambda: now[0])
        monkeypatch.setattr("pyrogram_client.settings.TELEGRAM_SESSION_STRING", "fixture-session")
        try:
            for ident in range(100, 106):
                assert (await worker._resolve_numeric_chat_id(ident))[2] == "CHAT_NOT_ACCESSIBLE"
            assert await worker._resolve_numeric_chat_id(106) == (False, None, "UNKNOWN")
            assert worker.client.get_dialogs.call_count == 6
            now[0] += 3600
            assert (await worker._resolve_numeric_chat_id(106))[2] == "CHAT_NOT_ACCESSIBLE"
            assert worker.client.get_dialogs.call_count == 7
        finally:
            await worker.redis_client.aclose()

    @pytest.mark.asyncio
    async def test_dialog_transport_failure_is_not_cached(self, monkeypatch, redis_client):
        worker = self.worker(redis_client)
        monkeypatch.setattr("pyrogram_client.settings.TELEGRAM_SESSION_STRING", "fixture-session")
        try:
            worker.client.get_chat.side_effect = TimeoutError()
            await worker._resolve_numeric_chat_id(141)
            await worker._resolve_numeric_chat_id(141)
            assert worker.client.get_dialogs.call_count == 2
            assert not await worker.redis_client.keys("tg:numeric_miss:*")
        finally:
            await worker.redis_client.aclose()


@pytest.mark.asyncio
@pytest.mark.parametrize("route", ["canonical", "raw"])
async def test_numeric_export_cannot_follow_a_reassigned_public_username(route):
    requested_id = -1001234567890
    unrelated_id = -1001234567891
    client = TelegramClient()
    client.client = AsyncMock()
    client.redis_client = AsyncMock()
    client.redis_client.get.return_value = "former_public_name"
    client.client.invoke.return_value = SimpleNamespace(chats=[
        SimpleNamespace(id=1234567890, username="former_public_name"),
    ])
    client.client.get_chat.return_value = SimpleNamespace(
        id=unrelated_id, title="Another channel", username="former_public_name", type="channel",
    )

    if route == "canonical":
        result = await client._resolve_via_canonical_mapping(requested_id)
    else:
        result, _ = await client._resolve_via_raw_channel(requested_id, None)

    client.client.get_chat.assert_awaited_once_with("former_public_name")
    assert result == (False, None, "CHAT_NOT_ACCESSIBLE")
    client.redis_client.set.assert_not_awaited()


@pytest.mark.parametrize("operation", [
    "date_count", "topic_count", "topic_name", "dialog", "raw", "canonical", "article", "refetch",
])
async def test_guarded_revocation_escapes_optional_rpc(operation):
    from pyrogram_client import InvalidTelegramSession

    client = TelegramClient()
    client.client = AsyncMock()
    client.client.invoke.side_effect = SessionRevoked("test")
    client._install_global_floodwait_guard()
    client.client.get_chat = client.client.get_messages = client.client.invoke
    chat_id = -1001234567890
    client.redis_client = AsyncMock()
    client.redis_client.get.return_value = b"public"
    client.router = AsyncMock()

    with pytest.raises(InvalidTelegramSession):
        if operation == "date_count":
            await client.get_messages_count(chat_id, from_date=datetime.now(timezone.utc))
        elif operation == "topic_count":
            await client.get_messages_count(chat_id, topic_id=42)
        elif operation == "topic_name":
            await client.get_topic_name(chat_id, 42)
        elif operation == "dialog":
            client.client.get_dialogs = MagicMock(return_value=AsyncMock())
            await client._resolve_numeric_chat_id(chat_id)
        elif operation == "raw":
            await client._resolve_via_raw_channel(chat_id, None)
        elif operation == "canonical":
            client._reserve_dialog_sync = lambda: False
            await client._resolve_numeric_chat_id(123)
        elif operation == "article":
            message = SimpleNamespace(id=1, web_page=SimpleNamespace(url="https://example.org"))
            await client._convert_history_batch_with_refetch(chat_id, [message], [0], None)
        else:
            client._convert_message = AsyncMock(side_effect=ValueError("failed conversion"))
            await client._convert_history_batch_with_refetch(chat_id, [SimpleNamespace(id=1)], [0], None)
    client.router.check.assert_awaited_once()
    client.redis_client.set.assert_not_awaited()
