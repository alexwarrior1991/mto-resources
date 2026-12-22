package com.alejandro.mtoresources.application.service.impl;

import com.alejandro.mtoresources.application.dto.audit.EntityRevisionResponse;
import com.alejandro.mtoresources.application.dto.common.MergePatch;
import com.alejandro.mtoresources.application.dto.common.PageResponse;
import com.alejandro.mtoresources.application.dto.person.MeResponse;
import com.alejandro.mtoresources.application.dto.person.PersonRequest;
import com.alejandro.mtoresources.application.dto.person.PersonResponse;
import com.alejandro.mtoresources.application.dto.person.PersonUpdateRequest;
import com.alejandro.mtoresources.application.exception.DuplicateCodeException;
import com.alejandro.mtoresources.application.exception.NotFoundException;
import com.alejandro.mtoresources.application.exception.OrganizationRuleException;
import com.alejandro.mtoresources.application.exception.StaleVersionException;
import com.alejandro.mtoresources.application.exception.KeycloakUnavailableException;
import com.alejandro.mtoresources.application.exception.UnknownUserException;
import com.alejandro.mtoresources.application.exception.ValidationException;
import com.alejandro.mtoresources.application.mapper.PageMapper;
import com.alejandro.mtoresources.application.mapper.PersonMapper;
import com.alejandro.mtoresources.application.service.DomainEventPublisher;
import com.alejandro.mtoresources.application.service.EntityAuditService;
import com.alejandro.mtoresources.application.service.KeycloakDirectory;
import com.alejandro.mtoresources.application.service.KeycloakDirectory.DirectoryUser;
import com.alejandro.mtoresources.application.service.PersonService;
import com.alejandro.mtoresources.configuration.security.CurrentUserService;
import com.alejandro.mtoresources.domain.model.CrewComposition;
import com.alejandro.mtoresources.domain.model.OrganizationRules;
import com.alejandro.mtoresources.infrastructure.persistence.entity.OrganizationUnit;
import com.alejandro.mtoresources.infrastructure.persistence.entity.Person;
import com.alejandro.mtoresources.infrastructure.persistence.entity.PersonCategory;
import com.alejandro.mtoresources.infrastructure.persistence.entity.PersonEmployer;
import com.alejandro.mtoresources.infrastructure.persistence.entity.TeamMember;
import com.alejandro.mtoresources.infrastructure.persistence.repository.OrganizationUnitRepository;
import com.alejandro.mtoresources.infrastructure.persistence.repository.PersonQualificationRepository;
import com.alejandro.mtoresources.infrastructure.persistence.repository.PersonRepository;
import com.alejandro.mtoresources.infrastructure.persistence.repository.TeamMemberRepository;
import com.alejandro.mtoresources.infrastructure.persistence.specification.PersonSpecification;
import com.alejandro.mtoresources.infrastructure.persistence.specification.SpecificationUtils;
import jakarta.persistence.OptimisticLockException;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

@Service
@RequiredArgsConstructor
class PersonServiceImpl implements PersonService {

    private static final Set<String> CLEARABLE = Set.of("employeeNumber", "username", "keycloakUserId", "company", "phone");
    /** Como llama Keycloak al usuario de una cuenta de servicio: no es el de una persona (mto-users lo reserva). */
    static final String SERVICE_ACCOUNT_PREFIX = "service-account-";

    private final PersonRepository repository;
    private final OrganizationUnitRepository unitRepository;
    private final TeamMemberRepository memberRepository;
    private final PersonQualificationRepository qualifications;
    private final OrganizationLookups lookups;
    private final PersonMapper mapper;
    private final EntityAuditService auditService;
    private final DomainEventPublisher events;
    private final Unavailability unavailability;
    private final CurrentUserService currentUser;
    private final Clock clock;
    private final KeycloakDirectory directory;
    private final KeycloakReads keycloak;
    private final PlatformTransactionManager transactionManager;

    /**
     * Keycloak primero, fuera de la transaccion y sin ninguna fila retenida: si no responde, nada se ha
     * leido ni escrito de la base (503 {@code KCK-503}). El {@code keycloakUserId} de la peticion se ignora.
     */
    @Override
    public PersonResponse create(PersonRequest request) {
        String username = username(request.username());
        DirectoryUser user = username == null ? null : keycloakUser(username);
        return transactions().execute(status -> create(request, username, user));
    }

