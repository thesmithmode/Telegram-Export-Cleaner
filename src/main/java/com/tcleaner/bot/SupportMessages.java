package com.tcleaner.bot;

import com.tcleaner.ai.AiProviders;
import com.tcleaner.core.BotLanguage;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.InlineKeyboardMarkup;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardButton;
import org.telegram.telegrambots.meta.api.objects.replykeyboard.buttons.InlineKeyboardRow;

@Service
public class SupportMessages {
    public record Entry(long id, String source, Integer report, String text, String status, long created) {}
    private final JdbcTemplate db;
    private final ObjectProvider<BotMessenger> bots;
    private final BotI18n i18n;
    private final long admin;

    SupportMessages(JdbcTemplate db, ObjectProvider<BotMessenger> bots, BotI18n i18n,
                    @Value("${dashboard.auth.admin.telegram-id:0}") long admin) {
        this.db = db;
        this.bots = bots;
        this.i18n = i18n;
        this.admin = admin;
    }

    public List<Entry> history(long owner, long before) {
        return db.query("""
                SELECT id,source,report_id,body,status,created FROM support_messages
                WHERE owner=? AND id<? ORDER BY id DESC LIMIT 50
                """, (r,i) -> new Entry(r.getLong(1), r.getString(2), (Integer) r.getObject(3),
                r.getString(4), r.getString(5), r.getLong(6)), owner, before);
    }

    public void incoming(long owner, String text) {
        String request = UUID.randomUUID().toString();
        // Retry a transient SQLite failure once with the same key, including an ambiguous commit.
        try {
            recordIncoming(owner, text, request);
        } catch (org.springframework.dao.TransientDataAccessException busy) {
            recordIncoming(owner, text, request);
        }
    }

    private void recordIncoming(long owner, String text, String request) {
        db.update("""
                INSERT INTO support_messages(request_id,owner,source,body,status)
                VALUES(?,?,'user',?,'RECEIVED') ON CONFLICT(request_id) DO NOTHING
                """, request, owner, text);
    }

    record Pending(long owner, Integer report, String text) {}

    void remember(long actor, String token, long owner, Integer report, String body) {
        db.update("""
                INSERT INTO support_prompts(actor,token,owner,report_id,body)
                VALUES(?,?,?,?,?)
                """, actor, token, owner, report, body);
    }

    Pending take(long actor, String token) {
        // SQLite serializes the claim, including across restarts and duplicate callbacks.
        return db.query("""
                DELETE FROM support_prompts WHERE actor=? AND token=? AND expires>unixepoch()
                RETURNING owner,report_id,body
                """, r -> r.next() ? new Pending(r.getLong(1), (Integer) r.getObject(2), r.getString(3)) : null,
                actor, token);
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 60000)
    void purgeExpired() {
        db.update("DELETE FROM support_prompts WHERE expires<=unixepoch()");
    }

    String recipient(long owner) {
        if (owner <= 0 || owner == admin) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return db.query("SELECT username FROM bot_users WHERE bot_user_id=?", r -> {
            if (!r.next()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
            String name = r.getString(1);
            return (name == null || name.isBlank() ? "" : "@" + name + " · ") + "ID " + owner;
        }, owner);
    }

    public String send(long owner, UUID request, String text, String source, Integer report) {
        recipient(owner);
        if (text == null || text.isBlank() || text.length() > 4096 || AiProviders.recognizableKey(text)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        var bot = bots.getIfAvailable();
        if (bot == null) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        var lang = db.query("SELECT language FROM bot_users WHERE bot_user_id=?",
                r -> r.next() ? BotLanguage.fromCode(r.getString(1)).orElse(BotLanguage.EN) : BotLanguage.EN, owner);
        var button = InlineKeyboardButton.builder().text(i18n.msg(lang, "bot.ai.reply_button"))
                .callbackData("contact:reply").build();
        var markup = InlineKeyboardMarkup.builder().keyboardRow(new InlineKeyboardRow(button)).build();
        // Commit before touching Telegram. An ambiguous response must never replay a send.
        int claimed = db.update("""
                INSERT INTO support_messages(request_id,owner,source,report_id,body,status)
                VALUES(?,?,?,?,?,'UNKNOWN') ON CONFLICT(request_id) DO NOTHING
                """, request.toString(), owner, source, report, text);
        if (claimed == 0) {
            return db.query("SELECT status FROM support_messages WHERE request_id=? AND owner=? AND body=?",
                    r -> {
                        if (!r.next()) throw new ResponseStatusException(HttpStatus.CONFLICT);
                        return r.getString(1);
                    }, request.toString(), owner, text);
        }
        String status = switch (bot.trySendWithKeyboardOutcome(owner, text, markup)) {
            case DELIVERED -> "SENT";
            case RECIPIENT_UNREACHABLE -> "UNREACHABLE";
            case PERMANENT_FAILURE -> "REJECTED";
            case RETRYABLE_FAILURE -> "UNKNOWN";
        };
        db.update("UPDATE support_messages SET status=? WHERE request_id=?", status, request.toString());
        return status;
    }
}
