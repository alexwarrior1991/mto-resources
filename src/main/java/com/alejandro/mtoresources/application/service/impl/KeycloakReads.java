package com.alejandro.mtoresources.application.service.impl;

import com.alejandro.mtoresources.application.exception.KeycloakUnavailableException;
import com.alejandro.mtoresources.configuration.async.AsyncConfiguration;
import com.alejandro.mtoresources.configuration.keycloak.KeycloakAdminProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Una lectura de Keycloak con plazo ({@code app.keycloak.admin.report-deadline}, por debajo de los 15 s del
 * gateway): cada llamada tiene su timeout, pero el token y la lectura (o varias paginas seguidas) suman, y un
 * Keycloak lento en todas contestaba con el gateway ya rendido. Corre en un hilo aparte para poder dejar de
 * esperarla; cumplido el plazo se interrumpe y es 503 {@code KCK-503}. Quien la llama no tiene abierta una
 * transaccion ni retiene ninguna fila: Keycloak va antes.
 */
@Component
class KeycloakReads {

    private final AsyncTaskExecutor executor;
    private final Duration deadline;

    @Autowired
    KeycloakReads(@Qualifier(AsyncConfiguration.TASK_EXECUTOR) AsyncTaskExecutor executor, KeycloakAdminProperties properties) {
        this(executor, properties.reportDeadline());
    }

    KeycloakReads(AsyncTaskExecutor executor, Duration deadline) {
        this.executor = executor;
        this.deadline = deadline;
    }

    /** Lo que lee {@code reading}, o {@code KCK-503} si Keycloak no lo ha dicho todo dentro del plazo. */
    <T> T within(String what, Callable<T> reading) {
        Future<T> future = executor.submit(reading);
        try {
            return future.get(deadline.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException late) {
            future.cancel(true);
            throw new KeycloakUnavailableException("Keycloak did not answer " + what + " within " + deadline.toMillis()
                    + " ms (app.keycloak.admin.report-deadline)");
        } catch (InterruptedException interrupted) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new KeycloakUnavailableException("Reading Keycloak was interrupted", interrupted);
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof RuntimeException failure) {
                throw failure;
            }
            throw new KeycloakUnavailableException("Keycloak cannot be read now (" + failed.getCause() + ")", failed.getCause());
        }
    }
}
