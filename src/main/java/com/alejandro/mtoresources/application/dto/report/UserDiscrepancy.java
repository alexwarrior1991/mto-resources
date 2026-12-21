package com.alejandro.mtoresources.application.dto.report;

import com.alejandro.mtoresources.infrastructure.persistence.entity.PersonCategory;

import java.util.UUID;

/**
 * Una persona activa cuyo usuario no esta en Keycloak, o esta desactivado alli.
 *
 * @param keycloakUserId el id del usuario al que esta enlazada su ficha; nulo en una de antes de {@code V15}
 * @param reason         {@code USER_NOT_FOUND} o {@code USER_DISABLED}
 */
public record UserDiscrepancy(
        UUID personId,
        String personCode,
        String fullName,
        String username,
        PersonCategory category,
        String keycloakUserId,
        Reason reason
) {

    public enum Reason {
        /** Keycloak no tiene ningun usuario con ese nombre: se borro, o nunca existio (una ficha de antes de comprobarlo). */
        USER_NOT_FOUND,
        /** El usuario existe y esta desactivado: la persona no puede entrar. */
        USER_DISABLED
    }
}
