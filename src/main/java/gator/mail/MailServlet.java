package gator.mail;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import gator.lib.db.ADO;
import gator.lib.db.GappSQLStatement;
import gator.lib.db.helpers.GappDBHelper;
import gator.lib.web.gui.GatorJsonView;
import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.internet.InternetAddress;
import jakarta.servlet.annotation.MultipartConfig;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.Part;
import java.io.IOException;
import java.net.URLEncoder;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.commonmark.parser.Parser;
import org.commonmark.renderer.html.HtmlRenderer;

@MultipartConfig(fileSizeThreshold = 1_048_576)
public final class MailServlet extends HttpServlet {
    private static final long CODE_LIFETIME_MS = 300_000;
    private static final long RESEND_WAIT_MS = 30_000;
    private static final int MAX_ATTEMPTS = 5;
    private static final String SMS_ENDPOINT = System.getenv("GATOR_MAIL_SMS_ENDPOINT");
    private static final String SMS_SECRET = System.getenv("GATOR_MAIL_SMS_SECRET");
    private static final boolean SMS_ENABLED = Boolean.parseBoolean(
            System.getenv().getOrDefault("GATOR_MAIL_SMS_ENABLED", "false"));
    private static final String EVENT_ENDPOINT = System.getenv("GATOR_MAIL_EVENT_ENDPOINT");
    private static final String EVENT_SECRET = System.getenv("GATOR_MAIL_EVENT_SECRET");
    private static final String USER_PROVISIONER = System.getenv().getOrDefault(
            "GATOR_MAIL_USER_PROVISIONER", "/usr/local/sbin/gator-mail-user-add");
    private static final String USER_DELETER = System.getenv().getOrDefault(
            "GATOR_MAIL_USER_DELETER", "/usr/local/sbin/gator-mail-user-delete");
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm")
            .withZone(ZoneId.systemDefault());
    private static final Parser MARKDOWN = Parser.builder().build();
    private static final HtmlRenderer MARKDOWN_HTML = HtmlRenderer.builder().build();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final byte[] IMAGE_KEY = RANDOM.generateSeed(32);
    private static final List<Map.Entry<String, String>> FILTER_HEADERS = List.of(
            Map.entry("From", "Remitente"),
            Map.entry("To", "Destinatario"),
            Map.entry("X-Spam-Flag", "Detección de spam"),
            Map.entry("X-Spam-Status", "Estado y puntuación de spam"),
            Map.entry("Authentication-Results", "Resultado de autenticación"),
            Map.entry("Received-SPF", "Validación SPF"),
            Map.entry("DKIM-Signature", "Firma DKIM"),
            Map.entry("List-Id", "Lista de correo"),
            Map.entry("List-Unsubscribe", "Cancelar suscripción"),
            Map.entry("Auto-Submitted", "Envío automático"),
            Map.entry("Precedence", "Tipo de envío"),
            Map.entry("Reply-To", "Dirección de respuesta"),
            Map.entry("Return-Path", "Dirección de rebote"),
            Map.entry("Message-ID", "Identificador del mensaje"),
            Map.entry("Content-Type", "Tipo de contenido"));
    private final Gson gson = new Gson();
    private final GatorJsonView view = new GatorJsonView();
    private final ImapMailbox imap = new ImapMailbox();
    // ponytail: locks coordinate one JVM; use a shared lock if multiple nodes edit the same mailbox.
    private final Map<String, Object> composeLocks = new ConcurrentHashMap<>();

    private MailCache cache;
    private MailReader reader;
    private MailRefresh background;

    @Override public void init() {
        cache = MailCache.configured(getServletContext().getInitParameter("gappContactsDbFile"));
        reader = new MailReader(cache, imap);
        background = new MailRefresh(this::refreshMailbox);
        background.collect(cache);
    }

    @Override public void destroy() {
        if (background != null) background.close();
    }

    private void refreshMailbox(String mailbox, String selected, String token, int cycle) throws Exception {
        var folders = cachedFolders(mailbox);
        if (folders.isEmpty() || cycle % 15 == 14 || folders.stream().noneMatch(f -> f.name().equals(selected))) {
            syncFolders(mailbox, token, false);
            folders = cachedFolders(mailbox);
        }
        var targets = new java.util.LinkedHashSet<String>();
        targets.add("INBOX");
        targets.add(selected);
        if (!folders.isEmpty()) targets.add(folders.get(cycle % folders.size()).name());
        for (String folder : targets) {
            if (Thread.currentThread().isInterrupted()) return;
            if (folders.stream().noneMatch(f -> f.name().equals(folder))) continue;
            try {
                syncFolder(mailbox, folder, token);
                imap.prefetch(mailbox, folder, token, cache);
            } catch (AuthenticationFailedException denied) {
                throw denied;
            } catch (Exception error) {
                getServletContext().log("Se reintentará una carpeta: " + error.getClass().getSimpleName());
            }
        }
    }

