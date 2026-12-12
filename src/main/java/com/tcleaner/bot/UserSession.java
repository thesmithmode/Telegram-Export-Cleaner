package com.tcleaner.bot;

import java.time.Instant;
import java.util.UUID;

public class UserSession {

    public enum State {
        IDLE,
        AWAITING_DATE_CHOICE,
        AWAITING_FROM_DATE,
        AWAITING_TO_DATE,
        AWAITING_RETRY
    }

    // A new token for each prompt also invalidates old cards after Back or a restart.
    private String promptToken = UUID.randomUUID().toString();

    synchronized String bind(String action) {
        return action + ":" + promptToken;
    }

    private State state = State.IDLE;
    private String retryPreset;

    synchronized void offerRetry(String preset) {
        setState(State.AWAITING_RETRY);
        retryPreset = preset;
    }

    synchronized String retryPreset() {
        return retryPreset;
    }

    // A task status is never a draft panel: the notifier still owns that message.
    private int panelId;

    synchronized int panelId() {
        return panelId;
    }

    synchronized void rememberPanel(Integer messageId) {
        if (messageId != null && messageId > 0) {
            panelId = messageId;
        }
    }

    private int feedbackReplyId;
    private String chatId;
    private String chatDisplay;
    private Integer topicId;
    private String fromDate;
    private String toDate;
    private Instant lastAccess = Instant.now();

    synchronized void expectFeedback(int messageId) {
        feedbackReplyId = messageId;
        touch();
    }

    synchronized boolean isFeedbackReply(Integer messageId) {
        return feedbackReplyId > 0 && Integer.valueOf(feedbackReplyId).equals(messageId);
    }

    public synchronized State getState() {
        return state;
    }

    public synchronized void setState(State state) {
        promptToken = UUID.randomUUID().toString();
        retryPreset = null;
        this.state = state;
        touch();
    }

    public synchronized String getChatId() {
        return chatId;
    }

    public synchronized void setChatId(String chatId) {
        this.chatId = chatId;
        touch();
    }

    public synchronized String getChatDisplay() {
        return chatDisplay;
    }

    public synchronized void setChatDisplay(String chatDisplay) {
        this.chatDisplay = chatDisplay;
        touch();
    }

    public synchronized Integer getTopicId() {
        return topicId;
    }

    public synchronized void setTopicId(Integer topicId) {
        this.topicId = topicId;
        touch();
    }

    public synchronized String getFromDate() {
        return fromDate;
    }

    public synchronized void setFromDate(String fromDate) {
        this.fromDate = fromDate;
        touch();
    }

    public synchronized String getToDate() {
        return toDate;
    }

    public synchronized void setToDate(String toDate) {
        this.toDate = toDate;
        touch();
    }

    public synchronized Instant getLastAccess() {
        return lastAccess;
    }

    public synchronized void touch() {
        this.lastAccess = Instant.now();
    }

    public synchronized void reset() {
        setState(State.IDLE);
        this.panelId = 0;
        this.feedbackReplyId = 0;
        this.chatId = null;
        this.chatDisplay = null;
        this.topicId = null;
        this.fromDate = null;
        this.toDate = null;
        this.lastAccess = Instant.now();
    }
}
