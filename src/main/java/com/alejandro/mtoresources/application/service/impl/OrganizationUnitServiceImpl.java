package com.alejandro.mtoresources.application.service.impl;

import com.alejandro.mtoresources.application.dto.audit.EntityRevisionResponse;
import com.alejandro.mtoresources.application.dto.common.MergePatch;
import com.alejandro.mtoresources.application.dto.common.PageResponse;
import com.alejandro.mtoresources.application.dto.organization.OrganizationTreeNode;
import com.alejandro.mtoresources.application.dto.organization.OrganizationUnitRequest;
import com.alejandro.mtoresources.application.dto.organization.OrganizationUnitResponse;
import com.alejandro.mtoresources.application.dto.organization.OrganizationUnitUpdateRequest;
import com.alejandro.mtoresources.application.dto.organization.TeamMemberLeaveRequest;
import com.alejandro.mtoresources.application.dto.organization.TeamMemberRequest;
import com.alejandro.mtoresources.application.dto.organization.TeamMemberResponse;
import com.alejandro.mtoresources.application.dto.organization.TeamMembersRequest;
import com.alejandro.mtoresources.application.dto.organization.TeamVehicleSummary;
import com.alejandro.mtoresources.application.exception.DuplicateCodeException;
import com.alejandro.mtoresources.application.exception.FleetRuleException;
import com.alejandro.mtoresources.application.exception.NotFoundException;
import com.alejandro.mtoresources.application.exception.OrganizationRuleException;
import com.alejandro.mtoresources.application.exception.StaleVersionException;
import com.alejandro.mtoresources.application.exception.ValidationException;
import com.alejandro.mtoresources.application.mapper.AuditableMapper;
import com.alejandro.mtoresources.application.mapper.OrganizationUnitMapper;
import com.alejandro.mtoresources.application.mapper.PageMapper;
import com.alejandro.mtoresources.application.mapper.PersonMapper;
import com.alejandro.mtoresources.application.service.EntityAuditService;
import com.alejandro.mtoresources.application.service.OrganizationUnitService;
import com.alejandro.mtoresources.domain.model.CrewComposition;
import com.alejandro.mtoresources.domain.model.OrganizationRules;
import com.alejandro.mtoresources.infrastructure.persistence.entity.OrganizationUnit;
import com.alejandro.mtoresources.infrastructure.persistence.entity.OrganizationUnitKind;
import com.alejandro.mtoresources.infrastructure.persistence.entity.Person;
import com.alejandro.mtoresources.infrastructure.persistence.entity.TeamMember;
import com.alejandro.mtoresources.infrastructure.persistence.entity.TeamVehicle;
import com.alejandro.mtoresources.infrastructure.persistence.entity.Vehicle;
import com.alejandro.mtoresources.infrastructure.persistence.entity.WorkDiscipline;
import com.alejandro.mtoresources.infrastructure.persistence.repository.OrganizationUnitRepository;
import com.alejandro.mtoresources.infrastructure.persistence.repository.TeamMemberRepository;
import com.alejandro.mtoresources.infrastructure.persistence.repository.TeamVehicleRepository;
import com.alejandro.mtoresources.infrastructure.persistence.specification.OrganizationUnitSpecification;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

@Service
@RequiredArgsConstructor
class OrganizationUnitServiceImpl implements OrganizationUnitService {

    private static final Set<String> CLEARABLE = Set.of("headPersonId", "executionPackageIds", "defaultVehicleId", "vehicleIds");

    private final OrganizationUnitRepository repository;
    private final TeamMemberRepository memberRepository;
    private final TeamVehicleRepository vehicleRepository;
    private final OrganizationLookups lookups;
    private final OrganizationUnitMapper mapper;
    private final PersonMapper personMapper;
    private final AuditableMapper auditableMapper;
    private final EntityAuditService auditService;
    private final Clock clock;

    // ------------------------------------------------------------------------------ alta

