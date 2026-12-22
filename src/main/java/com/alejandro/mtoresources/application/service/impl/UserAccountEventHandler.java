package com.alejandro.mtoresources.application.service.impl;

import com.alejandro.mtoresources.application.dto.messaging.IncomingEvent;
import com.alejandro.mtoresources.application.dto.messaging.IncomingEventContext;
import com.alejandro.mtoresources.application.service.DomainEventPublisher;
import com.alejandro.mtoresources.application.service.IncomingEventHandler;
import com.alejandro.mtoresources.infrastructure.messaging.rabbitmq.UsersRabbitMqNames;
import com.alejandro.mtoresources.infrastructure.persistence.entity.OrganizationUnit;
import com.alejandro.mtoresources.infrastructure.persistence.entity.Person;
import com.alejandro.mtoresources.infrastructure.persistence.repository.PersonQualificationRepository;
import com.alejandro.mtoresources.infrastructure.persistence.repository.PersonRepository;
import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * Lo que {@code mto-users} cuenta de la cuenta de un usuario ({@code mto.users.user.deleted},
 * {@code disabled} y {@code enabled}), llevado a la ficha de su persona: la que tiene ese
 * {@code keycloakUserId} ({@code values.targetUserId}) o, si ninguna lo tiene, la de ese usuario
 * ({@code values.targetUsername}, sin mayusculas) que no este enlazada a otro.
 *
 * <ul>
 *   <li>{@code deleted}: la persona se queda sin usuario ({@code username}, {@code keycloakUserId} y
 *       {@code userEnabled} vacios). Su ficha sigue: un operario sin login tiene la suya igual.</li>
 *   <li>{@code disabled} y {@code enabled}: {@code userEnabled}. Si la persona se encontro por su nombre
 *       (una de antes de {@code V15}), queda ademas enlazada a ese id.</li>
 * </ul>
 *
 * <p>Un usuario que no es de ninguna persona se ignora: la mayoria de los de Keycloak no tienen ficha aqui.
 * Cada cambio bloquea antes los equipos en cuyo evento sale la persona y despues su fila (el orden de
 * siempre), publica su {@code person.updated} y, si cambia lo que sus equipos cuentan de ella,
 * el {@code team.updated} de cada uno, como {@code PersonService.patch}. Corre dentro de la transaccion del
 * inbox, y es idempotente por lo que hace: deja un estado, no suma nada, asi que un mensaje repetido
 * despues de que el inbox lo olvide no cambia nada ni publica nada.</p>
 */
@Component
@RequiredArgsConstructor
class UserAccountEventHandler implements IncomingEventHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(UserAccountEventHandler.class);

    static final String USER = "user";
    static final String DELETED = "deleted";
    static final String DISABLED = "disabled";
    static final String ENABLED = "enabled";

    private final PersonRepository repository;
    private final PersonQualificationRepository qualifications;
    private final OrganizationLookups lookups;
    private final Unavailability unavailability;
    private final DomainEventPublisher events;
    private final EntityManager entityManager;

    @Override
    public String sourceService() {
        return UsersRabbitMqNames.USERS_SOURCE_SERVICE;
    }

    @Override
    public String entityName() {
        return USER;
    }

    /** Se une a la transaccion del inbox; llamado suelto, abre la suya. */
    @Override
    @Transactional
    public void handle(IncomingEvent event, IncomingEventContext context) {
        String eventName = event.eventName();
        if (!DELETED.equals(eventName) && !DISABLED.equals(eventName) && !ENABLED.equals(eventName)) {
            LOGGER.debug("User event {} ignored", eventName);
            return;
        }
        Map<String, Object> values = event.values() == null ? Map.of() : event.values();
        String userId = text(values.get("targetUserId")).or(() -> text(event.entityId())).orElse(null);
        String username = text(values.get("targetUsername")).orElse(null);
        Optional<Person> found = find(userId, username);
        if (found.isEmpty()) {
            LOGGER.info("User {} ({}) {} in Keycloak: it is nobody's user here, ignored", username, userId, eventName);
            return;
        }
        UUID personId = found.get().getId();
        // El orden de bloqueo de siempre: primero los equipos en cuyo evento sale, despues su fila.
        List<OrganizationUnit> teams = lookups.lockTeams(lookups.teamsReferencing(personId));
        Person person = repository.findByIdForUpdate(personId).orElseThrow();
        entityManager.refresh(person);
        if (!isTheirs(person, userId, username)) {
            LOGGER.info("User {} ({}) {} in Keycloak: {} is no longer linked to it, ignored", username, userId, eventName, person.getCode());
            return;
        }
        String before = OrganizationLookups.teamFacing(person);
        String state = state(person);
        if (DELETED.equals(eventName)) {
            person.setUsername(null);
            person.setKeycloakUserId(null);
            person.setUserEnabled(null);
        } else {
            if (person.getKeycloakUserId() == null && userId != null && !repository.existsKeycloakUserId(userId, personId)) {
                person.setKeycloakUserId(userId);
            }
            person.setUserEnabled(ENABLED.equals(eventName));
        }
        if (state.equals(state(person))) {
            LOGGER.debug("User {} {} in Keycloak: {} already says so", username, eventName, person.getCode());
            return;
        }
        Person saved = repository.saveAndFlush(person);
        LOGGER.info("User {} ({}) {} in Keycloak: applied to {}", username, userId, eventName, saved.getCode());
        events.publish(ResourcesEvents.person(saved, qualifications.findAllOfPerson(personId), unavailability.ofPerson(personId),
                ResourcesEvents.UPDATED));
        if (!before.equals(OrganizationLookups.teamFacing(saved))) {
            lookups.publishActiveTeamsUpdated(teams);
        }
    }

    /** Por su id de Keycloak; si nadie lo tiene, por su nombre, siempre que esa persona no este enlazada a otro usuario. */
    private Optional<Person> find(String userId, String username) {
        Optional<Person> byId = userId == null ? Optional.empty() : repository.findByKeycloakUserId(userId);
        if (byId.isPresent() || username == null) {
            return byId;
        }
        return repository.findByUsernameIgnoreCase(username).filter(person -> isTheirs(person, userId, username));
    }

    /**
     * Enlazada a ese id; o sin enlazar y con ese nombre. Una persona con ese nombre y otro id es de un
     * usuario creado despues con el mismo nombre: lo que le paso al anterior no es suyo.
     */
    private static boolean isTheirs(Person person, String userId, String username) {
        if (person.getKeycloakUserId() != null) {
            return person.getKeycloakUserId().equals(userId);
        }
        return username != null && username.equalsIgnoreCase(person.getUsername());
    }

    private static String state(Person person) {
        return String.join("|", Objects.toString(person.getUsername(), ""), Objects.toString(person.getKeycloakUserId(), ""),
                Objects.toString(person.getUserEnabled(), ""));
    }

    private static Optional<String> text(Object value) {
        return value == null || value.toString().isBlank() ? Optional.empty() : Optional.of(value.toString().trim());
    }
}
