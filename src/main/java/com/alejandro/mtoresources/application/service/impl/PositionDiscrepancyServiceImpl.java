package com.alejandro.mtoresources.application.service.impl;

import com.alejandro.mtoresources.application.dto.report.PositionDiscrepancy;
import com.alejandro.mtoresources.application.dto.report.PositionDiscrepancyReport;
import com.alejandro.mtoresources.application.dto.report.UserDiscrepancy;
import com.alejandro.mtoresources.application.service.KeycloakDirectory;
import com.alejandro.mtoresources.application.service.KeycloakDirectory.DirectoryUser;
import com.alejandro.mtoresources.application.service.PositionDiscrepancyService;
import com.alejandro.mtoresources.infrastructure.persistence.entity.Person;
import com.alejandro.mtoresources.infrastructure.persistence.entity.PersonCategory;
import com.alejandro.mtoresources.infrastructure.persistence.repository.PersonRepository;
import com.alejandro.mtoresources.application.exception.KeycloakUnavailableException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Lee de Keycloak quien tiene cada perfil de puesto ({@code mto-position-*}, de
 * {@code mto-platform/keycloak/mto-positions-cross-service.json}) y lo compara con la categoria de cada
 * persona activa con usuario, por el usuario sin mayusculas. Primero Keycloak, fuera de la transaccion: si
 * no responde, no se ha leido nada de la base. Cada categoria tiene su perfil.
 *
 * <p>Lee ademas los usuarios del realm, y dice que personas activas tienen un usuario que alli no existe o
 * esta desactivado ({@code withoutActiveUser}): lo que un evento de {@code mto-users} que no llego dejo sin
 * contar, y las fichas de antes de que el usuario se comprobara.</p>
 *
 * <p>Toda la lectura de Keycloak (el token, cada pagina de cada perfil y las de los usuarios) tiene un plazo,
 * el de {@code app.keycloak.admin.report-deadline} ({@link KeycloakReads}); cumplido, 503 {@code KCK-503}.</p>
 */
@Service
class PositionDiscrepancyServiceImpl implements PositionDiscrepancyService {

    /** El perfil de puesto de cada categoria. */
    static final Map<PersonCategory, String> POSITION_PROFILES = positionProfiles();

    private final KeycloakDirectory directory;
    private final PersonRepository personRepository;
    private final Clock clock;
    private final KeycloakReads keycloak;

    @Autowired
    PositionDiscrepancyServiceImpl(KeycloakDirectory directory, PersonRepository personRepository, Clock clock, KeycloakReads keycloak) {
        this.directory = directory;
        this.personRepository = personRepository;
        this.clock = clock;
        this.keycloak = keycloak;
    }

    PositionDiscrepancyServiceImpl(KeycloakDirectory directory, PersonRepository personRepository, Clock clock,
                                   AsyncTaskExecutor executor, Duration deadline) {
        this(directory, personRepository, clock, new KeycloakReads(executor, deadline));
    }

    /** Lo que se lee de Keycloak para un informe: quien tiene cada perfil de puesto, y los usuarios que hay. */
    private record Reading(Map<String, TreeSet<String>> holders, Map<String, DirectoryUser> users) {
    }

    @Override
    public PositionDiscrepancyReport report() {
        // Todo Keycloak dentro de un solo plazo, o KCK-503: los perfiles primero y despues los usuarios.
        return compare(keycloak.within("the whole report", () -> new Reading(holders(), users())));
    }

    /** usuario (sin mayusculas) -> su usuario de Keycloak. Hasta {@code max-pages} paginas, como cada perfil. */
    private Map<String, DirectoryUser> users() {
        if (Thread.currentThread().isInterrupted()) {
            throw new KeycloakUnavailableException("Reading Keycloak was interrupted");
        }
        Map<String, DirectoryUser> users = new HashMap<>();
        directory.users().forEach(user -> {
            if (user.username() != null) {
                users.put(user.username().toLowerCase(Locale.ROOT), user);
            }
        });
        return users;
    }

    /** usuario -> sus perfiles de puesto, en orden. Deja de pedir perfiles en cuanto lo interrumpen. */
    private Map<String, TreeSet<String>> holders() {
        Map<String, TreeSet<String>> holders = new TreeMap<>();
        for (String profile : new TreeSet<>(POSITION_PROFILES.values())) {
            if (Thread.currentThread().isInterrupted()) {
                throw new KeycloakUnavailableException("Reading Keycloak was interrupted");
            }
            directory.realmRoleMembers(profile).forEach(user ->
                    holders.computeIfAbsent(user.username().toLowerCase(Locale.ROOT), username -> new TreeSet<>()).add(profile));
        }
        return holders;
    }