    @Override
    @Transactional
    public OrganizationUnitResponse create(OrganizationUnitRequest request) {
        String code = request.code().trim().toUpperCase(Locale.ROOT);
        if (repository.existsByCode(code)) {
            throw new DuplicateCodeException("Organization unit", code);
        }
        OrganizationUnitKind kind = request.kind();
        OrganizationUnit parent = request.parentId() == null ? null : lookups.unit(request.parentId());
        requireParent(kind, parent);
        WorkDiscipline discipline = discipline(kind, request.discipline(), parent);

        // El equipo aun no tiene fila que bloquear; su jefe y sus linemen si (OrganizationLookups, orden de bloqueo).
        lookups.lockPeople(people(request.headPersonId(), request.memberPersonIds()));
        Person head = request.headPersonId() == null ? null : lookups.person(request.headPersonId());
        boolean team = kind == OrganizationUnitKind.TEAM;
        if (team && head == null) {
            throw new ValidationException("A team is created with its team leader (headPersonId): a team always works with one");
        }
        if (head != null) {
            requireHead(kind, discipline, head, null);
        }
        List<Person> members = List.of();
        if (team) {
            members = newMembers("Team " + code, head, request.memberPersonIds(), Set.of(), null);
            CrewComposition.completeViolation("Team " + code, true, members.size()).ifPresent(reason -> {
                throw new ValidationException(reason);
            });
        } else if (request.memberPersonIds() != null && !request.memberPersonIds().isEmpty()) {
            throw new ValidationException("Only a team has linemen; a " + label(kind) + " has a head and the units under it");
        }

        // Y al final los vehiculos, con sus filas bloqueadas: un vehiculo es de un solo equipo activo.
        Set<UUID> vehicleIds = requestedVehicles(request.vehicleIds(), request.defaultVehicleId());
        if (!team && !vehicleIds.isEmpty()) {
            throw new ValidationException("Only a team has vehicles");
        }
        if (team && vehicleIds.isEmpty()) {
            throw new ValidationException("A team is created with at least one vehicle (vehicleIds, or defaultVehicleId): "
                    + "a team works in a vehicle");
        }
        List<Vehicle> vehicles = teamVehicles("Team " + code, vehicleIds, null, true);
        Vehicle main = mainVehicle(vehicles, request.defaultVehicleId(), null);

        OrganizationUnit unit = OrganizationUnit.builder()
                .code(code)
                .name(PatchRules.requireText(request.name(), "name"))
                .kind(kind)
                .discipline(discipline)
                .parent(parent)
                .head(head)
                .defaultVehicle(main)
                .executionPackageIds(new LinkedHashSet<>(request.executionPackageIds() == null ? Set.of() : request.executionPackageIds()))
                .build();
        OrganizationUnit saved = repository.save(unit);

        LocalDate joinedOn = request.joinedOn() == null ? LocalDate.now(clock) : request.joinedOn();
        for (Person member : members) {
            memberRepository.save(TeamMember.builder().team(saved).person(member).joinedOn(joinedOn).build());
        }
        for (Vehicle vehicle : vehicles) {
            vehicleRepository.save(TeamVehicle.builder().team(saved).vehicle(vehicle).main(vehicle == main).build());
        }
        if (team) {
            lookups.publishTeams(List.of(saved), ResourcesEvents.CREATED);
        }
        return toResponse(saved);
    }

    // ---------------------------------------------------------------------- modificacion

    @Override
    @Transactional
    public OrganizationUnitResponse update(UUID id, OrganizationUnitUpdateRequest request) {
        return patch(id, MergePatch.of(request));
    }

    @Override
    @Transactional
    public OrganizationUnitResponse patch(UUID id, MergePatch<OrganizationUnitUpdateRequest> patch) {
        PatchRules.requireClearable(patch, CLEARABLE);
        OrganizationUnitUpdateRequest values = patch.values();
        OrganizationUnit unit = lookups.lockedUnit(id);
        StaleVersionException.check("Organization unit " + unit.getCode(), unit.getVersion(), values.version());

        if (values.isDeactivating()) {
            deactivate(unit);
            return toResponse(unit);
        }
        boolean reactivating = Boolean.TRUE.equals(values.active()) && !Boolean.TRUE.equals(unit.getActive());
        if (values.memberPersonIds() != null && !(reactivating && unit.isTeam())) {
            throw new ValidationException("The linemen of a team change through /units/{id}/members; memberPersonIds only travel "
                    + "to reactivate a team");
        }

        boolean parentChanges = values.parentId() != null
                && (unit.getParent() == null || !values.parentId().equals(unit.getParent().getId()));
        boolean headChanges = patch.clears("headPersonId")
                || (values.headPersonId() != null && (unit.getHead() == null || !values.headPersonId().equals(unit.getHead().getId())));

        // Los equipos cuyo evento cambia: el propio, y los de debajo si cambia su jefe o de donde cuelga.
        Set<UUID> affected = new LinkedHashSet<>();
        if (unit.isTeam()) {
            affected.add(unit.getId());
        }
        if (parentChanges || headChanges) {
            affected.addAll(lookups.teamsUnder(List.of(unit.getId())));
        }
        List<OrganizationUnit> teams = lookups.lockTeams(affected);
        // Despues de los equipos, las personas a las que se da un papel: el jefe nuevo y, si un equipo
        // vuelve, su jefe de siempre y sus linemen nuevos (OrganizationLookups, orden de bloqueo).
        boolean teamReturns = reactivating && unit.isTeam();
        lookups.lockPeople(people(
                headChanges ? values.headPersonId() : teamReturns && unit.getHead() != null ? unit.getHead().getId() : null,
                teamReturns ? values.memberPersonIds() : null));

        if (values.name() != null) {
            unit.setName(PatchRules.requireText(values.name(), "name"));
        }
        if (parentChanges) {
            moveUnder(unit, lookups.unit(values.parentId()));
        }
        if (patch.clears("headPersonId")) {
            if (unit.isTeam()) {
                throw new ValidationException("A team always works with its team leader: replace them with headPersonId, do not empty it");
            }
            unit.setHead(null);
        } else if (headChanges) {
            Person head = lookups.person(values.headPersonId());
            requireHead(unit.getKind(), unit.getDiscipline(), head, unit.getId());
            unit.setHead(head);
        }
        if (values.executionPackageIds() != null || patch.clears("executionPackageIds")) {
            unit.getExecutionPackageIds().clear();
            if (values.executionPackageIds() != null) {
                unit.getExecutionPackageIds().addAll(new TreeSet<>(values.executionPackageIds()));
            }
        }
        if (reactivating) {
            reactivate(unit, values);
        }
        // Lo ultimo, los vehiculos: sus filas se bloquean despues de las unidades y de las personas.
        writeVehicles(unit, patch, teamReturns);

        OrganizationUnit saved = repository.saveAndFlush(unit);
        lookups.publishActiveTeamsUpdated(teams);
        return toResponse(saved);
    }

