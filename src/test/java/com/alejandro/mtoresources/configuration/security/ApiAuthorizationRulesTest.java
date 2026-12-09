package com.alejandro.mtoresources.configuration.security;

import com.alejandro.mtoresources.application.dto.common.MergePatch;
import com.alejandro.mtoresources.infrastructure.web.exception.GlobalExceptionHandler;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.context.annotation.Import;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.JwtRequestPostProcessor;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.lang.reflect.ParameterizedType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Que cada recurso pida su permiso y que ninguno implique a otro: escribir personas no basta para la
 * flota, la flota no basta para mover un vehiculo... salvo que mover un vehiculo es justo lo que puede
 * hacer quien solo tiene {@code resources-location-write}. Contra controladores sonda en las rutas reales:
 * lo que se prueba son los patrones de la cadena, no los servicios.
 */
@WebMvcTest(controllers = ApiAuthorizationRulesTest.Probes.class)
@AutoConfigureMockMvc
@Import({SecurityConfiguration.class, RestAuthenticationEntryPoint.class, RestAccessDeniedHandler.class, GlobalExceptionHandler.class,
        ApiAuthorizationRulesTest.Probes.class})
@TestPropertySource(properties = {
        "app.security.client-id=mto-resources-api",
        "app.security.principal-claim=preferred_username",
        "app.security.audience-validation-enabled=false",
        "app.security.expose-api-docs=false",
        "spring.security.oauth2.resourceserver.jwt.issuer-uri=http://localhost:8082/realms/mto"
})
class ApiAuthorizationRulesTest {

    private static final String API = SecurityConfiguration.API;

    @Autowired
    private MockMvc mockMvc;

    @Test
    void withoutATokenEverythingUnderTheApiIsUnauthorized() throws Exception {
        mockMvc.perform(get(API + "/people")).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.errorCode").value("AUTH-401"));
        mockMvc.perform(post(API + "/vehicles/1/locations")).andExpect(status().isUnauthorized());
        mockMvc.perform(get("/actuator/republish")).andExpect(status().isUnauthorized());
    }

    @Test
    void readingNeedsResourcesReadAndNothingElseImpliesIt() throws Exception {
        expect(get(API + "/people"), 200, SecurityRoles.RESOURCES_READ);
        expect(get(API + "/vehicles/positions"), 200, SecurityRoles.RESOURCES_READ);
        expect(get(API + "/people"), 403, SecurityRoles.RESOURCES_WRITE, SecurityRoles.RESOURCES_FLEET_WRITE,
                SecurityRoles.RESOURCES_LOCATION_WRITE, SecurityRoles.RESOURCES_DELETE);
    }

    @Test
    void peopleUnitsAndParkingSitesAreResourcesWrite() throws Exception {
        for (MockHttpServletRequestBuilder request : new MockHttpServletRequestBuilder[]{post(API + "/people"), patch(API + "/people/1"),
                post(API + "/units"), put(API + "/units/1/members"), post(API + "/units/1/members/2/leave"), post(API + "/parking-sites")}) {
            expect(request, 200, SecurityRoles.RESOURCES_WRITE);
        }
        expect(post(API + "/people"), 403, SecurityRoles.RESOURCES_READ, SecurityRoles.RESOURCES_FLEET_WRITE, SecurityRoles.RESOURCES_DELETE);
        expect(post(API + "/units"), 403, SecurityRoles.RESOURCES_FLEET_WRITE);
    }

