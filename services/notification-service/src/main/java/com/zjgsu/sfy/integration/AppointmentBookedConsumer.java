package com.zjgsu.sfy.integration;

import com.zjgsu.sfy.appointment.AppointmentBooked;
import com.zjgsu.sfy.notification.service.listener.AppointmentNotificationListener;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

@Component
@ConditionalOnProperty(name = "petcare.messaging.appointments.enabled", havingValue = "true")
class AppointmentBookedConsumer {

  private static final Logger log = LoggerFactory.getLogger(AppointmentBookedConsumer.class);

  private final JsonMapper json;
  private final AppointmentNotificationListener notifications;

  AppointmentBookedConsumer(JsonMapper json, AppointmentNotificationListener notifications) {
    this.json = json;
    this.notifications = notifications;
  }

  @RabbitListener(queues = AppointmentMessagingConfiguration.BOOKING_QUEUE)
  public void receive(Message message) {
    String messageId = message.getMessageProperties().getMessageId();
    try {
      AppointmentBooked event = json.readValue(message.getBody(), AppointmentBooked.class);
      if (event == null
          || event.appointmentId() == null
          || !event.appointmentId().toString().equals(messageId)
          || event.petId() == null
          || event.doctorId() == null
          || event.startAt() == null
          || event.endAt() == null
          || !event.endAt().isAfter(event.startAt())
          || event.bookedAt() == null) {
        throw new IllegalArgumentException("Invalid AppointmentBooked v1 message");
      }
      notifications.createBookingNotification(event);
      log.info("appointment.booked.consumed appointmentId={}", messageId);
    } catch (RuntimeException ex) {
      log.warn(
          "appointment.booked.consume_failed messageId={} errorType={}",
          messageId,
          ex.getClass().getSimpleName());
      throw ex;
    }
  }
}