    /** Un equipo desactivado solto a sus linemen: vuelve como nacio, con su jefe y de 2 a 6. */
    private void reactivate(OrganizationUnit unit, OrganizationUnitUpdateRequest values) {
        if (unit.getParent() != null && !Boolean.TRUE.equals(unit.getParent().getActive())) {
            throw new OrganizationRuleException(unit.getCode() + " hangs from " + unit.getParent().getCode()
                    + ", which is deactivated: reactivate it first or move " + unit.getCode() + " elsewhere");
        }
        if (unit.isTeam()) {
            if (values.memberPersonIds() == null) {
                throw new ValidationException("A team comes back complete: reactivate it with its linemen (memberPersonIds, "
                        + CrewComposition.MIN_LINEMEN + " to " + CrewComposition.MAX_LINEMEN + ")");
            }
            requireHead(unit.getKind(), unit.getDiscipline(), unit.getHead(), unit.getId());
            List<Person> members = newMembers("Team " + unit.getCode(), unit.getHead(), values.memberPersonIds(), Set.of(), unit.getId());
            CrewComposition.completeViolation("Team " + unit.getCode(), true, members.size()).ifPresent(reason -> {
                throw new ValidationException(reason);
            });
            LocalDate joinedOn = values.joinedOn() == null ? LocalDate.now(clock) : values.joinedOn();
            for (Person member : members) {
                memberRepository.save(TeamMember.builder().team(unit).person(member).joinedOn(joinedOn).build());
            }
        }
        unit.setActive(true);
    }

    // --------------------------------------------------------------------------- vehiculos

    /**
     * Los vehiculos que dice una peticion: {@code vehicleIds} entero, o solo {@code defaultVehicleId}, que es
     * entonces el unico. Si vienen los dos, el principal esta entre los del conjunto.
     */
    private static Set<UUID> requestedVehicles(Set<UUID> vehicleIds, UUID defaultVehicleId) {
        Set<UUID> ids = new LinkedHashSet<>();
        if (vehicleIds != null) {
            vehicleIds.stream().filter(Objects::nonNull).forEach(ids::add);
            if (defaultVehicleId != null && !ids.contains(defaultVehicleId)) {
                throw new ValidationException("defaultVehicleId is the main vehicle of the team: it is one of its vehicleIds");
            }
        } else if (defaultVehicleId != null) {
            ids.add(defaultVehicleId);
        }
        return ids;
    }

    /**
     * Los vehiculos que se dan a un equipo, con sus filas bloqueadas y comprobados: existen, no estan
     * retirados y, si el equipo esta (o va a estar) activo, no son de otro equipo activo. Devueltos por codigo.
     */
    private List<Vehicle> teamVehicles(String team, Collection<UUID> vehicleIds, UUID teamId, boolean teamActive) {
        if (vehicleIds.isEmpty()) {
            return List.of();
        }
        lookups.lockVehicles(vehicleIds);
        List<Vehicle> vehicles = new ArrayList<>();
        for (UUID vehicleId : vehicleIds) {
            Vehicle vehicle = lookups.vehicle(vehicleId);
            if (!Boolean.TRUE.equals(vehicle.getActive())) {
                throw new FleetRuleException("Vehicle " + vehicle.getCode() + " is retired: it is no team's vehicle");
            }
            vehicles.add(vehicle);
        }
        if (teamActive) {
            // Con un id que no es de ningun equipo cuando este aun no tiene fila.
            vehicleRepository.findInOtherActiveTeams(vehicleIds, teamId == null ? new UUID(0L, 0L) : teamId).stream().findFirst()
                    .ifPresent(taken -> {
                        throw new OrganizationRuleException("Vehicle " + taken.getVehicle().getCode() + " is a vehicle of team "
                                + taken.getTeam().getCode() + ": a vehicle works with one team at a time; take it out of "
                                + taken.getTeam().getCode() + " first (" + team + ")");
                    });
        }
        vehicles.sort(Comparator.comparing(Vehicle::getCode));
        return vehicles;
    }

