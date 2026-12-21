package com.alejandro.mtoresources.application.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

import java.util.List;
import java.util.Optional;

/**
 * Lo que este servicio lee de Keycloak: quien tiene cada perfil de puesto y que usuarios hay, para el
 * informe de discrepancias, y el usuario de un nombre, para enlazarlo a una persona. Nunca escribe el realm. Si Keycloak no responde, rechaza la cuenta de servicio o la lectura esta
 * apagada, {@code KeycloakUnavailableException} (503 {@code KCK-503}).
 */
public interface KeycloakDirectory {

    /**
     * Los usuarios con ese rol de realm asignado directamente (no por un grupo ni dentro de otro compuesto),
     * todos. Vacio si el rol no existe en el realm.
     */
    List<DirectoryUser> realmRoleMembers(String roleName);

    /**
     * El usuario con exactamente ese nombre (Keycloak los guarda en minusculas; se compara sin ellas), o
     * vacio si no hay ninguno.
     */
    Optional<DirectoryUser> findUserByUsername(String username);

    /** Todos los usuarios del realm, tambien los desactivados y las cuentas de servicio. */
    List<DirectoryUser> users();

    /** Un usuario de Keycloak: su id, su nombre de usuario y si esta activo; lo demas que mande se ignora. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record DirectoryUser(String id, String username, Boolean enabled) {
    }
}
