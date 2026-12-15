package com.teamplemate.meeting.entity;

/** 안건이 어디서 왔는가(ERD meeting_agenda_items.source_kind). */
public enum AgendaSourceKind {
    MANUAL, DEFERRED_DECISION, BLOCKED_TASK, MILESTONE, DEVIL_CARD, UNASSIGNED_TASKS
}