    @Test
    void qualificationTypesAndTheQualificationsOfAPersonAreResourcesWrite() throws Exception {
        expect(get(API + "/qualification-types"), 200, SecurityRoles.RESOURCES_READ);
        expect(get(API + "/people/1/qualifications"), 200, SecurityRoles.RESOURCES_READ);
        for (MockHttpServletRequestBuilder request : new MockHttpServletRequestBuilder[]{post(API + "/qualification-types"),
                put(API + "/qualification-types/1"), patch(API + "/qualification-types/1"), post(API + "/people/1/qualifications"),
                patch(API + "/people/1/qualifications/2")}) {
            expect(request, 200, SecurityRoles.RESOURCES_WRITE);
        }
        expect(post(API + "/qualification-types"), 403, SecurityRoles.RESOURCES_READ, SecurityRoles.RESOURCES_FLEET_WRITE,
                SecurityRoles.RESOURCES_DELETE);
        expect(post(API + "/people/1/qualifications"), 403, SecurityRoles.RESOURCES_FLEET_WRITE, SecurityRoles.RESOURCES_LOCATION_WRITE);
        expect(delete(API + "/people/1/qualifications/2"), 200, SecurityRoles.RESOURCES_DELETE);
        expect(delete(API + "/qualification-types/1"), 200, SecurityRoles.RESOURCES_DELETE);
        expect(delete(API + "/people/1/qualifications/2"), 403, SecurityRoles.RESOURCES_WRITE);
    }

    @Test
    void vehiclesAndTheirModelsAreFleetWrite() throws Exception {
        expect(post(API + "/vehicles"), 200, SecurityRoles.RESOURCES_FLEET_WRITE);
        expect(patch(API + "/vehicle-types/1"), 200, SecurityRoles.RESOURCES_FLEET_WRITE);
        expect(post(API + "/vehicles"), 403, SecurityRoles.RESOURCES_WRITE, SecurityRoles.RESOURCES_LOCATION_WRITE);
    }

    @Test
    void theDocumentsOfAVehicleAreFleetWriteAndRemovingOneIsDelete() throws Exception {
        expect(get(API + "/vehicles/1/documents"), 200, SecurityRoles.RESOURCES_READ);
        expect(post(API + "/vehicles/1/documents"), 200, SecurityRoles.RESOURCES_FLEET_WRITE);
        expect(patch(API + "/vehicles/1/documents/2"), 200, SecurityRoles.RESOURCES_FLEET_WRITE);
        expect(post(API + "/vehicles/1/documents"), 403, SecurityRoles.RESOURCES_WRITE, SecurityRoles.RESOURCES_LOCATION_WRITE,
                SecurityRoles.RESOURCES_DELETE);
        expect(delete(API + "/vehicles/1/documents/2"), 200, SecurityRoles.RESOURCES_DELETE);
        expect(delete(API + "/vehicles/1/documents/2"), 403, SecurityRoles.RESOURCES_FLEET_WRITE);
    }

    @Test
    void instrumentsAreFleetWriteAndRetiringOneIsDelete() throws Exception {
        expect(get(API + "/instruments"), 200, SecurityRoles.RESOURCES_READ);
        expect(get(API + "/instruments/1/revisions"), 200, SecurityRoles.RESOURCES_READ);
        for (MockHttpServletRequestBuilder request : new MockHttpServletRequestBuilder[]{post(API + "/instruments"), put(API + "/instruments/1"),
                patch(API + "/instruments/1")}) {
            expect(request, 200, SecurityRoles.RESOURCES_FLEET_WRITE);
        }
        expect(post(API + "/instruments"), 403, SecurityRoles.RESOURCES_READ, SecurityRoles.RESOURCES_WRITE,
                SecurityRoles.RESOURCES_LOCATION_WRITE, SecurityRoles.RESOURCES_DELETE);
        expect(delete(API + "/instruments/1"), 200, SecurityRoles.RESOURCES_DELETE);
        expect(delete(API + "/instruments/1"), 403, SecurityRoles.RESOURCES_FLEET_WRITE);
    }

    @Test
    void recordingWhereAVehicleIsIsLocationWriteAndOnlyThat() throws Exception {
        expect(post(API + "/vehicles/1/locations"), 200, SecurityRoles.RESOURCES_LOCATION_WRITE);
        expect(post(API + "/vehicles/1/locations"), 403, SecurityRoles.RESOURCES_FLEET_WRITE, SecurityRoles.RESOURCES_WRITE);
        expect(patch(API + "/vehicles/1"), 403, SecurityRoles.RESOURCES_LOCATION_WRITE);
    }

