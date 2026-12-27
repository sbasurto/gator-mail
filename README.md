# Gator Mail

Cliente web IMAP ligero integrado con las cuentas, grupos y aplicaciones de
Gator. El primer alcance permite iniciar sesión, verificar opcionalmente el acceso
mediante una clave enviada por SMS, consultar las carpetas IMAP y leer
mensajes de texto o HTML aislado. También permite mover, renombrar y eliminar
carpetas directamente en el servidor IMAP, redactar en Markdown y guardar el
resultado como texto y HTML sanitizado en Borradores. Los mensajes se pueden
buscar, seleccionar y eliminar por bloque, o mover arrastrándolos a otra carpeta.
Las carpetas se renombrarán o eliminarán desde su menú de clic derecho.
El buzón pagina 20 mensajes de forma predeterminada y permite mostrar 20, 40,
60, 80 o 100 mensajes por página.
La redacción admite Para, CC y CCO, con selección múltiple desde el directorio
de contactos asociado a los grupos del usuario.

Keycloak autentica al usuario y el mismo token OAuth2 abre su
buzón en Dovecot mediante XOAUTH2. Exim recibe el envío por SMTPS desde la IP
autorizada de la aplicación, con el remitente fijado al buzón autenticado y sin
almacenar contraseñas por usuario.

## Requisitos

- Java 21 y un contenedor compatible con Jakarta Servlet 6.1, como Tomcat 11.
- PostgreSQL con el esquema autónomo de Gator Mail instalado.
- Keycloak 26.7 con el proveedor de usuarios Gator instalado.
- Dovecot 2.3.21 o posterior con TLS, `OAUTHBEARER` y `XOAUTH2`.
- `gator-lib` 1.0.0-SNAPSHOT. Durante el desarrollo se resuelve como un build
  compuesto desde `../gator-lib`.

## Listados compartidos

El WAR incluye el motor canónico `../../internal/lib/js/pool.js`. Para compilar
se requiere ese archivo junto al árbol de proyectos Java. Los siete listados de
`screens/mail.json` usan `getPool` con filas DOM autorizadas por Mail. El motor
ordena y controla las columnas sin interpretar el texto del correo como HTML.
Correo ordena la página visible. En Contactos, Mis carpetas, Usuarios, Mis filtros,
Spam global y Actividad reciente, el servlet busca y ordena antes de paginar
los registros autorizados. Solo un administrador puede consultar propietario y grupos.

## Configuración IMAP

El proceso de Tomcat puede recibir estas variables de entorno:

- `GATOR_MAIL_IMAP_HOST` (predeterminado: `mail.soft-gator.com`)
- `GATOR_MAIL_IMAP_PORT` (predeterminado: `993`)
- `GATOR_MAIL_SMTP_HOST` (predeterminado: `mail.soft-gator.com`)
- `GATOR_MAIL_SMTP_PORT` (predeterminado: `465`)
- `GATOR_MAIL_OAUTH_ISSUER` (issuer HTTPS; si falta, usa `GATOR_OIDC_ISSUER`;
  debe definirse al menos una de las dos variables, sin URL incorporada)
- `GATOR_MAIL_OAUTH_REDIRECT_URI` (opcional; se calcula desde la petición si
  no se define)
- `GATOR_MAIL_SMS_ENABLED` (`true` para habilitar el desafío; deshabilitado por defecto)
- `GATOR_MAIL_SMS_ENDPOINT` (opcional; URL HTTPS del proveedor de desafíos)
- `GATOR_MAIL_SMS_SECRET` (secreto Bearer compartido con ese proveedor)
- `GATOR_MAIL_EVENT_ENDPOINT` (opcional; URL HTTPS para sincronizar eventos)
- `GATOR_MAIL_EVENT_SECRET` (secreto Bearer compartido con ese endpoint)
- `GATOR_MAIL_USER_PROVISIONER` (opcional; por defecto
  `/usr/local/sbin/gator-mail-user-add`)
- `GATOR_MAIL_USER_DELETER` (opcional; por defecto
  `/usr/local/sbin/gator-mail-user-delete`)

