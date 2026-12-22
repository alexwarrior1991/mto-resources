-- Los vehiculos de un equipo. Hasta ahora un equipo tenia como mucho uno, su default_vehicle_id, y dos
-- equipos podian compartirlo. Desde ahora un equipo trabaja con uno o varios vehiculos de la flota, uno de
-- ellos el principal (main), que sigue siendo organization_unit.default_vehicle_id: esa columna se queda,
-- la mantiene al dia el servicio y es la que ya publican los eventos y leen los demas.
--
-- Un vehiculo es de un solo equipo ACTIVO a la vez (409 UNI-001). No hay indice unico que lo diga: que el
-- equipo este activo vive en otra tabla, y hoy dos equipos activos pueden compartir vehiculo, cosa que
-- esta migracion conserva (una fila para cada uno). Lo decide el servicio con las filas de esos vehiculos
-- bloqueadas, al escribir los vehiculos de un equipo o al reactivarlo. Las filas de un equipo desactivado
-- se quedan y no cuentan.

CREATE TABLE team_vehicle (
    id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    team_id uuid NOT NULL,
    vehicle_id uuid NOT NULL,
    main boolean NOT NULL DEFAULT false,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    created_by varchar(100) NOT NULL DEFAULT 'system',
    updated_by varchar(100) NOT NULL DEFAULT 'system',
    CONSTRAINT fk_team_vehicle_team FOREIGN KEY (team_id) REFERENCES organization_unit (id) ON DELETE RESTRICT,
    CONSTRAINT fk_team_vehicle_vehicle FOREIGN KEY (vehicle_id) REFERENCES vehicle (id) ON DELETE RESTRICT,
    CONSTRAINT uq_team_vehicle_team_vehicle UNIQUE (team_id, vehicle_id)
);

-- Un equipo tiene como mucho un vehiculo principal.
CREATE UNIQUE INDEX uq_team_vehicle_main ON team_vehicle (team_id) WHERE main;
CREATE INDEX idx_team_vehicle_vehicle ON team_vehicle (vehicle_id);

-- Gemela de Envers, como la de team_member, con su indice por fila (V14).
CREATE TABLE team_vehicle_aud (
    id uuid NOT NULL,
    rev integer NOT NULL,
    revtype smallint,
    team_id uuid,
    vehicle_id uuid,
    main boolean,
    CONSTRAINT pk_team_vehicle_aud PRIMARY KEY (rev, id),
    CONSTRAINT fk_team_vehicle_aud_revision FOREIGN KEY (rev) REFERENCES audit_revision (id)
);

CREATE INDEX idx_team_vehicle_aud_id_rev ON team_vehicle_aud (id, rev);

-- Lo que hay: el vehiculo por defecto de cada equipo es su vehiculo principal. Con su revision inicial,
-- como la siembra de V7, para que el historial de la fila no empiece vacio.
INSERT INTO team_vehicle (team_id, vehicle_id, main)
SELECT id, default_vehicle_id, true
FROM organization_unit
WHERE kind = 'TEAM' AND default_vehicle_id IS NOT NULL;

INSERT INTO audit_revision (id, timestamp, username, source)
SELECT nextval('audit_revision_seq'), (extract(epoch FROM now()) * 1000)::bigint, 'system', 'BASELINE'
WHERE EXISTS (SELECT 1 FROM team_vehicle);

INSERT INTO team_vehicle_aud (id, rev, revtype, team_id, vehicle_id, main)
SELECT id, currval('audit_revision_seq'), 0, team_id, vehicle_id, main
FROM team_vehicle;
