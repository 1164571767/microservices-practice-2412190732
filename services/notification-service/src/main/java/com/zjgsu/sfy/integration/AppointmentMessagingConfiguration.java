package com.zjgsu.sfy.integration;

import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.retry.MessageRecoverer;
import org.springframework.amqp.rabbit.retry.RejectAndDontRequeueRecoverer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "petcare.messaging.appointments.enabled", havingValue = "true")
class AppointmentMessagingConfiguration {

  static final String BOOKING_QUEUE = "petcare.notification.appointment-booked.v1";
  private static final String BOOKING_KEY = "appointment.booked.v1";

  @Bean
  Declarables appointmentNotificationTopology() {
    var exchange = new DirectExchange("petcare.appointment.events");
    var deadLetterExchange = new DirectExchange("petcare.appointment.events.dlx");
    var queue =
        QueueBuilder.durable(BOOKING_QUEUE)
            .deadLetterExchange(deadLetterExchange.getName())
            .deadLetterRoutingKey(BOOKING_KEY)
            .build();
    var deadLetters = QueueBuilder.durable(BOOKING_QUEUE + ".dlq").build();
    return new Declarables(
        exchange,
        deadLetterExchange,
        queue,
        deadLetters,
        BindingBuilder.bind(queue).to(exchange).with(BOOKING_KEY),
        BindingBuilder.bind(deadLetters).to(deadLetterExchange).with(BOOKING_KEY));
  }

  @Bean
  MessageRecoverer appointmentNotificationRecoverer() {
    return new RejectAndDontRequeueRecoverer();
  }
}