El cliente público `gator-mail` debe habilitar Authorization Code con PKCE S256
y registrar exactamente los URI de retorno usados por cada entorno.
El tema anterior de entrada y salida se encuentra en `keycloak-theme/gator-mail`.
El login estándar por aplicación está en [`keycloak-theme/gator-standard`](keycloak-theme/gator-standard/README.md), con nombre y logo de la configuración existente.

## Arquitectura híbrida de Gator Mail

Dovecot conserva el mensaje MIME original y el estado oficial de cada buzón.
PostgreSQL mantiene una copia reconstruible para consultar el correo.

![Arquitectura de Gator Mail con Dovecot, PostgreSQL y archivos privados](docs/diagramas/arquitectura-gator-mail.png)

**Lectura y búsqueda.** Las carpetas, los contadores y los encabezados se consultan en
`mail_carpetas` y `mail_mensajes_resumen`. La búsqueda incluye remitente, Para, CC,
CCO, asunto, fecha y estado. En Enviados se muestran los destinatarios.
`mail_mensajes_contenido` guarda el mensaje procesado por el lector, incluidos texto,
HTML, encabezados y metadatos de adjuntos. La vista previa conserva el estado de
lectura. Al abrir, imprimir, responder o reenviar se reutiliza la copia disponible.
Si falta, se recupera por IMAP. El filtro de contenido busca en PostgreSQL cuando
la carpeta está completa. Mientras se llena, ese filtro consulta IMAP, al igual
que los filtros de destacados y adjuntos.

**Sincronización.** Al entrar al buzón se programa una tarea por cuenta en la
instancia de Mail. Comienza tras dos segundos y espera un minuto entre rondas.
Revisa Entrada, la carpeta seleccionada y otra por turno. Cada 15 rondas revisa
el árbol de carpetas. Recupera hasta ocho cuerpos pendientes por carpeta y ronda
con `PEEK`. La tarea usa la sesión verificada y se detiene al cerrar sesión o
caducar el token. Volver a la bandeja la reactiva. **Mostrar** fuerza una consulta
inmediata. La pantalla refleja los cambios externos al volver a consultar la lista.

Cada mensaje se identifica por buzón, carpeta, `UIDVALIDITY` y `UID`. Se consultan
altas con `UIDNEXT` y cambios de estado con `MODSEQ` cuando está disponible.
Tras una eliminación se concilia la carpeta y se conservan las copias que siguen
vigentes. Un cambio de `UIDVALIDITY` invalida la generación anterior. Las acciones
de marcar, mover y eliminar pasan por Dovecot primero. Tras su confirmación se
actualizan los contadores de las filas afectadas y se prioriza el destino.

**Adjuntos.** La primera descarga guarda hasta 1 MiB en `mail_mensajes_adjuntos`.
Los mayores, hasta el límite de 25 MiB, se guardan en archivos privados con UUID.
La tabla registra la referencia, el tamaño y la huella SHA-256. Si falta un archivo
o falla la verificación, se vuelve a descargar desde Dovecot. Configure
`GATOR_MAIL_ATTACHMENT_DIR` como ruta absoluta y exclusiva de la base, fuera de
la raíz web, propiedad del servicio con permisos `0700`. Por defecto se usa
`gator-mail-attachments` bajo `java.io.tmpdir`. Se reserva 1 GiB libre antes de
escribir. Cada hora se retiran archivos propios sin referencia con más de una hora
de antigüedad. Proteja la base y sus respaldos como el propio buzón.

### Instalación y pruebas

Antes del WAR, aplique en `db_gatormail` los cambios canónicos de `internal`
mediante `gator-deployer`. Si la base autónoma aún carece de la estructura de buzones, aplique primero
en una etapa separada `app_usuario_mail/20261227_033__buzon_autonomo.sql` y
`mail_carpetas/20261227_034__buzon_autonomo.sql` con sus verificaciones.
Estos cambios requieren `app_usuarios` y dejan el directorio de buzones vacío.
Antes de habilitar usuarios compruebe que `pg_mail_master` y
`pg_gatormail_identity` correspondan al ambiente de destino.
Aplique en orden los cambios de `deploy/schema/changes/app` para
`mail_mensajes_resumen/20261102_004__cache_recipient_headers.sql`,
`mail_mensajes_contenido/20261227_031__contenido_correo.sql` y
`mail_mensajes_adjuntos/20261227_032__adjuntos_correo.sql`. Publique después
las funciones de `mail/postgresql/mail_pg_cache.sql`, reflejadas en
`db/mail_cache.sql`. Repita la validación del esquema antes de instalar el WAR.