    /**
     * Los puntos de acceso a la via se leen con {@code resources-read}, por la regla de todo {@code GET}, y no se
     * escriben con ningun permiso: el maestro es de mto-configuration y llega por sus datos maestros.
     */
    @Test
    void trackAccessPointsAreReadWithResourcesReadAndWrittenByNobody() throws Exception {
        expect(get(API + "/track-access-points?trackId=3&enabled=true"), 200, SecurityRoles.RESOURCES_READ);
        expect(get(API + "/track-access-points"), 403, SecurityRoles.RESOURCES_WRITE, SecurityRoles.RESOURCES_FLEET_WRITE,
                SecurityRoles.RESOURCES_LOCATION_WRITE, SecurityRoles.RESOURCES_DELETE);
        for (String role : new String[]{SecurityRoles.RESOURCES_WRITE, SecurityRoles.RESOURCES_FLEET_WRITE,
                SecurityRoles.RESOURCES_LOCATION_WRITE, SecurityRoles.RESOURCES_READ}) {
            expect(post(API + "/track-access-points"), 403, role);
            expect(put(API + "/track-access-points/77"), 403, role);
        }
    }

    @Test
    void theAbsencesOfAPersonAreResourcesWriteAndRemovingOneIsDelete() throws Exception {
        expect(get(API + "/people/1/absences"), 200, SecurityRoles.RESOURCES_READ);
        expect(post(API + "/people/1/absences"), 200, SecurityRoles.RESOURCES_WRITE);
        expect(patch(API + "/people/1/absences/2"), 200, SecurityRoles.RESOURCES_WRITE);
        expect(post(API + "/people/1/absences"), 403, SecurityRoles.RESOURCES_FLEET_WRITE, SecurityRoles.RESOURCES_LOCATION_WRITE,
                SecurityRoles.RESOURCES_DELETE, SecurityRoles.RESOURCES_TELEMATICS_WRITE);
        expect(delete(API + "/people/1/absences/2"), 200, SecurityRoles.RESOURCES_DELETE);
        expect(delete(API + "/people/1/absences/2"), 403, SecurityRoles.RESOURCES_WRITE);
    }

    @Test
    void theRepairsOfAVehicleAreFleetWrite() throws Exception {
        expect(get(API + "/vehicles/1/repairs"), 200, SecurityRoles.RESOURCES_READ);
        for (MockHttpServletRequestBuilder request : new MockHttpServletRequestBuilder[]{post(API + "/vehicles/1/repairs"),
                patch(API + "/vehicles/1/repairs/2"), post(API + "/vehicles/1/repairs/2/open"), post(API + "/vehicles/1/repairs/2/close"),
                post(API + "/vehicles/1/repairs/2/cancel")}) {
            expect(request, 200, SecurityRoles.RESOURCES_FLEET_WRITE);
        }
        expect(post(API + "/vehicles/1/repairs"), 403, SecurityRoles.RESOURCES_WRITE, SecurityRoles.RESOURCES_LOCATION_WRITE,
                SecurityRoles.RESOURCES_DELETE, SecurityRoles.RESOURCES_TELEMATICS_WRITE);
    }

    /** Las posiciones de los GPS las manda una cuenta de servicio con su rol, y ese rol no abre nada mas. */
    @Test
    void theGpsPositionsAreTelematicsWriteAndThatRoleOpensNothingElse() throws Exception {
        expect(post(API + "/telematics/positions"), 200, SecurityRoles.RESOURCES_TELEMATICS_WRITE);
        expect(post(API + "/telematics/positions"), 403, SecurityRoles.RESOURCES_WRITE, SecurityRoles.RESOURCES_FLEET_WRITE,
                SecurityRoles.RESOURCES_LOCATION_WRITE, SecurityRoles.RESOURCES_DELETE, SecurityRoles.RESOURCES_READ);
        expect(post(API + "/vehicles/1/locations"), 403, SecurityRoles.RESOURCES_TELEMATICS_WRITE);
        expect(patch(API + "/vehicles/1"), 403, SecurityRoles.RESOURCES_TELEMATICS_WRITE);
        expect(get(API + "/people"), 403, SecurityRoles.RESOURCES_TELEMATICS_WRITE);
    }

