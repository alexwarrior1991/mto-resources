package com.alejandro.mtoresources.infrastructure.keycloak;

import com.alejandro.mtoresources.application.exception.KeycloakUnavailableException;
import com.alejandro.mtoresources.application.service.KeycloakDirectory;
import com.alejandro.mtoresources.configuration.keycloak.KeycloakAdminProperties;
import com.alejandro.mtoresources.configuration.keycloak.KeycloakClientConfiguration;
import com.alejandro.mtoresources.configuration.security.KeycloakHttpProperties;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.security.oauth2.client.InMemoryOAuth2AuthorizedClientService;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientService;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.OAuth2AuthorizationException;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withResourceNotFound;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/**
 * La lectura de la Admin API de Keycloak (el informe de discrepancias y el usuario de una persona), contra un
 * servidor simulado: las paginas, un rol o un usuario que no existe y lo que convierte en {@code KCK-503}. La cuenta de servicio y su token son
 * los de Spring Security, que ya prueba el proyecto.
 */
class KeycloakClientTest {

    private static final String ADMIN = "http://keycloak.test/admin/realms/mto";

    private final RestClient.Builder builder = RestClient.builder().baseUrl(ADMIN);
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final RestClientKeycloakDirectory directory = new RestClientKeycloakDirectory(builder.build(), true, 50);