En una base desechable con el esquema de Mail y dos usuarios, ejecute
`db/mail_cache_test.sql`, `db/mail_sent_test.sql` y `db/mail_hybrid_test.sql`
con `psql -v ON_ERROR_STOP=1`. Para la prueba JDBC use los usuarios
`first@test.invalid` y `second@test.invalid`, defina `PGUSER`, `PGPASSWORD`
y el puerto de la instancia desechable en `PGPORT`. Ejecute
`./gradlew hybridMailTest`. La prueba crea carpetas temporales y verifica
aislamiento, búsqueda, contadores, integridad y limpieza de adjuntos.

El tablero calcula los remitentes de los últimos siete días y los históricos
con `db/mail_sender_rankings.sql`, exclusivamente a partir de la caché de Entrada.
El benchmark reversible `db/mail_cache_benchmark.sql` mide listado y rankings
con 100 000 encabezados y siempre termina con `rollback`.
El directorio autónomo se instala con `db/mail_contacts.sql`; no requiere
tablas externas ni copia hashes de usuario.
El guardado de contactos desde las aplicaciones Gator mediante `mail-sms.jsp`
requiere `db/mail_login_contact.sql` en la base autónoma de correo, después de
`db/mail_admin.sql`. Se verifica con `db/mail_login_contact_test.sql` (rollback).
Esta variante utiliza `mail_usuario_telefonos` y conserva usuarios, contraseñas
y permisos existentes.

La administración de usuarios y contactos se instala con `db/mail_admin.sql`;
las cuentas asociadas a `sbasurto@soft-gator.com` y la cuenta local `admin`
quedan autorizadas inicialmente y pueden ampliarse desde la tabla
`mail_administradores`.

La administración central permanece desactivada por defecto. El parámetro de
contexto confiable `gator.identityAdmin.enabled=true` la habilita; si el parámetro
no existe se consulta `GATOR_IDENTITY_ADMIN_ENABLED`. Un parámetro de contexto
`false` prevalece sobre el entorno. Desactivada, conserva las rutas anteriores;
los guards SQL impiden usarlas para eludir una activación central en la base.
Activarla requiere el proveedor y contrato SQL canónicos, un destino Mail
explícito y el mapper UserInfo `resource_access.gator-mail.roles`.

En modo central, las altas crean identidades deshabilitadas sin contraseña ni
roles. Tras confirmar la proyección SQL se prepara el buzón Linux. **Conceder
acceso**, **Restablecer contraseña** y **Activar** son acciones separadas. Sólo
las identidades creadas expresamente para Mail requieren el rol `access` de
`gator-mail`, comprobado mediante UserInfo autenticado y procedencia SQL exacta;
los usuarios anteriores conservan su contrato de acceso. Nombre/correo/estado
se administran por subject exacto; el teléfono sigue siendo una preferencia
local y la duración de sesión sigue la política homologada de la aplicación.
Retirar un buzón bloquea primero la identidad y conserva
sus perfiles e historial. Las operaciones pendientes o fallidas se muestran
sin afirmar que el destino confirmó una actualización; comprobar estado no
reenvía contraseñas ni repite un retiro Linux ya confirmado.