    /** La lectura de las fichas es una sola consulta de columnas simples: no hace falta transaccion. */
    private PositionDiscrepancyReport compare(Reading reading) {
        Map<String, TreeSet<String>> holders = reading.holders();
        Map<String, Person> byUsername = new HashMap<>();
        for (Person person : personRepository.findAllWithUsername()) {
            String username = person.getUsername().toLowerCase(Locale.ROOT);
            // Un usuario con una ficha activa y otra antigua: cuenta la activa.
            byUsername.merge(username, person, (stored, other) -> Boolean.TRUE.equals(stored.getActive()) ? stored : other);
        }
        List<PositionDiscrepancy> wrong = new ArrayList<>();
        List<PositionDiscrepancy> several = new ArrayList<>();
        List<PositionDiscrepancy> without = new ArrayList<>();
        List<PositionDiscrepancy> withoutRecord = new ArrayList<>();
        List<UserDiscrepancy> withoutActiveUser = new ArrayList<>();
        int checked = 0;
        for (Map.Entry<String, Person> entry : new TreeMap<>(byUsername).entrySet()) {
            Person person = entry.getValue();
            if (!Boolean.TRUE.equals(person.getActive())) {
                continue;
            }
            checked++;
            DirectoryUser user = reading.users().get(entry.getKey());
            if (user == null) {
                withoutActiveUser.add(of(person, UserDiscrepancy.Reason.USER_NOT_FOUND));
            } else if (Boolean.FALSE.equals(user.enabled())) {
                withoutActiveUser.add(of(person, UserDiscrepancy.Reason.USER_DISABLED));
            }
            List<String> profiles = List.copyOf(holders.getOrDefault(entry.getKey(), new TreeSet<>()));
            String expected = POSITION_PROFILES.get(person.getCategory());
            if (profiles.size() > 1) {
                several.add(of(person, expected, profiles));
            } else if (profiles.size() == 1 && !profiles.getFirst().equals(expected)) {
                wrong.add(of(person, expected, profiles));
            } else if (profiles.isEmpty() && expected != null) {
                without.add(of(person, expected, profiles));
            }
        }
        holders.forEach((username, profiles) -> {
            Person person = byUsername.get(username);
            if (person == null || !Boolean.TRUE.equals(person.getActive())) {
                withoutRecord.add(person == null
                        ? new PositionDiscrepancy(null, null, null, username, null, null, null, List.copyOf(profiles))
                        : of(person, null, List.copyOf(profiles)));
            }
        });
        Comparator<PositionDiscrepancy> byUser = Comparator.comparing(PositionDiscrepancy::username);
        return new PositionDiscrepancyReport(clock.instant(), checked, holders.size(), sorted(wrong, byUser), sorted(several, byUser),
                sorted(without, byUser), sorted(withoutRecord, byUser),
                withoutActiveUser.stream().sorted(Comparator.comparing(UserDiscrepancy::username)).toList());
    }

    private static UserDiscrepancy of(Person person, UserDiscrepancy.Reason reason) {
        return new UserDiscrepancy(person.getId(), person.getCode(), person.fullName(), person.getUsername(), person.getCategory(),
                person.getKeycloakUserId(), reason);
    }

    private static PositionDiscrepancy of(Person person, String expected, List<String> profiles) {
        return new PositionDiscrepancy(person.getId(), person.getCode(), person.fullName(), person.getUsername(), person.getCategory(),
                person.getActive(), expected, profiles);
    }

    private static List<PositionDiscrepancy> sorted(List<PositionDiscrepancy> list, Comparator<PositionDiscrepancy> order) {
        return list.stream().sorted(order).toList();
    }

    private static Map<PersonCategory, String> positionProfiles() {
        Map<PersonCategory, String> profiles = new EnumMap<>(PersonCategory.class);
        profiles.put(PersonCategory.WORKER, "mto-position-worker");
        profiles.put(PersonCategory.TEAM_LEADER, "mto-position-team-leader");
        profiles.put(PersonCategory.SUPERVISOR, "mto-position-supervisor");
        profiles.put(PersonCategory.CHIEF_SUPERVISOR, "mto-position-chief-supervisor");
        profiles.put(PersonCategory.CHIEF_MAINTENANCE, "mto-position-chief-maintenance");
        profiles.put(PersonCategory.CHIEF_CONSTRUCTION, "mto-position-chief-construction");
        profiles.put(PersonCategory.PROJECT_MANAGER, "mto-position-project-manager");
        return Map.copyOf(profiles);
    }
}
