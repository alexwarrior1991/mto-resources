package com.alejandro.mtoresources.infrastructure.messaging.rabbitmq;

import java.util.List;

/**
 * Lo que este servicio escucha de {@code mto-users}: su exchange y sus claves, que son contrato del
 * emisor, y la cola con su descarte, que son de este servicio porque una cola es de quien la consume.
 *
 * <p>Solo lo que le pasa a la cuenta de un usuario y cambia lo que se guarda de el en la ficha de su
 * persona: borrado, desactivado y activado. Lo demas de {@code mto-users} (altas, contrasenas, roles,
 * perfiles, sesiones) no le dice nada a una ficha, y no se ata a la cola.</p>
 */
public final class UsersRabbitMqNames {

    /** Exchange de los eventos de {@code mto-users}. */
    public static final String USERS_EXCHANGE = "mto.users.exchange";

    public static final String USER_DELETED_ROUTING_KEY = "mto.users.user.deleted";
    public static final String USER_DISABLED_ROUTING_KEY = "mto.users.user.disabled";
    public static final String USER_ENABLED_ROUTING_KEY = "mto.users.user.enabled";

    /** Las tres claves a las que se ata la cola, una atadura por cada una. */
    public static final List<String> USER_ROUTING_KEYS = List.of(USER_DELETED_ROUTING_KEY, USER_DISABLED_ROUTING_KEY,
            USER_ENABLED_ROUTING_KEY);

    public static final String RESOURCES_USERS_QUEUE = "mto.resources.users.queue";
    public static final String RESOURCES_USERS_DEAD_LETTER_EXCHANGE = "mto.resources.users.queue.dlx";
    public static final String RESOURCES_USERS_DEAD_LETTER_QUEUE = "mto.resources.users.queue.dlq";
    public static final String RESOURCES_USERS_DEAD_LETTER_ROUTING_KEY = "mto.resources.users.queue.dlq";

    /** El {@code origin} que tienen que traer sus sobres; uno distinto no es suyo y va a la DLQ. */
    public static final String USERS_SOURCE_SERVICE = "mto-users";

    private UsersRabbitMqNames() {
    }
}