    @Test
    void theDiscrepancyReportIsReadWithResourcesRead() throws Exception {
        expect(get(API + "/reports/position-discrepancies"), 200, SecurityRoles.RESOURCES_READ);
        expect(get(API + "/reports/position-discrepancies"), 403, SecurityRoles.RESOURCES_WRITE, SecurityRoles.RESOURCES_FLEET_WRITE,
                SecurityRoles.RESOURCES_TELEMATICS_WRITE);
    }

    @Test
    void deletingIsResourcesDeleteAndWritingDoesNotImplyIt() throws Exception {
        expect(delete(API + "/people/1"), 200, SecurityRoles.RESOURCES_DELETE);
        expect(delete(API + "/vehicles/1"), 200, SecurityRoles.RESOURCES_DELETE);
        expect(delete(API + "/people/1"), 403, SecurityRoles.RESOURCES_WRITE, SecurityRoles.RESOURCES_FLEET_WRITE);
    }

    @Test
    void aRouteNobodyDeclaredIsDenied() throws Exception {
        expect(post(API + "/undeclared"), 403, SecurityRoles.RESOURCES_WRITE, SecurityRoles.RESOURCES_FLEET_WRITE,
                SecurityRoles.RESOURCES_LOCATION_WRITE, SecurityRoles.RESOURCES_DELETE);
    }

    @Test
    void writingThroughActuatorIsOpsWriteAndReadingItOpsMetrics() throws Exception {
        expect(post("/actuator/republish"), 403, SecurityRoles.OPS_METRICS, SecurityRoles.RESOURCES_WRITE);
        expect(get("/actuator/republish"), 403, SecurityRoles.RESOURCES_READ);
    }

    /**
     * Las sondas no llevan el {@code @PreAuthorize} de los controladores reales, asi que esto mira los
     * reales: todo {@code PUT}/{@code PATCH} cuyo cuerpo trae {@code active} retira con
     * {@code active=false}, y retirar es {@code resources-delete} como el {@code DELETE}. Un recurso
     * nuevo con {@code active} en su modificacion y sin la anotacion falla aqui.
     */
    @Test
    void everyUpdateThatCanDeactivateAlsoAsksForTheDeleteRole() throws Exception {
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        List<String> checked = new ArrayList<>();
        for (BeanDefinition controller : scanner.findCandidateComponents("com.alejandro.mtoresources.infrastructure.web.controller")) {
            for (Method method : Class.forName(controller.getBeanClassName()).getDeclaredMethods()) {
                if (!method.isAnnotationPresent(PutMapping.class) && !method.isAnnotationPresent(PatchMapping.class)) {
                    continue;
                }
                for (Parameter parameter : method.getParameters()) {
                    Class<?> body = parameter.getType() == MergePatch.class
                            ? (Class<?>) ((ParameterizedType) parameter.getParameterizedType()).getActualTypeArguments()[0]
                            : parameter.getType();
                    boolean carriesActive = body.isRecord()
                            && Arrays.stream(body.getRecordComponents()).anyMatch(component -> component.getName().equals("active"));
                    if (!carriesActive) {
                        continue;
                    }
                    String where = method.getDeclaringClass().getSimpleName() + "." + method.getName();
                    PreAuthorize rule = method.getAnnotation(PreAuthorize.class);
                    assertNotNull(rule, where + " deactivates without asking for resources-delete");
                    assertTrue(rule.value().contains(SecurityRoles.RESOURCES_DELETE) && rule.value().contains("deactivating"), where);
                    assertNotNull(body.getMethod("isDeactivating"), where);
                    checked.add(where);
                }
            }
        }
        assertTrue(checked.containsAll(List.of("VehicleTypeController.update", "VehicleTypeController.patch",
                "ParkingSiteController.update", "ParkingSiteController.patch", "PersonController.update", "VehicleController.patch",
                "QualificationTypeController.update", "QualificationTypeController.patch", "InstrumentController.update",
                "InstrumentController.patch")), checked.toString());
    }

