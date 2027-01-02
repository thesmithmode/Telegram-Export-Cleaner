
import pytest

from models import ExportRequest, ExportedMessage, MessageEntity

@pytest.fixture
def sample_export_request():
    return ExportRequest(
        task_id="export_test_12345",
        user_id=123456789,
        chat_id=-1001234567890,
        limit=1000,
        offset_id=0,
        from_date="2025-01-01T00:00:00",
        to_date="2025-12-31T23:59:59"
    )

@pytest.fixture
def sample_export_request_with_topic():
    return ExportRequest(
        task_id="export_topic_12345",
        user_id=123456789,
        chat_id=-1001234567890,
        topic_id=148220,
        limit=1000,
        offset_id=0,
        from_date="2025-01-01T00:00:00",
        to_date="2025-12-31T23:59:59"
    )

@pytest.fixture
def sample_exported_message():
    return ExportedMessage(
        id=123,
        type="message",
        date="2025-06-24T15:29:46",
        text="Hello world",
        from_user="John Doe",
        from_id={"peer_type": "user", "peer_id": 456}
    )

@pytest.fixture
def sample_message_entity():
    return MessageEntity(
        type="bold",
        offset=0,
        length=5
    )

@pytest.fixture
def url_message_entity():
    return MessageEntity(
        type="text_link",
        offset=0,
        length=7,
        url="https://example.com"
    )

@pytest.fixture
def mention_message_entity():
    return MessageEntity(
        type="text_mention",
        offset=0,
        length=4,
        user_id=123456789
    )
