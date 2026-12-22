package com.alejandro.mtoresources.infrastructure.persistence.repository;

import com.alejandro.mtoresources.infrastructure.persistence.entity.TeamVehicle;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

public interface TeamVehicleRepository extends JpaRepository<TeamVehicle, UUID> {

    /** Los vehiculos de un equipo, por su codigo: el orden en el que salen en su respuesta y en su evento. */
    @Query("select tv from TeamVehicle tv join fetch tv.vehicle v join fetch v.type where tv.team.id = :teamId order by v.code")
    List<TeamVehicle> findByTeam(@Param("teamId") UUID teamId);

    /**
     * Las filas de esos vehiculos en OTROS equipos activos: un vehiculo es de un solo equipo activo a la vez.
     * Solo vale con las filas de esos vehiculos bloqueadas ({@code VehicleRepository.lockAllInIdOrder}), que es
     * lo que pone en fila a dos equipos que quieren el mismo.
     */
    @Query("""
            select tv from TeamVehicle tv join fetch tv.team t join fetch tv.vehicle v
            where v.id in :vehicleIds and t.active = true and t.id <> :teamId
            order by v.code, t.code
            """)
    List<TeamVehicle> findInOtherActiveTeams(@Param("vehicleIds") Collection<UUID> vehicleIds, @Param("teamId") UUID teamId);
}