    /** El principal: el que se dice; si no, el que ya lo era si sigue en el equipo; si no, el primero por codigo. */
    private static Vehicle mainVehicle(List<Vehicle> vehicles, UUID requestedId, UUID currentMainId) {
        if (vehicles.isEmpty()) {
            return null;
        }
        for (UUID wanted : new UUID[] {requestedId, currentMainId}) {
            for (Vehicle vehicle : vehicles) {
                if (vehicle.getId().equals(wanted)) {
                    return vehicle;
                }
            }
        }
        return vehicles.getFirst();
    }

    /**
     * Lo que un PUT o un PATCH dice de los vehiculos de un equipo. Con {@code vehicleIds}, ese es el
     * conjunto; solo con {@code defaultVehicleId}, como los clientes de antes: si ya es del equipo pasa a ser
     * el principal, y si no, es su unico vehiculo. Se sustituyen, no se vacian: un equipo trabaja en un
     * vehiculo (el que nunca tuvo ninguno, de antes de esta regla, sigue asi mientras no se le de).
     *
     * <p>Solo se comprueban los que entran: los que ya estaban no se vuelven a mirar, salvo cuando el equipo
     * vuelve ({@code teamReturns}), que es cuando sus filas vuelven a contar: entonces todos.</p>
     */
    private void writeVehicles(OrganizationUnit unit, MergePatch<OrganizationUnitUpdateRequest> patch, boolean teamReturns) {
        OrganizationUnitUpdateRequest values = patch.values();
        boolean clears = patch.clears("vehicleIds") || patch.clears("defaultVehicleId")
                || (values.vehicleIds() != null && values.vehicleIds().isEmpty());
        boolean written = values.vehicleIds() != null || values.defaultVehicleId() != null || clears;
        if (!written && !teamReturns) {
            return;
        }
        if (!unit.isTeam()) {
            if (values.defaultVehicleId() != null || (values.vehicleIds() != null && !values.vehicleIds().isEmpty())) {
                throw new ValidationException("Only a team has vehicles");
            }
            return;
        }
        List<TeamVehicle> current = vehicleRepository.findByTeam(unit.getId());
        Map<UUID, TeamVehicle> currentById = new HashMap<>();
        current.forEach(row -> currentById.put(row.getVehicle().getId(), row));
        UUID currentMainId = current.stream().filter(TeamVehicle::isMain).map(row -> row.getVehicle().getId()).findFirst().orElse(null);

        Set<UUID> wanted;
        if (values.vehicleIds() != null && (!values.vehicleIds().isEmpty() || values.defaultVehicleId() != null)) {
            wanted = requestedVehicles(values.vehicleIds(), values.defaultVehicleId());
        } else if (values.defaultVehicleId() != null && values.vehicleIds() == null) {
            wanted = currentById.containsKey(values.defaultVehicleId()) ? new LinkedHashSet<>(currentById.keySet())
                    : requestedVehicles(null, values.defaultVehicleId());
        } else if (clears) {
            if (!current.isEmpty()) {
                throw new ValidationException("A team works in at least one vehicle: replace its vehicles, do not empty them");
            }
            return;
        } else {
            wanted = new LinkedHashSet<>(currentById.keySet());
        }

        String label = "Team " + unit.getCode();
        boolean active = Boolean.TRUE.equals(unit.getActive());
        Set<UUID> entering = new LinkedHashSet<>(wanted);
        if (!teamReturns) {
            entering.removeAll(currentById.keySet());
        }
        teamVehicles(label, entering, unit.getId(), active);
        List<Vehicle> vehicles = new ArrayList<>();
        wanted.forEach(vehicleId -> vehicles.add(currentById.containsKey(vehicleId) ? currentById.get(vehicleId).getVehicle()
                : lookups.vehicle(vehicleId)));
        vehicles.sort(Comparator.comparing(Vehicle::getCode));
        Vehicle main = mainVehicle(vehicles, values.defaultVehicleId(), currentMainId);

        // Primero lo que sale y el principal de antes; despues lo que entra y el de ahora: el indice unico
        // del principal (uno por equipo) se comprueba sentencia a sentencia.
        for (TeamVehicle row : current) {
            UUID vehicleId = row.getVehicle().getId();
            if (!wanted.contains(vehicleId)) {
                vehicleRepository.delete(row);
            } else if (row.isMain() && !vehicleId.equals(main.getId())) {
                row.setMain(false);
            }
        }
        vehicleRepository.flush();
        for (Vehicle vehicle : vehicles) {
            TeamVehicle row = currentById.get(vehicle.getId());
            if (row == null) {
                vehicleRepository.save(TeamVehicle.builder().team(unit).vehicle(vehicle).main(vehicle == main).build());
            } else if (vehicle == main && !row.isMain()) {
                row.setMain(true);
            }
        }
        vehicleRepository.flush();
        unit.setDefaultVehicle(main);
    }