    @Test
    void theMembersOfARoleArePagedUntilAShortPageAndWhatElseKeycloakSaysIsIgnored() {
        server.expect(requestTo(ADMIN + "/roles/mto-position-worker/users?first=0&max=100&briefRepresentation=true"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(users(0, 100), MediaType.APPLICATION_JSON));
        server.expect(requestTo(ADMIN + "/roles/mto-position-worker/users?first=100&max=100&briefRepresentation=true"))
                .andRespond(withSuccess(users(100, 1), MediaType.APPLICATION_JSON));

        List<KeycloakDirectory.DirectoryUser> members = directory.realmRoleMembers("mto-position-worker");

        assertEquals(101, members.size());
        assertEquals("user.0", members.getFirst().username());
        assertEquals("user.100", members.getLast().username());
        assertEquals(Boolean.TRUE, members.getFirst().enabled());
        server.verify();
    }

    @Test
    void aRoleThatDoesNotExistHasNoMembers() {
        server.expect(requestTo(ADMIN + "/roles/mto-position-not-in-the-realm/users?first=0&max=100&briefRepresentation=true"))
                .andRespond(withResourceNotFound());

        assertEquals(List.of(), directory.realmRoleMembers("mto-position-not-in-the-realm"));
    }

    @Test
    void anyOtherAnswerIsKeycloakUnavailableAndSwitchedOffNothingIsCalled() {
        server.expect(requestTo(ADMIN + "/roles/mto-position-worker/users?first=0&max=100&briefRepresentation=true"))
                .andRespond(withServerError());
        server.expect(requestTo(ADMIN + "/roles/mto-position-worker/users?first=0&max=100&briefRepresentation=true"))
                .andRespond(withStatus(HttpStatus.FORBIDDEN));

        KeycloakUnavailableException down = assertThrows(KeycloakUnavailableException.class, () -> directory.realmRoleMembers("mto-position-worker"));
        assertTrue(down.getMessage().contains("500"), down.getMessage());
        KeycloakUnavailableException refused = assertThrows(KeycloakUnavailableException.class,
                () -> directory.realmRoleMembers("mto-position-worker"));
        assertTrue(refused.getMessage().contains("403"), "The service account without its roles: " + refused.getMessage());
        server.verify();

        RestClientKeycloakDirectory off = new RestClientKeycloakDirectory(RestClient.builder().baseUrl(ADMIN).build(), false, 50);
        assertThrows(KeycloakUnavailableException.class, () -> off.realmRoleMembers("mto-position-worker"));
    }

    /** Un perfil con mas paginas que el tope (o un Keycloak que siempre devuelve una llena) no es un bucle sin fin. */
    @Test
    void aRoleWithMorePagesThanTheCapIsKeycloakUnavailableInsteadOfAnEndlessLoop() {
        RestClient.Builder capped = RestClient.builder().baseUrl(ADMIN);
        MockRestServiceServer cappedServer = MockRestServiceServer.bindTo(capped).build();
        cappedServer.expect(requestTo(ADMIN + "/roles/mto-position-worker/users?first=0&max=100&briefRepresentation=true"))
                .andRespond(withSuccess(users(0, 100), MediaType.APPLICATION_JSON));
        cappedServer.expect(requestTo(ADMIN + "/roles/mto-position-worker/users?first=100&max=100&briefRepresentation=true"))
                .andRespond(withSuccess(users(100, 100), MediaType.APPLICATION_JSON));

        KeycloakUnavailableException tooMany = assertThrows(KeycloakUnavailableException.class,
                () -> new RestClientKeycloakDirectory(capped.build(), true, 2).realmRoleMembers("mto-position-worker"));

        assertTrue(tooMany.getMessage().contains("more than 2 pages"), tooMany.getMessage());
        cappedServer.verify();
    }

    /**
     * El usuario de una persona se busca por su nombre exacto: Keycloak lo devuelve como esta (activo o no), el
     * que solo se parece no vale, y el que no existe es «no existe», no un error. Cualquier otra respuesta es
     * {@code KCK-503}: sin Keycloak no se da por bueno ningun usuario.
     */
    @Test
    void aUserIsLookedUpByItsExactUsernameAndOneThatDoesNotExistIsNotAnError() {
        server.expect(requestTo(ADMIN + "/users?username=ana.nueva&exact=true&briefRepresentation=true"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess("[{\"id\":\"id-ana\",\"username\":\"ana.nueva\",\"enabled\":false,\"email\":\"ignored\"}]",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo(ADMIN + "/users?username=nobody&exact=true&briefRepresentation=true"))
                .andRespond(withSuccess("[]", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ADMIN + "/users?username=ana&exact=true&briefRepresentation=true"))
                .andRespond(withSuccess("[{\"id\":\"id-ana\",\"username\":\"ana.nueva\",\"enabled\":true}]", MediaType.APPLICATION_JSON));
        server.expect(requestTo(ADMIN + "/users?username=ana.nueva&exact=true&briefRepresentation=true"))
                .andRespond(withServerError());

        KeycloakDirectory.DirectoryUser found = directory.findUserByUsername("ana.nueva").orElseThrow();
        assertEquals("id-ana", found.id());
        assertEquals("ana.nueva", found.username());
        assertEquals(Boolean.FALSE, found.enabled());
        assertTrue(directory.findUserByUsername("nobody").isEmpty());
        assertTrue(directory.findUserByUsername("ana").isEmpty(), "Another user that only looks like it is not that user");
        assertThrows(KeycloakUnavailableException.class, () -> directory.findUserByUsername("ana.nueva"));
        server.verify();

        RestClientKeycloakDirectory off = new RestClientKeycloakDirectory(RestClient.builder().baseUrl(ADMIN).build(), false, 50);
        assertThrows(KeycloakUnavailableException.class, () -> off.findUserByUsername("ana.nueva"));
    }

    /** Los usuarios del realm, para el informe, paginados como los de un perfil y con el mismo tope. */
    @Test
    void theUsersOfTheRealmArePagedUntilAShortPageWithTheSameCap() {
        server.expect(requestTo(ADMIN + "/users?first=0&max=100&briefRepresentation=true"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(users(0, 100), MediaType.APPLICATION_JSON));
        server.expect(requestTo(ADMIN + "/users?first=100&max=100&briefRepresentation=true"))
                .andRespond(withSuccess(users(100, 2), MediaType.APPLICATION_JSON));

        assertEquals(102, directory.users().size());
        server.verify();

        RestClient.Builder capped = RestClient.builder().baseUrl(ADMIN);
        MockRestServiceServer cappedServer = MockRestServiceServer.bindTo(capped).build();
        cappedServer.expect(requestTo(ADMIN + "/users?first=0&max=100&briefRepresentation=true"))
                .andRespond(withSuccess(users(0, 100), MediaType.APPLICATION_JSON));
        KeycloakUnavailableException tooMany = assertThrows(KeycloakUnavailableException.class,
                () -> new RestClientKeycloakDirectory(capped.build(), true, 1).users());
        assertTrue(tooMany.getMessage().contains("more than 1 pages"), tooMany.getMessage());
    }

    /**
     * Un Keycloak que acepta la conexion y no contesta al pedirle el token: el cliente de token por defecto de
     * Spring Security no tiene plazo y dejaba colgado para siempre a quien pedia el informe. Con el plazo de
     * {@code app.keycloak.http.token-read-timeout} es {@code KCK-503}.
     */
    @Test
    void aKeycloakThatAcceptsTheTokenRequestAndNeverAnswersIsKeycloakUnavailableWithinTheTimeout() throws Exception {
        try (ServerSocket mute = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            String keycloak = "http://127.0.0.1:" + mute.getLocalPort();
            RestClientKeycloakDirectory wired = wiredDirectory(keycloak, keycloak + "/realms/mto/protocol/openid-connect/token");

            KeycloakUnavailableException down = assertTimeoutPreemptively(Duration.ofSeconds(5),
                    () -> assertThrows(KeycloakUnavailableException.class, () -> wired.realmRoleMembers("mto-position-worker")),
                    "The token request has no timeout");

            assertInstanceOf(OAuth2AuthorizationException.class, down.getCause(), "It is the token request that timed out");
        }
    }

    /**
     * El cliente de token con plazo sigue siendo el de OAuth2: manda el formulario de client_credentials con
     * el secreto en Basic, lee la respuesta de token (el Bearer sale hacia la Admin API), convierte un 400 de
     * OAuth2 en su error y deja leer el 401 de un secreto rechazado.
     */
    @Test
    void theTokenClientWithTimeoutsStillSpeaksOAuth2TheTokenTravelsAsBearerAndARefusedSecretIsItsError() throws Exception {
        List<String> tokenRequests = new CopyOnWriteArrayList<>();
        List<String> bearers = new CopyOnWriteArrayList<>();
        HttpServer keycloak = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        keycloak.createContext("/realms/mto/protocol/openid-connect/token", exchange -> {
            tokenRequests.add(exchange.getRequestHeaders().getFirst("Content-Type") + "|" + exchange.getRequestHeaders().getFirst("Authorization")
                    + "|" + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, 200, "{\"access_token\":\"the-token\",\"token_type\":\"Bearer\",\"expires_in\":300}");
        });
        keycloak.createContext("/realms/disabled/token", exchange -> respond(exchange, 400,
                "{\"error\":\"unauthorized_client\",\"error_description\":\"Client not enabled to retrieve service account\"}"));
        keycloak.createContext("/realms/refused/token", exchange -> {
            exchange.getResponseHeaders().add("WWW-Authenticate", "Basic realm=\"mto\"");
            respond(exchange, 401, "{\"error\":\"invalid_client\",\"error_description\":\"Invalid client or Invalid client credentials\"}");
        });
        keycloak.createContext("/admin/realms/mto/roles/", exchange -> {
            bearers.add(exchange.getRequestHeaders().getFirst("Authorization"));
            respond(exchange, 200, users(0, 1));
        });
        keycloak.start();
        try {
            String base = "http://127.0.0.1:" + keycloak.getAddress().getPort();

            List<KeycloakDirectory.DirectoryUser> members = wiredDirectory(base, base + "/realms/mto/protocol/openid-connect/token")
                    .realmRoleMembers("mto-position-worker");

            assertEquals(List.of("user.0"), members.stream().map(KeycloakDirectory.DirectoryUser::username).toList());
            assertEquals(List.of("Bearer the-token"), bearers);
            assertEquals(1, tokenRequests.size());
            assertTrue(tokenRequests.getFirst().startsWith("application/x-www-form-urlencoded"), tokenRequests.getFirst());
            assertTrue(tokenRequests.getFirst().contains("|Basic "), tokenRequests.getFirst());
            assertTrue(tokenRequests.getFirst().endsWith("grant_type=client_credentials"), tokenRequests.getFirst());

            // Un 400 con el error de OAuth2 lo lee OAuth2ErrorResponseErrorHandler: llega su codigo.
            KeycloakUnavailableException disabled = assertThrows(KeycloakUnavailableException.class,
                    () -> wiredDirectory(base, base + "/realms/disabled/token").realmRoleMembers("mto-position-worker"));
            assertEquals("unauthorized_client", assertInstanceOf(OAuth2AuthorizationException.class, disabled.getCause()).getError()
                    .getErrorCode(), "The OAuth2 error handler is still there");

            // El 401 de un secreto rechazado (con su WWW-Authenticate) se lee, como con el cliente por defecto:
            // el manejador de OAuth2 solo interpreta el 400, y lo demas llega como invalid_token_response con el estado.
            KeycloakUnavailableException refused = assertThrows(KeycloakUnavailableException.class,
                    () -> wiredDirectory(base, base + "/realms/refused/token").realmRoleMembers("mto-position-worker"));
            OAuth2AuthorizationException error = assertInstanceOf(OAuth2AuthorizationException.class, refused.getCause());
            assertEquals("invalid_token_response", error.getError().getErrorCode());
            assertTrue(error.getError().getDescription().contains("401") && error.getError().getDescription().contains("invalid_client"),
                    error.getError().getDescription());
        } finally {
            keycloak.stop(0);
        }
    }

    /** El directorio como lo arma la configuracion real, con su gestor de tokens, contra ese Keycloak y con plazos de test. */
    private static RestClientKeycloakDirectory wiredDirectory(String keycloakUrl, String tokenUri) {
        ClientRegistration registration = ClientRegistration.withRegistrationId("mto-resources-svc")
                .clientId("mto-resources-svc")
                .clientSecret("not-a-secret")
                .authorizationGrantType(AuthorizationGrantType.CLIENT_CREDENTIALS)
                .tokenUri(tokenUri)
                .build();
        ClientRegistrationRepository registrations = new InMemoryClientRegistrationRepository(registration);
        DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        beans.registerSingleton("registrations", registrations);
        beans.registerSingleton("authorizedClients", new InMemoryOAuth2AuthorizedClientService(registrations));
        Duration timeout = Duration.ofMillis(300);
        return new KeycloakClientConfiguration().keycloakDirectory(RestClient.builder(),
                new KeycloakAdminProperties(true, keycloakUrl, "mto", "mto-resources-svc", Duration.ofSeconds(12), 50),
                new KeycloakHttpProperties(timeout, timeout, timeout, timeout),
                beans.getBeanProvider(ClientRegistrationRepository.class), beans.getBeanProvider(OAuth2AuthorizedClientService.class));
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status, String json) throws java.io.IOException {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        try (exchange) {
            exchange.getResponseBody().write(body);
        }
    }

    private static String users(int from, int count) {
        return IntStream.range(from, from + count)
                .mapToObj(i -> "{\"id\":\"id-" + i + "\",\"username\":\"user." + i + "\",\"enabled\":true,\"email\":\"user." + i
                        + "@mto.local\",\"createdTimestamp\":1}")
                .collect(Collectors.joining(",", "[", "]"));
    }
}