Los helpers se publican desde el archivo canónico interno
`app/postgresql/mail/mail_pg_fn_identity_admin.sql`, mediante el deployer y el
contrato de esquema obligatorio. El WAR no instala SQL. IMAP usa XOAUTH2; SMTP
de esta aplicación no autentica por contraseña de usuario. No se copian hashes
al habilitar una identidad nativa.
El calendario autónomo se instala con `db/mail_calendar.sql` y administra sus
eventos, grupos y participantes directamente en `db_gatormail`.
Cuando `GATOR_MAIL_EVENT_ENDPOINT` y `GATOR_MAIL_EVENT_SECRET` están definidos,
cada alta se envía además por `POST` como JSON con `action: event`; aceptar,
marcar como tentativa o rechazar una invitación se envía con `action: reply`,
`uid`, `sequence`, `attendee` y `status` (`ACCEPTED`, `TENTATIVE` o
`DECLINED`); concluir un evento propio se envía con `action: complete`,
`eventId`, `organizer`, `sequence` y `status: COMPLETED`. El endpoint debe ser idempotente por `eventId` y devolver
`codigo: "0"`. Cada instalación puede reemplazarlo para sincronizar su propio
calendario externo.
Este contrato es independiente de `GATOR_MAIL_SMS_ENDPOINT`: no se deben
combinar las URL ni los secretos. Si no se configura el endpoint de eventos,
el calendario continúa funcionando únicamente con `db_gatormail`; si no se
configura el endpoint SMS, no se solicita la clave temporal.

## Compilar y probar

Coloque `gator-mail` y `gator-lib` como directorios hermanos y ejecute:

```bash
./gradlew clean check war
```

El artefacto queda en `dist/gator-mail.war`.

## Despliegue Gator

El contexto esperado es `/gator-mail`. La aplicación requiere acceso a la
configuración de identidad `pg_gatormail_identity`, una entrada `broker_db` con
`db_use = 'mail'` y la asignación de esa aplicación a los grupos autorizados.
El segundo factor sólo se solicita cuando `GATOR_MAIL_SMS_ENABLED=true`,
`GATOR_MAIL_SMS_ENDPOINT` y `GATOR_MAIL_SMS_SECRET` están configurados, y el usuario lo mantiene habilitado
en **Configuración > Opciones de usuario**. El endpoint recibe JSON por `POST`
con autenticación `Bearer`: `action` (`send`, `status`, `cancel` o `correct`), `usuario`,
`application`, `userHint` y, para corregir, `telefono`. Debe devolver
`codigo`, `phoneSent`, `challengeHash`, `expiresAt` y, en errores de envío,
`mensaje` y `phoneCorrectionAllowed`. Cada instalación puede reemplazarlo por
su propio proveedor; sin endpoint, el correo abre sin solicitar clave.
Cancelar, rechazar, expirar o fallar una solicitud sólo termina ese intento: la
misma sesión permite crear una autorización móvil nueva con un `requestToken`
distinto o cambiar a SMS. Los identificadores de solicitudes cerradas nunca se
reutilizan.
La acción explícita **Intentar autorización en el iPhone** envía
`mobileOnly=true`: si la cuenta no tiene un dispositivo registrado o el canal
móvil no está disponible, el proveedor debe devolver un error descriptivo y
nunca sustituir esa acción por un SMS silencioso.
La administración de usuarios muestra el teléfono y la acción **Agregar a
Global Safe List** sólo cuando ese endpoint y su secreto están configurados.
Para actualizar un teléfono envía `action: sync`, `usuario`, `email`, `name` y
`telefono`; para autorizar el número envía `action: safeList`, `usuario` y
`telefono`. El proveedor debe validar que el teléfono corresponda al usuario.
Una instalación sin soporte de lista segura puede omitir el endpoint completo;
Gator Mail no incluye credenciales ni dependencias de Twilio.
La preferencia se guarda en `app_usuarios.usuario_sms_auth` y su valor inicial
es `false`: el segundo factor es opt-in. En producción sólo `sbasurto` y
`appreview` se inicializan en `true`; cualquier otro usuario puede activarlo en
**Configuración > Opciones de usuario**. Una instalación que implemente el
endpoint debe omitir todos los canales del desafío cuando ese valor sea falso.
Si el proveedor confirma `smsDisabled: true`, Gator Mail considera satisfecho
el flujo sin crear un desafío; una respuesta incompleta nunca debe provocar un
error de aplicación.
Con la integración Soft Gator, el endpoint intenta primero una autorización en
Gator Mobile y utiliza SMS sólo cuando no hay un dispositivo conectado, vence
la solicitud o el usuario elige **Cancelar y usar SMS**. Mientras espera, la
interfaz consulta silenciosamente el estado y muestra un spinner; no recarga la
página ni presenta alertas periódicas. La cancelación envía `authorizationId` y
`requestToken`, marca la solicitud móvil como `CANCELLED` y continúa con el
método alternativo. Gator Mail nunca usa correo como
fallback para evitar depender del mismo buzón que se está intentando abrir.
Para habilitar este orden en el proveedor de Soft Gator, configure
`GATOR_MOBILE_AUTH_MODE=first`; Gator Mail envía `smsOnly=false` en la solicitud
inicial y reserva `fallback=true` para la acción explícita **Cancelar y usar SMS**.

