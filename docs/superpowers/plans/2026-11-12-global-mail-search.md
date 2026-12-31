# Búsqueda global de correo

**Estado: revertido el 2026-11-13 a petición del usuario.** Se restauró la búsqueda original por carpeta y se retiraron los selectores, la búsqueda IMAP global y su caché de resultados. Este documento conserva el historial, no describe el comportamiento vigente. La corrección independiente de acceso local se conserva.

**Objetivo:** encontrar mensajes en todas las carpetas del buzón propio por defecto, permitir elegir una carpeta concreta y elegir Todos, Remitente, Destinatarios (Para/CC/CCO), Asunto o Contenido.

**Arquitectura:** consultar IMAP en modo de sólo lectura para búsquedas con texto; conservar la caché existente al navegar sin búsqueda. Combinar coincidencias por fecha descendente y conservar carpeta y UID juntos. Reutilizar Jakarta Mail y los formularios existentes, sin dependencias ni migraciones.

**Alternativas:** ampliar la caché requeriría indexar cuerpos y sincronizar todas las carpetas; consultar IMAP permite buscar el contenido actual sin esa migración. Se elige IMAP para esta entrega.

**Revisión:** colisiones de UID entre carpetas, destinatarios CC/CCO, coincidencias exclusivas del cuerpo, navegación con criterio seleccionado y acciones sobre una selección de varias carpetas.

- [x] Agregar autopruebas de criterios, orden global, paginación e identidad carpeta/UID; comprobar fallo inicial con `./gradlew selfTest`.
- [x] Implementar búsqueda IMAP con una conexión, carpetas en modo READ_ONLY y paginación global.
- [x] Integrar resultados, enlaces y selecciones en `MailServlet`; validar antes de ejecutar acciones.
- [x] Agregar selector a ambas búsquedas y carpeta de origen a los resultados; adaptar arrastre y borrado.
- [x] Ejecutar `./gradlew check war`, comprobar pantallas renderizadas y documentar límites de la validación.

Verificación: `./gradlew check war -PuiFixtureDir=/tmp/gator-mail-search-ui` pasó. Playwright sobre las pantallas renderizadas pasó en 1600×1000 y 390×844: selección de ámbito, preservación del criterio, limpieza, selección y cargas de arrastre/borrado entre carpetas. Sin errores de ejecución, consola ni solicitudes fallidas. La revisión independiente no dejó hallazgos críticos o importantes. La validación inicial no consultó un buzón real.

Despliegue local (2026-11-12): publicado el WAR mediante `gator-deployer war-file --server=localhost --execute`. SHA-256 `77fb43da1d12938340217b62ea19093028e7ac68829f1d2c3039e7ac2b7376ee`; respaldo automático `gator-war-backups/20261112-17-14-20-088-22879`. Verificados recursos HTTP 200, entrada y redirección OAuth HTTP 302, y clases/pantalla expandidas iguales al WAR. Contexto: `http://localhost:8080/gator-mail/`. Sin validación autenticada de un buzón.

## Rendimiento (2026-11-12)

La consulta real anterior tardó 41.105 segundos en un buzón con 129 carpetas y 22 253 mensajes. Se reemplazó el recorrido secuencial por un máximo de cuatro consultas IMAP simultáneas y un pool de cuatro conexiones por Store. La última consulta se conserva durante dos minutos por sesión, separada por buzón, texto, campo y carpeta; paginar y abrir un resultado reutilizan esa instantánea. Actualizar, caducidad y operaciones POST autenticadas la invalidan. Las lecturas actualizan la bandera del resultado por carpeta y UID.

Verificación: `./gradlew check war` pasó; pruebas de paralelismo limitado, identidad carpeta/UID, paginación, caducidad, actualización explícita, cambios de clave, fallos recuperables y carreras con invalidación. Pendiente registrar mediciones tras la publicación local.

Reversión publicada en local el 2026-11-13, 10:02:06: WAR `9434add793af2256bd5ffd5f0fa015a1a749c568966617d50c863fb99be19681`. `./gradlew clean check war` pasó. Código de aplicación, JavaScript, CSS, plantilla y autopruebas restaurados exactamente a HEAD. Se conservaron la asociación OIDC y la política autónoma de acceso local de `docs/local-access-2026-11-12.md`. Respaldo del WAR sustituido: `gator-war-backups/20261113-10-02-05-045-8079`.
