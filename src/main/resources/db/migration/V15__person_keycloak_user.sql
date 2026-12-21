-- La persona y su usuario de Keycloak. Hasta ahora username y keycloak_user_id eran texto libre que nadie
-- comprobaba; desde ahora, al poner o cambiar el usuario de una persona el servicio lo busca en Keycloak
-- (400 PER-001 si no existe) y guarda su id (keycloak_user_id) y si esta activo (user_enabled). Los
-- eventos de mto-users (usuario borrado, desactivado, activado) los mantienen al dia.
--
-- Nada de lo que hay cambia: una persona de antes sigue con su usuario sin comprobar y user_enabled
-- nulo («no se sabe») hasta que se le vuelve a poner el usuario o llega un evento de mto-users que la
-- nombra. La regla es de lo que se escribe desde ahora.

ALTER TABLE person ADD COLUMN user_enabled boolean;
ALTER TABLE person_aud ADD COLUMN user_enabled boolean;
