package com.scenic.ticketing.config;

import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.DirectExchange;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.Jackson2JsonMessageConverter;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class RabbitConfig {

    public static final String ORDER_EXCHANGE = "ticket.order.exchange";
    public static final String DLX_EXCHANGE = "ticket.dlx.exchange";

    public static final String ORDER_CREATE_QUEUE = "ticket.order.create.queue";
    public static final String ORDER_CREATE_RK = "order.create";
    public static final String ORDER_CREATE_DLQ = "ticket.order.create.dlq";
    public static final String ORDER_CREATE_DLQ_RK = "order.create.dlq";

    public static final String ORDER_TIMEOUT_DELAY_QUEUE = "ticket.order.timeout.delay.queue";
    public static final String ORDER_TIMEOUT_DELAY_RK = "order.timeout.delay";
    public static final String ORDER_TIMEOUT_EXECUTE_QUEUE = "ticket.order.timeout.queue";
    public static final String ORDER_TIMEOUT_EXECUTE_RK = "order.timeout.execute";

    @Bean
    public DirectExchange orderExchange() {
        return new DirectExchange(ORDER_EXCHANGE, true, false);
    }

    @Bean
    public DirectExchange dlxExchange() {
        return new DirectExchange(DLX_EXCHANGE, true, false);
    }

    @Bean
    public Queue orderCreateQueue() {
        return QueueBuilder.durable(ORDER_CREATE_QUEUE)
                .withArgument("x-dead-letter-exchange", DLX_EXCHANGE)
                .withArgument("x-dead-letter-routing-key", ORDER_CREATE_DLQ_RK)
                .build();
    }

    @Bean
    public Queue orderCreateDlq() {
        return QueueBuilder.durable(ORDER_CREATE_DLQ).build();
    }

    @Bean
    public Queue orderTimeoutDelayQueue() {
        return QueueBuilder.durable(ORDER_TIMEOUT_DELAY_QUEUE)
                .withArgument("x-dead-letter-exchange", ORDER_EXCHANGE)
                .withArgument("x-dead-letter-routing-key", ORDER_TIMEOUT_EXECUTE_RK)
                .build();
    }

    @Bean
    public Queue orderTimeoutExecuteQueue() {
        return QueueBuilder.durable(ORDER_TIMEOUT_EXECUTE_QUEUE).build();
    }

    @Bean
    public Binding orderCreateBinding(Queue orderCreateQueue, DirectExchange orderExchange) {
        return BindingBuilder.bind(orderCreateQueue).to(orderExchange).with(ORDER_CREATE_RK);
    }

    @Bean
    public Binding orderCreateDlqBinding(Queue orderCreateDlq, DirectExchange dlxExchange) {
        return BindingBuilder.bind(orderCreateDlq).to(dlxExchange).with(ORDER_CREATE_DLQ_RK);
    }

    @Bean
    public Binding orderTimeoutDelayBinding(Queue orderTimeoutDelayQueue, DirectExchange orderExchange) {
        return BindingBuilder.bind(orderTimeoutDelayQueue).to(orderExchange).with(ORDER_TIMEOUT_DELAY_RK);
    }

    @Bean
    public Binding orderTimeoutExecuteBinding(Queue orderTimeoutExecuteQueue, DirectExchange orderExchange) {
        return BindingBuilder.bind(orderTimeoutExecuteQueue).to(orderExchange).with(ORDER_TIMEOUT_EXECUTE_RK);
    }

    @Bean
    public MessageConverter jacksonMessageConverter() {
        return new Jackson2JsonMessageConverter();
    }

    @Bean
    public RabbitTemplate rabbitTemplate(ConnectionFactory connectionFactory, MessageConverter messageConverter) {
        RabbitTemplate template = new RabbitTemplate(connectionFactory);
        template.setMessageConverter(messageConverter);
        template.setMandatory(true);
        return template;
    }
}
