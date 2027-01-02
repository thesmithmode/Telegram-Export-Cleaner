
from datetime import datetime
from pyrogram import enums, types

from json_converter import MessageConverter
from models import ExportedMessage

class TestUserDisplayName:

    def test_user_with_first_and_last_name(self):
        user = types.User(id=123, first_name="John", last_name="Doe")
        result = MessageConverter.get_user_display_name(user)
        assert result == "John Doe"

    def test_user_with_only_first_name(self):
        user = types.User(id=123, first_name="John")
        result = MessageConverter.get_user_display_name(user)
        assert result == "John"

    def test_user_with_only_username(self):
        user = types.User(id=123, username="johndoe")
        result = MessageConverter.get_user_display_name(user)
        assert result == "@johndoe"

    def test_user_with_only_id(self):
        user = types.User(id=123)
        result = MessageConverter.get_user_display_name(user)
        assert result == "ID:123"

    def test_none_user(self):
        result = MessageConverter.get_user_display_name(None)
        assert result is None

class TestEntityConversion:

    def test_pre_language_and_custom_emoji_id_reach_delivery_json(self):
        from java_client import JavaBotClient

        pre = types.MessageEntity(type=enums.MessageEntityType.PRE, offset=0,
                                  length=4, language="python")
        emoji = types.MessageEntity(type=enums.MessageEntityType.CUSTOM_EMOJI, offset=4,
                                    length=2, custom_emoji_id=987654321)
        entities = MessageConverter.convert_entities([pre, emoji])
        assert entities[0].language == "python"
        assert entities[1].custom_emoji_id == 987654321
        cached = ExportedMessage(id=1, type="message", date="2026-01-01T00:00:00",
                                 text="code🙂", text_entities=entities)
        restored = ExportedMessage.model_validate_json(cached.model_dump_json())
        transformed = JavaBotClient._transform_entities(
            restored.text,
            [entity.model_dump(exclude_none=True) for entity in restored.text_entities],
        )
        assert transformed == [
            {"type": "pre", "text": "code", "language": "python"},
            {"type": "custom_emoji", "text": "🙂", "document_id": 987654321},
        ]

    def test_single_bold_entity(self):
        entity = types.MessageEntity(type=enums.MessageEntityType.BOLD, offset=0, length=4)
        result = MessageConverter.convert_entities([entity])

        assert len(result) == 1
        assert result[0].type == "bold"
        assert result[0].offset == 0
        assert result[0].length == 4

    def test_multiple_entities(self):
        bold = types.MessageEntity(type=enums.MessageEntityType.BOLD, offset=0, length=4)
        link = types.MessageEntity(type=enums.MessageEntityType.URL, offset=5, length=10)
        result = MessageConverter.convert_entities([bold, link])

        assert len(result) == 2
        assert result[0].type == "bold"
        assert result[1].type == "link"

    def test_text_link_entity(self):
        entity = types.MessageEntity(type=enums.MessageEntityType.TEXT_LINK, offset=0,
                                     length=4, url="https://example.com")
        result = MessageConverter.convert_entities([entity])

        assert len(result) == 1
        assert result[0].type == "text_link"
        assert result[0].url == "https://example.com"

    def test_empty_entities_list(self):
        result = MessageConverter.convert_entities([])
        assert result is None

    def test_none_entities(self):
        result = MessageConverter.convert_entities(None)
        assert result is None

def photo_attachment():
    return types.Photo(file_id="photo", file_unique_id="unique", width=1024, height=768,
                       file_size=4096, date=datetime(2025, 6, 24, 15, 31))


class TestMediaTypeDetection:

    def test_photo_detection(self):
        media = photo_attachment()
        result = MessageConverter.get_media_type(media)
        assert result == "photo"

    def test_video_detection(self):
        media = types.Video(file_id="video", file_unique_id="unique", width=320, height=180,
                            codec="h264", duration=8)
        result = MessageConverter.get_media_type(media)
        assert result == "video"

    def test_audio_detection(self):
        media = types.Audio(file_id="audio", file_unique_id="unique", duration=30)
        result = MessageConverter.get_media_type(media)
        assert result == "audio"

    def test_document_detection(self):
        media = types.Document(file_id="document", file_unique_id="unique")
        result = MessageConverter.get_media_type(media)
        assert result == "document"

    def test_none_media(self):
        result = MessageConverter.get_media_type(None)
        assert result is None

    def test_unknown_media_type(self):
        media = types.User(id=123)
        result = MessageConverter.get_media_type(media)
        assert result is None

