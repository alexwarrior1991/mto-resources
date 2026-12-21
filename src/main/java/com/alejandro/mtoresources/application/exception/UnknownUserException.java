package com.alejandro.mtoresources.application.exception;

/**
 * El usuario que se quiere dar a una persona no vale: no existe en Keycloak, o es una cuenta de servicio
 * ({@code service-account-*}). Responde 400 {@code PER-001}, con el error en el campo {@code username}; nada
 * se ha escrito. Que Keycloak no responda es otra cosa (503 {@code KCK-503}): un usuario sin comprobar nunca
 * se da por bueno.
 */
public class UnknownUserException extends BusinessException {

    public static final String FIELD = "username";

    public UnknownUserException(String message) {
        super(message);
    }
}