    @Override protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        process(request, response);
    }

    @Override protected void doPost(HttpServletRequest request, HttpServletResponse response) throws IOException {
        process(request, response);
    }

    private void process(HttpServletRequest request, HttpServletResponse response) throws IOException {
        request.setCharacterEncoding(StandardCharsets.UTF_8);
        prepare(response);
        if (mailImage(request, response)) return;
        HttpSession session = request.getSession(false);
        if (session == null || session.getAttribute("oidc.user") == null) {
            if (jsonRequest(request)) response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
            else response.sendRedirect(request.getContextPath() + "/oauth/login");
            return;
        }

        Map<String, Object> model = baseModel(request, "");
        String user = "";
        try {
            JsonObject authenticatedUser = OAuthServlet.authenticatedUserInfo(request);
            JsonObject identity = OAuthServlet.identityRequest(new JsonObject(), authenticatedUser);
            String configuration = getServletContext().getInitParameter("gappConfigFile");
            user = operationalUser(session, identity,
                    (issuer, subject) -> gator.lib.sec.GatorOidcIdentity.resolve(configuration, issuer, subject));
            JsonObject access = MailAccess.load(getServletContext(), identity, user, authenticatedUser);
            session.setMaxInactiveInterval(sessionTimeoutSeconds(access));
            String mailbox = access.get("email").getAsString();
            model.put("mailbox", mailbox);
            model.put("accountName", user);
            model.put("accountInitials", initials(user));
            String notice = challenge(request, session, user);
            if (mobileChallengePoll(request)) {
                mobileChallengeResponse(request, response, session, notice);
                return;
            }
            if (!Boolean.TRUE.equals(session.getAttribute("mail.challenge.verified"))) {
                challengeModel(model, session, notice);
            } else if (composeSession(request, response, session, mailbox)) {
                return;
            } else if (validateRecipients(request, response, session)) {
                return;
            } else if (signature(request, response, session, mailbox)) {
                return;
            } else if (configuration(request, response, session, model, mailbox, OAuthServlet.accessToken(request))) {
                if (response.isCommitted()) return;
            } else if (overview(request, response, session, model, mailbox, OAuthServlet.accessToken(request))) {
                if (response.isCommitted()) return;
            } else if (manageFolders(request, response, session, mailbox, OAuthServlet.accessToken(request))) {
                return;
            } else if (poolAction(request, response, session, mailbox, OAuthServlet.accessToken(request))) {
                return;
            } else if (moveMessage(request, response, session, mailbox, OAuthServlet.accessToken(request))) {
                return;
            } else if (deleteMessages(request, response, session, mailbox, OAuthServlet.accessToken(request))) {
                return;
            } else if (replyInvitation(request, response, session, mailbox, OAuthServlet.accessToken(request))) {
                return;
            } else if (sendMessage(request, response, session, mailbox, OAuthServlet.accessToken(request))) {
                return;
            } else if (saveDraft(request, response, session, mailbox, OAuthServlet.accessToken(request))) {
                return;
            } else if (printMessage(request, response, mailbox, OAuthServlet.accessToken(request))) {
                return;
            } else if (htmlContent(request, response, mailbox, OAuthServlet.accessToken(request))) {
                return;
            } else if (downloadAttachment(request, response, mailbox, OAuthServlet.accessToken(request))) {
                return;
            } else {
                mailboxModel(model, request, mailbox, OAuthServlet.accessToken(request));
            }
        } catch (SecurityException denied) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
            return;
        } catch (IllegalArgumentException error) {
            if (jsonRequest(request)) {
                response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
                response.setContentType("application/json;charset=UTF-8");
                response.getWriter().print(gson.toJson(Map.of("error", error.getMessage())));
            } else response.sendError(HttpServletResponse.SC_BAD_REQUEST, error.getMessage());
            return;
        } catch (Exception error) {
            if (causedBy(error, OAuthServlet.ReauthenticationRequired.class)
                    || causedBy(error, AuthenticationFailedException.class) && !OAuthServlet.active(request)) {
                session.invalidate();
                if (jsonRequest(request)) response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
                else response.sendRedirect(request.getContextPath() + "/oauth/logged-out?expired=true");
                return;
            }
            getServletContext().log("No fue posible abrir el correo de " + user, error);
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            if (jsonRequest(request)) {
                response.setContentType("application/json;charset=UTF-8");
                response.getWriter().print(gson.toJson(Map.of("error",
                        "No fue posible completar la operación. Tu mensaje y los adjuntos siguen aquí. "
                        + "Si intentabas enviar, revisa Enviados antes de repetir.")));
                return;
            }
            model.put(causedBy(error, AuthenticationFailedException.class) ? "pending" : "error", true);
        }
        workspace(model);
        response.getWriter().print(view.renderResource("gator-mail/screens/mail.json", model));
    }

    static String operationalUser(HttpSession session, JsonObject authenticatedIdentity,
            java.util.function.BiFunction<String, String, String> resolver) {
        String user = resolver.apply(authenticatedIdentity.get("issuer").getAsString(),
                authenticatedIdentity.get("subject").getAsString());
        if (user == null || user.isBlank()) throw new SecurityException("Identity is not assigned");
        synchronized (session) {
            if (!user.equals(session.getAttribute("mail.local.user"))) {
                java.util.Collections.list(session.getAttributeNames()).stream()
                        .filter(name -> name.startsWith("mail.")).forEach(session::removeAttribute);
            }
            session.setAttribute("mail.local.user", user);
        }
        return user;
    }

    static void prepare(HttpServletResponse response) {
        response.setContentType("text/html;charset=UTF-8");
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Content-Security-Policy", "default-src 'self'; style-src 'self'; script-src 'self'; img-src 'self' data:; object-src 'none'; base-uri 'none'; frame-ancestors 'self'");
    }

    static Map<String, Object> baseModel(HttpServletRequest request, String mailbox) {
        Map<String, Object> model = new HashMap<>();
        model.put("contextPath", request.getContextPath());
        model.put("mailbox", mailbox);
        model.put("accountHref", request.getContextPath() + "/oauth/password");
        model.put("challenge", false);
        model.put("codeChallenge", false);
        model.put("mobileChallenge", false);
        model.put("factorChoice", false);
        model.put("mobileRetryAvailable", false);
        model.put("resendChallenge", false);
        model.put("phoneCorrection", false);
        model.put("mailboxView", false);
        model.put("messageView", false);
        model.put("composeView", false);
        model.put("mailContent", false);
        model.put("mailHtml", false);
        model.put("mailText", false);
        model.put("originalHtmlAvailable", false);
        model.put("originalHtml", "");
        model.put("attachmentsAvailable", false);
        model.put("composeAttachmentsAvailable", false);
        model.put("composeSourceFolder", "");
        model.put("composeSourceUid", "");
        model.put("messageUid", "");
        model.put("filterFromAvailable", false);
        model.put("filterHref", "");
        model.put("contactEmail", "");
        model.put("contactName", "");
        model.put("composeAction", false);
        model.put("folderActionsDisabled", true);
        model.put("selectedFolder", "");
        model.put("csrf", "");
        model.put("composeDraftId", UUID.randomUUID().toString());
        model.put("composeTo", "");
        model.put("composeCc", "");
        model.put("composeBcc", "");
        model.put("composeSubject", "");
        model.put("composeBody", "");
        model.put("composeMarkdownSelected", "");
        model.put("composeHtmlSelected", "selected");
        model.put("invitationAvailable", false);
        model.put("invitationCanReply", false);
        model.put("invitationCannotReply", false);
        model.put("invitationCancelled", false);
        model.put("invitationReplyNotice", false);
        model.put("invitationSyncFailed", false);
        model.put("composeTitle", "Nuevo mensaje");
        model.put("composeCancelHref", request.getContextPath() + "/mail");
        model.put("contactsAvailable", false);
        model.put("contactsEmpty", true);
        model.put("configurationAvailable", false);
        model.put("configurationAdminAvailable", false);
        model.put("configurationUsersView", false);
        model.put("configurationContactsView", false);
        model.put("configurationFiltersView", false);
        model.put("configurationFoldersView", false);
        model.put("configurationOptionsView", false);
        model.put("configurationOpen", false);
        model.put("configurationUsersClass", "");
        model.put("configurationContactsClass", "");
        model.put("configurationFiltersClass", "");
        model.put("configurationFoldersClass", "");
        model.put("configurationOptionsClass", "");
        model.put("smsAuthenticationEnabled", true);
        model.put("filterDestinationAvailable", false);
        model.put("filterRulesEmpty", true);
        model.put("filterAuditEmpty", true);
        model.put("filterErrorAvailable", false);
        model.put("configurationFoldersEmpty", true);
        model.put("smsAdminAvailable", false);
        model.put("userAdminNotice", false);
        model.put("userAdminMessage", "");
        model.put("spamGlobalNotice", false);
        model.put("spamGlobalMessage", "");
        model.put("globalSpamAvailable", false);
        model.put("globalSpamEmpty", true);
        model.put("globalSpam", List.of());
        model.put("calendarView", false);
        model.put("eventFormView", false);
        model.put("eventReadOnlyView", false);
        model.put("eventCanComplete", false);
        model.put("eventCompletedState", false);
        model.put("eventCreated", false);
        model.put("eventUpdated", false);
        model.put("eventCompleted", false);
        model.put("eventSyncFailed", false);
        model.put("dashboardView", false);
        model.put("calendarClass", "");
        model.put("eventsAvailable", false);
        model.put("eventsEmpty", false);
        model.put("eventsCount", 0);
        model.put("mailOpen", true);
        model.put("mailFoldersMenu", true);
        model.put("mailNavigationOnly", false);
        model.put("folderMenus", List.of());
        model.put("query", "");
        model.put("emptyText", "No hay mensajes en esta carpeta.");
        model.put("empty", false);
        model.put("hasMessages", false);
        model.put("pending", false);
        model.put("error", false);
        model.put("loggedOut", false);
        model.put("logoutTitle", "Sesión cerrada correctamente");
        model.put("logoutCopy", "Tu sesión de Gator Mail terminó de forma segura. Puedes cerrar esta ventana o volver a ingresar.");
        model.put("noticeVisible", false);
        model.put("sendNotice", false);
        model.put("passwordReset", false);
        model.put("temporaryPassword", "");
        model.put("layoutClass", "container-fluid");
        model.put("contentClass", "container py-4");
        model.put("sessionActive", true);
        return model;
    }

    private String challenge(HttpServletRequest request, HttpSession session, String user) {
        if (!smsConfigured() || !smsAuthenticationEnabled(user)) {
            session.setAttribute("mail.challenge.verified", true);
            return "";
        }
        if (Boolean.TRUE.equals(session.getAttribute("mail.challenge.verified"))) return "";
        String token = (String) session.getAttribute("mail.challenge.token");
        if (token == null) {
            token = UUID.randomUUID().toString();
            session.setAttribute("mail.challenge.token", token);
        }
        long now = System.currentTimeMillis();
        boolean mobilePending = session.getAttribute("mail.challenge.mobile.id") != null;
        boolean fallback = false;
        boolean retryMobile = "retryMobile".equals(request.getParameter("action"));
        if (retryMobile) {
            if (!token.equals(request.getParameter("token"))) return "Solicitud inválida";
            clearMobileAuthorization(session);
            session.removeAttribute("mail.challenge.denied");
            session.removeAttribute("mail.challenge.hash");
            session.removeAttribute("mail.challenge.expires");
            session.removeAttribute("mail.challenge.attempts");
            session.removeAttribute("mail.phone.correction");
            mobilePending = false;
        }
        if (mobilePending && "cancelMobile".equals(request.getParameter("action"))) {
            if (!token.equals(request.getParameter("token"))) return "Solicitud inválida";
            JsonObject cancellation = json("usuario", user);
            cancellation.addProperty("action", "cancel");
            cancellation.addProperty("authorizationId", String.valueOf(session.getAttribute("mail.challenge.mobile.id")));
            cancellation.addProperty("requestToken", mobileRequestToken(session));
            sms(OAuthServlet.identityRequest(request,cancellation));
            clearMobileAuthorization(session);
            mobilePending = false;
            fallback = true;
        }
        if (mobilePending && "checkMobile".equals(request.getParameter("action"))) {
            if (!token.equals(request.getParameter("token"))) return "Solicitud inválida";
            JsonObject status = json("usuario", user);
            status.addProperty("action", "status");
            status.addProperty("authorizationId", String.valueOf(session.getAttribute("mail.challenge.mobile.id")));
            status.addProperty("requestToken", mobileRequestToken(session));
            JsonObject result = sms(OAuthServlet.identityRequest(request,status));
            String state = result.has("status") ? result.get("status").getAsString() : "";
            if (result.has("authorized") && result.get("authorized").getAsBoolean()) {
                session.setAttribute("mail.challenge.verified", true);
                clearMobileAuthorization(session);
                return "";
            }
            if ("REJECTED".equals(state)) {
                clearMobileAuthorization(session);
                session.setAttribute("mail.challenge.denied", true);
                return "Rechazaste esta solicitud. Puedes volver a intentarlo en el iPhone o usar SMS.";
            }
            if ("EXPIRED".equals(state)) {
                clearMobileAuthorization(session);
                mobilePending = false;
                session.setAttribute("mail.challenge.denied", true);
                return "La solicitud venció. Puedes volver a intentarlo en el iPhone o usar SMS.";
            }
            return "Aprueba este acceso desde Gator Mobile";
        }
        if ("correctPhone".equals(request.getParameter("action"))) {
            if (!token.equals(request.getParameter("token"))
                    || !Boolean.TRUE.equals(session.getAttribute("mail.phone.correction")))
                return "Solicitud inválida";
            JsonObject requestJson = json("usuario", user);
            requestJson.addProperty("action", "correct");
            requestJson.addProperty("telefono", phone(request.getParameter("phone")));
            requestJson.addProperty("application", applicationLabel("Gator Mail"));
            requestJson.addProperty("userHint", userHint(user));
            JsonObject result = sms(OAuthServlet.identityRequest(request,requestJson));
            session.setAttribute("mail.phone.correction.used", true);
            session.removeAttribute("mail.phone.correction");
            if (!"0".equals(string(result, "codigo")) || !bool(result, "phoneSent"))
                return result.has("mensaje") ? result.get("mensaje").getAsString() : "No fue posible enviar la clave por SMS";
            saveChallenge(session, result, now);
            return "Guardamos el teléfono y enviamos una clave temporal por SMS";
        }
        if ("verify".equals(request.getParameter("action"))) {
            if (!token.equals(request.getParameter("token"))) return "Solicitud inválida";
            long expires = number(session.getAttribute("mail.challenge.expires"));
            int attempts = (int) number(session.getAttribute("mail.challenge.attempts"));
            if (now > expires) return "La clave expiró";
            if (attempts >= MAX_ATTEMPTS) return "Demasiados intentos";
            if (AccessCode.matches(request.getParameter("code"), (String) session.getAttribute("mail.challenge.hash"))) {
                session.setAttribute("mail.challenge.verified", true);
                session.removeAttribute("mail.challenge.hash");
                return "";
            }
            session.setAttribute("mail.challenge.attempts", attempts + 1);
            return "La clave no es válida";
        }
        boolean resend = "resend".equals(request.getParameter("action"));
        long lastSent = number(session.getAttribute("mail.challenge.sent"));
        if (resend && (!token.equals(request.getParameter("token")) || now - lastSent < RESEND_WAIT_MS))
            return "Espera 30 segundos antes de solicitar otra clave";
        if ((!mobilePending && session.getAttribute("mail.challenge.hash") == null
                && !Boolean.TRUE.equals(session.getAttribute("mail.challenge.denied")))
                || resend || fallback || retryMobile) {
            JsonObject requestJson = json("usuario", user);
            requestJson.addProperty("action", "send");
            requestJson.addProperty("smsOnly", false);
            requestJson.addProperty("application", applicationLabel("Gator Mail"));
            requestJson.addProperty("purpose", "Abrir el correo");
            requestJson.addProperty("origin", authorizationOrigin(request));
            requestJson.addProperty("userHint", userHint(user));
            requestJson.addProperty("requestToken", mobileRequestToken(session));
            requestJson.addProperty("fallback", resend || fallback);
            requestJson.addProperty("mobileOnly", retryMobile);
            JsonObject result = sms(OAuthServlet.identityRequest(request,requestJson));
            if (bool(result, "mobilePending") && result.has("authorizationId") && result.has("expiresAt")) {
                session.setAttribute("mail.challenge.mobile.id", result.get("authorizationId").getAsString());
                session.setAttribute("mail.challenge.expires", result.get("expiresAt").getAsLong());
                session.setAttribute("mail.challenge.sent", now);
                return "Aprueba este acceso desde Gator Mobile";
            }
            if (retryMobile) {
                clearMobileAuthorization(session);
                session.setAttribute("mail.challenge.denied", true);
                return result.has("mensaje") ? result.get("mensaje").getAsString()
                        : "No hay un iPhone registrado para esta cuenta. Abre Gator Mobile con la misma cuenta o usa SMS.";
            }
            if (bool(result, "smsDisabled")) {
                session.setAttribute("mail.challenge.verified", true);
                return "";
            }
            if (!"0".equals(string(result, "codigo")) || !bool(result, "phoneSent")) {
                if (!Boolean.TRUE.equals(session.getAttribute("mail.phone.correction.used"))
                        && result.has("phoneCorrectionAllowed") && result.get("phoneCorrectionAllowed").getAsBoolean())
                    session.setAttribute("mail.phone.correction", true);
                return result.has("mensaje") ? result.get("mensaje").getAsString() : "No fue posible enviar la clave por SMS";
            }
            saveChallenge(session, result, now);
            session.removeAttribute("mail.challenge.denied");
            return "Enviamos una clave temporal por SMS";
        }
        return "";
    }

    private boolean overview(HttpServletRequest request, HttpServletResponse response, HttpSession session,
            Map<String, Object> model,
            String mailbox, String accessToken) throws Exception {
        String action = request.getParameter("action");
        boolean calendar = "calendar".equals(action);
        boolean eventNew = "eventNew".equals(action);
        boolean eventEdit = "eventEdit".equals(action);
        boolean eventOpen = "eventOpen".equals(action);
        boolean eventSave = "eventSave".equals(action);
        boolean eventComplete = "eventComplete".equals(action);
        boolean dashboard = "dashboard".equals(action);
        if (!calendar && !dashboard && !eventNew && !eventEdit && !eventOpen && !eventSave && !eventComplete)
            return false;
        if (eventSave) {
            saveEvent(request, response, session, mailbox, accessToken);
            return true;
        }
        if (eventComplete) {
            completeEvent(request, response, session, mailbox);
            return true;
        }
        List<ImapMailbox.FolderInfo> folders = cachedFolders(mailbox);
        int total = 0;
        int unread = 0;
        for (ImapMailbox.FolderInfo folder : folders) {
            if (!folder.name().equalsIgnoreCase("INBOX")) continue;
            total = folder.total();
            unread = folder.unread();
            break;
        }
        int size = rememberedPageSize(request, session);
        model.put("folderMenus", folderMenus(folders, "", size));
        model.put("csrf", csrf(session));
        model.put("mailContent", true);
        model.put("layoutClass", "mail-workspace");
        model.put("contentClass", "mail-content");
        model.put("mailOpen", false);
        model.put("mailTotal", total);
        model.put("mailUnread", unread);
        model.put("mailRead", Math.max(0, total - unread));

        if (eventNew || eventEdit || eventOpen)
            eventFormModel(model, mailbox, eventNew ? "" : request.getParameter("id"));
        else if (calendar) calendarModel(request, model, mailbox);
        else dashboardModel(model, mailbox);
        return true;
    }

    private void eventFormModel(Map<String, Object> model, String mailbox, String eventId) {
        LocalDateTime start = LocalDateTime.now().plusHours(1).withMinute(0).withSecond(0).withNano(0);
        JsonObject event = new JsonObject();
        if (eventId != null && !eventId.isBlank()) {
            JsonObject value = json("email", mailbox);
            value.addProperty("eventId", eventId);
            event = checked(mailDbCall("mail_fn_get_evento", gson.toJson(value))).getAsJsonObject("evento");
        }
        boolean editable = event.size() == 0 || event.get("editable").getAsBoolean();
        boolean completed = event.size() > 0 && event.get("completed").getAsBoolean();
        model.put("eventFormView", editable);
        model.put("eventReadOnlyView", !editable);
        model.put("eventCanComplete", editable && event.size() > 0 && !completed);
        model.put("eventCompletedState", completed);
        model.put("eventStatus", event.size() == 0 ? "Activo" : event.get("status").getAsString());
        model.put("eventFormTitle", event.size() == 0 ? "Agregar evento"
                : editable ? "Actualizar evento" : "Detalle del evento");
        model.put("eventSubmitLabel", event.size() == 0 ? "Guardar y enviar invitaciones" : "Guardar cambios");
        model.put("eventId", event.size() == 0 ? "" : event.get("id").getAsString());
        model.put("eventOrganizer", event.size() == 0 ? mailbox : string(event, "organizer"));
        model.put("eventSummary", string(event, "summary"));
        model.put("eventDescription", string(event, "description"));
        model.put("eventPlace", string(event, "place"));
        model.put("eventStart", event.size() == 0 ? start.toString() : event.get("start").getAsString());
        model.put("eventEnd", event.size() == 0 ? start.plusHours(1).toString() : event.get("end").getAsString());
        model.put("eventTimezone", event.size() == 0 ? "America/Mexico_City" : event.get("timezone").getAsString());
        model.put("eventGuests", string(event, "guests"));
        model.put("eventTags", string(event, "tags"));
        model.put("eventLink", webLink(string(event, "link")));
        model.put("eventLinkAvailable", !string(event, "link").isBlank());
        if (editable) contactsModel(model, mailbox);
    }

    private void completeEvent(HttpServletRequest request, HttpServletResponse response, HttpSession session,
            String mailbox) throws Exception {
        if (!"POST".equals(request.getMethod()) || !csrf(session).equals(request.getParameter("csrf"))) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
            return;
        }
        JsonObject value = json("organizer", mailbox);
        value.addProperty("eventId", UUID.fromString(request.getParameter("eventId")).toString());
        JsonObject completed = checked(mailDbCall("mail_fn_evento_concluir", gson.toJson(value)));
        boolean synced = syncEvent(completed, "complete");
        response.sendRedirect("mail?action=calendar&month=" + completed.get("month").getAsString()
                + "&completed=1" + (synced ? "" : "&sync=0"));
    }

    private void saveEvent(HttpServletRequest request, HttpServletResponse response, HttpSession session,
            String mailbox, String accessToken) throws Exception {
        if (!"POST".equals(request.getMethod()) || !csrf(session).equals(request.getParameter("csrf"))) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
            return;
        }
        EventDraft event = EventDraft.from(request, mailbox);
        String requestedId = request.getParameter("eventId");
        String eventId = requestedId == null || requestedId.isBlank()
                ? UUID.randomUUID().toString() : UUID.fromString(requestedId).toString();
        JsonObject value = event.json(eventId);
        JsonObject saved = checked(mailDbCall("mail_fn_evento_guardar", gson.toJson(value)));
        eventId = saved.get("eventoId").getAsString();
        int sequence = saved.get("sequence").getAsInt();
        boolean updated = saved.get("updated").getAsBoolean();
        value.addProperty("sequence", sequence);
        boolean synced = syncEvent(value);
        if (!event.guests().isEmpty()) {
            byte[] calendar = event.ics(eventId, sequence);
            String body = (updated ? "Se actualizó" : "Has sido invitado a") + " el evento **"
                    + event.summary() + "**.\n\n"
                    + "Inicia: " + event.start().format(DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm"))
                    + "\n\nSe adjunta event.ics para incorporarlo a tu calendario.";
            String html = ImapMailbox.sanitizeHtml(MARKDOWN_HTML.render(MARKDOWN.parse(body)));
            imap.send(mailbox, String.join(",", event.guests()), "", "",
                    (updated ? "Actualización: " : "Invitación: ") + event.summary(),
                    body, html, List.of(new ImapMailbox.Upload("event.ics",
                            "text/calendar; method=REQUEST; charset=UTF-8", calendar, false)), accessToken);
        }
        response.sendRedirect("mail?action=calendar&month=" + YearMonth.from(event.start())
                + (updated ? "&updated=1" : "&created=1")
                + (synced ? "" : "&sync=0"));
    }

    private record EventDraft(String organizer, String summary, String description, String place,
            LocalDateTime start, LocalDateTime end, ZoneId timezone, String tags, String link,
            List<String> guests) {
        static EventDraft from(HttpServletRequest request, String mailbox) throws Exception {
            String summary = required(request, "summary", 200);
            LocalDateTime start = dateTime(request.getParameter("start"));
            LocalDateTime end = dateTime(request.getParameter("end"));
            if (!end.isAfter(start)) throw new IllegalArgumentException("La fecha final debe ser posterior a la inicial");
            ZoneId timezone;
            try { timezone = ZoneId.of(text(request.getParameter("timezone"), 80)); }
            catch (RuntimeException error) { throw new IllegalArgumentException("Zona horaria inválida"); }
            List<String> guests = new ArrayList<>();
            String rawGuests = text(request.getParameter("guests"), 20_000);
            if (!rawGuests.isBlank()) {
                for (jakarta.mail.internet.InternetAddress address
                        : jakarta.mail.internet.InternetAddress.parse(rawGuests.replace(';', ','), true)) {
                    String email = address.getAddress().strip().toLowerCase(Locale.ROOT);
                    if (!guests.contains(email)) guests.add(email);
                }
            }
            if (guests.size() > 100) throw new IllegalArgumentException("Máximo 100 invitados");
            return new EventDraft(mailbox, summary, text(request.getParameter("description"), 5000),
                    text(request.getParameter("place"), 500), start, end, timezone,
                    text(request.getParameter("tags"), 500), webLink(text(request.getParameter("link"), 1000)),
                    List.copyOf(guests));
        }

        JsonObject json(String eventId) {
            JsonObject value = new JsonObject();
            value.addProperty("eventId", eventId);
            value.addProperty("organizer", organizer);
            value.addProperty("summary", summary);
            value.addProperty("description", description);
            value.addProperty("place", place);
            value.addProperty("start", start.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
            value.addProperty("end", end.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
            value.addProperty("timezone", timezone.getId());
            value.addProperty("tags", tags);
            value.addProperty("link", link);
            com.google.gson.JsonArray invitees = new com.google.gson.JsonArray();
            for (String guest : guests) {
                JsonObject invitee = new JsonObject();
                invitee.addProperty("id", UUID.randomUUID().toString());
                invitee.addProperty("email", guest);
                invitees.add(invitee);
            }
            value.add("guests", invitees);
            return value;
        }

        byte[] ics(String id, int sequence) {
            DateTimeFormatter utc = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'");
            StringBuilder value = new StringBuilder("BEGIN:VCALENDAR\r\nVERSION:2.0\r\nPRODID:-//SoftGator//Gator Mail//ES\r\nCALSCALE:GREGORIAN\r\nMETHOD:REQUEST\r\nBEGIN:VEVENT\r\n");
            value.append("UID:").append(escapeIcs(id + "@soft-gator.com")).append("\r\n")
                    .append("DTSTAMP:").append(OffsetDateTime.now(ZoneOffset.UTC).format(utc)).append("\r\n")
                    .append("DTSTART:").append(start.atZone(timezone).withZoneSameInstant(ZoneOffset.UTC).format(utc)).append("\r\n")
                    .append("DTEND:").append(end.atZone(timezone).withZoneSameInstant(ZoneOffset.UTC).format(utc)).append("\r\n")
                    .append("ORGANIZER:mailto:").append(escapeIcs(organizer)).append("\r\n");
            for (String guest : guests) value.append("ATTENDEE;RSVP=TRUE:mailto:").append(escapeIcs(guest)).append("\r\n");
            value.append("SUMMARY:").append(escapeIcs(summary)).append("\r\n")
                    .append("DESCRIPTION:").append(escapeIcs(description)).append("\r\n")
                    .append("LOCATION:").append(escapeIcs(place)).append("\r\n")
                    .append("URL:").append(escapeIcs(link)).append("\r\n")
                    .append("STATUS:CONFIRMED\r\nSEQUENCE:").append(sequence)
                    .append("\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n");
            return value.toString().getBytes(StandardCharsets.UTF_8);
        }

        private static String escapeIcs(String value) {
            return value.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,")
                    .replace("\r\n", "\\n").replace("\n", "\\n").replace("\r", "\\n");
        }

        private static LocalDateTime dateTime(String value) {
            try { return LocalDateTime.parse(value); }
            catch (RuntimeException error) { throw new IllegalArgumentException("Fecha de evento inválida"); }
        }

        private static String required(HttpServletRequest request, String name, int max) {
            String value = text(request.getParameter(name), max);
            if (value.isBlank()) throw new IllegalArgumentException("El resumen es obligatorio");
            return value;
        }

        private static String text(String value, int max) {
            String result = value == null ? "" : value.strip();
            if (result.length() > max) throw new IllegalArgumentException("Un campo excede la longitud permitida");
            return result;
        }
    }

    private static String string(JsonObject value, String name) {
        return value.has(name) && !value.get(name).isJsonNull() ? value.get(name).getAsString() : "";
    }

    private static boolean bool(JsonObject value, String name) {
        return value.has(name) && !value.get(name).isJsonNull() && value.get(name).getAsBoolean();
    }

    private static String webLink(String value) {
        if (value == null || value.isBlank()) return "";
        try {
            URI uri = URI.create(value);
            if ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme())) return value;
        } catch (RuntimeException ignored) { }
        throw new IllegalArgumentException("El enlace del evento debe iniciar con http:// o https://");
    }

    private void dashboardModel(Map<String, Object> model, String mailbox) throws Exception {
        model.put("dashboardView", true);
        JsonObject result = checked(mailDbCall("mail_fn_get_eventos", mailbox));
        LocalDateTime now = LocalDateTime.now();
        List<Map<String, Object>> events = dashboardEvents(result.getAsJsonArray("eventos"), now);
        model.put("events", events);
        model.put("eventsAvailable", !events.isEmpty());
        model.put("eventsEmpty", events.isEmpty());
        model.put("eventsCount", events.size());
        model.put("eventsPagination", events.size() > 5);
        Locale spanish = Locale.forLanguageTag("es-MX");
        String date = now.format(DateTimeFormatter.ofPattern("EEEE d 'de' MMMM 'de' yyyy", spanish));
        String month = now.format(DateTimeFormatter.ofPattern("MMMM 'de' yyyy", spanish));
        model.put("dashboardDate", Character.toUpperCase(date.charAt(0)) + date.substring(1));
        model.put("dashboardMonth", Character.toUpperCase(month.charAt(0)) + month.substring(1));
        List<Map<String, Object>> pending = unreadForDashboard(mailbox);
        model.put("reviewMessages", pending);
        model.put("reviewEmpty", pending.isEmpty());
        JsonObject senders = checked(mailDbCall("mail_fn_cache_remitentes", mailbox));
        senderRanking(model, "recentSenders", senders.getAsJsonArray("recientes"));
        senderRanking(model, "historicSenders", senders.getAsJsonArray("historicos"));
    }

    static List<Map<String, Object>> dashboardEvents(com.google.gson.JsonArray values, LocalDateTime now) {
        DateTimeFormatter format = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm");
        DateTimeFormatter day = DateTimeFormatter.ofPattern("d MMM", Locale.forLanguageTag("es-MX"));
        List<Map<String, Object>> rows = new ArrayList<>();
        for (JsonElement element : values) {
            JsonObject event = element.getAsJsonObject();
            LocalDateTime start = LocalDateTime.parse(string(event, "start"), format);
            String status = string(event, "status");
            if (start.isBefore(now) || !YearMonth.from(start).equals(YearMonth.from(now))
                    || "Terminado".equals(status) || "Rechazado".equals(status)) continue;
            rows.add(Map.of("summary", string(event, "summary"), "place", string(event, "place"),
                    "startDate", start.format(day).toUpperCase(Locale.forLanguageTag("es-MX")),
                    "startTime", start.toLocalTime().toString(), "sortDate", start,
                    "status", status, "statusClass", string(event, "statusClass"),
                    "href", "mail?action=eventOpen&id=" + url(string(event, "id"))));
        }
        rows.sort(java.util.Comparator.comparing(row -> (LocalDateTime) row.get("sortDate")));
        return rows;
    }

    static String initials(String name) {
        if (name == null || name.isBlank()) return "GM";
        String[] words = name.strip().split("\\s+");
        return (words[0].substring(0, 1) + (words.length > 1 ? words[words.length - 1].substring(0, 1) : ""))
                .toUpperCase(Locale.ROOT);
    }

    private List<Map<String, Object>> unreadForDashboard(String mailbox) throws Exception {
        GappSQLStatement statement = new GappSQLStatement();
        statement.setQuery("SELECT r.mensaje_uid, r.mensaje_remitente, r.mensaje_asunto, r.mensaje_fecha "
                + "FROM public.mail_mensajes_resumen r JOIN public.mail_carpetas c ON c.carpeta_id = r.carpeta_id "
                + "WHERE c.carpeta_activa AND lower(concat(c.usuario_id, '@', c.mail_domain)) = lower(btrim(?)) "
                + "AND c.carpeta_imap = 'INBOX' AND NOT r.mensaje_leido "
                + "ORDER BY r.mensaje_fecha DESC, r.mensaje_uid DESC LIMIT 5");
        statement.addParam(mailbox);
        ADO database = new ADO(getServletContext().getInitParameter("gappContactsDbFile"), true);
        try (java.sql.ResultSet rows = database.executePreparedStmtRset(statement);
                java.sql.Statement query = rows == null ? null : rows.getStatement()) {
            if (rows == null) throw new IllegalStateException("No fue posible consultar los mensajes pendientes");
            List<Map<String, Object>> pending = new ArrayList<>();
            while (rows.next()) pending.add(Map.of("from", rows.getString("mensaje_remitente"),
                    "subject", rows.getString("mensaje_asunto"),
                    "sent", DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault())
                            .format(rows.getTimestamp("mensaje_fecha").toInstant()),
                    "href", "mail?folder=INBOX&uid=" + rows.getLong("mensaje_uid")));
            return pending;
        } finally { database.close(); }
    }

    private static void senderRanking(Map<String, Object> model, String name, com.google.gson.JsonArray values) {
        List<Map<String, Object>> rows = new ArrayList<>();
        int maximum = 1;
        for (JsonElement element : values) maximum = Math.max(maximum,
                element.getAsJsonObject().get("count").getAsInt());
        for (JsonElement element : values) {
            JsonObject sender = element.getAsJsonObject();
            rows.add(Map.of("sender", sender.get("sender").getAsString(),
                    "count", sender.get("count").getAsInt(), "max", maximum,
                    "initials", initials(contactName(sender.get("sender").getAsString(), ""))));
        }
        model.put(name, rows);
        model.put(name + "Count", rows.size());
        model.put(name + "Available", !rows.isEmpty());
        model.put(name + "Empty", rows.isEmpty());
    }

    private void calendarModel(HttpServletRequest request, Map<String, Object> model, String mailbox) {
        YearMonth month;
        try { month = YearMonth.parse(request.getParameter("month")); }
        catch (RuntimeException ignored) { month = YearMonth.now(); }
        JsonObject value = new JsonObject();
        value.addProperty("email", mailbox);
        value.addProperty("month", month.toString());
        JsonObject result = checked(mailDbCall("mail_fn_get_calendario", gson.toJson(value)));
        Map<String, List<Map<String, Object>>> byDay = new HashMap<>();
        for (JsonElement element : result.getAsJsonArray("eventos")) {
            JsonObject event = element.getAsJsonObject();
            boolean editable = event.get("editable").getAsBoolean();
            byDay.computeIfAbsent(event.get("date").getAsString(), ignored -> new ArrayList<>()).add(Map.of(
                    "summary", event.get("summary").getAsString(),
                    "description", event.get("description").getAsString(),
                    "time", event.get("time").getAsString(),
                    "editable", editable,
                    "viewOnly", !editable,
                    "editHref", "mail?action=eventOpen&id=" + url(event.get("id").getAsString()),
                    "statusClass", event.get("statusClass").getAsString()));
        }
        LocalDate first = month.atDay(1);
        LocalDate start = first.minusDays(first.getDayOfWeek().getValue() % 7);
        LocalDate today = LocalDate.now();
        List<Map<String, Object>> days = new ArrayList<>();
        for (int index = 0; index < 42; index++) {
            LocalDate day = start.plusDays(index);
            String className = (YearMonth.from(day).equals(month) ? "" : "is-outside ")
                    + (day.equals(today) ? "is-today" : "");
            days.add(Map.of("number", day.getDayOfMonth(), "className", className,
                    "events", byDay.getOrDefault(day.toString(), List.of())));
        }
        String label = month.format(DateTimeFormatter.ofPattern("MMMM yyyy", Locale.forLanguageTag("es-MX")));
        model.put("calendarView", true);
        model.put("calendarClass", "active");
        model.put("calendarMonth", Character.toUpperCase(label.charAt(0)) + label.substring(1));
        model.put("calendarPrevious", "mail?action=calendar&month=" + month.minusMonths(1));
        model.put("calendarNext", "mail?action=calendar&month=" + month.plusMonths(1));
        model.put("calendarDays", days);
        boolean syncFailed = "0".equals(request.getParameter("sync"));
        model.put("eventCreated", "1".equals(request.getParameter("created")) && !syncFailed);
        model.put("eventUpdated", "1".equals(request.getParameter("updated")) && !syncFailed);
        model.put("eventCompleted", "1".equals(request.getParameter("completed")) && !syncFailed);
        model.put("eventSyncFailed", syncFailed);
    }

    private void challengeModel(Map<String, Object> model, HttpSession session, String notice) {
        long remaining = Math.max(0, (RESEND_WAIT_MS - (System.currentTimeMillis()
                - number(session.getAttribute("mail.challenge.sent"))) + 999) / 1000);
        model.put("challenge", true);
        boolean correction = Boolean.TRUE.equals(session.getAttribute("mail.phone.correction"));
        boolean mobile = session.getAttribute("mail.challenge.mobile.id") != null;
        boolean denied = Boolean.TRUE.equals(session.getAttribute("mail.challenge.denied"));
        boolean hasCode = session.getAttribute("mail.challenge.hash") != null;
        model.put("phoneCorrection", correction);
        model.put("mobileChallenge", mobile);
        model.put("codeChallenge", !correction && !mobile && hasCode);
        model.put("factorChoice", !correction && !mobile && denied && !hasCode);
        model.put("mobileRetryAvailable", !mobile);
        model.put("resendChallenge", !correction && !mobile);
        model.put("token", String.valueOf(session.getAttribute("mail.challenge.token")));
        model.put("notice", notice);
        model.put("noticeVisible", !notice.isBlank() && !mobile);
        model.put("resendDisabled", remaining > 0);
        model.put("resendWait", remaining > 0 ? "Disponible en " + remaining + " s" : "");
    }

    private static boolean mobileChallengePoll(HttpServletRequest request) {
        return "checkMobile".equals(request.getParameter("action"))
                && "json".equals(request.getParameter("format"));
    }

    private void mobileChallengeResponse(HttpServletRequest request, HttpServletResponse response,
            HttpSession session, String notice) throws IOException {
        JsonObject result = new JsonObject();
        if (Boolean.TRUE.equals(session.getAttribute("mail.challenge.verified"))) {
            result.addProperty("status", "APPROVED");
            result.addProperty("authorized", true);
            result.addProperty("redirect", request.getContextPath() + "/mail");
        } else if (Boolean.TRUE.equals(session.getAttribute("mail.challenge.denied"))) {
            result.addProperty("status", "REJECTED");
            result.addProperty("message", notice.isBlank() ? "El acceso fue rechazado" : notice);
            result.addProperty("redirect", request.getContextPath() + "/mail");
        } else if (session.getAttribute("mail.challenge.mobile.id") != null) {
            result.addProperty("status", "PENDING");
            result.addProperty("authorized", false);
        } else {
            result.addProperty("status", "FALLBACK");
            result.addProperty("redirect", request.getContextPath() + "/mail");
            if (!notice.isBlank()) result.addProperty("message", notice);
        }
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().print(gson.toJson(result));
    }

    private static String mobileRequestToken(HttpSession session) {
        Object current = session.getAttribute("mail.challenge.mobile.requestToken");
        if (current != null && !String.valueOf(current).isBlank()) return String.valueOf(current);
        String value = UUID.randomUUID().toString();
        session.setAttribute("mail.challenge.mobile.requestToken", value);
        return value;
    }

    private static void clearMobileAuthorization(HttpSession session) {
        session.removeAttribute("mail.challenge.mobile.id");
        session.removeAttribute("mail.challenge.mobile.requestToken");
    }

    static String authorizationOrigin(HttpServletRequest request) {
        String agent = String.valueOf(request.getHeader("User-Agent"));
        String browser = agent.contains("Edg/") ? "Microsoft Edge"
                : agent.contains("CriOS/") || agent.contains("Chrome/") ? "Google Chrome"
                : agent.contains("Firefox/") || agent.contains("FxiOS/") ? "Firefox"
                : agent.contains("Safari/") ? "Safari" : "Navegador";
        String system = agent.contains("iPhone") ? "iPhone" : agent.contains("iPad") ? "iPad"
                : agent.contains("Mac OS X") ? "macOS" : agent.contains("Windows") ? "Windows"
                : agent.contains("Android") ? "Android" : agent.contains("Linux") ? "Linux"
                : "dispositivo desconocido";
        return browser + " en " + system;
    }

    static void workspace(Map<String, Object> model) {
        model.put("ui", MailLabels.TEXT);
        boolean control = List.of("configurationContactsView", "configurationFoldersView", "configurationFiltersView", "configurationUsersView", "configurationOptionsView")
                .stream().anyMatch(key -> Boolean.TRUE.equals(model.get(key)));
        model.put("mailNavigation", !control);
        model.put("standaloneHeader", !Boolean.TRUE.equals(model.get("mailContent")));
        boolean calendar = Boolean.TRUE.equals(model.get("calendarView")) || Boolean.TRUE.equals(model.get("eventFormView"));
        boolean contacts = Boolean.TRUE.equals(model.get("configurationContactsView"));
        model.put("navMail", calendar || contacts ? "" : "selected");
        model.put("navCalendar", calendar ? "selected" : "");
        model.put("navContacts", contacts ? "selected" : "");
        model.put("controlView", control);
        model.put("noSelection", Boolean.TRUE.equals(model.get("mailboxView")) && !Boolean.TRUE.equals(model.get("messageView")));
        if (Boolean.TRUE.equals(model.get("mailContent"))) {
            model.put("layoutClass", control ? "manage" : "c");
            if (Boolean.TRUE.equals(model.get("mailboxView"))) model.put("contentClass", "stack");
            else if (control) model.put("contentClass", "v-desk");
        }
    }

    private static String briefDate(java.time.Instant instant) {
        var sent = instant.atZone(ZoneId.systemDefault());
        long days = java.time.temporal.ChronoUnit.DAYS.between(sent.toLocalDate(), LocalDate.now());
        String time = sent.format(DateTimeFormatter.ofPattern("HH:mm"));
        return days == 0 ? "Hoy, " + time : days == 1 ? "Ayer, " + time : DATE.format(instant);
    }

    private static boolean isArchive(String name) {
        return name.equalsIgnoreCase("Archive") || name.equalsIgnoreCase("Archivados") || name.equalsIgnoreCase("Archives");
    }

    static boolean needsImapSearch(HttpServletRequest request) {
        return "1".equals(request.getParameter("star")) || "1".equals(request.getParameter("files"))
                || !searchQuery(request.getParameter("matchBody")).isEmpty();
    }

    static jakarta.mail.search.SearchTerm poolSearch(HttpServletRequest request) {
        List<jakarta.mail.search.SearchTerm> filters = new ArrayList<>();
        for (String field : List.of("matchFrom", "matchTo", "matchCc", "matchBcc", "matchSubject", "matchBody")) {
            String value = searchQuery(request.getParameter(field));
            if (value.isEmpty()) continue;
            filters.add(switch (field) {
                case "matchFrom" -> new jakarta.mail.search.FromStringTerm(value);
                case "matchTo" -> new jakarta.mail.search.RecipientStringTerm(jakarta.mail.Message.RecipientType.TO, value);
                case "matchCc" -> new jakarta.mail.search.RecipientStringTerm(jakarta.mail.Message.RecipientType.CC, value);
                case "matchBcc" -> new jakarta.mail.search.RecipientStringTerm(jakarta.mail.Message.RecipientType.BCC, value);
                case "matchSubject" -> new jakarta.mail.search.SubjectTerm(value);
                case "matchBody" -> new jakarta.mail.search.BodyTerm(value);
                default -> throw new IllegalArgumentException("Filtro de correo inválido");
            });
        }
        var status = request.getParameter("status");
        if ("read".equals(status) || "unread".equals(status))
            filters.add(new jakarta.mail.search.FlagTerm(new jakarta.mail.Flags(jakarta.mail.Flags.Flag.SEEN), "read".equals(status)));
        if ("1".equals(request.getParameter("star")))
            filters.add(new jakarta.mail.search.FlagTerm(new jakarta.mail.Flags(jakarta.mail.Flags.Flag.FLAGGED), true));
        if ("1".equals(request.getParameter("files")))
            filters.add(new jakarta.mail.search.OrTerm(new jakarta.mail.search.HeaderTerm("Content-Type", "multipart/mixed"),
                    new jakarta.mail.search.HeaderTerm("Content-Disposition", "attachment")));
        try {
            for (String field : List.of("since", "until")) {
                String value = request.getParameter(field);
                if (value == null || value.isBlank()) continue;
                var date = LocalDate.parse(value);
                boolean since = "since".equals(field);
                filters.add(new jakarta.mail.search.SentDateTerm(since ? jakarta.mail.search.ComparisonTerm.GE
                        : jakarta.mail.search.ComparisonTerm.LT, java.util.Date.from((since ? date : date.plusDays(1))
                                .atStartOfDay(ZoneId.systemDefault()).toInstant())));
            }
        } catch (java.time.DateTimeException invalid) {
            throw new IllegalArgumentException("Fecha inválida");
        }
        return filters.isEmpty() ? null : new jakarta.mail.search.AndTerm(filters.toArray(jakarta.mail.search.SearchTerm[]::new));
    }

    private boolean poolAction(HttpServletRequest request, HttpServletResponse response, HttpSession session,
            String mailbox, String token) throws Exception {
        String action = request.getParameter("action");
        boolean details = "poolDetails".equals(action);
        if (!details && !"messageFlag".equals(action)) return false;
        if (!"POST".equals(request.getMethod()) || !csrf(session).equals(request.getParameter("csrf"))) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
            return true;
        }
        String folder = request.getParameter("folder");
        response.setContentType("application/json;charset=UTF-8");
        long[] ids = uids(request.getParameterValues("uid"));
        if (details) {
            response.getWriter().print(gson.toJson(imap.poolDetails(mailbox, folder, ids, token)));
        } else {
            String flag = request.getParameter("flag");
            if (!"star".equals(flag) && !"seen".equals(flag)) throw new IllegalArgumentException("Estado inválido");
            if (!"0".equals(request.getParameter("value")) && !"1".equals(request.getParameter("value")))
                throw new IllegalArgumentException("Valor inválido");
            boolean value = "1".equals(request.getParameter("value"));
            imap.setFlag(mailbox, folder, ids, "star".equals(flag), value, token, 0);
            if ("seen".equals(flag)) updateCachedSelection(mailbox, folder, ids, value, null);
            response.getWriter().print("{\"ok\":true}");
        }
        return true;
    }


    // Links from older pages can still request a refresh when navigating to Inbox.
    static boolean refreshFolder(String action, String folder, String nav) {
        return "refresh".equals(action) && (!"1".equals(nav)
                || (folder != null && !folder.isBlank() && !"INBOX".equalsIgnoreCase(folder)));
    }

    private void mailboxModel(Map<String, Object> model, HttpServletRequest request, String mailbox,
            String accessToken) throws Exception {
        String requested = request.getParameter("folder");
        String action = request.getParameter("action");
        List<ImapMailbox.FolderInfo> folders = cachedFolders(mailbox);
        boolean refresh = refreshFolder(action, requested, request.getParameter("nav"));
        if (refresh) {
            String target = requested == null || requested.isBlank() ? "INBOX" : requested;
            boolean manual = !"1".equals(request.getParameter("nav"));
            var known = folders.stream().filter(f -> f.name().equals(target)).findFirst();
            if (manual || known.isEmpty()) syncFolders(mailbox, accessToken);
            if (manual || known.isEmpty() || known.get().uidValidity() <= 0) {
                syncFolder(mailbox, target, accessToken);
                folders = cachedFolders(mailbox);
            }
        }
        var available = folders;
        ImapMailbox.FolderInfo selected = folders.stream().filter(folder -> folder.name().equals(requested))
                .findFirst().orElseGet(() -> available.stream().filter(folder -> folder.name().equalsIgnoreCase("INBOX"))
                        .findFirst().orElseGet(MailServlet::emptyInbox));
        String folderName = selected.name();
        background.watch(mailbox, folderName, request.getSession(false));
        String query = searchQuery(request.getParameter("q"));
        int size = rememberedPageSize(request, request.getSession());
        model.put("folderMenus", folderMenus(folders, folderName, size));
        model.put("selectedFolder", folderName);
        model.put("pageSize", size);
        model.put("folderActionsDisabled", folderName.equalsIgnoreCase("INBOX"));
        model.put("csrf", csrf(request.getSession()));
        model.put("query", query);
        model.put("mailContent", true);
        model.put("composeAction", true);
        model.put("layoutClass", "mail-workspace");
        model.put("contentClass", "mail-content");
        model.put("sendNotice", "1".equals(request.getParameter("sent")));
        String invitationReply = request.getParameter("invite");
        model.put("invitationReply", invitationReply == null ? ""
                : invitationReply.substring(0, Math.min(invitationReply.length(), 20)));
        model.put("invitationSyncFailed", "0".equals(request.getParameter("sync"))
                && request.getParameter("invite") != null);

        if ("compose".equals(action) || "reply".equals(action) || "replyAll".equals(action)
                || "forward".equals(action) || "editDraft".equals(action)) {
            model.put("composeView", true);
            model.put("composeAction", false);
            if ("compose".equals(action) && request.getParameter("recipient") != null) {
                String recipient = request.getParameter("recipient").strip();
                if (recipient.length() > 320 || recipient.chars().anyMatch(Character::isISOControl))
                    throw new IllegalArgumentException("Correo inválido");
                try {
                    var address = new InternetAddress(recipient, true);
                    if (!recipient.equals(address.getAddress()) || address.isGroup())
                        throw new IllegalArgumentException("Correo inválido");
                } catch (jakarta.mail.internet.AddressException invalid) {
                    throw new IllegalArgumentException("Correo inválido", invalid);
                }
                model.put("composeTo", recipient);
            }
            contactsModel(model, mailbox);
            signatureModel(model, mailbox);
            if (!"compose".equals(action) && !"editDraft".equals(action)) {
                String uid = request.getParameter("uid");
                if (uid == null || !uid.matches("[0-9]+")) throw new IllegalArgumentException("Mensaje inválido");
                ImapMailbox.Mail mail = reader.read(mailbox, folderName, Long.parseLong(uid), accessToken, false);
                if (mail == null) throw new IllegalArgumentException("Mensaje inexistente");
                model.put("composeCancelHref", mailboxHref(folderName, query, page(request.getParameter("page")), size)
                        + "&uid=" + uid);
                composeReply(model, action, mailbox, mail);
                if (!mail.attachments().isEmpty()) {
                    model.put("composeAttachmentsAvailable", true);
                    model.put("composeSourceFolder", folderName);
                    model.put("composeSourceUid", uid);
                    model.put("composeAttachments", mail.attachments().stream().map(attachment -> Map.of(
                            "name", attachment.name(), "size", fileSize(attachment.size()), "part", attachment.part(),
                            "href", "mail?action=attachment&folder=" + url(folderName) + "&uid=" + uid
                                    + "&part=" + url(attachment.part()))).toList());
                }
            }
            return;
        }

        int requestedPage = page(request.getParameter("page"));
        boolean panel = "readerPanel".equals(action);
        String uid = request.getParameter("uid");
        if (panel && (!folderName.equals(requested) || uid == null || !uid.matches("[1-9][0-9]{0,17}")))
            throw new IllegalArgumentException("Mensaje inválido");
        var search = panel ? null : poolSearch(request);
        boolean remote = !panel && needsImapSearch(request)
                && ("1".equals(request.getParameter("star")) || "1".equals(request.getParameter("files"))
                    || !reader.localSearch(mailbox, selected));
        ImapMailbox.MessagePage result;
        if (panel || folders.isEmpty() || (remote && selected.uidNext() <= 1))
            result = new ImapMailbox.MessagePage(List.of(), 0, 1, size, true);
        else if (remote) result = imap.messages(mailbox, selected, query, requestedPage, size, accessToken, search);
        else if (search != null) result = filteredHeaders(request, mailbox, folderName, query, requestedPage, size);
        else result = cachedMessages(mailbox, folderName, query, requestedPage, size);
        List<ImapMailbox.Summary> messages = result.messages();
        var inbox = folders.stream().filter(f -> f.name().equalsIgnoreCase("INBOX")).findFirst();
        int count = inbox.map(ImapMailbox.FolderInfo::total).orElse(0);
        int unread = inbox.map(ImapMailbox.FolderInfo::unread).orElse(0);
        model.put("mailTotal", count);
        model.put("archiveFolder", folders.stream().filter(f -> isArchive(f.name())).map(ImapMailbox.FolderInfo::name)
                .findFirst().orElse(""));
        if (!panel) model.put("eventsCount", dashboardEvents(checked(mailDbCall("mail_fn_get_eventos", mailbox))
                .getAsJsonArray("eventos"), LocalDateTime.now()).size());
        model.put("correspondentLabel", MailLabels.TEXT.get("Enviados".equals(selected.label()) ? "To" : "From"));

        boolean peek = panel && "1".equals(request.getParameter("peek"));
        model.put("loadDetails", !panel && ((refresh && !"1".equals(request.getParameter("nav"))) || remote || uid != null));
        if (uid != null && uid.matches("[0-9]+")) {
            ImapMailbox.Mail mail = null;
            try {
                mail = reader.read(mailbox, folderName, Long.parseLong(uid), accessToken, peek);
            } catch (Exception error) {
                if (!peek || causedBy(error, AuthenticationFailedException.class)
                        || causedBy(error, OAuthServlet.ReauthenticationRequired.class)) throw error;
                getServletContext().log("Vista previa automática no disponible", error);
            }
            if (mail == null && !peek) {
                model.put("error", true);
                return;
            }
            if (mail == null) uid = null;
            if (mail != null) {
                model.put("messageView", true);
                model.put("messageUid", uid);
                model.put("folderHref", mailboxHref(folderName, query, requestedPage, size));
                model.put("folderLabel", selected.label());
                model.put("subject", mail.subject());
                model.put("from", mail.from());
                model.put("to", mail.to());
                model.put("cc", mail.cc());
                model.put("sent", DATE.format(mail.sent()));
                model.put("body", mail.body());
                model.put("htmlContentHref", "mail?action=htmlContent&folder=" + url(folderName) + "&uid=" + uid);
                model.put("mailHtml", mail.html());
                model.put("mailText", !mail.html());
                model.put("originalHtmlAvailable", !mail.originalHtml().isBlank());
                model.put("originalHtml", mail.originalHtml());
                model.put("messageHeaders", mail.headers());
                if (!peek) {
                    markRead(mailbox, folderName, Long.parseLong(uid));
                    long opened = Long.parseLong(uid);
                    if (messages.stream().anyMatch(m -> m.uid() == opened && !m.seen())) {
                        int remaining = Math.max(0, selected.unread() - 1);
                        if ("INBOX".equalsIgnoreCase(folderName)) unread = remaining;
                        var updated = new ImapMailbox.FolderInfo(folderName, selected.label(), selected.parent(),
                                selected.root(), selected.depth(), remaining, selected.total());
                        model.put("folderMenus", folderMenus(folders.stream()
                                .map(f -> f.equals(selected) ? updated : f).toList(), folderName, size));
                    }
                }
                model.put("shortDate", briefDate(mail.sent()));
                String address = filterSender(mail.from());
                String name = contactName(mail.from(), address);
                model.put("senderName", name.isBlank() ? mail.from() : name);
                model.put("senderAddress", address.equals(name) || address.isBlank() ? "" : "<" + address + ">");
                model.put("senderInitials", initials(name));
                List<Map<String, Object>> attachments = new ArrayList<>();
                for (ImapMailbox.Attachment attachment : mail.attachments()) attachments.add(Map.of(
                        "name", attachment.name(), "size", fileSize(attachment.size()),
                        "href", "mail?action=attachment&folder=" + url(folderName) + "&uid=" + uid
                                + "&part=" + url(attachment.part())));
                model.put("attachments", attachments);
                model.put("attachmentsAvailable", !attachments.isEmpty());
                invitationModel(model, mail, mailbox, folderName, uid);
                String source = "&folder=" + url(folderName) + "&uid=" + uid;
                model.put("replyHref", "mail?action=reply" + source);
                model.put("replyAllHref", "mail?action=replyAll" + source);
                model.put("forwardHref", "mail?action=forward" + source);
                model.put("printHref", "mail?action=print" + source);
                String sender = filterSender(mail.from());
                model.put("filterFromAvailable", !sender.isBlank());
                model.put("filterHref", "mail?action=settings&section=filters&sender=" + url(sender));
                model.put("contactEmail", sender);
                model.put("contactName", contactName(mail.from(), sender));
            }
        }

        // A panel request only needs the canonical reader, never another listing or IMAP search.
        if (panel) return;
        model.put("mailboxView", true);
        String label = selected.label();
        if (isArchive(folderName)) label = MailLabels.TEXT.get("Archived");
        else if ("Spam".equals(label)) label = MailLabels.TEXT.get("JunkMail");
        else if ("INBOX".equalsIgnoreCase(folderName) && "1".equals(request.getParameter("star")))
            label = MailLabels.TEXT.get("Starred");
        model.put("folderLabel", label);
        model.put("mailUnread", unread);
        model.put("mailRead", Math.max(0, count - unread));
        int pages = Math.max(1, (result.total() + result.size() - 1) / result.size());
        model.put("refreshHref", mailboxHref(folderName, query, result.page(), result.size()) + "&action=refresh");
        model.put("page", result.page());
        model.put("pageSize", result.size());
        model.put("pageSummary", "Página " + result.page() + " de " + pages + " · " + result.total() + " mensajes");
        int offset = (result.page() - 1) * result.size();
        model.put("visibleRange", (messages.isEmpty() ? 0 : offset + 1) + "–" + (offset + messages.size()) + " de " + result.total());
        List<Map<String, Object>> links = new ArrayList<>();
        int first = Math.max(1, Math.min(result.page() - 1, pages - 2));
        for (int n = first; n <= Math.min(pages, first + 2); n++)
            links.add(Map.of("page", n, "css", n == result.page() ? "active" : "",
                    "href", mailboxHref(folderName, query, n, result.size())));
        model.put("pages", links);
        model.put("hasPrevious", result.page() > 1);
        model.put("hasNext", result.page() < pages);
        model.put("previousHref", mailboxHref(folderName, query, result.page() - 1, result.size()));
        model.put("nextHref", mailboxHref(folderName, query, result.page() + 1, result.size()));
        List<Map<String, Object>> sizes = new ArrayList<>();
        for (int option = 20; option <= 100; option += 20)
            sizes.add(Map.of("label", option, "href", mailboxHref(folderName, query, 1, option),
                    "selected", option == result.size(), "className", option == result.size() ? "active" : ""));
        model.put("pageSizes", sizes);
        model.put("empty", messages.isEmpty());
        model.put("emptyText", query.isBlank() ? "No hay mensajes en esta carpeta." : "No se encontraron mensajes.");
        model.put("hasMessages", !messages.isEmpty());
        List<Map<String, Object>> messageModels = new ArrayList<>();
        for (ImapMailbox.Summary mail : messages) {
            boolean seen = mail.seen() || (!peek && String.valueOf(mail.uid()).equals(uid));
            String state = seen ? "Leído" : "No leído";
            boolean outgoing = "Enviados".equals(selected.label());
            String contact = mail.contact(outgoing);
            String sender = filterSender(contact);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("href", mailboxHref(folderName, query, result.page(), result.size())
                    + ("Borradores".equals(selected.label()) ? "&action=editDraft" : "") + "&uid=" + mail.uid());
            item.put("from", mail.correspondents(outgoing));
            item.put("addressTitle", outgoing ? mail.correspondents(true) + " · De: " + mail.from()
                    : sender + "\nClick derecho para ver acciones");
            item.put("subject", mail.subject());
            item.put("sent", DATE.format(mail.sent()));
            item.put("uid", mail.uid());
            item.put("folder", folderName);
            item.put("state", state);
            item.put("stateClass", (seen ? "is-read" : "is-unread")
                    + (String.valueOf(mail.uid()).equals(uid) ? " is-selected" : ""));
            item.put("icon", seen ? "fa-envelope-open" : "fa-envelope");
            item.put("contactEmail", sender);
            item.put("contactName", contactName(contact, sender));
            String display = contactName(contact, sender);
            if (display.isBlank() || outgoing) display = mail.correspondents(outgoing);
            item.put("displayName", display);
            item.put("initials", initials(display));
            item.put("shortDate", briefDate(mail.sent()));
            item.put("epoch", mail.sent().getEpochSecond());
            messageModels.add(item);
        }
        model.put("messages", messageModels);
    }

    private boolean deleteMessages(HttpServletRequest request, HttpServletResponse response, HttpSession session,
            String mailbox, String accessToken) throws Exception {
        if (!"messageDelete".equals(request.getParameter("action"))) return false;
        if (!"POST".equals(request.getMethod()) || !csrf(session).equals(request.getParameter("csrf"))) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
            return true;
        }
        String folder = request.getParameter("folder");
        long[] ids = uids(request.getParameterValues("uid"));
        String destination = imap.deleteMessages(mailbox, folder, ids, accessToken);
        updateCachedSelection(mailbox, folder, ids, null, destination);
        background.prioritize(mailbox, destination, session);
        String query = searchQuery(request.getParameter("q"));
        response.sendRedirect(mailboxHref(folder, query, page(request.getParameter("page")),
                pageSize(request.getParameter("size"))));
        return true;
    }

    private boolean moveMessage(HttpServletRequest request, HttpServletResponse response, HttpSession session,
            String mailbox, String accessToken) throws Exception {
        if (!"messageMove".equals(request.getParameter("action"))) return false;
        if (!"POST".equals(request.getMethod()) || !csrf(session).equals(request.getParameter("csrf"))) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
            return true;
        }
        try {
            String source = request.getParameter("source");
            String target = request.getParameter("target");
            long[] selectedIds = uids(request.getParameterValues("uid"));
            if ("1".equals(request.getParameter("archive"))) {
                target = cachedFolders(mailbox).stream().map(ImapMailbox.FolderInfo::name)
                        .filter(MailServlet::isArchive).findFirst().orElse(null);
                if (target == null) {
                    target = imap.create(mailbox, "", "Archive", accessToken);
                    syncFolders(mailbox, accessToken);
                }
            }
            imap.moveMessages(mailbox, source, target, selectedIds, accessToken);
            updateCachedSelection(mailbox, source, selectedIds, null, target);
            background.prioritize(mailbox, target, session);
            response.sendRedirect("mail?folder=" + url(source));
        } catch (IllegalArgumentException error) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST, "No fue posible mover el mensaje");
        }
        return true;
    }

    private static void composeReply(Map<String, Object> model, String action, String mailbox,
            ImapMailbox.Mail mail) {
        boolean forward = "forward".equals(action);
        model.put("composeTitle", forward ? "Reenviar" : "replyAll".equals(action) ? "Responder a todos" : "Responder");
        model.put("composeTo", forward ? "" : mail.replyTo());
        model.put("composeCc", "replyAll".equals(action) ? replyAllCc(mailbox, mail.replyTo(), mail.to(), mail.cc()) : "");
        model.put("composeSubject", subject(mail.subject(), forward ? "RV:" : "Re:"));
        String original = mail.plain().isBlank() ? mail.body().replaceAll("<[^>]+>", "") : mail.plain();
        String header = forward
                ? "<hr><p><strong>Mensaje reenviado</strong><br>De: " + htmlText(mail.from())
                        + "<br>Fecha: " + htmlText(DATE.format(mail.sent()))
                        + "<br>Asunto: " + htmlText(mail.subject()) + "<br>Para: " + htmlText(mail.to()) + "</p>"
                : "<p>El " + htmlText(DATE.format(mail.sent())) + ", " + htmlText(mail.from())
                        + " escribió:</p>";
        model.put("composeBody", "<p><br></p>" + header + "<blockquote>" + htmlText(original) + "</blockquote>");
    }

    static String htmlText(String value) {
        return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\n", "<br>");
    }

    static String subject(String value, String prefix) {
        return value.regionMatches(true, 0, prefix, 0, prefix.length()) ? value : prefix + " " + value;
    }

    static String replyAllCc(String mailbox, String replyTo, String to, String cc) {
        Map<String, String> values = new LinkedHashMap<>();
        for (String source : List.of(to, cc)) try {
            for (InternetAddress address : InternetAddress.parse(source, false))
                values.putIfAbsent(address.getAddress().toLowerCase(Locale.ROOT), address.toUnicodeString());
        } catch (Exception ignored) { }
        for (String source : List.of(mailbox, replyTo)) try {
            for (InternetAddress address : InternetAddress.parse(source, false))
                values.remove(address.getAddress().toLowerCase(Locale.ROOT));
        } catch (Exception ignored) { }
        return String.join(", ", values.values());
    }

    private SignatureStore signatures() {
        String configured = System.getenv("GATOR_MAIL_SIGNATURE_DIR");
        Path directory = configured == null || configured.isBlank()
                ? Path.of(System.getProperty("catalina.base", System.getProperty("user.home")),
                        "data", "gator-mail", "signatures") : Path.of(configured);
        return new SignatureStore(directory);
    }

    private void signatureModel(Map<String, Object> model, String mailbox) throws IOException {
        model.put("signatureAvailable", signatures().read(mailbox) != null);
    }

    private boolean signature(HttpServletRequest request, HttpServletResponse response, HttpSession session,
            String mailbox) throws Exception {
        String action = request.getParameter("action");
        if (!List.of("signatureImage", "signatureSave", "signatureDelete").contains(action == null ? "" : action))
            return false;
        if ("signatureImage".equals(action)) {
            if (!"GET".equals(request.getMethod())) { response.sendError(405); return true; }
            byte[] data = signatures().read(mailbox);
            if (data == null) { response.sendError(404); return true; }
            response.setContentType("image/png");
            response.setContentLength(data.length);
            response.getOutputStream().write(data);
            return true;
        }
        if (!"POST".equals(request.getMethod()) || !csrf(session).equals(request.getParameter("csrf"))) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
            return true;
        }
        if ("signatureDelete".equals(action)) {
            signatures().remove(mailbox);
        } else {
            Part part = request.getPart("signature");
            if (part == null || part.getSize() == 0 || part.getSize() > SignatureStore.MAX_BYTES)
                throw new IllegalArgumentException("Selecciona una firma PNG o JPG de hasta 2 MiB");
            try (var input = part.getInputStream()) {
                signatures().save(mailbox, input.readNBytes(SignatureStore.MAX_BYTES + 1));
            }
        }
        response.sendRedirect("mail?action=settings&section=options&signatureSaved=1");
        return true;
    }

    private static boolean validateRecipients(HttpServletRequest request, HttpServletResponse response,
            HttpSession session) throws IOException {
        if (!"validateRecipients".equals(request.getParameter("action"))) return false;
        if (!"POST".equals(request.getMethod()) || !csrf(session).equals(request.getParameter("csrf"))) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
            return true;
        }
        JsonObject result = new JsonObject();
        try {
            ImapMailbox.validateRecipients(request.getParameter("to"), request.getParameter("cc"), request.getParameter("bcc"));
        } catch (IllegalArgumentException error) {
            response.setStatus(HttpServletResponse.SC_BAD_REQUEST);
            result.addProperty("error", error.getMessage());
        }
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(result.toString());
        return true;
    }

    private static boolean jsonRequest(HttpServletRequest request) {
        String accept = request.getHeader("Accept");
        return accept != null && accept.contains("application/json");
    }

    private boolean composeSession(HttpServletRequest request, HttpServletResponse response, HttpSession session,
            String mailbox) throws Exception {
        String action = request.getParameter("action");
        if (!"composeSession".equals(action) && !"draftData".equals(action)) return false;
        if (!"POST".equals(request.getMethod()) || !csrf(session).equals(request.getParameter("csrf"))) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
            return true;
        }
        String token = OAuthServlet.accessToken(request);
        JsonObject result = new JsonObject();
        if ("draftData".equals(action)) {
            String uid = request.getParameter("uid");
            result = imap.readDraft(mailbox, request.getParameter("draftId"),
                    uid == null || uid.isBlank() ? 0 : Long.parseLong(uid), token);
        }
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().print(result);
        return true;
    }

    private void composeResult(HttpServletRequest request, HttpServletResponse response, String redirect) throws IOException {
        if (!jsonRequest(request)) { response.sendRedirect(redirect); return; }
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().print(gson.toJson(Map.of("redirect", redirect)));
    }

    private boolean saveDraft(HttpServletRequest request, HttpServletResponse response, HttpSession session,
            String mailbox, String accessToken) throws Exception {
        if (!"saveDraft".equals(request.getParameter("action"))) return false;
        if (!"POST".equals(request.getMethod()) || !csrf(session).equals(request.getParameter("csrf"))) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
            return true;
        }
        String raw = requestBody(request);
        String drafts;
        synchronized (composeLocks.computeIfAbsent(mailbox, key -> new Object())) {
            String id = ImapMailbox.draftId(request.getParameter("draftId"));
            if (Boolean.TRUE.equals(session.getAttribute("mail.sent." + id)))
                throw new IllegalArgumentException("Este borrador ya fue enviado");
            List<ImapMailbox.Upload> files = uploads(request, mailbox, accessToken);
            MessageBody body = raw == null || raw.isBlank() ? new MessageBody("", "")
                    : messageBody(raw, request.getParameter("format"), files);
            drafts = imap.saveDraft(mailbox, id, request.getParameter("to"),
                    request.getParameter("cc"), request.getParameter("bcc"), request.getParameter("subject"),
                    body.plain(), body.html(), files,
                    request.getParameter("includeSignature") != null, accessToken);
        }
        // Cache refresh must not turn a successful save into an apparent failure.
        try { syncFolders(mailbox, accessToken); syncFolder(mailbox, drafts, accessToken); }
        catch (Exception error) { getServletContext().log("No fue posible actualizar la lista de borradores", error); }
        composeResult(request, response, "mail?folder=" + url(drafts));
        return true;
    }

    private boolean sendMessage(HttpServletRequest request, HttpServletResponse response, HttpSession session,
            String mailbox, String accessToken) throws Exception {
        if (!"sendMessage".equals(request.getParameter("action"))) return false;
        if (!"POST".equals(request.getMethod()) || !csrf(session).equals(request.getParameter("csrf"))) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
            return true;
        }
        String id = ImapMailbox.draftId(request.getParameter("draftId"));
        String folder;
        synchronized (composeLocks.computeIfAbsent(mailbox, key -> new Object())) {
            if (Boolean.TRUE.equals(session.getAttribute("mail.sent." + id)))
                throw new IllegalArgumentException("Este borrador ya fue enviado");
            List<ImapMailbox.Upload> files = uploads(request, mailbox, accessToken);
            MessageBody body = messageBody(requestBody(request), request.getParameter("format"), files);
            imap.saveDraft(mailbox, id, request.getParameter("to"), request.getParameter("cc"),
                    request.getParameter("bcc"), request.getParameter("subject"), body.plain(), body.html(), files,
                    request.getParameter("includeSignature") != null, accessToken);
            if (request.getParameter("includeSignature") != null) signatures().append(mailbox, files);
            folder = imap.send(mailbox, id, request.getParameter("to"), request.getParameter("cc"),
                    request.getParameter("bcc"), request.getParameter("subject"), body.plain(), body.html(), files, accessToken);
            session.setAttribute("mail.sent." + id, true);
            // SMTP has confirmed delivery; cleanup failures must never invite a duplicate send.
            try {
                String drafts = imap.discardDraft(mailbox, id, accessToken);
                syncFolder(mailbox, drafts, accessToken);
            } catch (Exception error) { getServletContext().log("Mensaje enviado; no fue posible retirar el borrador", error); }
        }
        try { syncFolders(mailbox, accessToken); syncFolder(mailbox, folder, accessToken); }
        catch (Exception error) { getServletContext().log("Mensaje enviado; no fue posible actualizar la lista", error); }
        composeResult(request, response, "mail?folder=" + url(folder) + "&sent=1");
        return true;
    }

    private boolean replyInvitation(HttpServletRequest request, HttpServletResponse response, HttpSession session,
            String mailbox, String accessToken) throws Exception {
        if (!"inviteReply".equals(request.getParameter("action"))) return false;
        if (!"POST".equals(request.getMethod()) || !csrf(session).equals(request.getParameter("csrf"))) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
            return true;
        }
        String folder = request.getParameter("folder");
        String uidValue = request.getParameter("uid");
        if (uidValue == null || !uidValue.matches("[0-9]+")) throw new IllegalArgumentException("Mensaje inválido");
        String status = switch (String.valueOf(request.getParameter("status"))) {
            case "accepted" -> "ACCEPTED";
            case "tentative" -> "TENTATIVE";
            case "declined" -> "DECLINED";
            default -> throw new IllegalArgumentException("Respuesta de invitación inválida");
        };
        ImapMailbox.InvitationResponse result = imap.replyInvitation(
                mailbox, folder, Long.parseLong(uidValue), status, accessToken);
        JsonObject value = invitationJson(result.invitation(), mailbox, status);
        boolean synced = true;
        try {
            checked(mailDbCall("mail_fn_invitacion_responder", gson.toJson(value)));
            synced = syncEvent(value, "reply");
        } catch (Exception error) {
            synced = false;
            getServletContext().log("La invitación se respondió, pero no pudo sincronizarse", error);
        }
        response.sendRedirect("mail?folder=" + url(folder) + "&uid=" + uidValue + "&invite="
                + status.toLowerCase(Locale.ROOT) + (synced ? "" : "&sync=0"));
        return true;
    }

    private static JsonObject invitationJson(ICalendar.Invite invite, String mailbox, String status) {
        ZoneId zone = zone(invite.timezone());
        JsonObject value = new JsonObject();
        value.addProperty("eventId", UUID.nameUUIDFromBytes(("ical:" + invite.uid() + ":" + mailbox)
                .getBytes(StandardCharsets.UTF_8)).toString());
        value.addProperty("participantId", UUID.nameUUIDFromBytes(("ical:" + invite.uid() + ":" + mailbox)
                .getBytes(StandardCharsets.UTF_8)).toString());
        value.addProperty("uid", invite.uid());
        value.addProperty("sequence", invite.sequence());
        value.addProperty("organizer", invite.organizer());
        value.addProperty("attendee", mailbox);
        value.addProperty("summary", invite.summary());
        value.addProperty("description", invite.description());
        value.addProperty("place", invite.location());
        value.addProperty("start", LocalDateTime.ofInstant(invite.start(), zone).format(
                DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        value.addProperty("end", LocalDateTime.ofInstant(invite.end(), zone).format(
                DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        value.addProperty("timezone", zone.getId());
        value.addProperty("status", status);
        return value;
    }

    private static void invitationModel(Map<String, Object> model, ImapMailbox.Mail mail, String mailbox,
            String folder, String uid) {
        ICalendar.Invite invite = mail.invitation();
        if (invite == null) return;
        ZoneId zone = zone(invite.timezone());
        DateTimeFormatter date = invite.allDay() ? DateTimeFormatter.ofPattern("dd/MM/yyyy")
                : DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm");
        model.put("invitationAvailable", true);
        model.put("invitationCanReply", mail.invitationTrusted() && invite.canReply(mailbox));
        model.put("invitationCancelled", "CANCEL".equals(invite.method()));
        model.put("invitationCannotReply", !"CANCEL".equals(invite.method())
                && (!mail.invitationTrusted() || !invite.canReply(mailbox)));
        model.put("invitationTitle", invite.summary().isBlank() ? "(Invitación sin título)" : invite.summary());
        model.put("invitationOrganizer", invite.organizer());
        model.put("invitationLocation", invite.location().isBlank() ? "Sin ubicación" : invite.location());
        model.put("invitationStart", date.format(invite.start().atZone(zone)));
        model.put("invitationEnd", date.format(invite.end().atZone(zone)));
        model.put("invitationDescription", invite.description());
        model.put("invitationDescriptionAvailable", !invite.description().isBlank());
        model.put("invitationAttendees", String.join(", ", invite.attendees()));
        model.put("invitationAttendeesAvailable", !invite.attendees().isEmpty());
        model.put("invitationTimezone", zone.getId());
        model.put("invitationStatus", invite.status().isBlank() ? "Sin estado" : invite.status());
        model.put("invitationLink", invite.link());
        model.put("invitationLinkAvailable", !invite.link().isBlank());
        model.put("invitationMethod", invite.method());
        model.put("invitationSequence", invite.sequence());
        model.put("invitationEventUid", invite.uid());
        model.put("invitationFolder", folder);
        model.put("invitationUid", uid);
        String replied = String.valueOf(model.getOrDefault("invitationReply", ""));
        model.put("invitationReplyNotice", !replied.isBlank());
        model.put("invitationReplyLabel", switch (replied.toUpperCase(Locale.ROOT)) {
            case "ACCEPTED" -> "Aceptaste esta invitación.";
            case "TENTATIVE" -> "Marcaste tu asistencia como tentativa.";
            case "DECLINED" -> "Rechazaste esta invitación.";
            default -> "";
        });
    }

    record MessageBody(String plain, String html) { }

    static String requestBody(HttpServletRequest request) throws Exception {
        String body = request.getParameter("body");
        if (body != null || request.getContentType() == null
                || !request.getContentType().toLowerCase(Locale.ROOT).startsWith("multipart/form-data")) return body;
        Part part = request.getPart("body");
        if (part == null) return null;
        try (var input = part.getInputStream()) { return new String(input.readAllBytes(), StandardCharsets.UTF_8); }
    }

    static MessageBody messageBody(String body, String format) {
        return messageBody(body, format, new ArrayList<>());
    }

    static MessageBody messageBody(String body, String format, List<ImapMailbox.Upload> uploads) {
        String value = body == null ? "" : body;
        if (value.isBlank())
            throw new IllegalArgumentException("El contenido no es válido");
        if ("html".equals(format)) {
            String html = ImapMailbox.composeHtml(value, uploads);
            if (html.isBlank()) throw new IllegalArgumentException("El contenido HTML no es válido");
            String plain = html.replaceAll("(?i)<br\\s*/?>", "\n").replaceAll("(?i)</p\\s*>", "\n")
                    .replaceAll("<[^>]+>", "").replace("&nbsp;", " ").replace("&amp;", "&")
                    .replace("&lt;", "<").replace("&gt;", ">").strip();
            return new MessageBody(plain.isBlank() ? "Mensaje HTML" : plain, html);
        }
        if (format != null && !format.isBlank() && !"markdown".equals(format))
            throw new IllegalArgumentException("Formato de mensaje inválido");
        return new MessageBody(value,
                ImapMailbox.sanitizeHtml(MARKDOWN_HTML.render(MARKDOWN.parse(value))));
    }

    private static ZoneId zone(String value) {
        try { return ZoneId.of(value); }
        catch (RuntimeException error) { return ZoneId.systemDefault(); }
    }

    private boolean downloadAttachment(HttpServletRequest request, HttpServletResponse response, String mailbox,
            String accessToken) throws Exception {
        if (!"attachment".equals(request.getParameter("action"))) return false;
        long uid = Long.parseLong(request.getParameter("uid"));
        if (uid <= 0) throw new IllegalArgumentException("Adjunto inválido");
        ImapMailbox.Download download = reader.download(mailbox, request.getParameter("folder"), uid,
                request.getParameter("part"), accessToken);
        response.reset();
        response.setHeader("Cache-Control", "private, no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setContentType("application/octet-stream");
        response.setHeader("Content-Disposition", "attachment; filename*=UTF-8''" + url(download.name()));
        response.setContentLength(download.data().length);
        response.getOutputStream().write(download.data());
        return true;
    }

    private boolean printMessage(HttpServletRequest request, HttpServletResponse response, String mailbox,
            String accessToken) throws Exception {
        if (!"print".equals(request.getParameter("action"))) return false;
        String uid = request.getParameter("uid");
        if (uid == null || !uid.matches("[0-9]+")) throw new IllegalArgumentException("Mensaje inválido");
        ImapMailbox.Mail mail = reader.read(mailbox, request.getParameter("folder"), Long.parseLong(uid), accessToken, false);
        if (mail == null) throw new IllegalArgumentException("Mensaje inexistente");
        response.reset();
        response.setContentType("text/html;charset=UTF-8");
        response.setHeader("Cache-Control", "private, no-store");
        response.setHeader("Content-Security-Policy", "default-src 'none'; style-src 'self'; script-src 'self'; img-src data:; base-uri 'none'");
        response.getWriter().print(printDocument(request.getContextPath(), mail));
        return true;
    }

    static String printDocument(String contextPath, ImapMailbox.Mail mail) {
        StringBuilder attachments = new StringBuilder();
        for (ImapMailbox.Attachment attachment : mail.attachments())
            attachments.append("<li>").append(htmlText(attachment.name())).append(" — ")
                    .append(fileSize(attachment.size())).append("</li>");
        String body = mail.html() ? mail.body() : "<div class=\"mail-print-text\">" + htmlText(mail.body()) + "</div>";
        return "<!doctype html><html lang=\"es\"><head><meta charset=\"UTF-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>" + htmlText(mail.subject()) + "</title><link rel=\"stylesheet\" href=\"" + contextPath
                + "/css/gator-mail-print.css?v=1\"><script src=\"" + contextPath
                + "/js/gator-mail-print.js?v=1\" defer></script></head><body><main class=\"mail-print\">"
                + "<button id=\"mail-print-again\" type=\"button\">Imprimir</button><header><h1>" + htmlText(mail.subject())
                + "</h1><time>" + htmlText(DATE.format(mail.sent())) + "</time></header><dl><dt>De</dt><dd>"
                + htmlText(mail.from()) + "</dd><dt>Para</dt><dd>" + htmlText(mail.to()) + "</dd><dt>CC</dt><dd>"
                + htmlText(mail.cc()) + "</dd></dl>" + (attachments.isEmpty() ? "" : "<section class=\"mail-print-attachments\"><strong>Archivos adjuntos</strong><ul>" + attachments + "</ul></section>")
                + "<article class=\"mail-print-body\">" + body + "</article></main></body></html>";
    }

    private static List<ImapMailbox.Upload> uploads(HttpServletRequest request) throws Exception {
        List<ImapMailbox.Upload> result = new ArrayList<>();
        long total = 0;
        for (Part part : request.getParts()) {
            boolean inline = "images".equals(part.getName());
            if (!inline && !"attachments".equals(part.getName())) continue;
            if (part.getSubmittedFileName() == null || part.getSize() == 0) continue;
            if (result.size() >= 10 || part.getSize() > 25 * 1024 * 1024 || (total += part.getSize()) > 25 * 1024 * 1024)
                throw new IllegalArgumentException("Máximo 10 archivos y 25 MB en total");
            String name = Path.of(part.getSubmittedFileName().replace('\\', '/')).getFileName().toString()
                    .replaceAll("[\\p{Cntrl}]", "").strip();
            if (name.isEmpty() || name.length() > 180) throw new IllegalArgumentException("Nombre de archivo inválido");
            byte[] data = part.getInputStream().readNBytes(25 * 1024 * 1024 + 1);
            result.add(upload(name, part.getContentType(), data, inline));
        }
        return result;
    }

    private List<ImapMailbox.Upload> uploads(HttpServletRequest request, String mailbox, String accessToken)
            throws Exception {
        List<ImapMailbox.Upload> result = uploads(request);
        String folder = request.getParameter("sourceFolder");
        String uid = request.getParameter("sourceUid");
        if (folder == null || folder.isBlank() || uid == null || uid.isBlank()) return result;
        if (!uid.matches("[0-9]+")) throw new IllegalArgumentException("Mensaje original inválido");
        ImapMailbox.Mail source = reader.read(mailbox, folder, Long.parseLong(uid), accessToken, false);
        if (source == null) throw new IllegalArgumentException("Mensaje original inexistente");
        String[] requested = request.getParameterValues("sourceAttachment");
        if (requested == null) return result;
        Set<String> selected = new HashSet<>(List.of(requested));
        if (source.attachments().stream().filter(attachment -> selected.contains(attachment.part())).count()
                != selected.size()) throw new IllegalArgumentException("Adjunto original inválido");
        long total = result.stream().mapToLong(upload -> upload.data().length).sum();
        for (ImapMailbox.Attachment attachment : source.attachments()) {
            if (!selected.contains(attachment.part())) continue;
            ImapMailbox.Download download = reader.download(mailbox, folder, Long.parseLong(uid), attachment.part(), accessToken);
            if (result.size() >= 10 || (total += download.data().length) > 25 * 1024 * 1024)
                throw new IllegalArgumentException("Máximo 10 archivos y 25 MB en total");
            result.add(upload(download.name(), attachment.type(), download.data(), false));
        }
        return result;
    }

    static ImapMailbox.Upload upload(String name, String contentType, byte[] data, boolean requestedInline) {
        String type = contentType == null ? "" : contentType.split(";", 2)[0].toLowerCase(Locale.ROOT);
        boolean inline = requestedInline && ImapMailbox.safeImage(type, data);
        return new ImapMailbox.Upload(name, inline ? type : "application/octet-stream", data, inline);
    }

    private boolean htmlContent(HttpServletRequest request, HttpServletResponse response, String mailbox,
            String accessToken) throws Exception {
        if (!"htmlContent".equals(request.getParameter("action"))) return false;
        String uid = request.getParameter("uid");
        if (!"GET".equals(request.getMethod()) || uid == null || !uid.matches("[0-9]{1,18}"))
            throw new IllegalArgumentException("Mensaje inválido");
        ImapMailbox.Mail mail = reader.read(mailbox, request.getParameter("folder"), Long.parseLong(uid), accessToken, true);
        if (mail == null) throw new IllegalArgumentException("Mensaje inexistente");
        String original = !mail.html() ? "<pre>" + htmlText(mail.body()) + "</pre>"
                : mail.originalHtml().isBlank() ? mail.body() : mail.originalHtml();
        String content = renderMailHtml(request.getContextPath(), original);
        prepareHtmlContent(response);
        response.getWriter().print(content);
        return true;
    }

    static String renderMailHtml(String contextPath, String original) {
        Map<String, String> images = new HashMap<>();
        int[] embeddedBytes = {0};
        return MailHtml.render(original, source -> {
            if (images.containsKey(source)) return images.get(source);
            if (images.size() >= 40) return "";
            String safe = imageSource(contextPath, source);
            if (safe.startsWith("data:")) {
                embeddedBytes[0] += safe.length();
                if (embeddedBytes[0] > 20_000_000) safe = "";
            }
            images.put(source, safe);
            return safe;
        });
    }

    static void prepareHtmlContent(HttpServletResponse response) {
        response.reset();
        response.setContentType("text/html;charset=UTF-8");
        response.setHeader("Cache-Control", "private, no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; "
                + "img-src 'self' data:; script-src 'none'; form-action 'none'; base-uri 'none'; "
                + "frame-ancestors 'self'; sandbox allow-popups allow-popups-to-escape-sandbox");
    }

    static String imageSource(String contextPath, String source) {
        try {
            if (source.regionMatches(true, 0, "data:image/", 0, 11)) {
                int comma = source.indexOf(',');
                if (source.length() > 7_000_000 || comma < 0 || !source.substring(0, comma).endsWith(";base64")) return "";
                byte[] image = MailImages.png(Base64.getDecoder().decode(source.substring(comma + 1).replaceAll("\\s", "")));
                return "data:image/png;base64," + Base64.getEncoder().encodeToString(image);
            }
            if (source.startsWith("//")) source = "https:" + source;
            URI uri = URI.create(source);
            if (source.length() > 4096 || uri.getHost() == null || uri.getUserInfo() != null
                    || !("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))) return "";
            long expires = System.currentTimeMillis() / 1000 + 600;
            return contextPath + "/mail?action=mailImage&source=" + url(source) + "&expires=" + expires
                    + "&signature=" + imageSignature(source, expires);
        } catch (IllegalArgumentException | IOException invalid) { return ""; }
    }

    private static String imageSignature(String source, long expires) {
        try {
            var mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(IMAGE_KEY, "HmacSHA256"));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                    mac.doFinal((expires + "\n" + source).getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.GeneralSecurityException impossible) { throw new IllegalStateException(impossible); }
    }

    static boolean validImageLink(String source, String expiry, String signature) {
        if (source == null || source.length() > 4096 || expiry == null || signature == null) return false;
        try {
            long expires = Long.parseLong(expiry);
            long now = System.currentTimeMillis() / 1000;
            return expires >= now && expires <= now + 600 && java.security.MessageDigest.isEqual(
                    imageSignature(source, expires).getBytes(StandardCharsets.UTF_8), signature.getBytes(StandardCharsets.UTF_8));
        } catch (NumberFormatException invalid) { return false; }
    }

    private static boolean mailImage(HttpServletRequest request, HttpServletResponse response) throws IOException {
        if (!"mailImage".equals(request.getParameter("action"))) return false;
        // The isolated frame has no session cookies. A short-lived signature authorizes only this image URL.
        if (!"GET".equals(request.getMethod()) || !validImageLink(request.getParameter("source"),
                request.getParameter("expires"), request.getParameter("signature"))) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
            return true;
        }
        try {
            byte[] png = MailImages.fetch(request.getParameter("source"));
            response.reset();
            response.setContentType("image/png");
            response.setHeader("Cache-Control", "private, max-age=600");
            response.setHeader("X-Content-Type-Options", "nosniff");
            response.setHeader("Content-Security-Policy", "default-src 'none'; sandbox");
            response.setContentLength(png.length);
            response.getOutputStream().write(png);
        } catch (IOException | IllegalArgumentException unavailable) {
            response.sendError(HttpServletResponse.SC_NOT_FOUND);
        }
        return true;
    }

    private boolean manageFolders(HttpServletRequest request, HttpServletResponse response, HttpSession session,
            String mailbox, String accessToken) throws Exception {
        String action = request.getParameter("action");
        if (action == null || !action.startsWith("folder")) return false;
        if (!"POST".equals(request.getMethod()) || !csrf(session).equals(request.getParameter("csrf"))) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
            return true;
        }
        try {
            String folder = request.getParameter("folder");
            switch (action) {
                case "folderCreate" -> {
                    String created = imap.create(mailbox, request.getParameter("parent"),
                            request.getParameter("name"), accessToken);
                    syncFolders(mailbox, accessToken);
                    syncFolder(mailbox, created, accessToken);
                    response.sendRedirect(folderReturn(request, created));
                }
                case "folderRename" -> {
                    String renamed = imap.rename(mailbox, folder, request.getParameter("name"), accessToken);
                    syncFolders(mailbox, accessToken);
                    syncFolder(mailbox, renamed, accessToken);
                    response.sendRedirect(folderReturn(request, renamed));
                }
                case "folderMove" -> {
                    String moved = imap.move(mailbox, folder, request.getParameter("parent"), accessToken);
                    syncFolders(mailbox, accessToken);
                    syncFolder(mailbox, moved, accessToken);
                    response.sendRedirect("mail?folder=" + url(moved));
                }
                case "folderDelete" -> {
                    imap.delete(mailbox, folder, accessToken);
                    syncFolders(mailbox, accessToken);
                    response.sendRedirect(folderReturn(request, "INBOX"));
                }
                case "folderEmptyTrash" -> {
                    imap.emptyTrash(mailbox, folder, accessToken);
                    syncFolder(mailbox, folder, accessToken);
                    response.sendRedirect("mail?folder=" + url(folder));
                }
                default -> response.sendError(HttpServletResponse.SC_BAD_REQUEST);
            }
        } catch (IllegalArgumentException error) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST, error.getMessage());
        }
        return true;
    }

    private static String folderReturn(HttpServletRequest request, String folder) {
        return "settings".equals(request.getParameter("return"))
                ? "mail?action=settings&section=folders" : "mail?folder=" + url(folder);
    }

    static String csrf(HttpSession session) {
        String value = (String) session.getAttribute("mail.csrf");
        if (value == null) {
            value = UUID.randomUUID().toString();
            session.setAttribute("mail.csrf", value);
        }
        return value;
    }

    private JsonObject call(String procedure, JsonObject value) {
        GappSQLStatement statement = new GappSQLStatement();
        statement.setStoreProcedure(procedure);
        statement.addParam(gson.toJson(value));
        String config = getServletContext().getInitParameter("gappConfigFile");
        return JsonParser.parseString(new GappDBHelper(config).executeStore(statement)).getAsJsonObject();
    }

    private List<ImapMailbox.FolderInfo> cachedFolders(String mailbox) {
        JsonObject result = checked(mailDbCall("mail_fn_cache_carpetas", mailbox));
        List<ImapMailbox.FolderInfo> folders = new ArrayList<>();
        for (JsonElement element : result.getAsJsonArray("carpetas")) {
            JsonObject folder = element.getAsJsonObject();
            folders.add(new ImapMailbox.FolderInfo(folder.get("name").getAsString(),
                    folder.get("label").getAsString(), folder.get("parent").getAsString(),
                    folder.get("root").getAsString(), folder.get("depth").getAsInt(),
                    folder.get("unread").getAsInt(), folder.get("total").getAsInt(),
                    folder.get("uidValidity").getAsLong(), folder.get("uidNext").getAsLong()));
        }
        return folders;
    }

    private void syncFolders(String mailbox, String accessToken) throws Exception {
        syncFolders(mailbox, accessToken, true);
    }

    private void syncFolders(String mailbox, String accessToken, boolean interactive) throws Exception {
        JsonObject value = json("email", mailbox);
        var folders = new com.google.gson.JsonArray();
        int order = 0;
        for (ImapMailbox.FolderInfo folder : imap.folders(mailbox, accessToken, interactive)) {
            JsonObject item = new JsonObject();
            item.addProperty("name", folder.name());
            item.addProperty("label", folder.label());
            item.addProperty("parent", folder.parent());
            item.addProperty("root", folder.root());
            item.addProperty("depth", folder.depth());
            item.addProperty("unread", folder.unread());
            item.addProperty("total", folder.total());
            item.addProperty("sort_order", order++);
            folders.add(item);
        }
        value.add("folders", folders);
        checked(mailDbCall("mail_fn_cache_carpetas_guardar", gson.toJson(value)));
    }

    private void syncFolder(String mailbox, String folderName, String accessToken) throws Exception {
        JsonObject folders = checked(mailDbCall("mail_fn_cache_carpetas", mailbox));
        JsonObject cached = null;
        for (JsonElement element : folders.getAsJsonArray("carpetas")) {
            JsonObject folder = element.getAsJsonObject();
            if (folderName.equals(folder.get("name").getAsString())) {
                cached = folder;
                break;
            }
        }
        if (cached == null) return;
        ImapMailbox.CacheState state = cached.get("uidValidity").getAsLong() <= 0
                || !cached.get("recipientsCached").getAsBoolean() ? null
                : new ImapMailbox.CacheState(cached.get("uidValidity").getAsLong(),
                        cached.get("uidNext").getAsLong(), cached.get("modSeq").getAsLong(),
                        cached.get("cached").getAsInt(), cached.get("unread").getAsInt());
        ImapMailbox.MessageSync sync = imap.syncMessages(mailbox, folderName, state, accessToken);
        JsonObject value = json("email", mailbox);
        value.addProperty("folder", folderName);
        value.add("revision", cached.get("revision"));
        value.addProperty("uidValidity", sync.uidValidity());
        value.addProperty("uidNext", sync.uidNext());
        value.addProperty("modSeq", sync.modSeq());
        value.addProperty("total", sync.total());
        value.addProperty("unread", sync.unread());
        value.addProperty("reset", sync.reset());
        var messages = new com.google.gson.JsonArray();
        for (ImapMailbox.Summary message : sync.messages()) {
            JsonObject item = new JsonObject();
            item.addProperty("uid", message.uid());
            item.addProperty("sender", message.from());
            item.addProperty("recipient_to", message.to());
            item.addProperty("recipient_cc", message.cc());
            item.addProperty("recipient_bcc", message.bcc());
            item.addProperty("subject", message.subject());
            item.addProperty("sent_epoch", message.sent().getEpochSecond());
            item.addProperty("seen", message.seen());
            messages.add(item);
        }
        value.add("messages", messages);
        checked(mailDbCall("mail_fn_cache_mensajes_guardar", gson.toJson(value)));
    }

    // Scope the search to the active mailbox before counting and paginating.
    static final String FILTERED_HEADERS = """
            with params as (select ?::jsonb as p), matches as (
                select r.mensaje_resumen_id, r.mensaje_fecha, r.mensaje_uid
                from public.mail_mensajes_resumen r
                join public.mail_carpetas c using (carpeta_id)
                cross join params
                where c.carpeta_activa and lower(concat(c.usuario_id,'@',c.mail_domain)) = lower(p->>'email')
                  and c.carpeta_imap = p->>'folder' and c.carpeta_uidvalidity = r.mensaje_uidvalidity
                  and strpos(lower(r.mensaje_remitente), lower(p->>'matchFrom')) > 0
                  and strpos(lower(coalesce(r.mensaje_para,'')), lower(p->>'matchTo')) > 0
                  and strpos(lower(coalesce(r.mensaje_cc,'')), lower(p->>'matchCc')) > 0
                  and strpos(lower(coalesce(r.mensaje_cco,'')), lower(p->>'matchBcc')) > 0
                  and strpos(lower(r.mensaje_asunto), lower(p->>'matchSubject')) > 0
                  and (p->>'matchBody' = '' or exists (
                        select from public.mail_mensajes_contenido b where b.mensaje_resumen_id=r.mensaje_resumen_id
                            and strpos(b.texto, p->>'matchBody') > 0))
                  and (p->>'query' = '' or strpos(lower(concat_ws(chr(10),r.mensaje_remitente,
                        r.mensaje_para,r.mensaje_cc,r.mensaje_cco,r.mensaje_asunto)),lower(p->>'query')) > 0)
                  and (p->>'status' is null or r.mensaje_leido = (p->>'status' = 'read'))
                  and (p->>'since' is null or r.mensaje_fecha >= (p->>'since')::timestamptz)
                  and (p->>'until' is null or r.mensaje_fecha < (p->>'until')::timestamptz)
            ), totals as (
                select count(*) as total, least(?::int, greatest(1, (count(*) + ?::int - 1) / ?::int)) as page
                from matches
            )
            select t.total,t.page,r.mensaje_uid,r.mensaje_remitente,r.mensaje_para,r.mensaje_cc,r.mensaje_cco,
                   r.mensaje_asunto,r.mensaje_fecha,r.mensaje_leido
            from totals t left join lateral (
                select mensaje_resumen_id from matches order by mensaje_fecha desc, mensaje_uid desc
                limit ?::int offset (t.page-1)*?::int
            ) m on true left join public.mail_mensajes_resumen r using (mensaje_resumen_id)
            order by r.mensaje_fecha desc, r.mensaje_uid desc
            """;

    private ImapMailbox.MessagePage filteredHeaders(HttpServletRequest request, String mailbox, String folder,
            String query, int page, int size) throws Exception {
        JsonObject filters = json("email", mailbox);
        filters.addProperty("folder", folder);
        filters.addProperty("query", query);
        for (String field : List.of("matchFrom", "matchTo", "matchCc", "matchBcc", "matchSubject"))
            filters.addProperty(field, searchQuery(request.getParameter(field)));
        filters.addProperty("matchBody", MailCache.normalize(searchQuery(request.getParameter("matchBody"))));
        String status = request.getParameter("status");
        if ("read".equals(status) || "unread".equals(status)) filters.addProperty("status", status);
        for (String field : List.of("since", "until")) {
            String value = request.getParameter(field);
            if (value == null || value.isBlank()) continue;
            LocalDate day = LocalDate.parse(value);
            if ("until".equals(field)) day = day.plusDays(1);
            filters.addProperty(field, day.atStartOfDay(ZoneId.systemDefault()).toInstant().toString());
        }
        GappSQLStatement statement = new GappSQLStatement();
        statement.setQuery(FILTERED_HEADERS);
        statement.addParam(gson.toJson(filters));
        statement.addParam(String.valueOf(page));
        for (int i = 0; i < 4; i++) statement.addParam(String.valueOf(size));
        ADO database = new ADO(getServletContext().getInitParameter("gappContactsDbFile"), true);
        try (java.sql.ResultSet rows = database.executePreparedStmtRset(statement);
                java.sql.Statement prepared = rows == null ? null : rows.getStatement()) {
            if (rows == null || !rows.next()) throw new IllegalStateException("No fue posible consultar el correo");
            int total = rows.getInt("total"), current = rows.getInt("page");
            List<ImapMailbox.Summary> messages = new ArrayList<>();
            if (total > 0) do {
                messages.add(new ImapMailbox.Summary(rows.getLong("mensaje_uid"), rows.getString("mensaje_remitente"),
                        java.util.Objects.toString(rows.getString("mensaje_para"), ""),
                        java.util.Objects.toString(rows.getString("mensaje_cc"), ""),
                        java.util.Objects.toString(rows.getString("mensaje_cco"), ""), rows.getString("mensaje_asunto"),
                        rows.getTimestamp("mensaje_fecha").toInstant(), rows.getBoolean("mensaje_leido")));
            } while (rows.next());
            return new ImapMailbox.MessagePage(messages, total, current, size, true);
        } finally { database.close(); }
    }

    private ImapMailbox.MessagePage cachedMessages(String mailbox, String folder, String query, int page, int size) {
        JsonObject value = json("email", mailbox);
        value.addProperty("folder", folder);
        value.addProperty("query", query);
        value.addProperty("page", page);
        value.addProperty("size", size);
        JsonObject result = checked(mailDbCall("mail_fn_cache_mensajes", gson.toJson(value)));
        List<ImapMailbox.Summary> messages = new ArrayList<>();
        for (JsonElement element : result.getAsJsonArray("mensajes")) {
            JsonObject message = element.getAsJsonObject();
            messages.add(new ImapMailbox.Summary(message.get("uid").getAsLong(),
                    message.get("from").getAsString(), message.get("to").getAsString(),
                    message.get("cc").getAsString(), message.get("bcc").getAsString(),
                    message.get("subject").getAsString(),
                    java.time.Instant.ofEpochSecond(message.get("sentEpoch").getAsLong()),
                    message.get("seen").getAsBoolean()));
        }
        return new ImapMailbox.MessagePage(messages, result.get("total").getAsInt(),
                result.get("page").getAsInt(), result.get("size").getAsInt(),
                result.get("recipientsCached").getAsBoolean());
    }

    // Apply only the successful IMAP operation. A folder sync here would also import unrelated mail.
    private void updateCachedSelection(String mailbox, String folder, long[] ids, Boolean seen, String destination) throws Exception {
        GappSQLStatement statement = new GappSQLStatement();
        statement.setQuery(SELECTION_SQL);
        statement.addParam(mailbox);
        statement.addParam(folder);
        statement.addParam(seen == null ? "" : seen.toString());
        statement.addParam(gson.toJson(ids));
        statement.addParam(destination == null ? "" : destination);
        ADO database = new ADO(getServletContext().getInitParameter("gappContactsDbFile"), true);
        try (java.sql.ResultSet rows = database.executePreparedStmtRset(statement);
                java.sql.Statement prepared = rows == null ? null : rows.getStatement()) {
            if (rows == null) throw new IllegalStateException("No fue posible actualizar la caché de correo");
        } finally { database.close(); }
    }

    static final String SELECTION_SQL = """
                with scope as (
                    select carpeta_id from public.mail_carpetas
                    where carpeta_activa and lower(concat(usuario_id,'@',mail_domain)) = lower(?)
                      and carpeta_imap = ?
                ), selection as (
                    select carpeta_id, nullif(?,'')::boolean as seen, array(select jsonb_array_elements_text(?::jsonb)::bigint) as ids
                    from scope
                ), removed as (
                    delete from public.mail_mensajes_resumen r using selection s
                    where r.carpeta_id = s.carpeta_id and s.seen is null and r.mensaje_uid = any(s.ids)
                    returning r.carpeta_id, -1 as delta, case when r.mensaje_leido then 0 else -1 end as unread
                ), marked as (
                    update public.mail_mensajes_resumen r set mensaje_leido = s.seen, mensaje_actualizado = now()
                    from selection s where r.carpeta_id = s.carpeta_id and r.mensaje_leido <> s.seen
                      and r.mensaje_uid = any(s.ids)
                    returning r.carpeta_id, 0 as delta, case when r.mensaje_leido then -1 else 1 end as unread
                ), counts as (
                    select carpeta_id,sum(delta) as delta,sum(unread) as unread
                    from (select * from removed union all select * from marked) changes group by carpeta_id
                    union all
                    select dest.carpeta_id, -sum(d.delta), -sum(d.unread)
                    from removed d join public.mail_carpetas src on src.carpeta_id=d.carpeta_id
                    join public.mail_carpetas dest on dest.usuario_id=src.usuario_id and dest.mail_domain=src.mail_domain
                        and dest.carpeta_activa and dest.carpeta_imap=? and dest.carpeta_id<>src.carpeta_id
                    group by dest.carpeta_id
                )
                update public.mail_carpetas c set carpeta_total = greatest(0, c.carpeta_total + counts.delta),
                    carpeta_no_leidos = greatest(0, c.carpeta_no_leidos + counts.unread), carpeta_actualizada = now()
                from counts where c.carpeta_id = counts.carpeta_id returning c.carpeta_id
                """;

    private void markRead(String mailbox, String folder, long uid) {
        JsonObject value = json("email", mailbox);
        value.addProperty("folder", folder);
        value.addProperty("uid", uid);
        checked(mailDbCall("mail_fn_cache_marcar_leido", gson.toJson(value)));
    }

    private void contactsModel(Map<String, Object> model, String mailbox) {
        ADO database = null;
        try {
            String config = getServletContext().getInitParameter("gappContactsDbFile");
            if (config == null || config.isBlank()) return;
            GappSQLStatement statement = new GappSQLStatement();
            statement.setStoreProcedure("mail_fn_get_contactos");
            statement.addParam(mailbox);
            database = new ADO(config, true);
            JsonObject result = JsonParser.parseString(database.execStore(statement)).getAsJsonObject();
            if (!"0".equals(result.get("codigo").getAsString())) return;
            List<Map<String, Object>> contacts = new ArrayList<>();
            for (JsonElement element : result.getAsJsonArray("contactos")) {
                JsonObject contact = element.getAsJsonObject();
                contacts.add(Map.of("name", contact.get("nombre").getAsString(),
                        "email", contact.get("email").getAsString()));
            }
            model.put("contacts", contacts);
            model.put("contactsAvailable", !contacts.isEmpty());
            model.put("contactsEmpty", contacts.isEmpty());
        } catch (Exception error) {
            getServletContext().log("No fue posible cargar el directorio de contactos", error);
        } finally {
            if (database != null) database.close();
        }
    }

    static boolean centralIdentityAdministration(String configured, String environment) {
        return "true".equals(configured == null ? environment : configured);
    }

    static boolean centralMailAccess(boolean requiresGrant, JsonObject authenticatedUser) {
        if (!requiresGrant) return true;
        try {
            var roles = authenticatedUser.getAsJsonObject("resource_access")
                    .getAsJsonObject("gator-mail").getAsJsonArray("roles");
            for (var role : roles) {
                if (role.isJsonPrimitive() && role.getAsJsonPrimitive().isString()
                        && "access".equals(role.getAsString())) return true;
            }
        } catch (RuntimeException invalidClaim) { return false; }
        return false;
    }

    static boolean needsMailLoginPolicy(boolean feature,boolean helper,boolean projectionSchema) {
        if(helper) return true;
        if(feature || projectionSchema) throw new IllegalStateException("Mail login policy unavailable");
        return false;
    }

    private boolean centralIdentityAdministration() {
        return centralIdentityAdministration(getServletContext().getInitParameter("gator.identityAdmin.enabled"),
                System.getenv("GATOR_IDENTITY_ADMIN_ENABLED"));
    }

    private void legacyUserAdministration(HttpServletRequest request, HttpSession session, String mailbox) throws Exception {
        String action = request.getParameter("action");
        JsonObject value = new JsonObject(); value.addProperty("actor", mailbox);
        value.addProperty("user", request.getParameter("user"));
        if ("userCreate".equals(action)) {
            String password = temporaryPassword();
            value.addProperty("name", request.getParameter("name"));
            value.addProperty("email", request.getParameter("email"));
            value.addProperty("password", password);
            value.addProperty("sessionTimeoutMinutes", request.getParameter("sessionTimeoutMinutes"));
            LinuxMailbox linux = provisionLinuxUser(request.getParameter("user"), request.getParameter("email"));
            value.addProperty("mailDomain", linux.domain());
            value.addProperty("mailOsUid", linux.uid());
            value.addProperty("mailOsGid", linux.gid());
            value.addProperty("mailHome", linux.home());
            checked(mailDbCall("mail_fn_admin_usuario_crear", gson.toJson(value)));
            session.setAttribute("mail.password.reset", password);
            session.setAttribute("mail.user.admin.notice", "Usuario y cuenta Linux creados correctamente");
        } else if ("userDelete".equals(action)) {
            value.addProperty("destination", request.getParameter("destination"));
            JsonObject pending = checked(mailDbCall("mail_fn_admin_usuario_eliminar", gson.toJson(value)));
            retireLinuxUser(request.getParameter("user"), request.getParameter("destination"),
                    pending.get("token").getAsString());
            value.addProperty("token", pending.get("token").getAsString());
            value.addProperty("confirmed", true);
            checked(mailDbCall("mail_fn_admin_usuario_eliminar", gson.toJson(value)));
            session.setAttribute("mail.user.admin.notice",
                    "Usuario eliminado; su correo quedó en Revisión/" + request.getParameter("user"));
        } else if ("userReset".equals(action)) {
            String password = temporaryPassword();
            value.addProperty("password", password);
            checked(mailDbCall("mail_fn_admin_usuario_reset", gson.toJson(value)));
            session.setAttribute("mail.password.reset", password);
        } else {
            value.addProperty("name", request.getParameter("name"));
            boolean enabled = Boolean.parseBoolean(request.getParameter("enabled"));
            value.addProperty("enabled", "userToggle".equals(action) ? !enabled : enabled);
            value.addProperty("sessionTimeoutMinutes", request.getParameter("sessionTimeoutMinutes"));
            String number = null;
            if (!"userToggle".equals(action) && smsConfigured()) {
                String requestedPhone = request.getParameter("phone");
                if (requestedPhone != null && !requestedPhone.isBlank()) {
                    number = phone(requestedPhone);
                    value.addProperty("phone", number);
                }
            }
            if ("userSafeList".equals(action) && (number == null || !smsConfigured()))
                throw new IllegalArgumentException("Configura un teléfono y el endpoint SMS");
            checked(mailDbCall("mail_fn_admin_usuario_guardar", gson.toJson(value)));
            if (number != null) {
                JsonObject sync = json("action", "sync");
                sync.addProperty("usuario", request.getParameter("user"));
                sync.addProperty("email", request.getParameter("email"));
                sync.addProperty("name", request.getParameter("name"));
                sync.addProperty("telefono", number);
                checked(sms(OAuthServlet.identityRequest(request,sync)));
            }
            if ("userSafeList".equals(action)) {
                JsonObject safeList = json("action", "safeList");
                safeList.addProperty("usuario", request.getParameter("user"));
                safeList.addProperty("telefono", number);
                checked(sms(OAuthServlet.identityRequest(request,safeList)));
                checked(mailDbCall("mail_fn_admin_usuario_safe_list", gson.toJson(value)));
                session.setAttribute("mail.user.admin.notice",
                        "El teléfono quedó registrado en Global Safe List");
            }
        }
    }

    private boolean configuration(HttpServletRequest request, HttpServletResponse response, HttpSession session,
            Map<String, Object> model, String mailbox, String accessToken) throws Exception {
        boolean admin = mailDbCall("mail_fn_admin_access", mailbox).get("admin").getAsBoolean();
        model.put("configurationAvailable", true);
        model.put("configurationAdminAvailable", admin);
        Object spamNotice = session.getAttribute("mail.spam.global.notice");
        model.put("spamGlobalNotice", spamNotice != null);
        model.put("spamGlobalMessage", spamNotice == null ? "" : spamNotice);
        session.removeAttribute("mail.spam.global.notice");
        String action = request.getParameter("action");
        boolean requested = "settings".equals(action) || "optionsSave".equals(action)
                || "userCreate".equals(action) || "userSave".equals(action) || "userToggle".equals(action)
                || "userReset".equals(action) || "userSafeList".equals(action) || "userDelete".equals(action)
                || "userGrant".equals(action) || "userStatus".equals(action)
                || "contactSave".equals(action) || "contactDelete".equals(action)
                || "spamGlobalSave".equals(action) || "spamGlobalDelete".equals(action)
                || "filterSave".equals(action) || "filterDelete".equals(action)
                || "filterApply".equals(action);
        if (!requested) return false;
        boolean personalAction = action.startsWith("filter") || action.startsWith("contact")
                || "optionsSave".equals(action)
                || "settings".equals(action)
                && ("filters".equals(request.getParameter("section"))
                    || "folders".equals(request.getParameter("section"))
                    || "contacts".equals(request.getParameter("section"))
                    || "options".equals(request.getParameter("section")));
        if (!admin && !personalAction) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
            return true;
        }
        if (!"settings".equals(action)) {
            if (!"POST".equals(request.getMethod()) || !csrf(session).equals(request.getParameter("csrf"))) {
                response.sendError(HttpServletResponse.SC_FORBIDDEN);
                return true;
            }
            JsonObject value = new JsonObject();
            value.addProperty("actor", mailbox);
            if ("optionsSave".equals(action)) {
                value.addProperty("user", String.valueOf(session.getAttribute("mail.local.user")));
                value.addProperty("smsEnabled", request.getParameter("smsEnabled") != null);
                checked(mailDbCall("mail_fn_usuario_opciones_guardar", gson.toJson(value)));
                response.sendRedirect("mail?action=settings&section=options");
            } else if (action.startsWith("spamGlobal")) {
                String returnHref = filterReturn(request, "spam");
                if ("spamGlobalDelete".equals(action)) {
                    value.addProperty("id", request.getParameter("id"));
                    checked(mailDbCall("mail_fn_admin_spam_eliminar", gson.toJson(value)));
                    session.setAttribute("mail.spam.global.notice", "El remitente quedó desbloqueado globalmente.");
                } else {
                    String[] emails = request.getParameterValues("email");
                    if (emails == null || emails.length == 0)
                        throw new IllegalArgumentException("Selecciona al menos un remitente");
                    value.addProperty("scope", request.getParameter("scope"));
                    Set<String> blocked = new HashSet<>();
                    for (String email : emails) {
                        value.addProperty("email", email);
                        JsonObject result = checked(mailDbCall("mail_fn_admin_spam_guardar", gson.toJson(value)));
                        blocked.add(result.get("value").getAsString());
                    }
                    session.setAttribute("mail.spam.global.notice", blocked.size()
                            + " remitente(s) marcado(s) como spam global. Se programó la revisión histórica.");
                }
                response.sendRedirect(returnHref);
            } else if (action.startsWith("filter")) {
                String returnHref = filterReturn(request, "rules");
                if ("filterApply".equals(action)) {
                    checked(mailDbCall("mail_fn_filtros_aplicar", mailbox));
                    session.setAttribute("mail.filter.notice",
                            "Los filtros se aplicarán a los mensajes que ya están en Entrada.");
                    response.sendRedirect(returnHref);
                    return true;
                }
                value.addProperty("mailbox", mailbox);
                value.addProperty("id", request.getParameter("id"));
                if ("filterDelete".equals(action)) {
                    checked(mailDbCall("mail_fn_filtro_eliminar", gson.toJson(value)));
                } else {
                    String destination = request.getParameter("destination");
                    boolean exists = cachedFolders(mailbox).stream()
                            .anyMatch(folder -> folder.name().equals(destination) && !"INBOX".equalsIgnoreCase(destination));
                    if (!exists) throw new IllegalArgumentException("La carpeta destino no existe");
                    value.addProperty("name", request.getParameter("name"));
                    value.addProperty("priority", request.getParameter("priority"));
                    value.addProperty("enabled", request.getParameter("enabled") != null);
                    String field = request.getParameter("field");
                    String header = request.getParameter("header");
                    if ("HEADER".equals(field)
                            && FILTER_HEADERS.stream().noneMatch(option -> option.getKey().equals(header)))
                        throw new IllegalArgumentException("Selecciona un encabezado válido");
                    value.addProperty("field", field);
                    value.addProperty("operator", request.getParameter("operator"));
                    value.addProperty("header", "HEADER".equals(field) ? header : "");
                    value.addProperty("value", request.getParameter("value"));
                    value.addProperty("destination", destination);
                    checked(mailDbCall("mail_fn_filtro_guardar", gson.toJson(value)));
                    if (request.getParameter("applyExisting") != null) {
                        checked(mailDbCall("mail_fn_filtros_aplicar", mailbox));
                        session.setAttribute("mail.filter.notice",
                                "Filtro guardado y programado para revisar los mensajes existentes.");
                    }
                }
                response.sendRedirect(returnHref);
            } else if (action.startsWith("user")) {
                if (!centralIdentityAdministration()) {
                    if ("userGrant".equals(action) || "userStatus".equals(action)) {
                        response.sendError(HttpServletResponse.SC_NOT_FOUND); return true;
                    }
                    legacyUserAdministration(request, session, mailbox);
                    response.sendRedirect("mail?action=settings&section=users"); return true;
                }
                JsonObject parameters = new JsonObject();
                for (String field : new String[] {"user", "name", "email", "sessionTimeoutMinutes", "destination"}) {
                    String parameter = request.getParameter(field);
                    if (parameter != null) parameters.addProperty(field, parameter);
                }
                String number = null;
                if (smsConfigured() && request.getParameter("phone") != null && !request.getParameter("phone").isBlank()) {
                    number = phone(request.getParameter("phone")); parameters.addProperty("phone", number);
                }
                if ("userSafeList".equals(action) && number == null)
                    throw new IllegalArgumentException("Configura un teléfono y el endpoint SMS");
                MailIdentityAdmin administration = new MailIdentityAdmin(OAuthServlet.issuer(),
                        payload -> new gator.lib.sec.GatorIdentityAdminClient(URI.create(OAuthServlet.issuer()))
                                .send(OAuthServlet.accessToken(request), payload),
                        this::mailIdentityDbCall, MailServlet::provisionLinuxUser, MailServlet::retireLinuxUser);
                MailIdentityAdmin.Pending previous = session.getAttribute("mail.identity.admin.pending") instanceof MailIdentityAdmin.Pending operation
                        ? operation : null;
                if ("userStatus".equals(action) && previous != null) {
                    parameters = previous.parameters(); number = parameters.has("phone") ? parameters.get("phone").getAsString() : null;
                }
                JsonObject result;
                try {
                    result = administration.execute(action, parameters, String.valueOf(session.getAttribute("mail.local.user")),
                            String.valueOf(session.getAttribute("oidc.subject")), previous);
                } finally {
                    if (administration.pending() == null) session.removeAttribute("mail.identity.admin.pending");
                    else session.setAttribute("mail.identity.admin.pending", administration.pending());
                }
                boolean completed = "complete".equals(result.get("status").getAsString());
                if (result.has("temporaryPassword")) session.setAttribute("mail.password.reset", result.get("temporaryPassword").getAsString());
                String completedAction = "userStatus".equals(action) && previous != null ? previous.action() : action;
                if (completed && number != null && ("userSave".equals(completedAction) || "userSafeList".equals(completedAction))) {
                    JsonObject sync = json("action", "sync"); sync.addProperty("usuario", parameters.get("user").getAsString());
                    sync.addProperty("email", parameters.get("email").getAsString()); sync.addProperty("name", parameters.get("name").getAsString());
                    sync.addProperty("telefono", number); checked(sms(OAuthServlet.identityRequest(request, sync)));
                    if ("userSafeList".equals(completedAction)) {
                        JsonObject safeList = json("action", "safeList"); safeList.addProperty("usuario", parameters.get("user").getAsString());
                        safeList.addProperty("telefono", number); checked(sms(OAuthServlet.identityRequest(request, safeList)));
                        value.addProperty("user", parameters.get("user").getAsString()); value.addProperty("phone", number);
                        checked(mailDbCall("mail_fn_admin_usuario_safe_list", gson.toJson(value)));
                    }
                }
                session.setAttribute("mail.user.admin.notice", "failed".equals(result.get("status").getAsString())
                        ? "La actualización falló. Conservamos la solicitud para volver a comprobarla."
                        : completed ? ("userCreate".equals(completedAction) ? "Usuario creado sin acceso. Concede acceso y restablece su contraseña antes de activarlo."
                            : "userDelete".equals(completedAction) ? "Acceso bloqueado y buzón retirado; la identidad y su historial se conservan." : "Usuario actualizado")
                        : "Actualización pendiente. Comprueba su estado antes de repetirla.");
                response.sendRedirect("mail?action=settings&section=users");
            } else {
                value.addProperty("id", request.getParameter("id"));
                if ("contactDelete".equals(action)) {
                    checked(mailDbCall("mail_fn_admin_contacto_eliminar", gson.toJson(value)));
                } else {
                    value.addProperty("name", request.getParameter("name"));
                    value.addProperty("email", request.getParameter("email"));
                    if (admin) {
                        value.addProperty("owner", request.getParameter("owner"));
                        value.addProperty("group", request.getParameter("group"));
                    }
                    checked(mailDbCall("mail_fn_admin_contacto_guardar", gson.toJson(value)));
                }
                response.sendRedirect("mail?action=settings&section=contacts");
            }
            return true;
        }
        configurationModel(model, request, session, mailbox, accessToken);
        return true;
    }

    private void configurationModel(Map<String, Object> model, HttpServletRequest request, HttpSession session,
                                    String mailbox, String accessToken) throws Exception {
        String requested = request.getParameter("section");
        String section = "filters".equals(requested) ? "filters"
                : "folders".equals(requested) ? "folders"
                : "options".equals(requested) ? "options"
                : "contacts".equals(requested) ? "contacts" : "users";
        model.put("mailContent", true);
        model.put("layoutClass", "mail-workspace");
        model.put("contentClass", "mail-content");
        model.put("folderGroups", List.of());
        model.put("mailOpen", false);
        List<ImapMailbox.FolderInfo> mailFolders = cachedFolders(mailbox);
        model.put("folderMenus", folderMenus(mailFolders, "", rememberedPageSize(request, session)));
        model.put("mailFoldersMenu", true);
        model.put("mailNavigationOnly", false);
        model.put("csrf", csrf(session));
        model.put("configurationOpen", true);
        model.put("configurationUsersView", "users".equals(section));
        model.put("configurationContactsView", "contacts".equals(section));
        model.put("configurationFiltersView", "filters".equals(section));
        model.put("configurationFoldersView", "folders".equals(section));
        model.put("configurationOptionsView", "options".equals(section));
        model.put("configurationUsersClass", "users".equals(section) ? "active" : "");
        model.put("configurationContactsClass", "contacts".equals(section) ? "active" : "");
        model.put("configurationFiltersClass", "filters".equals(section) ? "active" : "");
        model.put("configurationFoldersClass", "folders".equals(section) ? "active" : "");
        model.put("configurationOptionsClass", "options".equals(section) ? "active" : "");
        model.put("smsAdminAvailable", smsConfigured());
        model.put("identityOperationPending", centralIdentityAdministration() && session.getAttribute("mail.identity.admin.pending") != null);
        model.put("configurationUserCreateDescription", centralIdentityAdministration()
                ? "Crea la cuenta sin acceso y su buzón. La concesión y el restablecimiento se solicitan por separado."
                : "Crea el acceso y su cuenta Linux en el directorio del dominio.");
        Object password = session.getAttribute("mail.password.reset");
        model.put("passwordReset", password != null);
        model.put("temporaryPassword", password == null ? "" : password);
        session.removeAttribute("mail.password.reset");
        Object userNotice = session.getAttribute("mail.user.admin.notice");
        model.put("userAdminNotice", userNotice != null);
        model.put("userAdminMessage", userNotice == null ? "" : userNotice);
        session.removeAttribute("mail.user.admin.notice");
        if ("options".equals(section)) {
            signatureModel(model, mailbox);
            model.put("signatureSaved", "1".equals(request.getParameter("signatureSaved")));
            JsonObject result = checked(mailDbCall("mail_fn_usuario_opciones",
                    String.valueOf(session.getAttribute("mail.local.user"))));
            model.put("smsAuthenticationEnabled", result.get("smsEnabled").getAsBoolean());
        } else if ("folders".equals(section)) {
            List<Map<String, Object>> folders = mailFolders.stream()
                    .filter(folder -> !systemFolder(folder))
                    .map(folder -> Map.<String, Object>of("name", folder.name(), "label", folder.label(),
                            "messages", folder.total()))
                    .toList();
            pagePool(model, request, "folders", "configurationFolders", folders);
            model.put("configurationFoldersEmpty", folders.isEmpty());
        } else if ("filters".equals(section)) {
            filtersModel(model, request, session, mailbox, mailFolders);
        } else if ("users".equals(section)) {
            JsonObject directoryRequest = json("actor", String.valueOf(session.getAttribute("mail.local.user")));
            boolean centralMode = centralIdentityAdministration();
            JsonObject result = centralMode ? mailIdentityDbCall("mail_fn_admin_identity_directory", directoryRequest)
                    : checked(mailDbCall("mail_fn_admin_usuarios", String.valueOf(model.get("mailbox"))));
            Map<String, JsonObject> identities = new HashMap<>();
            gator.lib.sec.GatorIdentityAdminClient central = new gator.lib.sec.GatorIdentityAdminClient(URI.create(OAuthServlet.issuer()));
            for (int first = 0; centralMode && first < 10_000; first += 100) {
                JsonObject page = json("action", "list"); page.addProperty("first", first); page.addProperty("max", 100);
                JsonObject listing = central.send(OAuthServlet.accessToken(request), page);
                var entries = listing.getAsJsonArray("users");
                if (entries == null) throw new IllegalStateException("El directorio central no está disponible");
                for (JsonElement entry : entries) {
                    JsonObject identity = entry.getAsJsonObject();
                    if (OAuthServlet.issuer().equals(identity.get("issuer").getAsString())) {
                        String subject = identity.get("targetSubject").getAsString();
                        if (identities.putIfAbsent(subject, identity) != null) throw new IllegalStateException("El directorio central es ambiguo");
                    }
                }
                if (entries.size() < 100) break;
                if (first == 9_900) throw new IllegalStateException("El directorio central supera el límite de consulta");
            }
            List<Map<String, Object>> users = new ArrayList<>();
            List<JsonObject> directory = new ArrayList<>();
            result.getAsJsonArray("usuarios").forEach(element -> directory.add(element.getAsJsonObject()));
            for (JsonObject user : directory) {
                String subject = centralMode ? user.get("targetSubject").getAsString() : "";
                JsonObject identity = identities.get(subject);
                boolean centralLinked = identity != null && OAuthServlet.issuer().equals(user.get("issuer").getAsString());
                boolean linked = !centralMode || centralLinked;
                boolean enabled = centralLinked ? identity.get("enabled").getAsBoolean() : user.get("enabled").getAsBoolean();
                boolean safeListed = user.get("safeListed").getAsBoolean();
                String id = user.get("id").getAsString();
                List<Map<String, String>> destinations = directory.stream()
                        .filter(candidate -> candidate.get("enabled").getAsBoolean()
                                && !candidate.get("email").getAsString().isBlank()
                                && !id.equals(candidate.get("id").getAsString()))
                        .map(candidate -> Map.of("value", candidate.get("id").getAsString(),
                                "label", candidate.get("name").getAsString() + " — "
                                        + candidate.get("email").getAsString()))
                        .toList();
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", id);
                item.put("name", centralLinked ? identity.get("name").getAsString() : user.get("name").getAsString());
                item.put("email", centralLinked ? identity.get("email").getAsString() : user.get("email").getAsString());
                item.put("identityLinked", linked);
                item.put("centralIdentity", centralMode && linked);
                item.put("enabled", enabled);
                item.put("phone", user.get("phone").getAsString());
                item.put("safeListed", safeListed);
                item.put("sessionTimeoutMinutes", user.get("sessionTimeoutMinutes").getAsInt());
                item.put("status", linked ? enabled ? "Activo" : "Inactivo" : "Sin vínculo central");
                item.put("toggleLabel", enabled ? "Desactivar" : "Activar");
                item.put("deleteTargets", destinations);
                item.put("deleteAvailable", linked && (!centralMode || !user.get("mailboxRetired").getAsBoolean()) && !destinations.isEmpty());
                users.add(item);
            }
            pagePool(model, request, "users", "configurationUsers", users);
            model.put("configurationUserCount", users.size());
            model.put("configurationActiveUserCount", users.stream()
                    .filter(user -> Boolean.TRUE.equals(user.get("enabled"))).count());
        } else {
            JsonObject result = checked(mailDbCall("mail_fn_admin_contactos", String.valueOf(model.get("mailbox"))));
            List<Map<String, Object>> contacts = new ArrayList<>();
            for (JsonElement element : result.getAsJsonArray("contactos")) {
                JsonObject contact = element.getAsJsonObject();
                Map<String, Object> row = new LinkedHashMap<>();
                for (String key : List.of("id", "name", "email")) row.put(key, contact.get(key).getAsString());
                if (Boolean.TRUE.equals(model.get("configurationAdminAvailable"))) {
                    row.put("owner", contact.get("owner").getAsString());
                    row.put("group", contact.get("group").getAsString());
                }
                contacts.add(row);
            }
            pagePool(model, request, "contacts", "configurationContacts", contacts);
        }
    }

    private boolean smsAuthenticationEnabled(String user) {
        return checked(mailDbCall("mail_fn_usuario_opciones", user)).get("smsEnabled").getAsBoolean();
    }

    private static LinuxMailbox provisionLinuxUser(String user, String email) throws Exception {
        String home = linuxHome(user, email);
        Process process = new ProcessBuilder("/usr/bin/sudo", "-n", USER_PROVISIONER, user, email)
                .redirectErrorStream(true).start();
        if (!process.waitFor(20, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("El alta de la cuenta Linux excedió el tiempo permitido");
        }
        String output = new String(process.getInputStream().readNBytes(4096), StandardCharsets.UTF_8).strip();
        if (process.exitValue() != 0)
            throw new IllegalStateException(output.isBlank() ? "No fue posible crear la cuenta Linux" : output);
        return linuxMailbox(user, email, linuxId(user, "-u"), linuxId(user, "-g"), home);
    }

    private static String linuxId(String user, String option) throws Exception {
        Process process = new ProcessBuilder("/usr/bin/id", option, user).redirectErrorStream(true).start();
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IllegalStateException("No fue posible consultar la identidad Linux");
        }
        String value = new String(process.getInputStream().readNBytes(128), StandardCharsets.UTF_8).strip();
        if (process.exitValue() != 0 || !value.matches("[0-9]+"))
            throw new IllegalStateException("La identidad Linux creada no es válida");
        return value;
    }

    private static void retireLinuxUser(String user, String destination, String token) throws Exception {
        Process process = new ProcessBuilder("/usr/bin/sudo", "-n", USER_DELETER, user, destination, token)
                .redirectErrorStream(true).start();
        if (!process.waitFor(30, TimeUnit.MINUTES)) {
            process.destroyForcibly();
            throw new IllegalStateException("El traslado del buzón excedió el tiempo permitido");
        }
        String output = new String(process.getInputStream().readNBytes(4096), StandardCharsets.UTF_8).strip();
        if (process.exitValue() != 0)
            throw new IllegalStateException(output.isBlank() ? "No fue posible trasladar el buzón" : output);
    }

    static String linuxHome(String user, String email) {
        String account = user == null ? "" : user.strip().toLowerCase(Locale.ROOT);
        String address = email == null ? "" : email.strip().toLowerCase(Locale.ROOT);
        if (!account.matches("[a-z_][a-z0-9_.-]{0,31}")
                || !address.matches("[a-z0-9.!#$%&'*+/=?^_`{|}~-]+@[a-z0-9.-]+\\.[a-z]{2,63}"))
            throw new IllegalArgumentException("Usuario o correo inválido");
        String domain = address.substring(address.indexOf('@') + 1).replaceAll("[^a-z0-9]", "");
        return "/home/" + domain + "/" + account;
    }

    static LinuxMailbox linuxMailbox(String user, String email, String uid, String gid, String home) {
        String address = email == null ? "" : email.strip().toLowerCase(Locale.ROOT);
        String expectedHome = linuxHome(user, address);
        if (uid == null || !uid.matches("[0-9]+") || gid == null || !gid.matches("[0-9]+")
                || !expectedHome.equals(home))
            throw new IllegalArgumentException("La identidad Linux creada no es válida");
        return new LinuxMailbox(address.substring(address.indexOf('@') + 1), uid, gid, home);
    }

    record LinuxMailbox(String domain, String uid, String gid, String home) { }

    private void filtersModel(Map<String, Object> model, HttpServletRequest request, HttpSession session,
            String mailbox,
            List<ImapMailbox.FolderInfo> mailFolders) {
        String sender = filterSender(request.getParameter("sender"));
        String tab = !sender.isBlank() ? "rules" : filterTab(request.getParameter("filterTab"));
        if ("spam".equals(tab) && !Boolean.TRUE.equals(model.get("configurationAdminAvailable"))) tab = "rules";
        model.put("filterRulesView", "rules".equals(tab));
        model.put("filterSpamView", "spam".equals(tab));
        model.put("filterActivityView", "activity".equals(tab));
        model.put("filterTab", tab);
        model.put("filterRulesTabClass", "rules".equals(tab) ? "active" : "");
        model.put("filterSpamTabClass", "spam".equals(tab) ? "active" : "");
        model.put("filterActivityTabClass", "activity".equals(tab) ? "active" : "");
        List<Map<String, Object>> destinations = mailFolders.stream()
                .filter(folder -> !"INBOX".equalsIgnoreCase(folder.name()))
                .map(folder -> Map.<String, Object>of("value", folder.name(), "label", folder.label()))
                .toList();
        model.put("filterDestinations", destinations);
        model.put("filterDestinationAvailable", !destinations.isEmpty());
        model.put("filterNewName", sender.isBlank() ? "" : limited("Correo de " + sender, 100));
        model.put("filterNewValue", sender);
        model.put("filterPreset", !sender.isBlank());
        model.put("filterFields", filterFields(sender.isBlank() ? "" : "FROM"));
        model.put("filterOperators", filterOperators(sender.isBlank() ? "" : "EQUALS"));
        model.put("filterHeaders", filterHeaders(""));
        Object filterNotice = session.getAttribute("mail.filter.notice");
        model.put("filterNotice", filterNotice != null);
        model.put("filterNoticeMessage", filterNotice == null ? "" : filterNotice);
        session.removeAttribute("mail.filter.notice");
        JsonObject result = checked(mailDbCall("mail_fn_filtros", mailbox));
        List<Map<String, Object>> rules = new ArrayList<>();
        for (JsonElement element : result.getAsJsonArray("reglas")) {
            JsonObject rule = element.getAsJsonObject();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", rule.get("id").getAsLong());
            item.put("name", rule.get("name").getAsString());
            item.put("priority", rule.get("priority").getAsInt());
            item.put("enabled", rule.get("enabled").getAsBoolean());
            item.put("value", rule.get("value").getAsString());
            item.put("destination", rule.get("destination").getAsString());
            item.put("fields", filterFields(rule.get("field").getAsString()));
            item.put("operators", filterOperators(rule.get("operator").getAsString()));
            item.put("headers", filterHeaders(rule.get("header").getAsString()));
            item.put("destinations", filterDestinations(destinations, rule.get("destination").getAsString()));
            rules.add(item);
        }
        model.put("filterRules", rules);
        model.put("filterRulesEmpty", rules.isEmpty());
        model.put("filterRulesAvailable", !rules.isEmpty());
        if ("rules".equals(tab)) {
            pagePool(model, request, tab, "filterRules", rules);
        }
        JsonObject state = result.getAsJsonObject("estado");
        model.put("filterStatus", filterStatus(state.get("status").getAsString()));
        model.put("filterHeartbeat", state.get("heartbeat").getAsString());
        model.put("filterLastUid", state.get("lastUid").getAsLong());
        model.put("filterRetries", state.get("retries").getAsInt());
        model.put("filterErrorAvailable", !state.get("error").getAsString().isBlank());
        model.put("filterError", state.get("error").getAsString());
        List<Map<String, Object>> audit = new ArrayList<>();
        for (JsonElement element : result.getAsJsonArray("auditoria")) {
            JsonObject row = element.getAsJsonObject();
            audit.add(Map.of("uid", row.get("uid").getAsLong(), "rule", row.get("rule").getAsString(),
                    "destination", row.get("destination").getAsString(), "status", row.get("status").getAsString(),
                    "attempt", row.get("attempt").getAsInt(), "date", row.get("date").getAsString(),
                    "detail", row.get("detail").getAsString()));
        }
        if ("activity".equals(tab)) pagePool(model, request, tab, "filterAudit", audit);
        model.put("filterAuditEmpty", audit.isEmpty());
        if ("spam".equals(tab)) {
            JsonObject global = checked(mailDbCall("mail_fn_admin_spam", mailbox));
            List<Map<String, Object>> blocked = new ArrayList<>();
            for (JsonElement element : global.getAsJsonArray("reglas")) {
                JsonObject rule = element.getAsJsonObject();
                long pending = rule.get("pending").getAsLong();
                blocked.add(Map.of("id", rule.get("id").getAsLong(),
                        "scope", "DOMAIN".equals(rule.get("scope").getAsString()) ? "Dominio" : "Dirección",
                        "value", rule.get("value").getAsString(), "actor", rule.get("actor").getAsString(),
                        "date", rule.get("date").getAsString(),
                        "status", pending == 0 ? "Activo" : "Revisando " + pending + " buzones"));
            }
            model.put("globalSpamAvailable", !blocked.isEmpty());
            model.put("globalSpamEmpty", blocked.isEmpty());
            pagePool(model, request, tab, "globalSpam", blocked);
        }
    }

    private static String filterTab(String value) {
        return "spam".equals(value) ? "spam" : "activity".equals(value) ? "activity" : "rules";
    }

    // Only fields shown by the canonical pool may influence search, order or result counts.
    private static final Map<String, List<String>> POOL_FIELDS = Map.of(
            "contacts", List.of("name", "email", "owner", "group"),
            "folders", List.of("name", "label", "messages"),
            "users", List.of("name", "id", "email", "sessionTimeoutMinutes", "enabled"),
            "rules", List.of("priority", "name", "value", "destination", "enabled"),
            "spam", List.of("scope", "value", "actor", "date", "status"),
            "activity", List.of("date", "uid", "rule", "destination", "status", "attempt", "detail"));

    static void pagePool(Map<String, Object> model, HttpServletRequest request, String pool,
            String key, List<Map<String, Object>> rows) {
        filterListModel(model, rows, request.getParameter("listQuery"), request.getParameter("listPage"),
                request.getParameter("listSize"), pool, request.getParameter("listSort"),
                "desc".equals(request.getParameter("listDir")));
        model.put(key, model.get("filterList"));
    }

    static void filterListModel(Map<String, Object> model, List<Map<String, Object>> rows,
            String queryValue, String pageValue, String sizeValue, String tab) {
        filterListModel(model, rows, queryValue, pageValue, sizeValue, tab, null, false);
    }

    static void filterListModel(Map<String, Object> model, List<Map<String, Object>> rows,
            String queryValue, String pageValue, String sizeValue, String tab, String sort, boolean descending) {
        List<String> fields = POOL_FIELDS.get(tab);
        if ("contacts".equals(tab) && !Boolean.TRUE.equals(model.get("configurationAdminAvailable")))
            fields = fields.subList(0, 2);
        String query = searchQuery(queryValue);
        int size = "25".equals(sizeValue) ? 25 : "50".equals(sizeValue) ? 50 : 10;
        String term = query.toLowerCase(Locale.ROOT);
        // shortcut: page the authorized result in memory until the catalog functions support SQL limits.
        List<Map<String, Object>> matches = new ArrayList<>();
        for (var row : rows) {
            if (term.isEmpty() || fields.stream().anyMatch(field ->
                    String.valueOf(row.getOrDefault(field, "")).toLowerCase(Locale.ROOT).contains(term))) matches.add(row);
        }
        String order = sort != null && fields.contains(sort) ? sort : "";
        if (!order.isEmpty()) {
            java.util.Comparator<Map<String, Object>> comparator = (left, right) -> {
                Object a = left.get(order), b = right.get(order);
                if (a instanceof Number x && b instanceof Number y) return Long.compare(x.longValue(), y.longValue());
                return String.valueOf(a).compareToIgnoreCase(String.valueOf(b));
            };
            matches.sort(descending ? comparator.reversed() : comparator);
        }
        model.put("listSort", order);
        model.put("listDir", descending ? "desc" : "asc");
        int pages = Math.max(1, (matches.size() + size - 1) / size);
        int current = Math.min(page(pageValue), pages);
        int start = (current - 1) * size;
        int end = Math.min(start + size, matches.size());
        model.put("filterList", matches.subList(start, end));
        model.put("filterListQuery", query);
        model.put("filterListPage", current);
        model.put("filterListSize", size);
        model.put("filterListSizes", choices(List.of(Map.entry("10", "10"), Map.entry("25", "25"),
                Map.entry("50", "50")), String.valueOf(size)));
        model.put("filterListEmpty", matches.isEmpty() && !rows.isEmpty());
        model.put("filterListSummary", matches.isEmpty() ? "0 resultados"
                : (start + 1) + "–" + end + " de " + matches.size() + " · Página " + current + " de " + pages);
        model.put("filterListHasPrevious", current > 1);
        model.put("filterListHasNext", current < pages);
        String section = switch (tab) {
            case "contacts", "folders", "users" -> tab;
            default -> "filters&filterTab=" + filterTab(tab);
        };
        String href = "mail?action=settings&section=" + section
                + "&listSort=" + order + "&listDir=" + (descending ? "desc" : "asc")
                + "&listQuery=" + url(query) + "&listSize=" + size + "&listPage=";
        model.put("filterListPrevious", href + Math.max(1, current - 1));
        model.put("filterListNext", href + Math.min(pages, current + 1));
    }

    private static String filterReturn(HttpServletRequest request, String tab) {
        return "mail?action=settings&section=filters&filterTab=" + filterTab(tab)
                + "&listQuery=" + url(searchQuery(request.getParameter("listQuery")))
                + "&listSize=" + ("25".equals(request.getParameter("listSize")) ? 25
                    : "50".equals(request.getParameter("listSize")) ? 50 : 10)
                + "&listPage=" + page(request.getParameter("listPage"));
    }

    private static String filterStatus(String status) {
        return switch (status) {
            case "ACTIVO", "IDLE" -> "Filtros activos";
            case "DETENIDO" -> "Sin reglas activas";
            case "REPROCESAR" -> "Revisión de Entrada pendiente";
            case "ERROR" -> "Requiere atención";
            default -> "Aún no se han procesado mensajes";
        };
    }

    static String filterSender(String value) {
        try {
            InternetAddress[] addresses = InternetAddress.parse(value == null ? "" : value, false);
            if (addresses.length == 0 || addresses[0].getAddress() == null) return "";
            String address = addresses[0].getAddress().strip().toLowerCase(Locale.ROOT);
            return address.matches("[^@\\s]+@[^@\\s]+\\.[^@\\s]+") && address.length() <= 320 ? address : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    static String contactName(String value, String email) {
        try {
            String name = InternetAddress.parse(value == null ? "" : value, false)[0].getPersonal();
            return name == null || name.isBlank() ? email : name.strip();
        } catch (Exception ignored) {
            return email;
        }
    }

    private static String limited(String value, int length) {
        return value.length() <= length ? value : value.substring(0, length);
    }

    private static List<Map<String, Object>> filterFields(String selected) {
        return choices(List.of(
                Map.entry("FROM", "Remitente"), Map.entry("TO", "Destinatario"),
                Map.entry("CC", "Con copia"), Map.entry("SUBJECT", "Asunto"),
                Map.entry("HEADER", "Encabezado"), Map.entry("SIZE", "Tamaño en bytes")), selected);
    }

    private static List<Map<String, Object>> filterOperators(String selected) {
        return choices(List.of(
                Map.entry("CONTAINS", "Contiene"), Map.entry("EQUALS", "Es igual"),
                Map.entry("STARTS_WITH", "Comienza con"), Map.entry("ENDS_WITH", "Termina con"),
                Map.entry("GT", "Mayor que"), Map.entry("LT", "Menor que")), selected);
    }

    private static List<Map<String, Object>> filterHeaders(String selected) {
        List<Map.Entry<String, String>> values = new ArrayList<>();
        values.add(Map.entry("", "Selecciona un encabezado"));
        values.addAll(FILTER_HEADERS);
        return choices(values, selected);
    }

    private static List<Map<String, Object>> choices(List<Map.Entry<String, String>> values, String selected) {
        return values.stream().map(value -> Map.<String, Object>of(
                "value", value.getKey(), "label", value.getValue(),
                "selected", value.getKey().equals(selected))).toList();
    }

    private static List<Map<String, Object>> filterDestinations(List<Map<String, Object>> values, String selected) {
        return values.stream().map(value -> Map.<String, Object>of(
                "value", value.get("value"), "label", value.get("label"),
                "selected", value.get("value").equals(selected))).toList();
    }

    private JsonObject mailIdentityDbCall(String procedure, JsonObject payload) {
        JsonObject raw = mailDbCall(procedure, gson.toJson(payload));
        JsonObject response = raw.getAsJsonArray("responses").get(0).getAsJsonObject();
        if (!"0".equals(response.get("resNum").getAsString()))
            throw new IllegalStateException("No fue posible completar la operación administrativa de correo");
        return response.getAsJsonObject("response");
    }

    private JsonObject mailDbCall(String procedure, String value) {
        ADO database = null;
        try {
            GappSQLStatement statement = new GappSQLStatement();
            statement.setStoreProcedure(procedure);
            statement.addParam(value);
            database = new ADO(getServletContext().getInitParameter("gappContactsDbFile"), true);
            return JsonParser.parseString(database.execStore(statement)).getAsJsonObject();
        } finally {
            if (database != null) database.close();
        }
    }

    private static JsonObject checked(JsonObject result) {
        if (!"0".equals(result.get("codigo").getAsString()))
            throw new IllegalArgumentException(result.get("mensaje").getAsString());
        return result;
    }

    private static JsonObject json(String key, String value) {
        JsonObject json = new JsonObject();
        json.addProperty(key, value);
        return json;
    }

    static List<Map<String, Object>> folderGroups(List<ImapMailbox.FolderInfo> folders, String selected, int size) {
        Map<String, List<ImapMailbox.FolderInfo>> children = new LinkedHashMap<>();
        for (ImapMailbox.FolderInfo folder : folders)
            if (folder.depth() > 0) children.computeIfAbsent(folder.root(), ignored -> new ArrayList<>()).add(folder);

        List<Map<String, Object>> groups = new ArrayList<>();
        for (ImapMailbox.FolderInfo folder : folders) {
            boolean inbox = folder.name().equalsIgnoreCase("INBOX")
                    || folder.depth() > 0 && folder.root().equalsIgnoreCase("INBOX");
            if (folder.depth() > 0 && !inbox) continue;
            List<ImapMailbox.FolderInfo> nested = children.remove(folder.name());
            if (nested == null || inbox) {
                Map<String, Object> leaf = folderModel(folder, selected, false, size);
                leaf.put("leaf", true);
                leaf.put("hasChildren", false);
                groups.add(leaf);
                continue;
            }
            List<Map<String, Object>> submenu = new ArrayList<>();
            for (ImapMailbox.FolderInfo child : nested) submenu.add(folderModel(child, selected, true, size));
            Map<String, Object> group = folderModel(folder, selected, false, size);
            group.put("leaf", false);
            group.put("hasChildren", true);
            group.put("open", folder.name().equals(selected)
                    || nested.stream().anyMatch(child -> child.name().equals(selected)));
            group.put("children", submenu);
            groups.add(group);
        }
        return groups;
    }

    private static ImapMailbox.FolderInfo emptyInbox() {
        return new ImapMailbox.FolderInfo("INBOX", "Entrada", "", "INBOX", 0, 0, 0);
    }

    static List<Map<String, Object>> folderMenus(List<ImapMailbox.FolderInfo> folders, String selected, int size) {
        if (folders.isEmpty()) folders = List.of(emptyInbox());
        List<ImapMailbox.FolderInfo> system = folders.stream().filter(MailServlet::systemFolder).toList();
        List<ImapMailbox.FolderInfo> personal = folders.stream().filter(folder -> !systemFolder(folder)).toList();
        boolean personalSelected = personal.stream().anyMatch(folder -> folder.name().equals(selected));
        List<Map<String, Object>> menus = new ArrayList<>();
        menus.add(Map.of("label", "Correo", "icon", "fas fa-envelope", "open",
                !personalSelected, "groups", folderGroups(system, selected, size)));
        if (!personal.isEmpty())
            menus.add(Map.of("label", "Carpetas personales", "icon", "fas fa-folder", "open",
                    personalSelected, "groups", folderGroups(personal, selected, size)));
        return menus;
    }

    private static boolean systemFolder(ImapMailbox.FolderInfo folder) {
        return switch (folder.label()) {
            case "Entrada", "Enviados", "Borradores", "Spam", "Papelera" -> true;
            default -> false;
        };
    }

    private static Map<String, Object> folderModel(ImapMailbox.FolderInfo folder, String selected, boolean child,
            int size) {
        Map<String, Object> model = new HashMap<>();
        model.put("className", (folder.name().equals(selected) ? "active " : "")
                + (child ? "mail-folder-child " : "")
                + (systemFolder(folder) ? "mail-folder-system " : "")
                + ("Papelera".equals(folder.label()) ? "mail-folder-trash " : "")
                + "mail-folder-depth-" + Math.min(8, folder.depth() + 1));
        model.put("href", mailboxHref(folder.name(), "", 1, size)
                + ("INBOX".equalsIgnoreCase(folder.name()) ? "" : "&action=refresh&nav=1"));
        model.put("label", folder.label());
        model.put("count", (folder.unread() > 0 ? folder.unread() + " sin leer · " : "") + folder.total());
        model.put("navCount", "Borradores".equals(folder.label()) ? folder.total() : folder.unread());
        model.put("navCountAvailable", ((Number) model.get("navCount")).intValue() > 0);
        model.put("icon", folderIcon(folder.label()));
        model.put("folder", folder.name());
        model.put("draggable", !folder.name().equalsIgnoreCase("INBOX"));
        return model;
    }

    private static String folderIcon(String label) {
        return switch (label) {
            case "Entrada" -> "fas fa-inbox";
            case "Enviados" -> "fas fa-paper-plane";
            case "Borradores" -> "fas fa-file-alt";
            case "Spam" -> "fas fa-shield-alt";
            case "Papelera" -> "fas fa-trash-alt";
            default -> "fas fa-folder";
        };
    }

    private static String url(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private static String fileSize(long bytes) {
        if (bytes < 0) return "";
        if (bytes < 1024) return bytes + " B";
        if (bytes < 1024 * 1024) return (bytes / 1024) + " KB";
        return String.format(java.util.Locale.ROOT, "%.1f MB", bytes / 1048576d);
    }

    private static String mailboxHref(String folder, String query, int page, int size) {
        return "mail?folder=" + url(folder) + (query.isBlank() ? "" : "&q=" + url(query))
                + "&page=" + page + "&size=" + size;
    }

    private static long number(Object value) {
        return value instanceof Number number ? number.longValue() : 0L;
    }

    static long[] uids(String[] values) {
        if (values == null || values.length == 0 || values.length > 100)
            throw new IllegalArgumentException("Selecciona entre 1 y 100 mensajes");
        long[] result = new long[values.length];
        for (int i = 0; i < values.length; i++) {
            try { result[i] = Long.parseLong(values[i]); }
            catch (RuntimeException error) { throw new IllegalArgumentException("Selección de mensajes inválida"); }
            if (result[i] <= 0) throw new IllegalArgumentException("Selección de mensajes inválida");
        }
        return result;
    }

    static String searchQuery(String value) {
        String query = value == null ? "" : value.strip();
        if (query.length() > 100 || query.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("Búsqueda inválida");
        return query;
    }

    static int page(String value) {
        if (value == null || value.isBlank()) return 1;
        try {
            int page = Integer.parseInt(value);
            if (page > 0 && page <= 100_000) return page;
        } catch (NumberFormatException ignored) { }
        throw new IllegalArgumentException("Página inválida");
    }

    static int pageSize(String value) {
        if (value == null || value.isBlank()) return 20;
        try {
            int size = Integer.parseInt(value);
            if (size >= 20 && size <= 100 && size % 20 == 0) return size;
        } catch (NumberFormatException ignored) { }
        throw new IllegalArgumentException("Tamaño de página inválido");
    }

    private static int rememberedPageSize(HttpServletRequest request, HttpSession session) {
        String value = request.getParameter("size");
        if (value != null && !value.isBlank()) {
            int size = pageSize(value);
            session.setAttribute("mail.pageSize", size);
            return size;
        }
        Object saved = session.getAttribute("mail.pageSize");
        return saved instanceof Integer size ? pageSize(String.valueOf(size)) : 20;
    }

    static String userHint(String user) {
        String value = user == null ? "" : user.strip();
        int at = value.indexOf('@');
        String identity = at > 0 ? value.substring(0, at) : value;
        if (identity.length() <= 2) return "*".repeat(identity.length());
        if (identity.length() <= 4) return identity.charAt(0) + "***" + identity.substring(identity.length() - 1);
        return identity.substring(0, 2) + "***" + identity.substring(identity.length() - 2);
    }

    static String phone(String value) {
        String phone = value == null ? "" : value.replaceAll("[\\s().-]", "");
        if (!phone.matches("\\+[1-9][0-9]{7,14}"))
            throw new IllegalArgumentException("Captura el teléfono con código de país, por ejemplo +5215512345678");
        return phone;
    }

    static String temporaryPassword() {
        byte[] value = new byte[18];
        RANDOM.nextBytes(value);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value);
    }

    static int sessionTimeoutSeconds(JsonObject access) {
        int milliseconds = access.has("sessionTimeout") ? access.get("sessionTimeout").getAsInt() : 10_800_000;
        return milliseconds > 0 ? Math.max(1, milliseconds / 1000) : 10_800;
    }

    static String applicationLabel(String application) {
        return applicationLabel(application,
                System.getenv("GATOR_NODE_NAME"), System.getenv("HOSTNAME"), localHostName());
    }

    static String applicationLabel(String application, String... candidates) {
        String base = application == null || application.isBlank() ? "Gator" : application.strip();
        for (String candidate : candidates) {
            if (candidate == null) continue;
            String normalized = candidate.strip().toLowerCase(Locale.ROOT);
            String node = switch (normalized) {
                case "artemisa", "10.100.0.1" -> "Artemisa";
                case "apolo", "10.100.0.40" -> "Apolo";
                case "quetzal", "10.100.0.7" -> "Quetzal";
                case "hera", "10.100.0.33" -> "Hera";
                case "poseidon", "10.100.0.34" -> "Poseidon";
                default -> {
                    if (normalized.startsWith("artemisa.")) yield "Artemisa";
                    if (normalized.startsWith("apolo.")) yield "Apolo";
                    if (normalized.startsWith("quetzal.")) yield "Quetzal";
                    if (normalized.startsWith("hera.")) yield "Hera";
                    if (normalized.startsWith("poseidon.")) yield "Poseidon";
                    yield "";
                }
            };
            if (!node.isEmpty()) return base.endsWith(" · " + node) ? base : base + " · " + node;
        }
        return base;
    }

    private static String localHostName() {
        try {
            return java.net.InetAddress.getLocalHost().getHostName();
        } catch (Exception ignored) {
            return "";
        }
    }

    private static boolean smsConfigured() {
        return SMS_ENABLED && SMS_ENDPOINT != null && !SMS_ENDPOINT.isBlank()
                && SMS_SECRET != null && !SMS_SECRET.isBlank();
    }

    private JsonObject sms(JsonObject value) {
        return endpoint(SMS_ENDPOINT, SMS_SECRET, value, "SMS");
    }

    private boolean syncEvent(JsonObject value) {
        return syncEvent(value, "event");
    }

    private boolean syncEvent(JsonObject value, String action) {
        if (EVENT_ENDPOINT == null || EVENT_ENDPOINT.isBlank() || EVENT_SECRET == null || EVENT_SECRET.isBlank())
            return true;
        try {
            JsonObject request = value.deepCopy();
            request.addProperty("action", action);
            checked(endpoint(EVENT_ENDPOINT, EVENT_SECRET, request, "de eventos"));
            return true;
        } catch (Exception error) {
            getServletContext().log("El evento quedó guardado, pero no fue posible sincronizarlo", error);
            return false;
        }
    }

    private JsonObject endpoint(String url, String secret, JsonObject value, String service) {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .header("Authorization", "Bearer " + secret)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(value))).build();
            HttpResponse<String> response = HTTP.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200)
                throw new IllegalStateException("El servicio " + service + " respondió " + response.statusCode());
            return JsonParser.parseString(response.body()).getAsJsonObject();
        } catch (Exception error) {
            throw new IllegalStateException("No fue posible consultar el servicio " + service, error);
        }
    }

    private static void saveChallenge(HttpSession session, JsonObject result, long now) {
        session.setAttribute("mail.challenge.hash", result.get("challengeHash").getAsString());
        session.setAttribute("mail.challenge.expires", Math.min(result.get("expiresAt").getAsLong(), now + CODE_LIFETIME_MS));
        session.setAttribute("mail.challenge.attempts", 0L);
        session.setAttribute("mail.challenge.sent", now);
    }

    private static boolean causedBy(Throwable error, Class<? extends Throwable> type) {
        for (Throwable current = error; current != null; current = current.getCause())
            if (type.isInstance(current)) return true;
        return false;
    }
}