    private PersonResponse create(PersonRequest request, String username, DirectoryUser user) {
        String employeeNumber = SpecificationUtils.normalize(request.employeeNumber());
        String keycloakUserId = user == null ? null : user.id();
        requireUnique(null, username, employeeNumber, keycloakUserId);

        PersonEmployer employer = request.employer() == null ? PersonEmployer.OWN : request.employer();
        Person person = Person.builder()
                .code("PER-%06d".formatted(repository.nextCodeValue()))
                .firstName(PatchRules.requireText(request.firstName(), "firstName"))
                .lastName(PatchRules.requireText(request.lastName(), "lastName"))
                .category(request.category())
                .employeeNumber(employeeNumber)
                .username(username)
                .keycloakUserId(keycloakUserId)
                .userEnabled(user == null ? null : user.enabled())
                .employer(employer)
                .company(SpecificationUtils.normalize(request.company()))
                .phone(SpecificationUtils.normalize(request.phone()))
                .build();
        requireCompany(person);

        Person saved = repository.saveAndFlush(person);
        // Una persona nueva aun no tiene cualificaciones: se dan despues, en /people/{id}/qualifications.
        events.publish(ResourcesEvents.person(saved, List.of(), List.of(), ResourcesEvents.CREATED));
        return mapper.toResponse(saved);
    }

    @Override
    public PersonResponse update(UUID id, PersonUpdateRequest request) {
        return patch(id, MergePatch.of(request));
    }

    /**
     * Un usuario que se pone o se cambia se busca antes en Keycloak, fuera de la transaccion; el que no
     * cambia no se vuelve a buscar (una persona de antes de {@code V15} sigue editandose con el suyo), salvo
     * el que consta como desactivado: los eventos de {@code mto-users} son de mejor esfuerzo, y si se perdio
     * el de su reactivacion, guardar la persona es la forma de ponerla al dia. Esa relectura nunca impide
     * guardar: si Keycloak no responde o ya no lo tiene, la persona se queda como estaba.
     */
    @Override
    public PersonResponse patch(UUID id, MergePatch<PersonUpdateRequest> patch) {
        PatchRules.requireClearable(patch, CLEARABLE);
        PersonUpdateRequest values = patch.values();
        String username = username(values.username());
        DirectoryUser user = null;
        if (!values.isDeactivating() && !(username == null && patch.clears("username"))) {
            Person current = repository.findById(id).orElseThrow(() -> new NotFoundException("Person", id));
            if (username != null && !username.equalsIgnoreCase(current.getUsername())) {
                user = keycloakUser(username);
            } else if (current.getUsername() != null && Boolean.FALSE.equals(current.getUserEnabled())) {
                user = refreshedUser(current.getUsername());
            }
        }
        DirectoryUser verified = user;
        return transactions().execute(status -> patch(id, patch, username, verified));
    }

    /** El usuario que ya tenia la persona, releido; {@code null} si ahora no se puede saber. */
    private DirectoryUser refreshedUser(String username) {
        try {
            return keycloakUser(username);
        } catch (UnknownUserException | KeycloakUnavailableException unknown) {
            return null;
        }
    }

