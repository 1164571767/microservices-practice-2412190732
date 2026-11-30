CREATE TABLE appointment_event_outbox (
    appointment_id CHAR(36) NOT NULL PRIMARY KEY,
    payload TEXT NOT NULL,
    next_attempt_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
) ENGINE=InnoDB;

CREATE INDEX idx_appointment_event_outbox_due
    ON appointment_event_outbox (next_attempt_at, appointment_id);