## Filtros IMAP

Los filtros no dependen de Sieve ni se ejecutan dentro de Tomcat. El servicio
independiente `gator-mail-filter` obtiene las reglas de `db_gatormail`, revisa
Entrada cada 15 segundos y mueve la primera coincidencia con UID MOVE.
Un administrador puede marcar desde el menú contextual una dirección o dominio como spam global;
el servicio revisa también los mensajes existentes en Entrada de cada buzón. Los bloqueos y el
avance de esa revisión se administran en **Configuración > Filtros**.
El checkpoint `(mailbox, UIDVALIDITY, UID)`, los reintentos y las últimas 50
decisiones se consultan en **Configuración > Filtros**. El primer arranque de
cada buzón toma como línea base su UID actual; la interfaz permite solicitar
explícitamente que las reglas también revisen los mensajes históricos de Entrada.

Instale primero `db/mail_filters.sql` y después el servicio. En servidores
systemd use `deploy/gator-mail-filter.service`; para Gentoo/OpenRC se incluye
`deploy/gator-mail-filter.openrc`. `deploy/install-filter.sh` crea un usuario
de sistema, un usuario maestro Dovecot y un rol PostgreSQL restringido sin
imprimir sus secretos. Los eventos estructurados se consultan con:

```bash
journalctl -u gator-mail-filter -f -o cat
```

Cada registro incluye buzón, UIDVALIDITY, UID, regla, carpeta, intento,
resultado y detalle. Nunca contiene cuerpos ni contraseñas.
La guía completa de construcción, instalación, actualización y reversa está en
[`docs/GATOR_MAIL_FILTER.md`](docs/GATOR_MAIL_FILTER.md).

La sesión HTTP se conserva durante reinicios controlados de Gator Mail para no
repetir el segundo factor mientras la misma sesión continúe activa. Cerrar
sesión o dejarla expirar elimina esa verificación.

La política homologada es de tres horas de inactividad (180 minutos en el
descriptor, 10800000 ms en los usuarios y 10800 segundos en Keycloak). Los
tokens de acceso conservan su vida corta y se renuevan automáticamente.
La recuperación de un error IMAP también renueva el token cuando corresponde;
un fallo temporal del proveedor de identidad conserva la sesión y permite
reintentar. Sólo una identidad o un refresh token definitivamente inválidos
requieren autenticarse otra vez. `oauthRefreshSelfTest` comprueba estos casos
con un proveedor HTTPS aislado, incluida la rotación y las peticiones simultáneas.
Si el primer SMS no puede entregarse, el proveedor puede habilitar una única
corrección del teléfono mediante `phoneCorrectionAllowed`.

El vínculo **Contraseña** inicia directamente la acción OIDC `UPDATE_PASSWORD`
con el formulario del tema de Gator Mail; no abre la consola de cuenta de
Keycloak. El proveedor conserva el comportamiento previo para clientes sin el
atributo administrativo `gator.exactIdentity=true`: aliases, recuperación y
sincronización por `app_fn_admon_tablas_all` no cambian. No habilitar el atributo
en clientes compartidos (`account-console`, `admin-cli`, Mail o Mobile).

Sólo los clientes seleccionados usan el formulario exacto y
`app_fn_sync_identity_password`; la selección procede del cliente autenticado
en Keycloak, nunca de un parámetro del navegador. El wrapper de recuperación
delega al selector estándar para los demás clientes. El flujo browser global
y `literalUsernames` permanecen intactos. Los cambios de contraseña de clientes
exactos deben iniciar AIA `UPDATE_PASSWORD` desde ese mismo cliente, porque la
consola compartida de cuenta conserva el comportamiento legacy.