class TestMessageConversion:

    def test_kurigram_video_uses_the_attachment_not_the_media_enum(self):
        from message_cache import MessageCache

        video = types.Video(file_id="file", file_unique_id="unique", width=320, height=180,
                            codec="h264", duration=8.25, file_name="clip.mp4")
        message = types.Message(id=1, media=enums.MessageMediaType.VIDEO, video=video, caption="Caption")
        result = MessageConverter.convert_message(message)
        assert result.text == "Caption"
        assert (result.media_type, result.video) == ("video", "clip.mp4")
        assert (result.width, result.height, result.duration) == (320, 180, 8.25)
        assert MessageCache._deserialize(MessageCache._serialize(result)) == result
        message.video = None
        assert MessageConverter.convert_message(message).text == "Caption"

    def test_kurigram_channel_and_forward_attribution(self):

        sender = types.Chat(id=-1000000000001, type=enums.ChatType.CHANNEL, title="News")
        origin = types.Chat(id=-1000000000002, type=enums.ChatType.CHANNEL, title="Source")
        message = types.Message(id=1, sender_chat=sender, text="Post",
                                forward_origin=types.MessageOriginChannel(chat=origin, message_id=3))
        result = MessageConverter.convert_message(message)
        assert result.from_user == "News"
        assert result.from_id == {"peer_type": "channel", "peer_id": sender.id}
        assert result.forward_from == "Source"
        assert result.text == "Post"

    def test_kurigram_forwarded_user_and_hidden_name(self):
        from pyrogram import types

        date = datetime(2026, 4, 17, 15, 30)
        sender = types.User(id=2, first_name="Alice")
        for origin, expected in (
            (types.MessageOriginUser(date=date, sender_user=sender), "Alice"),
            (types.MessageOriginHiddenUser(date=date, sender_user_name="Alias"), "Alias"),
        ):
            result = MessageConverter.convert_message(types.Message(id=1, text="Hi", forward_origin=origin))
            assert result.forward_from == expected
            assert result.forward_date == date.isoformat()

    def test_simple_text_message(self):
        message = types.Message(
            id=123,
            date=datetime(2025, 6, 24, 15, 29, 46),
            text="Hello world",
            from_user=types.User(id=456, first_name="John", last_name="Doe"),
        )
        result = MessageConverter.convert_message(message)

        assert result.id == 123
        assert result.type == "message"
        assert result.date == "2025-06-24T15:29:46"
        assert result.text == "Hello world"
        assert result.from_user == "John Doe"
        assert result.from_id == {"peer_type": "user", "peer_id": 456}

    def test_message_with_entities(self):
        message = types.Message(
            id=124,
            date=datetime(2025, 6, 24, 15, 30, 0),
            text="Bold text",
            entities=[types.MessageEntity(type=enums.MessageEntityType.BOLD, offset=0, length=4)],
        )
        result = MessageConverter.convert_message(message)

        assert result.text_entities is not None
        assert len(result.text_entities) == 1
        assert result.text_entities[0].type == "bold"

    def test_message_with_photo(self):
        photo = photo_attachment()
        photo.file_name = "photo_123.jpg"
        message = types.Message(
            id=125,
            date=datetime(2025, 6, 24, 15, 31, 0),
            text="Check photo",
            media=enums.MessageMediaType.PHOTO,
            photo=photo,
        )
        result = MessageConverter.convert_message(message)

        assert result.media_type == "photo"
        assert result.photo == "photo_123.jpg"
        assert result.width == 1024
        assert result.height == 768

    def test_message_with_forward(self):
        message = types.Message(
            id=126,
            date=datetime(2025, 6, 24, 15, 32, 0),
            text="Interesting",
            forward_origin=types.MessageOriginUser(
                date=datetime(2025, 6, 24, 14, 0), sender_user=types.User(id=789, first_name="Alice"),
            ),
        )
        result = MessageConverter.convert_message(message)

        assert result.forward_from == "Alice"
        assert result.forward_date == "2025-06-24T14:00:00"

    def test_message_with_edit(self):
        message = types.Message(
            id=127,
            date=datetime(2025, 6, 24, 15, 33, 0),
            text="Updated text",
            edit_date=datetime(2025, 6, 24, 15, 34, 0),
        )
        result = MessageConverter.convert_message(message)

        assert result.edited is True
        assert result.edit_date == "2025-06-24T15:34:00"

    def test_message_with_reply(self):
        message = types.Message(
            id=128,
            date=datetime(2025, 6, 24, 15, 35, 0),
            text="Reply text",
            reply_to_message_id=127,
        )
        result = MessageConverter.convert_message(message)

        assert result.reply_to_message_id == 127

    def test_message_without_text(self):
        message = types.Message(
            id=129,
            date=datetime(2025, 6, 24, 15, 36, 0),
        )
        result = MessageConverter.convert_message(message)

        assert result.text == ""

    def test_rich_page_text_is_used_only_as_empty_message_fallback(self):
        message = types.Message(
            id=129,
            date=datetime(2025, 6, 24, 15, 36, 0),
        )
        result = MessageConverter.convert_message(message, rich_page_text="Rich article")

        assert result.text == "Rich article"

    def test_normal_text_wins_over_rich_page_fallback(self):
        message = types.Message(
            id=129,
            date=datetime(2025, 6, 24, 15, 36, 0),
            text="Existing text",
        )
        result = MessageConverter.convert_message(message, rich_page_text="Duplicate article")

        assert result.text == "Existing text"

    def test_media_message_with_caption(self):
        message = types.Message(
            id=130,
            date=datetime(2025, 6, 24, 15, 37, 0),
            caption="Подпись к фото",
            media=enums.MessageMediaType.PHOTO,
            photo=photo_attachment(),
        )
        result = MessageConverter.convert_message(message)

        assert result.text == "Подпись к фото"
        assert result.media_type == "photo"

    def test_media_message_without_caption(self):
        message = types.Message(
            id=131,
            date=datetime(2025, 6, 24, 15, 38, 0),
            media=enums.MessageMediaType.PHOTO,
            photo=photo_attachment(),
        )
        result = MessageConverter.convert_message(message)

        assert result.text == ""
        assert result.media_type == "photo"

    def test_media_message_with_caption_entities(self):
        message = types.Message(
            id=132,
            date=datetime(2025, 6, 24, 15, 39, 0),
            caption="Жирный текст",
            caption_entities=[types.MessageEntity(type=enums.MessageEntityType.BOLD, offset=0, length=7)],
            media=enums.MessageMediaType.PHOTO,
            photo=photo_attachment(),
        )
        result = MessageConverter.convert_message(message)

        assert result.text == "Жирный текст"
        assert result.text_entities is not None
        assert len(result.text_entities) == 1
        assert result.text_entities[0].type == "bold"

    def test_text_message_ignores_caption(self):
        message = types.Message(
            id=133,
            date=datetime(2025, 6, 24, 15, 40, 0),
            text="Обычный текст",
            caption="Этот caption должен быть проигнорирован",
        )
        result = MessageConverter.convert_message(message)

        assert result.text == "Обычный текст"

    def test_convert_messages_batch(self):
        messages = [
            types.Message(id=100 + i, date=datetime(2025, 6, 24, 15, 30), text=f"Message {i}")
            for i in range(3)
        ]
        result = MessageConverter.convert_messages(messages)

        assert len(result) == 3
        assert result[0].id == 100
        assert result[1].id == 101
        assert result[2].id == 102

    def test_convert_messages_with_error_skips(self):
        good_msg = types.Message(id=100, date=datetime(2025, 6, 24, 15, 30), text="Good")
        bad_msg = types.Message(id=101, date="invalid date", text="Bad")
        result = MessageConverter.convert_messages([good_msg, bad_msg])

        # Should only have the good message
        assert len(result) == 1
        assert result[0].id == 100

class TestExportedMessageModel:

    def test_model_creation(self):
        msg = ExportedMessage(
            id=123,
            type="message",
            date="2025-06-24T15:29:46",
            text="Hello"
        )

        assert msg.id == 123
        assert msg.type == "message"
        assert msg.date == "2025-06-24T15:29:46"
        assert msg.text == "Hello"

    def test_model_json_serialization(self):
        msg = ExportedMessage(
            id=123,
            type="message",
            date="2025-06-24T15:29:46",
            text="Hello"
        )

        json_data = msg.model_dump()

        assert json_data["id"] == 123
        assert json_data["text"] == "Hello"

    def test_model_optional_fields(self):
        msg = ExportedMessage(
            id=123,
            type="message",
            date="2025-06-24T15:29:46"
        )

        assert msg.text == ""
        assert msg.from_user is None
        assert msg.media_type is None
