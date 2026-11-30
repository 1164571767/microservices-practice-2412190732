package com.zjgsu.sfy.integration;

import com.zjgsu.sfy.integration.AppointmentEventOutbox.PendingEvent;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@EnableScheduling
@ConditionalOnProperty(name = "petcare.messaging.appointments.enabled", havingValue = "true")
class AppointmentEventRelay {

  private static final Logger log = LoggerFactory.getLogger(AppointmentEventRelay.class);
  private static final String EXCHANGE = "petcare.appointment.events";
  private static final String ROUTING_KEY = "appointment.booked.v1";

  private final AppointmentEventOutbox outbox;
  private final RabbitTemplate rabbit;

  AppointmentEventRelay(AppointmentEventOutbox outbox, RabbitTemplate rabbit) {
    this.outbox = outbox;
    this.rabbit = rabbit;
  }

  @Scheduled(fixedDelay = 1000)
  public void relay() {
    for (PendingEvent event : outbox.due()) {
      try {
        publish(event);
        outbox.complete(event.appointmentId());
        log.info("appointment.booked.published appointmentId={}", event.appointmentId());
      } catch (InterruptedException ex) {
        Thread.currentThread().interrupt();
        return;
      } catch (ExecutionException | TimeoutException | RuntimeException ex) {
        log.warn("appointment.booked.publish_retry appointmentId={}", event.appointmentId(), ex);
        outbox.retryLater(event.appointmentId());
      }
    }
  }

  private void publish(PendingEvent event)
      throws ExecutionException, InterruptedException, TimeoutException {
    var message =
        MessageBuilder.withBody(event.payload().getBytes(StandardCharsets.UTF_8))
            .setContentType(MessageProperties.CONTENT_TYPE_JSON)
            .setContentEncoding(StandardCharsets.UTF_8.name())
            .setMessageId(event.appointmentId())
            .setDeliveryMode(MessageDeliveryMode.PERSISTENT)
            .build();
    // Each send needs its own correlation ID, even when relaying the same event again.
    var correlation = new CorrelationData();
    rabbit.send(EXCHANGE, ROUTING_KEY, message, correlation);
    var confirm = correlation.getFuture().get(3, TimeUnit.SECONDS);
    var returned = correlation.getReturned();
    if (returned != null || !confirm.ack()) {
      throw new IllegalStateException(
          "RabbitMQ did not enqueue the event: "
              + (returned != null ? returned.getReplyText() : confirm.reason()));
    }
  }
}
