package com.zjgsu.sfy.integration;

import com.zjgsu.sfy.appointment.AppointmentBooked;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import tools.jackson.databind.ObjectWriter;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.json.JsonMapper;

@Component
@ConditionalOnProperty(name = "petcare.messaging.appointments.enabled", havingValue = "true")
class AppointmentEventOutbox {

  private final JdbcTemplate jdbc;
  private final ObjectWriter json;

  AppointmentEventOutbox(JdbcTemplate jdbc, JsonMapper mapper) {
    this.jdbc = jdbc;
    this.json = mapper.writer().without(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS);
  }

  @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
  public void record(AppointmentBooked event) {
    jdbc.update(
        "INSERT INTO appointment_event_outbox (appointment_id, payload) VALUES (?, ?)",
        event.appointmentId().toString(),
        json.writeValueAsString(event));
  }

  List<PendingEvent> due() {
    return jdbc.query(
        """
        SELECT appointment_id, payload FROM appointment_event_outbox
        WHERE next_attempt_at <= CURRENT_TIMESTAMP(6)
        ORDER BY next_attempt_at, appointment_id LIMIT 10
        """,
        (row, index) ->
            new PendingEvent(row.getString("appointment_id"), row.getString("payload")));
  }

  void complete(String appointmentId) {
    jdbc.update("DELETE FROM appointment_event_outbox WHERE appointment_id = ?", appointmentId);
  }

  void retryLater(String appointmentId) {
    jdbc.update(
        "UPDATE appointment_event_outbox SET next_attempt_at = ? WHERE appointment_id = ?",
        Timestamp.from(Instant.now().plusSeconds(10)),
        appointmentId);
  }

  record PendingEvent(String appointmentId, String payload) {}
}
