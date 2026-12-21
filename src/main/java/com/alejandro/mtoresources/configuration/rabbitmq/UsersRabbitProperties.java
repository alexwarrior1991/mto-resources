package com.alejandro.mtoresources.configuration.rabbitmq;

import com.alejandro.mtoresources.infrastructure.messaging.rabbitmq.UsersRabbitMqNames;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

import java.util.List;

/**
 * La topologia de lo que se escucha de {@code mto-users} (la cuenta de un usuario borrada, desactivada o
 * activada), configurable por entorno, como {@link MaintenanceRabbitProperties}: los valores por defecto son
 * el contrato real y una cadena en blanco cuenta como no configurada. Aqui las claves son varias
 * ({@code routing-keys}, separadas por comas), una atadura por cada una: {@code mto.users.user.*} traeria
 * tambien las altas y las contrasenas, que no cambian nada de una ficha. El interruptor del consumidor
 * ({@code listener-enabled}) lo lee el {@code @ConditionalOnProperty} de {@link RabbitMqConfiguration}.
 */
@Validated
@ConfigurationProperties(prefix = "app.rabbitmq.users")
public record UsersRabbitProperties(
        @NotBlank String exchange,
        @NotBlank String queue,
        @NotEmpty List<String> routingKeys,
        @NotBlank String deadLetterExchange,
        @NotBlank String deadLetterQueue,
        @NotBlank String deadLetterRoutingKey
) {

    public UsersRabbitProperties {
        exchange = defaultIfBlank(exchange, UsersRabbitMqNames.USERS_EXCHANGE);
        queue = defaultIfBlank(queue, UsersRabbitMqNames.RESOURCES_USERS_QUEUE);
        List<String> keys = routingKeys == null ? List.of()
                : routingKeys.stream().filter(key -> key != null && !key.isBlank()).map(String::trim).toList();
        routingKeys = keys.isEmpty() ? UsersRabbitMqNames.USER_ROUTING_KEYS : keys;
        deadLetterExchange = defaultIfBlank(deadLetterExchange, UsersRabbitMqNames.RESOURCES_USERS_DEAD_LETTER_EXCHANGE);
        deadLetterQueue = defaultIfBlank(deadLetterQueue, UsersRabbitMqNames.RESOURCES_USERS_DEAD_LETTER_QUEUE);
        deadLetterRoutingKey = defaultIfBlank(deadLetterRoutingKey, UsersRabbitMqNames.RESOURCES_USERS_DEAD_LETTER_ROUTING_KEY);
    }

    private static String defaultIfBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }
}