    private PersonResponse patch(UUID id, MergePatch<PersonUpdateRequest> patch, String username, DirectoryUser user) {
        PersonUpdateRequest values = patch.values();
        Person person = lookups.person(id);
        StaleVersionException.check("Person " + person.getCode(), person.getVersion(), values.version());

        if (values.isDeactivating()) {
            deactivate(person);
            return mapper.toResponse(person);
        }

        // Los equipos en cuyo evento sale: se bloquean antes de cambiar nada (OrganizationLookups).
        List<OrganizationUnit> teams = lookups.lockTeams(lookups.teamsReferencing(id));
        // Y su fila, aunque no cambie nada de ella: su evento cuenta sus cualificaciones, que se cambian con
        // la persona bloqueada (PersonQualificationServiceImpl).
        repository.findByIdForUpdate(id);
        String before = OrganizationLookups.teamFacing(person);

        if (values.firstName() != null) {
            person.setFirstName(PatchRules.requireText(values.firstName(), "firstName"));
        }
        if (values.lastName() != null) {
            person.setLastName(PatchRules.requireText(values.lastName(), "lastName"));
        }
        if (values.category() != null && values.category() != person.getCategory()) {
            requireCategoryFits(person, values.category());
            person.setCategory(values.category());
        }
        PatchRules.set(patch, "employeeNumber", SpecificationUtils.normalize(values.employeeNumber()), person::setEmployeeNumber);
        if (user != null && username != null) {
            person.setUsername(username);
            person.setKeycloakUserId(user.id());
            person.setUserEnabled(user.enabled());
        } else if (user != null) {
            // El suyo de siempre, releido porque constaba desactivado: solo si sigue siendo el suyo.
            if (user.username() != null && user.username().equalsIgnoreCase(person.getUsername())) {
                person.setKeycloakUserId(user.id());
                person.setUserEnabled(user.enabled());
            }
        } else if (username != null && !username.equalsIgnoreCase(person.getUsername())) {
            // Otro cambio su usuario entre la lectura de antes y esta: el de la peticion no se ha comprobado.
            throw new OptimisticLockException("The username of " + person.getCode() + " changed meanwhile");
        } else if (username == null && patch.clears("username")) {
            person.setUsername(null);
            person.setKeycloakUserId(null);
            person.setUserEnabled(null);
        }
        PatchRules.set(patch, "employer", values.employer(), person::setEmployer);
        PatchRules.set(patch, "company", SpecificationUtils.normalize(values.company()), person::setCompany);
        PatchRules.set(patch, "phone", SpecificationUtils.normalize(values.phone()), person::setPhone);
        if (Boolean.TRUE.equals(values.active())) {
            person.setActive(true);
        }
        requireCompany(person);
        requireUnique(person.getId(), person.getUsername(), person.getEmployeeNumber(), person.getKeycloakUserId());

        Person saved = repository.saveAndFlush(person);
        events.publish(ResourcesEvents.person(saved, qualifications.findAllOfPerson(saved.getId()),
                unavailability.ofPerson(saved.getId()), ResourcesEvents.UPDATED));
        if (!before.equals(OrganizationLookups.teamFacing(saved))) {
            lookups.publishActiveTeamsUpdated(teams);
        }
        return mapper.toResponse(saved);
    }

