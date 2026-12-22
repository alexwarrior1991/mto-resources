package com.alejandro.mtoresources.infrastructure.persistence.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.ForeignKey;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.validation.constraints.NotNull;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;
import org.hibernate.envers.Audited;

/**
 * Un vehiculo de la flota con el que trabaja un equipo. Uno de los de cada equipo es el principal
 * ({@code main}), que es tambien el {@code defaultVehicle} de su unidad. La fila se borra cuando el vehiculo
 * deja el equipo (su historia es la de Envers); las de un equipo desactivado se quedan y no cuentan para
 * «un vehiculo es de un solo equipo activo».
 */
@Entity
@Audited
@Table(name = "team_vehicle")
@Getter
@Setter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor(access = AccessLevel.PRIVATE)
@Builder
@ToString(callSuper = true, onlyExplicitlyIncluded = true)
public class TeamVehicle extends AuditableEntity {

    @NotNull
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "team_id", nullable = false, updatable = false, foreignKey = @ForeignKey(name = "fk_team_vehicle_team"))
    private OrganizationUnit team;

    @NotNull
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "vehicle_id", nullable = false, updatable = false, foreignKey = @ForeignKey(name = "fk_team_vehicle_vehicle"))
    private Vehicle vehicle;

    @NotNull
    @Builder.Default
    @Column(name = "main", nullable = false)
    @ToString.Include
    private Boolean main = false;

    public boolean isMain() {
        return Boolean.TRUE.equals(main);
    }
}