La sincronización exacta revisa todos los destinos antes de escribir y rechaza
respuestas de error antes de cambiar la fuente. Los commits dblink son
independientes: un fallo puede dejar destinos parciales y requiere reconciliar
con la misma contraseña prevista. Publicar `allGatorIdentityPassword` antes de
activar un cliente exacto. El bootstrap nuevo de Mail consume el único canónico
`app_pg_identity_password_hash.sql`; su script legacy requiere la variable psql
`gator_identity_password_hash_sql` con la ruta absoluta de ese artefacto.

## Aprovisionamiento de usuarios y buzones

El alta administrativa crea primero la cuenta Linux y después registra el
usuario en PostgreSQL. Instale el helper y su regla limitada de `sudo` en el
servidor de correo:

```bash
sudo install -o root -g root -m 0755 deploy/gator-mail-user-add /usr/local/sbin/
sudo install -o root -g root -m 0755 deploy/gator-mail-user-delete /usr/local/sbin/
sudo install -o root -g root -m 0440 deploy/gator-mail-user-add.sudoers /etc/sudoers.d/gator-mail-user-add
sudo install -o root -g root -m 0440 deploy/gator-mail-user-delete.sudoers /etc/sudoers.d/gator-mail-user-delete
sudo visudo -cf /etc/sudoers.d/gator-mail-user-add
sudo visudo -cf /etc/sudoers.d/gator-mail-user-delete
```

El directorio base del dominio debe existir. Por ejemplo,
`jperez@soft-gator.com` se crea como `/home/softgatorcom/jperez`; el helper es
idempotente, prepara `.maildir/{cur,new,tmp}` y rechaza reutilizar un usuario
ubicado en otro directorio.

La baja bloquea el acceso Linux, importa el Maildir en `Revisión/<usuario>` de
la cuenta seleccionada y conserva una copia recuperable en
`/var/lib/gator-mail/deleted` antes de eliminar la identidad.

- Si el correo ya existe en `softmail_users`, se reutilizan su identidad,
  directorio y mensajes; Gator Mail no cambia su contraseña.
- Si existe como usuario Unix heredado, debe registrarse como buzón virtual
  apuntando al Maildir actual antes de retirar la compatibilidad PAM.
- Si no existe, el administrador crea la cuenta Unix en el directorio del
  dominio y registra el acceso de Gator Mail con contraseña temporal.
- Hasta que el aprovisionamiento termine, la aplicación muestra el estado
  `Tu buzón está pendiente` y permite comprobarlo nuevamente.

## Seguridad

- La segunda verificación dura cinco minutos, permite cinco intentos y limita
  el reenvío a una solicitud cada 30 segundos.
- Los tokens, sesiones y contraseñas no se escriben en el log.
- Authorization Code usa PKCE S256 y rota el identificador de sesión al entrar.
- Los mensajes se abren en modo de solo lectura, sin truncar el cuerpo.
- El lector conserva estilos y tablas del HTML recibido dentro de un `iframe sandbox`, sin scripts,
  formularios, redirecciones ni acceso a la sesión. Los estilos del lector no se aplican al mensaje.
- Al entrar en una carpeta o pulsar **Mostrar**, la vista previa automática usa el mismo
  proxy de imágenes que el lector. El mensaje conserva su estado de lectura en IMAP,
  aunque el remitente puede detectar la descarga de imágenes.
- Las imágenes externas se descargan desde Gator Mail usando `/usr/bin/curl`, sin cookies ni credenciales
  del usuario; cada destino y redirección se valida y la conexión se fija a una IP pública.
  PNG, JPEG y GIF se decodifican y reconstruyen como PNG antes de mostrarse (GIF: primer fotograma).
  Límite por imagen: 5 MiB, 4096 píxeles por lado y 8 millones de píxeles; hasta 40 fuentes por mensaje.
  Los enlaces de imagen están firmados por 10 minutos y las copias pueden almacenarse en la caché privada
  del navegador durante ese periodo. Se omiten formatos no compatibles, fuentes externas y hojas CSS
  externas. La descarga puede registrar una apertura ante el remitente, usando la IP del servidor.