    /**
     * El pool no da una conexion dentro de {@code spring.datasource.hikari.connection-timeout} (10 s, por
     * debajo de los 15 s del gateway): Spring lo dice con {@code CannotCreateTransactionException}, y es un
     * 503 {@code APP-503} con {@code Retry-After}, no el 500 {@code APP-500} del cajon de sastre.
     */
    @Test
    void aRequestThatGetsNoDatabaseConnectionInTimeIs503WithRetryAfterAndNotA500() throws Exception {
        mockMvc.perform(get(API + "/vehicle-types").with(withRoles(SecurityRoles.RESOURCES_READ)))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "1"))
                .andExpect(jsonPath("$.errorCode").value("APP-503"));
    }

    private void expect(MockHttpServletRequestBuilder request, int status, String... roles) throws Exception {
        mockMvc.perform(request.with(withRoles(roles))).andExpect(status().is(status));
    }

    private static JwtRequestPostProcessor withRoles(String... roles) {
        String[] authorities = new String[roles.length];
        for (int index = 0; index < roles.length; index++) {
            authorities[index] = SecurityAuthorityPrefixes.ROLE_PREFIX + roles[index];
        }
        return jwt().authorities(AuthorityUtils.createAuthorityList(authorities));
    }

    @RestController
    @RequestMapping(SecurityConfiguration.API)
    static class Probes {

        @GetMapping({"/people", "/vehicles/positions", "/qualification-types", "/people/{id}/qualifications", "/vehicles/{id}/documents",
                "/instruments", "/instruments/{id}/revisions", "/track-access-points", "/people/{id}/absences", "/vehicles/{id}/repairs",
                "/reports/position-discrepancies"})
        String read() {
            return "ok";
        }

        /** Lo que lanza Spring cuando Hikari no da una conexion a tiempo. */
        @GetMapping("/vehicle-types")
        String noConnection() {
            throw new CannotCreateTransactionException("Could not open JPA EntityManager for transaction",
                    new java.sql.SQLTransientConnectionException("HikariPool-1 - Connection is not available, request timed out after 10000ms"));
        }

        @PostMapping({"/people", "/units", "/parking-sites", "/vehicles", "/vehicles/{id}/locations", "/units/{id}/members/{person}/leave",
                "/undeclared", "/qualification-types", "/people/{id}/qualifications", "/vehicles/{id}/documents", "/instruments",
                "/track-access-points", "/people/{id}/absences", "/vehicles/{id}/repairs", "/vehicles/{id}/repairs/{repair}/open",
                "/vehicles/{id}/repairs/{repair}/close", "/vehicles/{id}/repairs/{repair}/cancel", "/telematics/positions"})
        String create() {
            return "ok";
        }

        @PatchMapping({"/people/{id}", "/vehicles/{id}", "/vehicle-types/{id}", "/qualification-types/{id}",
                "/people/{id}/qualifications/{qualification}", "/vehicles/{id}/documents/{document}", "/instruments/{id}",
                "/people/{id}/absences/{absence}", "/vehicles/{id}/repairs/{repair}"})
        String patchIt(@PathVariable String id) {
            return "ok";
        }

        @PutMapping({"/units/{id}/members", "/qualification-types/{id}", "/instruments/{id}", "/track-access-points/{id}"})
        String replace(@PathVariable String id) {
            return "ok";
        }

        @DeleteMapping({"/people/{id}", "/vehicles/{id}", "/qualification-types/{id}", "/people/{id}/qualifications/{qualification}",
                "/vehicles/{id}/documents/{document}", "/instruments/{id}", "/people/{id}/absences/{absence}"})
        String remove(@PathVariable String id) {
            return "ok";
        }
    }
}
