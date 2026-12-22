package com.alejandro.mtoresources.infrastructure.keycloak;

import com.alejandro.mtoresources.application.exception.KeycloakUnavailableException;
import com.alejandro.mtoresources.application.service.KeycloakDirectory;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.core.OAuth2AuthorizationException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.IntFunction;

/**
 * La Admin API de Keycloak con la cuenta de servicio, por paginas de {@value #PAGE} y hasta {@code maxPages}
 * ({@code app.keycloak.admin.max-pages}): un rol con mas miembros, un realm con mas usuarios o un Keycloak
 * que devolviera siempre una pagina llena es {@link KeycloakUnavailableException} y no un bucle sin fin. Un
 * rol que no existe (404) no tiene miembros; cualquier otro fallo (sin red, un 5xx, la cuenta de servicio
 * rechazada o sin token) es {@link KeycloakUnavailableException}. Sin circuito: la llama una persona que pide
 * un informe o que guarda una ficha, no un bucle.
 */
public class RestClientKeycloakDirectory implements KeycloakDirectory {

    static final int PAGE = 100;

    private static final ParameterizedTypeReference<List<DirectoryUser>> USERS = new ParameterizedTypeReference<>() {
    };

    private final RestClient restClient;
    private final boolean enabled;
    private final int maxPages;

    public RestClientKeycloakDirectory(RestClient restClient, boolean enabled, int maxPages) {
        this.restClient = restClient;
        this.enabled = enabled;
        this.maxPages = maxPages;
    }

    @Override
    public List<DirectoryUser> realmRoleMembers(String roleName) {
        return allPages("users holding " + roleName, first -> page("who holds " + roleName, true,
                "/roles/{role}/users?first={first}&max={max}&briefRepresentation=true", roleName, first, PAGE));
    }

    /**
     * {@code exact=true} compara el nombre entero, pero se vuelve a comprobar aqui: lo que se enlaza a una
     * persona es ese usuario y no otro que una version de Keycloak devolviera por parecido.
     */
    @Override
    public Optional<DirectoryUser> findUserByUsername(String username) {
        requireEnabled();
        return page("the user " + username, false, "/users?username={username}&exact=true&briefRepresentation=true", username)
                .stream()
                .filter(user -> user.username() != null && user.username().equalsIgnoreCase(username))
                .findFirst();
    }

    @Override
    public List<DirectoryUser> users() {
        return allPages("users in the realm", first -> page("the users of the realm", false,
                "/users?first={first}&max={max}&briefRepresentation=true", first, PAGE));
    }

    private void requireEnabled() {
        if (!enabled) {
            throw new KeycloakUnavailableException("Reading Keycloak is switched off (app.keycloak.admin.enabled=false)");
        }
    }

    private List<DirectoryUser> allPages(String what, IntFunction<List<DirectoryUser>> pageFrom) {
        requireEnabled();
        List<DirectoryUser> all = new ArrayList<>();
        for (int pages = 0; pages < maxPages; pages++) {
            // Quien espera esto tiene un plazo y, cumplido, interrumpe: no se pide otra pagina.
            if (Thread.currentThread().isInterrupted()) {
                throw new KeycloakUnavailableException("Reading the " + what + " was interrupted");
            }
            List<DirectoryUser> page = pageFrom.apply(pages * PAGE);
            all.addAll(page);
            if (page.size() < PAGE) {
                return all;
            }
        }
        throw new KeycloakUnavailableException("Keycloak has more than " + maxPages + " pages of " + PAGE + " " + what
                + " (app.keycloak.admin.max-pages)");
    }

    private List<DirectoryUser> page(String what, boolean missingIsEmpty, String uri, Object... variables) {
        try {
            List<DirectoryUser> users = restClient.get().uri(uri, variables).retrieve().body(USERS);
            return users == null ? List.of() : users;
        } catch (RestClientResponseException response) {
            if (missingIsEmpty && response.getStatusCode().isSameCodeAs(HttpStatus.NOT_FOUND)) {
                return List.of();
            }
            throw new KeycloakUnavailableException("Keycloak answered " + response.getStatusCode().value() + " reading " + what, response);
        } catch (RestClientException | OAuth2AuthorizationException failure) {
            throw new KeycloakUnavailableException("Keycloak cannot be read now (" + failure.getMessage() + ")", failure);
        }
    }
}