- El borrado mueve los mensajes a Papelera; desde Papelera es definitivo.
- Las operaciones sobre carpetas requieren sesión verificada y token CSRF;
  `INBOX` no se puede mover, renombrar ni eliminar.

## Licencia

GPL-3.0. Consulte [LICENSE](LICENSE) y [NOTICE](NOTICE).

## Apariencia y navegación

En la cabecera o en **Configuración > Opciones de usuario > Apariencia** se puede
escoger **Azul corporativo** (predeterminado) o **Verde**. Ambos diseños comparten
las mismas funciones y permisos. La preferencia se conserva por cuenta en este
navegador; no se sincroniza entre dispositivos. Si el almacenamiento está bloqueado,
el cambio funciona durante la página actual y se informa que no pudo guardarse.

En escritorio, abrir un mensaje mantiene el listado y la paginación a su lado.
En móvil, **Menú** abre la navegación y **Volver** regresa al listado. Los contactos
tienen búsqueda por nombre o correo y los formularios de registros se despliegan
al seleccionar su encabezado. El calendario permite alternar mes y agenda.

`./gradlew check` incluye `appearanceTest` (Node 22 o posterior), que comprueba
selección de paleta, separación entre cuentas y almacenamiento bloqueado.
Para generar pantallas de prueba con datos ficticios:
`./gradlew selfTest -PuiFixtureDir=/tmp/gator-mail-ui-fixtures`.
Los prototipos originales azul y verde se conservan en `gator-gui-essay/web/`.

## Firma personal

En **Configuración > Opciones de usuario > Firma del usuario** se puede subir,
reemplazar o quitar una imagen PNG/JPG (máximo 2 MiB y 2000 × 1000 píxeles).
Se valida, ajusta proporcionalmente a un máximo de 600 × 300 píxeles y convierte
a PNG; el nombre del archivo original no se utiliza.
Al redactar, responder o reenviar, **Incluir mi firma** permite decidir si se
adjunta como imagen incrustada al final del correo, también al guardar borrador.
La firma cuenta dentro del límite de 10 archivos y 25 MiB.

Las firmas se guardan por cuenta fuera del WAR, en
`${catalina.base}/data/gator-mail/signatures`; se puede cambiar con
`GATOR_MAIL_SIGNATURE_DIR`. El usuario de Tomcat necesita escritura en ese
directorio, que debe incluirse en los respaldos. En instalaciones con varias
instancias, usar un directorio persistente compartido. La consulta de la imagen
requiere sesión y verificación de acceso; cada cuenta sólo accede a su propia
firma. No se modifica el esquema de base de datos.

## Salida estándar

`GET /oauth/logout` muestra la confirmación compartida de Gator, con favicon
y traducciones de `gator-lib-i18`. Cancelar conserva la sesión; únicamente
`POST /oauth/logout` con el token `mail.csrf` la termina. Tras el logout OIDC,
`/oauth/logged-out` muestra la misma página final que las aplicaciones Spring.
El idioma procede de la identidad OIDC (`locale`); por defecto se usa español.

Keycloak debe permitir como retornos de salida las rutas exactas
`/gator-mail/oauth/logged-out`, también con `?language=es` y `?language=en`,
en los mismos orígenes ya registrados para el callback de Mail. No usar
comodines ni modificar callbacks, roles o las políticas de acceso.

La función compartida `mail_fn_usuario_opciones(text)` conserva su firma y ahora
se publica desde el repositorio SQL, `app/postgresql/mail/mail_pg_fn_usuario_opciones.sql`,
mediante `deploy/toUpload/allGatorMailService`. Publicar ese manifiesto antes de
instalar `db/mail_admin.sql`; el archivo de administración ya no mantiene otra copia.

## Scanner de navegador

Mail comparte `/api/scanner/*` y los dos assets de captura con las demás GatorApps.
Exige la identidad actual, acceso local al buzón, la política de permiso central
y el desafío verificado; los POST web usan `mail.csrf` en `X-CSRF-TOKEN`.
La tabla App se instala en la base de `gappConfigFile`, no en la caché IMAP.
El WAR copia únicamente los assets del scanner; no incorpora los JSP ajenos.
