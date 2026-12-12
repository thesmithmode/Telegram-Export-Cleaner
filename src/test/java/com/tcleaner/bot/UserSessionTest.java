package com.tcleaner.bot;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("UserSession")
class UserSessionTest {

    @Test
    void acceptedRangeCannotBeReopenedByAnotherTaskOrAfterTwoHours() {
        var session = new UserSession();
        session.setChatId("channel_a");
        session.setTopicId(371);
        session.rememberPanel(7);
        session.accepted("task1");
        var now = java.time.Instant.now();
        assertThat(session.panelId()).isZero();
        session.restoreLast("task2", now);
        assertThat(session.getChatId()).isNull();
        session.restoreLast("task1", now.plusSeconds(7200));
        assertThat(session.getChatId()).isNull();
        assertThat(session.getState()).isEqualTo(UserSession.State.IDLE);
    }

    @Test
    void explicitRecoveryIsAvailableBeforeExpiryWithoutReusingTheTaskMessage() {
        var session = new UserSession();
        session.setChatId("channel_a");
        session.setTopicId(371);
        session.rememberPanel(7);
        session.accepted("task1");
        session.reset();
        session.restoreLast(null, java.time.Instant.now());
        assertThat(session.getChatId()).isNull();
        session.restoreLast("task1", java.time.Instant.now().plusSeconds(3600));
        assertThat(session.getChatId()).isEqualTo("channel_a");
        assertThat(session.getTopicId()).isEqualTo(371);
        assertThat(session.panelId()).isZero();
        assertThat(session.getState()).isEqualTo(UserSession.State.AWAITING_DATE_CHOICE);
    }

    @Test
    @DisplayName("topicId по умолчанию null")
    void topicIdDefaultsToNull() {
        UserSession session = new UserSession();
        assertThat(session.getTopicId()).isNull();
    }

    @Test
    @DisplayName("setTopicId / getTopicId работают")
    void setAndGetTopicId() {
        UserSession session = new UserSession();
        session.setTopicId(148220);
        assertThat(session.getTopicId()).isEqualTo(148220);
    }

    @Test
    @DisplayName("setTopicId(null) обнуляет значение")
    void setTopicIdToNull() {
        UserSession session = new UserSession();
        session.setTopicId(123);
        session.setTopicId(null);
        assertThat(session.getTopicId()).isNull();
    }

    @Test
    @DisplayName("reset() обнуляет topicId")
    void resetClearsTopicId() {
        UserSession session = new UserSession();
        session.setTopicId(999);
        session.reset();
        assertThat(session.getTopicId()).isNull();
    }

    @Test
    @DisplayName("setTopicId() обновляет lastAccess")
    void setTopicIdTouchesLastAccess() {
        UserSession session = new UserSession();
        var before = session.getLastAccess();
        session.setTopicId(456);
        assertThat(session.getLastAccess()).isAfterOrEqualTo(before);
    }
}