    private void moveUnder(OrganizationUnit unit, OrganizationUnit parent) {
        if (unit.getKind() == OrganizationUnitKind.PROJECT) {
            throw new OrganizationRuleException("A project is the root of the organization: it has no parent");
        }
        requireParent(unit.getKind(), parent);
        WorkDiscipline inherited = OrganizationLookups.nearestWithDiscipline(parent).map(OrganizationUnit::getDiscipline).orElse(null);
        if (inherited != null && unit.getDiscipline() != null && inherited != unit.getDiscipline()) {
            throw new OrganizationRuleException(unit.getCode() + " is of " + unit.getDiscipline() + " and " + parent.getCode()
                    + " of " + inherited + ": a unit does not change discipline");
        }
        unit.setParent(parent);
    }

    // -------------------------------------------------------------------------------- baja

    @Override
    @Transactional
    public void deactivate(UUID id) {
        deactivate(lookups.lockedUnit(id));
    }

    private void deactivate(OrganizationUnit unit) {
        if (!Boolean.TRUE.equals(unit.getActive())) {
            return;
        }
        if (repository.existsByParentIdAndActiveTrue(unit.getId())) {
            throw new OrganizationRuleException(unit.getCode() + " has active units under it: deactivate or move them first");
        }
        if (unit.isTeam()) {
            LocalDate today = LocalDate.now(clock);
            for (TeamMember member : memberRepository.findOpenByTeam(unit.getId())) {
                member.setLeftOn(today.isBefore(member.getJoinedOn()) ? member.getJoinedOn() : today);
            }
        }
        unit.setActive(false);
        repository.saveAndFlush(unit);
        if (unit.isTeam()) {
            lookups.publishTeams(List.of(unit), ResourcesEvents.DEACTIVATED);
        }
    }

    // ---------------------------------------------------------------------------- linemen

    @Override
    @Transactional(readOnly = true)
    public List<TeamMemberResponse> members(UUID teamId, boolean includeFormer) {
        OrganizationUnit team = lookups.unit(teamId);
        requireTeam(team);
        List<TeamMember> members = includeFormer ? memberRepository.findAllByTeam(teamId) : memberRepository.findOpenByTeam(teamId);
        return members.stream().map(mapper::toMemberResponse).toList();
    }

    @Override
    @Transactional
    public OrganizationUnitResponse replaceMembers(UUID teamId, TeamMembersRequest request) {
        OrganizationUnit team = activeTeam(teamId);
        String label = "Team " + team.getCode();
        CrewComposition.completeViolation(label, team.getHead() != null, request.memberPersonIds().size()).ifPresent(reason -> {
            throw new ValidationException(reason);
        });
        lookups.lockPeople(request.memberPersonIds());
        LocalDate date = request.effectiveOn() == null ? LocalDate.now(clock) : request.effectiveOn();
        List<TeamMember> current = memberRepository.findOpenByTeam(teamId);
        Set<UUID> currentIds = new HashSet<>();
        current.forEach(member -> currentIds.add(member.getPerson().getId()));
        Set<UUID> wanted = new LinkedHashSet<>(request.memberPersonIds());

        List<Person> joining = newMembers(label, team.getHead(), request.memberPersonIds(), currentIds, teamId);
        for (TeamMember member : current) {
            if (!wanted.contains(member.getPerson().getId())) {
                leave(member, date);
            }
        }
        memberRepository.flush();
        for (Person person : joining) {
            memberRepository.save(TeamMember.builder().team(team).person(person).joinedOn(date).build());
        }
        lookups.publishTeams(List.of(team), ResourcesEvents.UPDATED);
        return toResponse(team);
    }

    @Override
    @Transactional
    public OrganizationUnitResponse addMember(UUID teamId, TeamMemberRequest request) {
        OrganizationUnit team = activeTeam(teamId);
        String label = "Team " + team.getCode();
        lookups.lockPeople(List.of(request.personId()));
        CrewComposition.addViolation(label, memberRepository.countOpenByTeam(teamId)).ifPresent(reason -> {
            throw new OrganizationRuleException(reason);
        });
        Person person = newMembers(label, team.getHead(), List.of(request.personId()), Set.of(), teamId).getFirst();
        LocalDate joinedOn = request.joinedOn() == null ? LocalDate.now(clock) : request.joinedOn();
        memberRepository.save(TeamMember.builder().team(team).person(person).joinedOn(joinedOn).build());
        lookups.publishTeams(List.of(team), ResourcesEvents.UPDATED);
        return toResponse(team);
    }

