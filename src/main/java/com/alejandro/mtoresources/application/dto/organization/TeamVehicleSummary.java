package com.alejandro.mtoresources.application.dto.organization;

import java.util.UUID;

/** Un vehiculo de un equipo dentro de la respuesta de su unidad; {@code main} es el principal, su {@code defaultVehicle}. */
public record TeamVehicleSummary(UUID id, String code, String name, boolean main) {
}
