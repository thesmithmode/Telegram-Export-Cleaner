package com.tcleaner.bot;

import java.time.Instant;
import java.util.UUID;

public class UserSession {

    public enum State {
        IDLE,
        AWAITING_TARGET,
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

    synchronized void detachPanel() {
        panelId = 0;
    }

    synchronized int panelId() {
        return panelId;
    }

    synchronized void rememberPanel(Integer messageId) {
        if (messageId != null && messageId > 0) {
            panelId = messageId;
        }
    }

    private record LastExport(String taskId, String chatId, String display, Integer topicId,
                              String fromDate, String toDate, Instant expiresAt) { }

    private LastExport lastExport;
    private boolean justAccepted;

    synchronized void accepted(String taskId) {
        lastExport = new LastExport(taskId, chatId, chatDisplay, topicId, fromDate, toDate,
                Instant.now().plus(java.time.Duration.ofHours(2)));
        reset();
        justAccepted = true;
    }

    synchronized void restoreLast(String taskId, Instant now) {
        if (lastExport != null && !now.isBefore(lastExport.expiresAt())) {
            lastExport = null;
        }
        // Never replace a newer draft, or attach a failed task button to another task.
        if (state != State.IDLE || lastExport == null || feedbackReplyId > 0
                || (taskId == null ? !justAccepted : !lastExport.taskId().equals(taskId))) {
            return;
        }
        chatId = lastExport.chatId();
        chatDisplay = lastExport.display();
        topicId = lastExport.topicId();
        fromDate = lastExport.fromDate();
        toDate = lastExport.toDate();
        setState(State.AWAITING_DATE_CHOICE);
    }

    static final String GENERAL_SUPPORT = "support:general";
    private int feedbackReplyId;
    private String billingAction;

    synchronized void expectBilling(int messageId, String action) {
        expectFeedback(messageId);
        billingAction = action;
    }

    synchronized String billingAction() {
        return billingAction;
    }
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

    // Support reuses the menu message. Only a separate ForceReply prompt may be deleted.
    synchronized boolean leaveSupportPanel() {
        if (!"billing:support".equals(billingAction) && !GENERAL_SUPPORT.equals(billingAction)) return false;
        feedbackReplyId = 0;
        billingAction = null;
        return true;
    }

    synchronized int resetAndTakePrompt() {
        int prompt = leaveSupportPanel() ? 0 : feedbackReplyId;
        reset();
        return prompt;
    }

    synchronized boolean isFeedbackReply(Integer messageId) {
        return feedbackReplyId > 0 && Integer.valueOf(feedbackReplyId).equals(messageId);
    }

    synchronized boolean awaitingFeedback() {
        return feedbackReplyId > 0;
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
        this.justAccepted = false;
        this.panelId = 0;
        this.feedbackReplyId = 0;
        this.billingAction = null;
        this.chatId = null;
        this.chatDisplay = null;
        this.topicId = null;
        this.fromDate = null;
        this.toDate = null;
        this.lastAccess = Instant.now();
    }
}