    @Override
    @Transactional
    public OrganizationUnitResponse removeMember(UUID teamId, UUID personId, TeamMemberLeaveRequest request) {
        OrganizationUnit team = activeTeam(teamId);
        List<TeamMember> current = memberRepository.findOpenByTeam(teamId);
        TeamMember member = current.stream().filter(candidate -> candidate.getPerson().getId().equals(personId)).findFirst()
                .orElseThrow(() -> new NotFoundException("Organization unit",
                        "Person " + personId + " is not a lineman of team " + team.getCode()));
        CrewComposition.removeViolation("Team " + team.getCode(), current.size()).ifPresent(reason -> {
            throw new OrganizationRuleException(reason);
        });
        leave(member, request == null || request.leftOn() == null ? LocalDate.now(clock) : request.leftOn());
        lookups.publishTeams(List.of(team), ResourcesEvents.UPDATED);
        return toResponse(team);
    }

    private static void leave(TeamMember member, LocalDate leftOn) {
        if (leftOn.isBefore(member.getJoinedOn())) {
            throw new ValidationException(member.getPerson().fullName() + " joined on " + member.getJoinedOn()
                    + ": they cannot leave on " + leftOn);
        }
        member.setLeftOn(leftOn);
    }

    /** El jefe y los linemen que se van a asignar, juntos: se bloquean de una vez, en orden de id. */
    private static Set<UUID> people(UUID headPersonId, Collection<UUID> memberPersonIds) {
        Set<UUID> ids = new LinkedHashSet<>();
        if (headPersonId != null) {
            ids.add(headPersonId);
        }
        if (memberPersonIds != null) {
            ids.addAll(memberPersonIds);
        }
        return ids;
    }

    /**
     * Los que entran en un equipo, comprobados: activos, operarios o jefes de equipo, que no sean el
     * jefe de este, ni linemen de otro equipo, ni jefes de otro equipo activo. Los que ya estaban
     * ({@code alreadyIn}) no se vuelven a comprobar ni se devuelven. Quien llama ha bloqueado antes sus
     * filas ({@code OrganizationLookups.lockPeople}): las dos lecturas cruzadas de abajo, y las de
     * {@link #requireHead}, solo valen con la persona bloqueada, porque miran otro equipo.
     */
    private List<Person> newMembers(String team, Person head, Collection<UUID> personIds, Set<UUID> alreadyIn, UUID teamId) {
        if (personIds == null || personIds.isEmpty()) {
            throw new ValidationException(team + " needs its linemen (memberPersonIds, " + CrewComposition.MIN_LINEMEN
                    + " to " + CrewComposition.MAX_LINEMEN + ")");
        }
        Set<UUID> distinct = new LinkedHashSet<>(personIds);
        if (distinct.size() != personIds.size()) {
            throw new ValidationException("A person appears twice among the linemen of " + team);
        }
        List<Person> joining = new ArrayList<>();
        for (UUID personId : distinct) {
            if (head != null && head.getId().equals(personId)) {
                throw new ValidationException(head.fullName() + " leads " + team + ": the team leader is not one of its linemen");
            }
            if (alreadyIn.contains(personId)) {
                continue;
            }
            Person person = lookups.person(personId);
            if (!Boolean.TRUE.equals(person.getActive())) {
                throw new OrganizationRuleException(person.fullName() + " is deactivated");
            }
            if (!OrganizationRules.canBeLineman(person.getCategory())) {
                throw new OrganizationRuleException("A lineman is a WORKER or a TEAM_LEADER; " + person.fullName() + " is a "
                        + person.getCategory());
            }
            memberRepository.findOpenByPerson(personId).ifPresent(membership -> {
                if (!membership.getTeam().getId().equals(teamId)) {
                    throw new OrganizationRuleException(person.fullName() + " is already a lineman of team "
                            + membership.getTeam().getCode() + ": take them out of it first");
                }
            });
            repository.findByHeadIdAndActiveTrue(personId).stream()
                    .filter(OrganizationUnit::isTeam)
                    .filter(other -> !other.getId().equals(teamId))
                    .findFirst()
                    .ifPresent(other -> {
                        throw new OrganizationRuleException(person.fullName() + " leads team " + other.getCode()
                                + ": a person works in one team at a time");
                    });
            joining.add(person);
        }
        return joining;
    }

    // ------------------------------------------------------------------------- consultas

