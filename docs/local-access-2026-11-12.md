# Recuperación del acceso local a Gator Mail

La autenticación central terminaba correctamente, pero la ruta
`/gator-mail/mail` devolvía HTTP 403. El usuario local estaba activo y tenía su
buzón asociado. Faltaba su fila en `app_oidc_identity`.

Se restauró la asociación exacta issuer/subject ya presente en las nueve
configuraciones OIDC locales. No se resolvió la identidad por coincidencia de
correo ni se modificó Keycloak.

La segunda causa era una versión antigua de `app_fn_has_mail_access`: exigía
destinos broker aunque esta base local no tiene ninguno. Se instaló la variante
autónoma existente en `db/app_fn_has_mail_access.sql`, que exige usuario activo,
correo vigente y asociación explícita usuario/dominio de buzón. Esta operación
es específica de la instalación autónoma local: no aplicar esta variante a una
instalación con destinos broker configurados, cuyo permiso explícito debe conservarse.

Antes de publicar se verificaron ambas correcciones con rollback: resolución de
identidad y buzón correctos; rechazo de identidad sin vincular, usuario inexistente
y usuario desactivado. La publicación se hizo con `gator-deployer exec-sql`, en
una transacción contra la base local de correo. No cambió contraseñas,
preferencias de SMS ni permisos de otras aplicaciones.

Verificación posterior: Firefox reutilizó la sesión autenticada; Mail respondió
HTTP 200 y sincronizó Entrada por IMAP. No fue necesario reiniciar Tomcat ni
volver a publicar el WAR.

Se respaldaron la función anterior, el estado inicial y los scripts de aplicación
y reversión. Al reaplicar manifiestos compartidos, comprobar que se conserve la
política autónoma.