    @Override
    @Transactional(readOnly = true)
    public PersonResponse findById(UUID id) {
        return mapper.toResponse(lookups.person(id));
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<PersonResponse> search(String search, Collection<PersonCategory> categories, UUID unitId, Boolean active, Pageable pageable) {
        return PageMapper.toPageResponse(
                repository.findAll(PersonSpecification.filter(search, categories, unitId, active), pageable), mapper::toResponse);
    }

    @Override
    @Transactional
    public void deactivate(UUID id) {
        deactivate(lookups.person(id));
    }

    /**
     * Una persona que dirige una unidad no se desactiva: primero se le da otro jefe a la unidad. Una que
     * va de lineman sale de su equipo hoy, si el equipo no se queda con menos de 2.
     */
    private void deactivate(Person person) {
        if (!Boolean.TRUE.equals(person.getActive())) {
            return;
        }
        List<OrganizationUnit> headed = unitRepository.findByHeadIdAndActiveTrue(person.getId());
        if (!headed.isEmpty()) {
            throw new OrganizationRuleException(person.fullName() + " leads " + codes(headed)
                    + ": give it another head before deactivating them");
        }
        List<OrganizationUnit> teams = List.of();
        Optional<TeamMember> membership = memberRepository.findOpenByPerson(person.getId());
        if (membership.isPresent()) {
            teams = lookups.lockTeams(List.of(membership.get().getTeam().getId()));
            OrganizationUnit team = membership.get().getTeam();
            CrewComposition.removeViolation("Team " + team.getCode(), memberRepository.countOpenByTeam(team.getId()))
                    .ifPresent(reason -> {
                        throw new OrganizationRuleException(reason);
                    });
            TeamMember member = membership.get();
            LocalDate today = LocalDate.now(clock);
            member.setLeftOn(today.isBefore(member.getJoinedOn()) ? member.getJoinedOn() : today);
        }
        person.setActive(false);
        Person saved = repository.saveAndFlush(person);
        events.publish(ResourcesEvents.person(saved, qualifications.findAllOfPerson(saved.getId()),
                unavailability.ofPerson(saved.getId()), ResourcesEvents.DEACTIVATED));
        lookups.publishActiveTeamsUpdated(teams);
    }

    @Override
    @Transactional(readOnly = true)
    public MeResponse me() {
        String username = currentUser.getUsername()
                .orElseThrow(() -> new NotFoundException("Person", "The token carries no username"));
        Person person = repository.findByUsernameIgnoreCase(username)
                .orElseThrow(() -> new NotFoundException("Person", "No person has the username " + username
                        + ": add it to their record in /people"));

        List<MeResponse.Unit> units = new ArrayList<>();
        List<UUID> unitIds = new ArrayList<>();
        for (OrganizationUnit unit : unitRepository.findByHeadIdAndActiveTrue(person.getId())) {
            units.add(unit(unit, MeResponse.Role.HEAD));
            unitIds.add(unit.getId());
        }
        memberRepository.findOpenByPerson(person.getId()).ifPresent(member -> {
            OrganizationUnit team = member.getTeam();
            units.add(unit(team, MeResponse.Role.LINEMAN));
            unitIds.add(team.getId());
        });

        // Los EP de lo que dirige y de todo lo que cuelga de ello: el ambito de un jefe de supervisores
        // es el de sus supervisiones aunque su jefatura no diga ninguno.
        Set<Long> executionPackages = new TreeSet<>();
        for (OrganizationUnit unit : unitRepository.findAllById(lookups.unitsUnder(unitIds))) {
            if (Boolean.TRUE.equals(unit.getActive())) {
                executionPackages.addAll(unit.getExecutionPackageIds());
            }
        }
        return new MeResponse(mapper.toResponse(person), units, executionPackages);
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<EntityRevisionResponse<PersonResponse>> findRevisions(UUID id, Pageable pageable) {
        return auditService.findRevisions(Person.class, id, mapper::toResponse, pageable);
    }

    /** Una categoria nueva tiene que seguir valiendo para lo que dirige y para el equipo en el que va. */
    private void requireCategoryFits(Person person, PersonCategory category) {
        for (OrganizationUnit unit : unitRepository.findByHeadIdAndActiveTrue(person.getId())) {
            OrganizationRules.headViolation(unit.getKind(), unit.getDiscipline(), category).ifPresent(reason -> {
                throw new OrganizationRuleException(person.fullName() + " leads " + unit.getCode() + ". " + reason);
            });
        }
        if (memberRepository.findOpenByPerson(person.getId()).isPresent() && !OrganizationRules.canBeLineman(category)) {
            throw new OrganizationRuleException(person.fullName() + " is a lineman, and a lineman is a WORKER or a TEAM_LEADER, not a "
                    + category + ": take them out of their team first");
        }
    }

    private void requireUnique(UUID id, String username, String employeeNumber, String keycloakUserId) {
        if (username != null && repository.existsUsername(username, id)) {
            throw new DuplicateCodeException("Person", "username", username);
        }
        if (employeeNumber != null && repository.existsEmployeeNumber(employeeNumber, id)) {
            throw new DuplicateCodeException("Person", "employee number", employeeNumber);
        }
        if (keycloakUserId != null && repository.existsKeycloakUserId(keycloakUserId, id)) {
            throw new DuplicateCodeException("Person", "Keycloak user", keycloakUserId);
        }
    }

    private static void requireCompany(Person person) {
        if (person.getEmployer() == PersonEmployer.SUBCONTRACTOR && person.getCompany() == null) {
            throw new ValidationException("A subcontractor says their company");
        }
    }

    /**
     * El usuario de Keycloak con ese nombre, con plazo. Sin el, o si es una cuenta de servicio, 400
     * {@code PER-001}; si Keycloak no responde, 503 {@code KCK-503}: nunca se da por bueno sin comprobarlo.
     */
    private DirectoryUser keycloakUser(String username) {
        if (username.startsWith(SERVICE_ACCOUNT_PREFIX)) {
            throw new UnknownUserException(username + " is a service account: a person is linked to the user of a person");
        }
        return keycloak.within("for the user " + username, () -> directory.findUserByUsername(username))
                .orElseThrow(() -> new UnknownUserException("Keycloak has no user called " + username
                        + ": create it in Users first, or leave the person without one"));
    }

    private TransactionTemplate transactions() {
        return new TransactionTemplate(transactionManager);
    }

    /** Keycloak guarda los nombres de usuario en minusculas. */
    private static String username(String value) {
        String normalized = SpecificationUtils.normalize(value);
        return normalized == null ? null : normalized.toLowerCase(Locale.ROOT);
    }

    private static MeResponse.Unit unit(OrganizationUnit unit, MeResponse.Role role) {
        return new MeResponse.Unit(unit.getId(), unit.getCode(), unit.getName(), unit.getKind(), unit.getDiscipline(), role);
    }

    private static String codes(List<OrganizationUnit> units) {
        return String.join(", ", units.stream().map(OrganizationUnit::getCode).sorted().toList());
    }
}