    @Override
    @Transactional(readOnly = true)
    public OrganizationUnitResponse findById(UUID id) {
        return toResponse(lookups.unit(id));
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<OrganizationUnitResponse> search(String search, OrganizationUnitKind kind, WorkDiscipline discipline, UUID parentId,
                                                         Long executionPackageId, UUID headPersonId, Boolean active, Pageable pageable) {
        return PageMapper.toPageResponse(repository.findAll(
                OrganizationUnitSpecification.filter(search, kind, discipline, parentId, executionPackageId, headPersonId, active),
                pageable), this::toResponse);
    }

    @Override
    @Transactional(readOnly = true)
    public List<OrganizationTreeNode> tree(boolean includeInactive) {
        List<OrganizationUnit> units = repository.findAllForTree();
        Map<UUID, Long> sizes = new HashMap<>();
        memberRepository.countOpenPerTeam().forEach(size -> sizes.put(size.getTeamId(), size.getLinemen()));
        Map<UUID, List<OrganizationUnit>> children = new HashMap<>();
        List<OrganizationUnit> roots = new ArrayList<>();
        for (OrganizationUnit unit : units) {
            if (!includeInactive && !Boolean.TRUE.equals(unit.getActive())) {
                continue;
            }
            if (unit.getParent() == null) {
                roots.add(unit);
            } else {
                children.computeIfAbsent(unit.getParent().getId(), ignored -> new ArrayList<>()).add(unit);
            }
        }
        return roots.stream().sorted(Comparator.comparing(OrganizationUnit::getCode)).map(root -> node(root, children, sizes)).toList();
    }

    private OrganizationTreeNode node(OrganizationUnit unit, Map<UUID, List<OrganizationUnit>> children, Map<UUID, Long> sizes) {
        List<OrganizationTreeNode> nodes = children.getOrDefault(unit.getId(), List.of()).stream()
                .sorted(Comparator.comparing((OrganizationUnit child) -> child.getKind().level()).thenComparing(OrganizationUnit::getCode))
                .map(child -> node(child, children, sizes))
                .toList();
        return new OrganizationTreeNode(unit.getId(), unit.getCode(), unit.getName(), unit.getKind(), unit.getDiscipline(),
                unit.getHead() == null ? null : personMapper.toSummary(unit.getHead()),
                new TreeSet<>(unit.getExecutionPackageIds()),
                unit.isTeam() ? sizes.getOrDefault(unit.getId(), 0L).intValue() : null,
                unit.getActive(), nodes);
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<EntityRevisionResponse<OrganizationUnitResponse>> findRevisions(UUID id, Pageable pageable) {
        return auditService.findRevisions(OrganizationUnit.class, id, this::toRevisionResponse, pageable);
    }

    // -------------------------------------------------------------------------- reglas

    private static void requireParent(OrganizationUnitKind kind, OrganizationUnit parent) {
        if (kind != OrganizationUnitKind.PROJECT && parent == null) {
            throw new ValidationException("A " + label(kind) + " hangs from a unit of a higher level (parentId)");
        }
        OrganizationRules.parentViolation(kind, parent == null ? null : parent.getKind()).ifPresent(reason -> {
            throw new OrganizationRuleException(reason);
        });
        if (parent != null && !Boolean.TRUE.equals(parent.getActive())) {
            throw new OrganizationRuleException(parent.getCode() + " is deactivated: nothing new hangs from it");
        }
    }

    /**
     * Un proyecto no tiene disciplina; un departamento dice la suya; lo demas la hereda de arriba, y si la
     * dice tiene que ser la misma.
     */
    private static WorkDiscipline discipline(OrganizationUnitKind kind, WorkDiscipline requested, OrganizationUnit parent) {
        if (kind == OrganizationUnitKind.PROJECT) {
            if (requested != null) {
                throw new ValidationException("A project spans every discipline: it has none");
            }
            return null;
        }
        WorkDiscipline inherited = parent == null ? null
                : OrganizationLookups.nearestWithDiscipline(parent).map(OrganizationUnit::getDiscipline).orElse(null);
        if (requested != null && inherited != null && requested != inherited) {
            throw new ValidationException("A unit under " + parent.getCode() + " is of " + inherited + ", not of " + requested);
        }
        WorkDiscipline discipline = requested != null ? requested : inherited;
        if (discipline == null) {
            throw new ValidationException("Nothing above this " + label(kind) + " has a discipline: say it (MAINTENANCE or CONSTRUCTION)");
        }
        return discipline;
    }

    /**
     * Quien dirige: activo, con usuario, de la categoria del nivel y, en un equipo, sin otro equipo. Con su
     * fila bloqueada. Es la regla de quien se pone desde ahora (un alta, un jefe nuevo, un equipo que
     * vuelve): un jefe de antes sin usuario sigue donde estaba.
     */
    private void requireHead(OrganizationUnitKind kind, WorkDiscipline discipline, Person head, UUID unitId) {
        if (!Boolean.TRUE.equals(head.getActive())) {
            throw new OrganizationRuleException(head.fullName() + " is deactivated");
        }
        if (head.getUsername() == null) {
            throw new OrganizationRuleException(head.fullName() + " has no user: whoever leads a unit signs in to the applications; "
                    + "give their record its Keycloak user (username) first");
        }
        OrganizationRules.headViolation(kind, discipline, head.getCategory()).ifPresent(reason -> {
            throw new OrganizationRuleException(reason);
        });
        if (kind != OrganizationUnitKind.TEAM) {
            return;
        }
        repository.findByHeadIdAndActiveTrue(head.getId()).stream()
                .filter(OrganizationUnit::isTeam)
                .filter(other -> !other.getId().equals(unitId))
                .findFirst()
                .ifPresent(other -> {
                    throw new OrganizationRuleException(head.fullName() + " already leads team " + other.getCode()
                            + ": a team leader leads one team");
                });
        memberRepository.findOpenByPerson(head.getId()).ifPresent(membership -> {
            String where = membership.getTeam().getId().equals(unitId) ? "this team" : "team " + membership.getTeam().getCode();
            throw new OrganizationRuleException(head.fullName() + " is a lineman of " + where + ": take them out of it first");
        });
    }

    private static void requireTeam(OrganizationUnit unit) {
        if (!unit.isTeam()) {
            throw new ValidationException(unit.getCode() + " is a " + label(unit.getKind()) + ": only a team has linemen");
        }
    }

    private OrganizationUnit activeTeam(UUID teamId) {
        OrganizationUnit team = lookups.lockedUnit(teamId);
        requireTeam(team);
        if (!Boolean.TRUE.equals(team.getActive())) {
            throw new OrganizationRuleException("Team " + team.getCode() + " is deactivated: reactivate it with its linemen");
        }
        return team;
    }

    private static String label(OrganizationUnitKind kind) {
        return kind.name().toLowerCase(Locale.ROOT).replace('_', ' ');
    }

    // ------------------------------------------------------------------------ respuestas

    private OrganizationUnitResponse toResponse(OrganizationUnit unit) {
        List<TeamMemberResponse> members = null;
        List<TeamVehicleSummary> vehicles = null;
        Integer linemen = null;
        Boolean complete = null;
        if (unit.isTeam()) {
            vehicles = vehicleRepository.findByTeam(unit.getId()).stream()
                    .map(row -> new TeamVehicleSummary(row.getVehicle().getId(), row.getVehicle().getCode(), row.getVehicle().getName(),
                            row.isMain()))
                    .toList();
            members = memberRepository.findOpenByTeam(unit.getId()).stream().map(mapper::toMemberResponse).toList();
            linemen = members.size();
            complete = Boolean.TRUE.equals(unit.getActive())
                    && CrewComposition.completeViolation(unit.getCode(), unit.getHead() != null, linemen).isEmpty();
        }
        Person supervisor = OrganizationLookups.nearest(unit, OrganizationUnitKind.SUPERVISION).map(OrganizationUnit::getHead).orElse(null);
        Person chief = OrganizationLookups.nearest(unit, OrganizationUnitKind.CHIEF_SUPERVISION).map(OrganizationUnit::getHead).orElse(null);
        return response(unit, members, vehicles, linemen, complete, supervisor, chief);
    }

    /** Una revision cuenta la unidad como era; sus linemen tienen su propio historial ({@code /members?includeFormer}), y sus vehiculos, el de Envers de sus filas. */
    private OrganizationUnitResponse toRevisionResponse(OrganizationUnit unit) {
        return response(unit, null, null, null, null, null, null);
    }

    private OrganizationUnitResponse response(OrganizationUnit unit, List<TeamMemberResponse> members, List<TeamVehicleSummary> vehicles,
                                              Integer linemen, Boolean complete, Person supervisor, Person chief) {
        return new OrganizationUnitResponse(
                unit.getId(),
                unit.getCode(),
                unit.getName(),
                unit.getKind(),
                unit.getDiscipline(),
                unit.getParent() == null ? null : mapper.toSummary(unit.getParent()),
                unit.getHead() == null ? null : personMapper.toSummary(unit.getHead()),
                new TreeSet<>(unit.getExecutionPackageIds()),
                FleetResponses.summary(unit.getDefaultVehicle()),
                vehicles,
                members,
                linemen,
                complete,
                supervisor == null ? null : personMapper.toSummary(supervisor),
                chief == null ? null : personMapper.toSummary(chief),
                unit.getActive(),
                unit.getVersion(),
                auditableMapper.toAuditMetadata(unit)
        );
    }
}
