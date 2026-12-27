package gator.mail;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import gator.lib.web.gui.GatorJsonView;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class AccessCodeSelfCheck {
    public static void main(String[] args) throws Exception {
        MailScannerSelfCheck.main(args);
        var identityBody = com.google.gson.JsonParser.parseString("{\"issuer\":\"forged\",\"subject\":\"forged\",\"usuario\":\"Admin\"}").getAsJsonObject();
        var authenticatedUser = com.google.gson.JsonParser.parseString("{\"sub\":\"Exact-Subject\",\"preferred_username\":\"renamed\"}").getAsJsonObject();
        var identityRequest = OAuthServlet.identityRequest(identityBody,authenticatedUser);
        assert identityRequest.get("issuer").getAsString().equals("https://identity.example/realms/test");
        assert identityRequest.get("subject").getAsString().equals("Exact-Subject");
        assert identityRequest.get("usuario").getAsString().equals("Admin");
        assert identityBody.get("subject").getAsString().equals("forged");
        for (String action : List.of("sync", "safeList")) {
            var target = JsonParser.parseString("{\"usuario\":\"admin\",\"issuer\":\"forged\",\"subject\":\"forged\"}").getAsJsonObject();
            target.addProperty("action", action);
            var actor = JsonParser.parseString("{\"sub\":\"actor-A\",\"preferred_username\":\"Admin\"}").getAsJsonObject();
            var administrative = OAuthServlet.identityRequest(target, actor);
            assert administrative.get("usuario").getAsString().equals("admin") : "Admin action must retain its exact target";
            assert administrative.get("subject").getAsString().equals("actor-A") : "Actor must come from authentication";
            assert administrative.get("issuer").getAsString().equals("https://identity.example/realms/test");
        }
        try { OAuthServlet.identityRequest(identityBody,new com.google.gson.JsonObject()); throw new AssertionError("Missing subject accepted"); }
        catch (IllegalArgumentException expected) { }
        assert OAuthServlet.authenticatedSubject(authenticatedUser).equals("Exact-Subject");
        for (String invalid : List.of("null", "42", "true", "[]", "{}", "\"\"", "\"   \"")) {
            var malformed = JsonParser.parseString("{\"sub\":" + invalid + "}").getAsJsonObject();
            try { OAuthServlet.authenticatedSubject(malformed); throw new AssertionError("Malformed subject accepted: " + invalid); }
            catch (IllegalArgumentException expected) { }
        }
        var oauthAttributes = new java.util.HashMap<String,Object>();
        oauthAttributes.put("oidc.subject", "previous-subject");
        oauthAttributes.put("oidc.user", "previous-user");
        oauthAttributes.put("oidc.access", "previous-token");
        oauthAttributes.put("oidc.refresh", "previous-refresh");
        oauthAttributes.put("oidc.id", "previous-id");
        oauthAttributes.put("mail.challenge.verified", true);
        var oauthSession = (jakarta.servlet.http.HttpSession) java.lang.reflect.Proxy.newProxyInstance(
                AccessCodeSelfCheck.class.getClassLoader(), new Class<?>[]{jakarta.servlet.http.HttpSession.class},
                (proxy, method, values) -> switch (method.getName()) {
                    case "getAttribute" -> oauthAttributes.get(values[0]);
                    case "getAttributeNames" -> java.util.Collections.enumeration(new java.util.ArrayList<>(oauthAttributes.keySet()));
                    case "setAttribute" -> { oauthAttributes.put((String) values[0], values[1]); yield null; }
                    case "removeAttribute" -> { oauthAttributes.remove(values[0]); yield null; }
                    default -> null;
                });
        var oauthRequest = (jakarta.servlet.http.HttpServletRequest) java.lang.reflect.Proxy.newProxyInstance(
                AccessCodeSelfCheck.class.getClassLoader(), new Class<?>[]{jakarta.servlet.http.HttpServletRequest.class},
                (proxy, method, values) -> switch (method.getName()) {
                    case "getSession" -> oauthSession;
                    case "changeSessionId" -> "rotated";
                    default -> null;
                });
        var freshToken = JsonParser.parseString("{\"access_token\":\"new-token\",\"expires_in\":300}").getAsJsonObject();
        for (String malformed : List.of("{\"sub\":42,\"preferred_username\":\"new-user\"}",
                "{\"sub\":\"new-subject\"}", "{\"sub\":\"new-subject\",\"preferred_username\":42}")) {
            try { OAuthServlet.saveAuthenticatedSession(oauthRequest, freshToken, JsonParser.parseString(malformed).getAsJsonObject());
                throw new AssertionError("Malformed callback changed session"); }
            catch (IllegalArgumentException expected) { }
            assert oauthAttributes.get("oidc.access").equals("previous-token");
            assert oauthAttributes.get("oidc.subject").equals("previous-subject");
            assert Boolean.TRUE.equals(oauthAttributes.get("mail.challenge.verified"));
        }
        var sameIdentity = JsonParser.parseString("{\"sub\":\"previous-subject\",\"preferred_username\":\"previous-user\"}").getAsJsonObject();
        OAuthServlet.saveAuthenticatedSession(oauthRequest, freshToken, sameIdentity);
        assert Boolean.TRUE.equals(oauthAttributes.get("mail.challenge.verified"));
        OAuthServlet.saveAuthenticatedSession(oauthRequest, freshToken, authenticatedUser);
        assert oauthAttributes.get("oidc.subject").equals("Exact-Subject");
        assert oauthAttributes.get("oidc.user").equals("renamed");
        assert !oauthAttributes.containsKey("oidc.refresh");
        assert !oauthAttributes.containsKey("oidc.id");
        assert !oauthAttributes.containsKey("mail.challenge.verified") : "A new identity must not inherit another account's challenge";
        var principal = JsonParser.parseString("{\"issuer\":\"https://identity.example/realms/test\",\"subject\":\"Exact-Subject\",\"preferred_username\":\"untrusted-label\"}").getAsJsonObject();
        assert MailServlet.operationalUser(oauthSession, principal, (issuer, subject) -> {
            assert issuer.equals("https://identity.example/realms/test");
            assert subject.equals("Exact-Subject");
            return "OperationalCase";
        }).equals("OperationalCase");
        oauthAttributes.put("mail.challenge.verified", true);
        principal.addProperty("preferred_username", "renamed-again");
        assert MailServlet.operationalUser(oauthSession, principal, (issuer, subject) -> "OperationalCase").equals("OperationalCase");
        assert Boolean.TRUE.equals(oauthAttributes.get("mail.challenge.verified"));
        try { MailServlet.operationalUser(oauthSession, principal, (issuer, subject) -> { throw new SecurityException("unlinked"); });
            throw new AssertionError("Unlinked identity accepted"); }
        catch (SecurityException expected) { }
        assert MailServlet.operationalUser(oauthSession, principal, (issuer, subject) -> "DifferentCase").equals("DifferentCase");
        assert !oauthAttributes.containsKey("mail.challenge.verified") : "Changed local mapping must clear account state";
        IdentityAdminSelfCheck.run();
        LogoutSelfCheck.run();
        MailImagesSelfCheck.run();
        MailHtmlSelfCheck.run();
        MailMimeSelfCheck.run();
        MailSentSelfCheck.run();
        var failedSession = (jakarta.servlet.http.HttpSession) java.lang.reflect.Proxy.newProxyInstance(
                AccessCodeSelfCheck.class.getClassLoader(), new Class<?>[]{jakarta.servlet.http.HttpSession.class},
                (proxy, method, values) -> {
                    if (method.getName().equals("getAttribute")) {
                        if (values[0].equals("oidc.user")) return "test";
                        throw new IllegalStateException("private backend failure");
                    }
                    return null;
                });
        var failedRequest = (jakarta.servlet.http.HttpServletRequest) java.lang.reflect.Proxy.newProxyInstance(
                AccessCodeSelfCheck.class.getClassLoader(), new Class<?>[]{jakarta.servlet.http.HttpServletRequest.class},
                (proxy, method, values) -> switch (method.getName()) {
                    case "getSession" -> failedSession;
                    case "getHeader" -> "application/json";
                    case "getParameter" -> values[0].equals("action") ? "sendMessage" : null;
                    case "getContextPath" -> "/gator-mail";
                    default -> null;
                });
        var errorBody = new java.io.StringWriter();
        Map<String, Object> errorResponse = new HashMap<>();
        var failedResponse = (jakarta.servlet.http.HttpServletResponse) java.lang.reflect.Proxy.newProxyInstance(
                AccessCodeSelfCheck.class.getClassLoader(), new Class<?>[]{jakarta.servlet.http.HttpServletResponse.class},
                (proxy, method, values) -> {
                    if (method.getName().equals("getWriter")) return new java.io.PrintWriter(errorBody);
                    if (method.getName().equals("setStatus") || method.getName().equals("setContentType"))
                        errorResponse.put(method.getName(), values[0]);
                    return null;
                });
        var context = (jakarta.servlet.ServletContext) java.lang.reflect.Proxy.newProxyInstance(
                AccessCodeSelfCheck.class.getClassLoader(), new Class<?>[]{jakarta.servlet.ServletContext.class},
                (proxy, method, values) -> method.getName().equals("getInitParameter")
                        && "gappContactsDbFile".equals(values[0]) ? "missing-test-mail-config" : null);
        var config = (jakarta.servlet.ServletConfig) java.lang.reflect.Proxy.newProxyInstance(
                AccessCodeSelfCheck.class.getClassLoader(), new Class<?>[]{jakarta.servlet.ServletConfig.class},
                (proxy, method, values) -> method.getName().equals("getServletContext") ? context : null);
        var servlet = new MailServlet();
        servlet.init(config);
        try { servlet.doPost(failedRequest, failedResponse); }
        finally { servlet.destroy(); }
        assert errorResponse.get("setStatus").equals(503);
        assert errorResponse.get("setContentType").equals("application/json;charset=UTF-8");
        assert JsonParser.parseString(errorBody.toString()).getAsJsonObject().get("error").getAsString().contains("Enviados");
        assert !errorBody.toString().contains("private backend failure");
        Map<String, Object> listing = new HashMap<>();
        var records = java.util.stream.IntStream.rangeClosed(1, 26)
                .mapToObj(i -> Map.<String, Object>of("value", "Dominio " + i)).toList();
        MailServlet.filterListModel(listing, records, "DOMINIO", "99", "10", "spam");
        assert ((List<?>) listing.get("filterList")).size() == 6;
        assert listing.get("filterListPage").equals(3);
        assert listing.get("filterListPrevious").toString().contains("listQuery=DOMINIO");
        assert Boolean.FALSE.equals(listing.get("filterListHasNext"));
        MailServlet.filterListModel(listing, records, "ausente", "2", "25", "rules");
        assert ((List<?>) listing.get("filterList")).isEmpty();
        assert listing.get("filterListPage").equals(1);
        assert listing.get("filterListSummary").equals("0 resultados");
        MailServlet.filterListModel(listing, records, "Dominio 26", "1", "50", "spam");
        assert ((List<?>) listing.get("filterList")).equals(List.of(records.getLast()));
        var contacts = List.of(Map.<String,Object>of("name", "Ana", "owner", "privado"));
        MailServlet.filterListModel(listing, contacts, "privado", "1", "10", "contacts", "owner", false);
        assert listing.get("listSort").equals("") && ((List<?>) listing.get("filterList")).isEmpty();
        listing.put("configurationAdminAvailable", true);
        MailServlet.filterListModel(listing, contacts, "privado", "1", "10", "contacts", "owner", false);
        assert listing.get("filterList").equals(contacts);
        var foldersBySize = java.util.stream.IntStream.rangeClosed(1, 12)
                .mapToObj(i -> Map.<String,Object>of("messages", i)).toList();
        MailServlet.filterListModel(listing, foldersBySize, "", "2", "10", "folders", "messages", true);
        assert listing.get("filterList").equals(List.of(foldersBySize.get(1), foldersBySize.get(0)));
        assert listing.get("filterListPrevious").toString().contains("section=folders&listSort=messages&listDir=desc");

        String rawHeaders = "Received: from relay.example\r\n\tby mail.example\r\n"
                + "Received: from sender.example\r\nFrom: <sender@example.com>\r\n"
                + "X-Untrusted: <script>alert('header')</script>";
        var headerMessage = new jakarta.mail.internet.MimeMessage(
                jakarta.mail.Session.getInstance(new java.util.Properties()),
                new java.io.ByteArrayInputStream((rawHeaders + "\r\n\r\nPrivate body")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assert ImapMailbox.headers(headerMessage).equals(rawHeaders);
        for (String error : List.of("invalid_grant", "invalid_token")) {
            try {
                OAuthServlet.tokenResponse(400, "{\"error\":\"" + error + "\"}");
                throw new AssertionError("Se aceptó un refresh token vencido: " + error);
            } catch (OAuthServlet.ReauthenticationRequired expected) { }
        }
        try {
            OAuthServlet.tokenResponse(503, "unavailable");
            throw new AssertionError("Se aceptó un fallo temporal");
        } catch (java.io.IOException expected) { }
        String draftId = "b92e72cc-7aeb-4328-a06f-7723f6f9697b";
        var draft = ImapMailbox.draftMessage("one@example.com", draftId, "ana@", "", "oculto@",
                "Pendiente", "", "", List.of(new ImapMailbox.Upload("nota.txt", "text/plain", new byte[]{65}, false)));
        assert draft.isSet(jakarta.mail.Flags.Flag.DRAFT);
        var restored = ImapMailbox.draftData(draft);
        assert restored.get("draftId").getAsString().equals(draftId);
        assert restored.get("to").getAsString().equals("ana@");
        assert restored.get("bcc").getAsString().equals("oculto@");
        assert restored.get("body").getAsString().isEmpty();
        assert restored.getAsJsonArray("uploads").get(0).getAsJsonObject().get("data").getAsString().equals("QQ==");
        byte[] draftImage = Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=");
        var richDraft = ImapMailbox.draftMessage("one@example.com", draftId, "ana@example.com", "", "", "", "Hola",
                "<p>Hola</p><img src=\"cid:inline-1@gator-mail\"><script>alert(1)</script>",
                List.of(new ImapMailbox.Upload("imagen.png", "image/png", draftImage, true)));
        var richRestored = ImapMailbox.draftData(richDraft);
        assert richRestored.get("body").getAsString().contains("cid:inline-1@gator-mail") : richRestored;
        assert !richRestored.get("body").getAsString().contains("script");
        var resaved = ImapMailbox.draftMessage("one@example.com", draftId, "ana@example.com", "", "", "", "Hola",
                richRestored.get("body").getAsString(), List.of(new ImapMailbox.Upload("imagen.png", "image/png", draftImage, true)));
        assert ImapMailbox.draftData(resaved).get("body").getAsString().split("<img", -1).length == 2;

        assert richRestored.getAsJsonArray("uploads").get(0).getAsJsonObject().get("name").getAsString().equals("imagen.png");
        assert richRestored.getAsJsonArray("uploads").get(0).getAsJsonObject().get("inline").getAsBoolean();
        try {
            ImapMailbox.draftMessage("one@example.com", "bad\r\nId", "", "", "", "", "", "", List.of());
            throw new AssertionError("Se aceptó un identificador inválido");
        } catch (IllegalArgumentException expected) { }

        SignatureSelfCheck.run();
        String multipartBody = "Texto íntegro áéíóú ".repeat(150_000);
        var bodyPart = (jakarta.servlet.http.Part) java.lang.reflect.Proxy.newProxyInstance(
                AccessCodeSelfCheck.class.getClassLoader(), new Class<?>[]{jakarta.servlet.http.Part.class},
                (proxy, method, arguments) -> method.getName().equals("getInputStream")
                        ? new java.io.ByteArrayInputStream(multipartBody.getBytes(java.nio.charset.StandardCharsets.UTF_8)) : null);
        for (boolean multipart : List.of(false, true)) {
            var bodyRequest = (jakarta.servlet.http.HttpServletRequest) java.lang.reflect.Proxy.newProxyInstance(
                    AccessCodeSelfCheck.class.getClassLoader(), new Class<?>[]{jakarta.servlet.http.HttpServletRequest.class},
                    (proxy, method, arguments) -> switch (method.getName()) {
                        case "getParameter" -> multipart ? null : multipartBody;
                        case "getContentType" -> "multipart/form-data; boundary=test";
                        case "getPart" -> bodyPart;
                        default -> null;
                    });
            assert MailServlet.requestBody(bodyRequest).equals(multipartBody);
        }
        String longText = "Contenido extenso ".repeat(15_000) + "FINAL_COMPLETO";
        for (String format : List.of("markdown", "html")) {
            var body = MailServlet.messageBody(format.equals("html") ? "<p>" + longText + "</p>" : longText, format);
            assert body.plain().endsWith("FINAL_COMPLETO");
            assert body.html().contains("FINAL_COMPLETO");
            var longDraft = ImapMailbox.draftMessage("one@example.com", draftId, "ana@example.com", "", "",
                    "Correo extenso", body.plain(), body.html(), List.of());
            assert ImapMailbox.draftData(longDraft).get("body").getAsString().contains("FINAL_COMPLETO");
        }
        var pastedImage = new java.awt.image.BufferedImage(320, 320, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var pixels = new java.util.Random(42);
        for (int y = 0; y < pastedImage.getHeight(); y++)
            for (int x = 0; x < pastedImage.getWidth(); x++) pastedImage.setRGB(x, y, pixels.nextInt());
        var imageBytes = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(pastedImage, "png", imageBytes);
        String pastedHtml = "<p>Inicio</p><img src='data:image/png;base64,"
                + Base64.getEncoder().encodeToString(imageBytes.toByteArray()) + "' onerror='alert(1)'><p>Final</p>";
        assert pastedHtml.length() > 200_000;
        var pastedUploads = new java.util.ArrayList<ImapMailbox.Upload>();
        pastedUploads.add(new ImapMailbox.Upload("existente.png", "image/png", draftImage, true));
        var pastedBody = MailServlet.messageBody(pastedHtml, "html", pastedUploads);
        assert pastedBody.html().contains("cid:inline-2@gator-mail");
        assert pastedBody.html().contains("Final") && !pastedBody.html().contains("onerror");
        assert !pastedBody.html().contains("data:");
        assert pastedUploads.size() == 2 && pastedUploads.get(1).inline();
        var pastedDraft = ImapMailbox.draftMessage("one@example.com", draftId, "ana@example.com", "", "",
                "Imagen pegada", pastedBody.plain(), pastedBody.html(), pastedUploads);
        var restoredPasted = ImapMailbox.draftData(pastedDraft);
        assert Arrays.equals(imageBytes.toByteArray(), Base64.getDecoder().decode(
                restoredPasted.getAsJsonArray("uploads").get(1).getAsJsonObject().get("data").getAsString()));
        for (String invalidImage : List.of("data:image/svg+xml;base64,PHN2Zy8+", "data:image/png;base64,AAAA")) {
            try {
                MailServlet.messageBody("<img src='" + invalidImage + "'>", "html");
                throw new AssertionError("Se aceptó una imagen incrustada inválida");
            } catch (IllegalArgumentException expected) { }
        }
        ImapMailbox.validateRecipients("\"Apellido, Nombre\" <uno@example.com>, dos@example.com", "", null);
        for (String bad : List.of("uno@@example.com", "sin-dominio")) {
            for (String field : List.of("Para", "CC", "CCO")) {
                try {
                    ImapMailbox.validateRecipients(field.equals("Para") ? bad : "uno@example.com",
                            field.equals("CC") ? bad : "", field.equals("CCO") ? bad : "");
                    throw new AssertionError("Se aceptó: " + bad);
                } catch (IllegalArgumentException expected) {
                    assert expected.getMessage().contains(field + ":");
                    assert expected.getMessage().contains("direcciones completas");
                }
            }
        }
        for (String separator : List.of(", ", "; ", " ", "\t", "\n", "\r\n")) {
            var recipients = ImapMailbox.validateRecipients("uno@example.com" + separator + "dos@example.com", "", "");
            assert recipients[0].length == 2 : separator;
        }
        assert ImapMailbox.validateRecipients("\"Apellido; Nombre\" <uno@example.com>; Dos <dos@example.com>", "", "")[0].length == 2;
        assert ImapMailbox.validateRecipients("Equipo: uno@example.com, dos@example.com;", "", "")[0].length == 1;
        assert MailServlet.initials("Mariana López").equals("ML");
        assert MailServlet.initials("  Alex   Campos  ").equals("AC");
        assert MailServlet.initials("").equals("GM");
        var dashboardInput = JsonParser.parseString("""
                [{"id":"later", "start":"20/09/2026 11:00", "status":"A tiempo"},
                 {"id":"earlier&id=unsafe", "start":"10/09/2026 11:00", "status":"A tiempo"},
                 {"id":"past", "start":"01/09/2026 11:00", "status":"Retrasado"},
                 {"id":"done", "start":"12/09/2026 11:00", "status":"Terminado"},
                 {"id":"declined", "start":"12/09/2026 11:00", "status":"Rechazado"},
                 {"id":"next-month", "start":"01/10/2026 11:00", "status":"A tiempo"}]
                """).getAsJsonArray();
        var upcoming = MailServlet.dashboardEvents(dashboardInput, java.time.LocalDateTime.of(2026, 9, 9, 10, 0));
        assert upcoming.size() == 2;
        assert upcoming.get(0).get("href").equals("mail?action=eventOpen&id=earlier%26id%3Dunsafe");
        assert upcoming.get(1).get("href").equals("mail?action=eventOpen&id=later");
        String hash = AccessCode.hash("A1B2C3D4");
        assert AccessCode.matches("a1b2c3d4", hash);
        assert !AccessCode.matches("A1B2C3D5", hash);
        assert !AccessCode.matches("123", hash);
        assert AccessCode.matches("AB12CD34EF56", AccessCode.hash("AB12CD34EF56"));
        assert AccessCode.matches("  AB12CD34  ", AccessCode.hash("AB12CD34"));
        assert !AccessCode.matches("AB12CD34EF567", AccessCode.hash("AB12CD34EF567"));
        assert "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM".equals(
                OAuthServlet.challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"));
        assert OAuthServlet.isLocal("localhost:8080");
        assert !OAuthServlet.isLocal("erp.soft-gator.com");
        assert OAuthServlet.validState("fresh-state", "fresh-state");
        assert !OAuthServlet.validState("fresh-state", "expired-state");
        assert !OAuthServlet.validState("null", "null");
        assert "Entrada".equals(ImapMailbox.label("INBOX"));
        assert "Enviados".equals(ImapMailbox.label("Sent Messages"));
        assert "Papelera".equals(ImapMailbox.label("Trash"));
        assert "Alberto".equals(ImapMailbox.part("Administracion.Alberto", '.'));
        assert "Administracion".equals(ImapMailbox.parent("Administracion.Alberto", '.'));
        assert ImapMailbox.depth("Administracion.Alberto", '.') == 1;
        assert "Administracion".equals(ImapMailbox.root("Administracion.Alberto", '.'));
        assert "Clientes.Nueva".equals(ImapMailbox.destination("Clientes.Anterior", "Clientes", "Nueva", '.'));
        boolean rejectedCycle = false;
        try { ImapMailbox.destination("Clientes", "Clientes.Hijo", "Clientes", '.'); }
        catch (IllegalArgumentException expected) { rejectedCycle = true; }
        assert rejectedCycle;
        String safeMail = ImapMailbox.sanitizeHtml("<p>Hola <strong>Gator</strong></p><script>alert(1)</script>");
        assert safeMail.contains("<p>Hola <strong>Gator</strong></p>");
        assert !safeMail.contains("script");
        assert !safeMail.contains("alert");
        String safeImage = ImapMailbox.sanitizeHtml("<img src=\"cid:logo\" onerror=\"alert(1)\">");
        assert safeImage.contains("cid:logo");
        assert !safeImage.contains("onerror");
        String styledMail = ImapMailbox.sanitizeHtml(
                "<p style=\"color:#123456;position:fixed;background-image:url(https://tracker.invalid/pixel)\">Hola</p>");
        assert styledMail.contains("style=");
        assert styledMail.contains("color");
        assert !styledMail.contains("position:fixed");
        assert !styledMail.contains("tracker.invalid");
        MailServlet.MessageBody htmlBody = MailServlet.messageBody(
                "<h1>Hola</h1><p><strong>HTML</strong></p><script>alert(1)</script>", "html");
        assert htmlBody.html().contains("<h1>Hola</h1>");
        assert htmlBody.html().contains("<strong>HTML</strong>");
        assert !htmlBody.html().contains("script");
        assert htmlBody.plain().contains("Hola");
        String richHtml = ImapMailbox.sanitizeHtml("<a href=\"https://example.com\">Enlace</a>"
                + "<table><tr><th>A</th></tr><tr><td>B</td></tr></table><img src=\"cid:logo\">");
        assert richHtml.contains("href=\"https://example.com\"");
        assert richHtml.contains("target=\"_blank\"");
        assert richHtml.contains("noopener") && richHtml.contains("noreferrer");
        assert richHtml.contains("<table>");
        assert richHtml.contains("cid:logo");
        assert !ImapMailbox.sanitizeHtml("<a href=\"javascript:alert(1)\">Peligro</a>").contains("javascript:");
        String calendarText = "BEGIN:VCALENDAR\r\nVERSION:2.0\r\nMETHOD:REQUEST\r\nBEGIN:VEVENT\r\n"
                + "UID:demo@example.com\r\nSEQUENCE:2\r\nDTSTART:20260724T160000Z\r\n"
                + "DTEND:20260724T170000Z\r\nORGANIZER:mailto:organizer@example.com\r\n"
                + "ATTENDEE;RSVP=TRUE:mailto:user@example.com\r\nSUMMARY:Reunión\r\n"
                + "DESCRIPTION:Agenda completa\\nSegundo punto\r\nLOCATION:Sala 1\r\n"
                + "URL:https://example.com/reunion\r\nSTATUS:CONFIRMED\r\nEND:VEVENT\r\nEND:VCALENDAR\r\n";
        ICalendar.Invite invite = ICalendar.parse(calendarText.getBytes());
        assert invite != null;
        assert invite.canReply("user@example.com");
        assert "organizer@example.com".equals(invite.organizer());
        assert "Agenda completa\nSegundo punto".equals(invite.description());
        assert "https://example.com/reunion".equals(invite.link());
        assert "CONFIRMED".equals(invite.status());
        assert new String(ICalendar.reply(invite, "user@example.com", "ACCEPTED"))
                .contains("ATTENDEE;PARTSTAT=ACCEPTED;RSVP=FALSE:mailto:user@example.com");
        assert ImapMailbox.safeImage("image/png", Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="));
        assert !ImapMailbox.safeImage("image/svg+xml", "<svg/>".getBytes());
        ImapMailbox.Upload arbitraryFile = MailServlet.upload("documento.pdf", "application/pdf",
                "%PDF".getBytes(), true);
        assert !arbitraryFile.inline();
        assert "application/octet-stream".equals(arbitraryFile.type());
        for (String archive : List.of("respaldo.zip", "respaldo.tar", "respaldo.tar.gz", "respaldo.7z", "respaldo.rar")) {
            ImapMailbox.Upload compressed = MailServlet.upload(archive, "application/octet-stream", new byte[]{1}, true);
            assert archive.equals(compressed.name());
            assert !compressed.inline();
            assert "application/octet-stream".equals(compressed.type());
        }
        String logout = OAuthServlet.endSession("id token");
        assert logout.startsWith("https://identity.example/realms/test/");
        assert logout.contains("id_token_hint=id+token");
        assert !logout.contains("post_logout_redirect_uri");
        assert !OAuthServlet.endSession("").contains("id_token_hint");
        assert "sb***to".equals(MailServlet.userHint("sbasurto"));
        assert "sb***to".equals(MailServlet.userHint("sbasurto@soft-gator.com"));
        assert "s***g".equals(MailServlet.userHint("sg" + "g"));
        assert "**".equals(MailServlet.userHint("sg"));
        assert "+5215511186677".equals(MailServlet.phone(" +52 (1) 55-1118-6677 "));
        boolean rejectedPhone = false;
        try { MailServlet.phone("5511186677"); }
        catch (IllegalArgumentException expected) { rejectedPhone = true; }
        assert rejectedPhone;
        MailServlet.LinuxMailbox linux = MailServlet.linuxMailbox(
                "appreview", "appreview@soft-gator.com", "1100", "1101", "/home/softgatorcom/appreview");
        assert "soft-gator.com".equals(linux.domain());
        assert "1100".equals(linux.uid());
        assert "1101".equals(linux.gid());
        assert "/home/softgatorcom/appreview".equals(linux.home());
        String temporaryPassword = MailServlet.temporaryPassword();
        assert temporaryPassword.matches("[A-Za-z0-9_-]{24}");
        assert !temporaryPassword.equals(MailServlet.temporaryPassword());
        assert MailServlet.sessionTimeoutSeconds(JsonParser.parseString("{\"sessionTimeout\":10800000}").getAsJsonObject()) == 10800;
        assert MailServlet.sessionTimeoutSeconds(new JsonObject()) == 10800;
        assert "Gator Mail · Artemisa".equals(
                MailServlet.applicationLabel("Gator Mail", "10.100.0.1"));
        assert "Gator Mail · Artemisa".equals(
                MailServlet.applicationLabel("Gator Mail · Artemisa", "artemisa.soft-gator.local"));
        assert "Gator Mail".equals(
                MailServlet.applicationLabel("Gator Mail", "unknown-container"));
        Map<String, String> params = new java.util.HashMap<>();
        var searchRequest = (jakarta.servlet.http.HttpServletRequest) java.lang.reflect.Proxy.newProxyInstance(
                AccessCodeSelfCheck.class.getClassLoader(), new Class<?>[]{jakarta.servlet.http.HttpServletRequest.class},
                (proxy, method, values) -> params.get(values[0]));
        assert MailServlet.poolSearch(searchRequest) == null;
        Map<String, String> byField = Map.of("matchFrom", "ana@", "matchTo", "luis@", "matchCc", "eva@",
                "matchBcc", "archivo@", "matchSubject", "Pedido", "matchBody", "tarimas");
        assert !MailServlet.needsImapSearch(searchRequest);
        params.putAll(byField);
        assert MailServlet.needsImapSearch(searchRequest);
        params.remove("matchBody");
        assert !MailServlet.needsImapSearch(searchRequest);
        params.put("files", "1");
        assert MailServlet.needsImapSearch(searchRequest);
        params.remove("files");
        params.put("matchBody", byField.get("matchBody"));
        params.put("star", "1");
        params.put("status", "unread");
        params.put("since", "2026-12-01");
        params.put("until", "2026-12-26");
        var filtered = new jakarta.mail.internet.MimeMessage(jakarta.mail.Session.getInstance(new java.util.Properties()));
        filtered.setFrom("ana@example.test");
        filtered.setRecipients(jakarta.mail.Message.RecipientType.TO, "luis@example.test");
        filtered.setRecipients(jakarta.mail.Message.RecipientType.CC, "eva@example.test");
        filtered.setRecipients(jakarta.mail.Message.RecipientType.BCC, "archivo@example.test");
        filtered.setSubject("Pedido 145");
        filtered.setText("Confirmación de 3 tarimas");
        filtered.setSentDate(java.util.Date.from(java.time.LocalDate.of(2026, 12, 26)
                .atTime(23, 59).atZone(java.time.ZoneId.systemDefault()).toInstant()));
        assert !MailServlet.poolSearch(searchRequest).match(filtered);
        filtered.setFlag(jakarta.mail.Flags.Flag.FLAGGED, true);
        assert MailServlet.poolSearch(searchRequest).match(filtered);
        for (String field : byField.keySet()) {
            params.put(field, field.equals("matchFrom") ? "luis@" : "ana@");
            assert !MailServlet.poolSearch(searchRequest).match(filtered) : field;
            params.put(field, byField.get(field));
        }
        filtered.setFlag(jakarta.mail.Flags.Flag.SEEN, true);
        assert !MailServlet.poolSearch(searchRequest).match(filtered);
        params.put("since", "2026-12-32");
        try {
            MailServlet.poolSearch(searchRequest);
            throw new AssertionError("Invalid date accepted");
        } catch (IllegalArgumentException expected) { }
        assert Arrays.equals(new long[]{1, 42}, MailServlet.uids(new String[]{"1", "42"}));
        assert "asunto urgente".equals(MailServlet.searchQuery("  asunto urgente  "));
        assert MailServlet.page(null) == 1;
        assert MailServlet.page("3") == 3;
        assert MailServlet.pageSize(null) == 20;
        assert MailServlet.pageSize("100") == 100;
        assert "Re: Hola".equals(MailServlet.subject("Hola", "Re:"));
        assert "re: Hola".equals(MailServlet.subject("re: Hola", "Re:"));
        assert "&lt;b&gt;&amp;<br>Hola".equals(MailServlet.htmlText("<b>&\nHola"));
        assert "otro@example.com".equals(MailServlet.replyAllCc("yo@example.com", "autor@example.com",
                "yo@example.com, otro@example.com", "autor@example.com"));
        assert "facturas@example.com".equals(MailServlet.filterSender("Proveedor <FACTURAS@example.com>"));
        assert MailServlet.filterSender("dirección inválida").isEmpty();
        assert "Proveedor".equals(MailServlet.contactName(
                "Proveedor <FACTURAS@example.com>", "facturas@example.com"));
        assert "facturas@example.com".equals(MailServlet.contactName(
                "facturas@example.com", "facturas@example.com"));
        assert "Junk".equals(ImapMailbox.promotedName("INBOX.Junk", '.'));
        assert "inline-1@gator-mail".equals(ImapMailbox.inlineCid(0));
        assert "Spam".equals(ImapMailbox.promotedName("INBOX.Spam", '.'));
        assert ImapMailbox.promotedName("INBOX.Archivo", '.').isEmpty();
        assert !MailServlet.refreshFolder("refresh", "inbox", "1");
        assert !MailServlet.refreshFolder("refresh", null, "1");
        assert MailServlet.refreshFolder("refresh", "INBOX", null);
        assert MailServlet.refreshFolder("refresh", "Sent", "1");
        assert !MailServlet.refreshFolder(null, "INBOX", null);
        List<Map<String, Object>> pagedFolders = MailServlet.folderGroups(List.of(
                new ImapMailbox.FolderInfo("INBOX", "Entrada", "", "INBOX", 0, 0, 1),
                new ImapMailbox.FolderInfo("Sent", "Enviados", "", "Sent", 0, 0, 4),
                new ImapMailbox.FolderInfo("INBOX.Spam", "Spam", "INBOX", "INBOX", 1, 0, 3),
                new ImapMailbox.FolderInfo("Archive", "Archivo", "", "Archive", 0, 0, 50)), "Archive", 60);
        assert "mail?folder=INBOX&page=1&size=60".equals(pagedFolders.get(0).get("href"));
        assert "Entrada".equals(pagedFolders.get(0).get("label"));
        assert Boolean.TRUE.equals(pagedFolders.get(0).get("leaf"));
        assert "Enviados".equals(pagedFolders.get(1).get("label"));
        assert "Spam".equals(pagedFolders.get(2).get("label"));
        assert Boolean.TRUE.equals(pagedFolders.get(2).get("leaf"));
        assert "mail?folder=Archive&page=1&size=60&action=refresh&nav=1".equals(pagedFolders.get(3).get("href"));
        assert String.valueOf(MailServlet.folderGroups(List.of(
                new ImapMailbox.FolderInfo("Trash", "Papelera", "", "Trash", 0, 0, 3)), "", 20)
                .get(0).get("className")).contains("mail-folder-trash");
        List<Map<String, Object>> folderMenus = MailServlet.folderMenus(List.of(
                new ImapMailbox.FolderInfo("INBOX", "Entrada", "", "INBOX", 0, 0, 1),
                new ImapMailbox.FolderInfo("Sent", "Enviados", "", "Sent", 0, 0, 4),
                new ImapMailbox.FolderInfo("Archive", "Archivo", "", "Archive", 0, 0, 50)), "Archive", 60);
        assert "Correo".equals(folderMenus.get(0).get("label"));
        assert "Carpetas personales".equals(folderMenus.get(1).get("label"));
        assert Boolean.TRUE.equals(folderMenus.get(1).get("open"));
        List<Map<String, Object>> deepFolders = MailServlet.folderGroups(List.of(
                new ImapMailbox.FolderInfo("Clientes", "Clientes", "", "Clientes", 0, 0, 3),
                new ImapMailbox.FolderInfo("Clientes.Activos", "Activos", "Clientes", "Clientes", 1, 0, 2),
                new ImapMailbox.FolderInfo("Clientes.Activos.VIP", "VIP", "Clientes.Activos", "Clientes", 2, 0, 1)),
                "", 20);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> deepChildren = (List<Map<String, Object>>) deepFolders.get(0).get("children");
        assert deepChildren.size() == 2;
        assert "Activos".equals(deepChildren.get(0).get("label"));
        assert String.valueOf(deepChildren.get(1).get("className")).contains("mail-folder-depth-3");
        assert !MailServlet.folderMenus(List.of(), "INBOX", 20).isEmpty();
        assert deepChildren.get(1).get("href").toString().endsWith("&action=refresh&nav=1");
        boolean rejectedUid = false;
        try { MailServlet.uids(new String[]{"0"}); }
        catch (IllegalArgumentException expected) { rejectedUid = true; }
        assert rejectedUid;
        assert "/home/softgatorcom/jperez".equals(MailServlet.linuxHome("jperez", "jperez@soft-gator.com"));
        boolean rejectedLinuxUser = false;
        try { MailServlet.linuxHome("JPerez;", "jperez@soft-gator.com"); }
        catch (IllegalArgumentException expected) { rejectedLinuxUser = true; }
        assert rejectedLinuxUser;

        Map<String, Object> model = new HashMap<>();
        for (String key : new String[]{"challenge", "codeChallenge", "mobileChallenge", "factorChoice", "mobileRetryAvailable", "phoneCorrection", "composeView", "mailboxView", "messageView", "mailContent", "empty",
                "hasMessages", "pending", "error", "loggedOut", "noticeVisible", "sendNotice", "mailHtml",
                "originalHtmlAvailable",
                "configurationAvailable", "configurationAdminAvailable", "configurationUsersView",
                "configurationContactsView", "configurationFiltersView", "configurationFoldersView",
                "configurationOptionsView", "calendarView",
                "dashboardView", "eventsAvailable", "eventFormView", "eventCreated", "eventUpdated", "eventSyncFailed",
                "eventCanComplete", "eventCompleted", "eventCompletedState",
                "invitationAvailable", "invitationCanReply", "invitationCancelled", "invitationReplyNotice",
                "invitationSyncFailed", "smsAdminAvailable", "userAdminNotice", "filterNotice",
                "filterRulesAvailable", "spamGlobalNotice"}) model.put(key, true);
        model.put("invitationCannotReply", false);
        model.put("smsAuthenticationEnabled", true);
        model.put("configurationOptionsClass", "active");
        model.put("mailText", false);
        model.put("passwordReset", true);
        model.put("temporaryPassword", "Abcd_1234-Efgh_5678-Ijkl");
        model.put("userAdminMessage", "Teléfono agregado");
        model.put("spamGlobalMessage", "example.com se marcó como spam global");
        model.put("filterNoticeMessage", "Filtros programados");
        model.put("body", "<script>parent.alert('bad')</script>");
        model.put("originalHtml", "<script>alert('original')</script><p>Hola</p>");
        model.put("htmlContentHref", "mail?action=htmlContent&folder=INBOX&uid=1");
        model.put("messageHeaders", ImapMailbox.headers(headerMessage));
        model.put("contextPath", "/gator-mail");
        model.put("layoutClass", "mail-workspace");
        model.put("contentClass", "mail-content");
        model.put("sessionActive", true);
        model.put("logoutTitle", "Sesión cerrada correctamente");
        model.put("logoutCopy", "Tu sesión de Gator Mail terminó de forma segura.");
        model.put("mailbox", "<user@example.com>");
        model.put("accountHref", "/gator-mail/oauth/password");
        model.put("folderMenus", folderMenus);
        model.put("signatureAvailable", true);
        model.put("selectedFolder", "INBOX");
        model.put("folderActionsDisabled", true);
        model.put("csrf", "csrf-token");
        model.put("composeTo", "");
        model.put("composeCc", "");
        model.put("composeBcc", "");
        model.put("composeSubject", "");
        model.put("composeBody", "");
        model.put("invitationTitle", "Reunión de proyecto");
        model.put("invitationOrganizer", "organizer@example.com");
        model.put("invitationLocation", "Sala 1");
        model.put("invitationDescription", "Agenda completa");
        model.put("invitationDescriptionAvailable", true);
        model.put("invitationAttendees", "user@example.com");
        model.put("invitationAttendeesAvailable", true);
        model.put("invitationTimezone", "UTC");
        model.put("invitationStatus", "CONFIRMED");
        model.put("invitationLink", "https://example.com/reunion");
        model.put("invitationLinkAvailable", true);
        model.put("invitationMethod", "REQUEST");
        model.put("invitationSequence", 2);
        model.put("invitationEventUid", "demo@example.com");
        model.put("invitationStart", "24/07/2026 10:00");
        model.put("invitationEnd", "24/07/2026 11:00");
        model.put("invitationFolder", "INBOX");
        model.put("invitationUid", "1");
        model.put("invitationReplyLabel", "Aceptaste esta invitación.");
        model.put("composeTitle", "Responder");
        model.put("composeCancelHref", "mail?folder=INBOX&uid=1");
        model.put("contactsAvailable", true);
        model.put("contactsEmpty", true);
        model.put("contacts", List.of(Map.of("name", "Contacto Uno", "email", "uno@example.com")));
        model.put("contactName", "Proveedor");
        model.put("contactEmail", "facturas@example.com");
        model.put("configurationOpen", true);
        model.put("mailOpen", true);
        model.put("mailFoldersMenu", true);
        model.put("mailNavigationOnly", true);
        model.put("configurationUsersClass", "active");
        model.put("configurationContactsClass", "");
        model.put("configurationFiltersClass", "");
        model.put("configurationFoldersClass", "");
        model.put("calendarClass", "active");
        model.put("eventsEmpty", false);
        model.put("mailTotal", 12);
        model.put("mailUnread", 5);
        model.put("mailRead", 7);
        model.put("recentSendersAvailable", true);
        model.put("recentSendersEmpty", false);
        model.put("recentSendersCount", 1);
        model.put("recentSenders", List.of(Map.of("sender", "reciente@example.com", "count", 4, "max", 4)));
        model.put("historicSendersAvailable", true);
        model.put("historicSendersEmpty", false);
        model.put("historicSendersCount", 1);
        model.put("historicSenders", List.of(Map.of("sender", "historico@example.com", "count", 12, "max", 12)));
        model.put("calendarMonth", "Julio 2026");
        model.put("calendarPrevious", "mail?action=calendar&month=2026-06");
        model.put("calendarNext", "mail?action=calendar&month=2026-08");
        model.put("eventOrganizer", "usuario@example.com");
        model.put("eventStatus", "Activo");
        model.put("eventFormTitle", "Actualizar evento");
        model.put("eventSubmitLabel", "Guardar cambios");
        model.put("eventId", "7dc5dfc8-756b-4d35-b6db-dba287f46d71");
        model.put("eventSummary", "Evento Uno");
        model.put("eventDescription", "Descripción");
        model.put("eventPlace", "Oficina");
        model.put("eventGuests", "uno@example.com");
        model.put("eventTags", "seguimiento");
        model.put("eventLink", "https://example.com/evento");
        model.put("eventLinkAvailable", true);
        model.put("eventReadOnlyView", false);
        model.put("eventStart", "2026-07-21T10:00");
        model.put("eventEnd", "2026-07-21T11:00");
        model.put("eventTimezone", "America/Mexico_City");
        model.put("calendarDays", List.of(Map.of("number", 21, "className", "is-today",
                "events", List.of(Map.of("summary", "Evento Uno", "description", "Descripción",
                        "time", "10:00", "statusClass", "is-on-time")))));
        model.put("eventsCount", 1);
        model.put("events", List.of(Map.of("summary", "Evento Uno", "description", "Descripción",
                "place", "Oficina", "startDate", "21/07/2026", "startTime", "10:00",
                "status", "A tiempo", "statusClass", "is-on-time")));
        model.put("configurationUsers", List.of(Map.ofEntries(
                Map.entry("id", "usuario"), Map.entry("name", "Usuario Uno"),
                Map.entry("email", "usuario@example.com"), Map.entry("enabled", true), Map.entry("identityLinked", true), Map.entry("centralIdentity", true),
                Map.entry("phone", "+525512345678"), Map.entry("safeListed", true),
                Map.entry("sessionTimeoutMinutes", 180), Map.entry("status", "Activo"),
                Map.entry("toggleLabel", "Desactivar"), Map.entry("deleteAvailable", true),
                Map.entry("deleteTargets", List.of(Map.of("value", "revision", "label", "Revisión"))))));
        model.put("identityOperationPending", true);
        model.put("configurationUserCount", 1);
        model.put("configurationActiveUserCount", 1);
        model.put("configurationContacts", List.of(Map.of("id", "contacto", "name", "Contacto Uno",
                "email", "uno@example.com", "owner", "usuario", "group", "2")));
        List<Map<String, Object>> filterFields = List.of(
                Map.of("value", "FROM", "label", "Remitente", "selected", true));
        List<Map<String, Object>> filterOperators = List.of(
                Map.of("value", "CONTAINS", "label", "Contiene", "selected", true));
        List<Map<String, Object>> filterHeaders = List.of(
                Map.of("value", "From", "label", "Remitente", "selected", false),
                Map.of("value", "To", "label", "Destinatario", "selected", false),
                Map.of("value", "X-Spam-Flag", "label", "Detección de spam", "selected", true),
                Map.of("value", "Authentication-Results", "label", "Resultado de autenticación", "selected", false));
        List<Map<String, Object>> filterDestinations = List.of(
                Map.of("value", "Archivo", "label", "Archivo", "selected", true));
        model.put("filterDestinationAvailable", true);
        model.put("filterPreset", false);
        model.put("filterRulesView", true);
        model.put("filterSpamView", true);
        model.put("filterActivityView", true);
        model.put("filterTab", "rules");
        model.put("filterRulesEmpty", false);
        model.put("filterAuditEmpty", false);
        model.put("filterErrorAvailable", false);
        model.put("filterFields", filterFields);
        model.put("filterOperators", filterOperators);
        model.put("filterHeaders", filterHeaders);
        model.put("filterDestinations", filterDestinations);
        model.put("filterStatus", "IDLE");
        model.put("filterLastUid", 42);
        model.put("filterHeartbeat", "2026-07-24 10:00:00");
        model.put("filterRetries", 0);
        model.put("filterRules", List.of(Map.of("id", 1, "name", "Facturas", "priority", 100,
                "enabled", true, "value", "factura", "fields", filterFields,
                "operators", filterOperators, "headers", filterHeaders, "destinations", filterDestinations)));
        model.put("globalSpamAvailable", true);
        model.put("globalSpamEmpty", false);
        model.put("globalSpam", List.of(Map.of("id", 9, "scope", "Dominio", "value", "example.com",
                "actor", "admin@example.com", "date", "2026-08-20 10:00:00",
                "status", "Revisando 2 buzones")));
        model.put("filterAudit", List.of(Map.of("uid", 42, "rule", "Facturas", "destination", "Archivo",
                "status", "MOVIDO", "attempt", 1, "date", "2026-07-24 10:00:00", "detail", "")));
        model.put("configurationFoldersEmpty", false);
        model.put("configurationFolders", List.of(Map.of("name", "Archivo", "label", "Archivo", "messages", 3)));
        model.put("attachmentsAvailable", true);
        model.put("attachments", List.of(Map.of("name", "documento.pdf", "size", "10 KB", "href", "mail?action=attachment")));
        model.put("composeAttachmentsAvailable", true);
        model.put("composeAttachments", List.of(Map.of("name", "documento.pdf", "size", "10 KB", "part", "2",
                "href", "mail?action=attachment&folder=INBOX&uid=1&part=2")));
        model.put("composeSourceFolder", "INBOX");
        model.put("composeSourceUid", "1");
        model.put("messageUid", "1");
        model.put("cc", "copia@example.com");
        model.put("replyHref", "mail?action=reply&uid=1");
        model.put("replyAllHref", "mail?action=replyAll&uid=1");
        model.put("forwardHref", "mail?action=forward&uid=1");
        model.put("printHref", "mail?action=print&folder=INBOX&uid=1");
        model.put("filterFromAvailable", true);
        model.put("filterHref", "mail?action=settings&section=filters&sender=facturas%40example.com");
        model.put("composeAction", true);
        model.put("query", "urgente");
        model.put("emptyText", "No se encontraron mensajes.");
        model.put("page", 1);
        model.put("pageSize", 20);
        model.put("pageSummary", "Por página · 1 mensajes");
        model.put("hasPrevious", false);
        model.put("hasNext", false);
        model.put("pageSizes", List.of(Map.of("label", 20, "href", "mail?size=20", "className", "active")));
        model.put("messages", List.of(Map.ofEntries(Map.entry("href", "mail?uid=1"), Map.entry("from", "Equipo"),
                Map.entry("subject", "Hola"), Map.entry("sent", "Hoy"), Map.entry("uid", 1L),
                Map.entry("folder", "INBOX"), Map.entry("state", "No leído"), Map.entry("stateClass", "is-unread"),
                Map.entry("icon", "fa-envelope"), Map.entry("contactName", "Equipo"),
                Map.entry("contactEmail", "equipo@example.com"))));
        model.put("eventsPagination", true);
        MailServlet.workspace(model);
        model.put("mailNavigation", true);
        try {
            String html = new GatorJsonView().renderResource("gator-mail/screens/mail.json", model);
            assert html.contains("Sesión cerrada");
            assert html.contains("/gator-mail/css/gator-mail.css?v=267ac1fb3ee5");
            assert html.contains("/elib/js/sweetalert2.all.min.js");
            assert html.contains("/gator-mail/js/gator-mail.js?v=85cffd991017");
            assert html.contains("spinner-border");
            assert html.contains("mail-mobile-status");
            assert html.contains("name=\"format\" value=\"json\"");
            assert html.contains("value=\"cancelMobile\"");
            assert html.contains("value=\"retryMobile\"");
            assert html.contains("Elige cómo continuar");
            assert html.contains("Nueva subcarpeta");
            assert html.contains("href=\"/gator-mail/oauth/password\"");
            assert html.contains("fontawesome-pro-7.1.0-web/css/all.min.css");
            assert html.contains("&lt;user@example.com&gt;");
            assert html.contains("pattern=\"[A-Za-z0-9]{8,12}\"");
            assert html.contains("maxlength=\"12\"");
            assert html.contains("sandbox=\"allow-popups allow-popups-to-escape-sandbox\"");
            assert html.contains("src=\"mail?action=htmlContent&amp;folder=INBOX&amp;uid=1\"");
            assert !html.contains("srcdoc=");
            assert html.contains("Ver HTML original");
            assert html.contains(">Crear filtro</span>");
            assert html.contains("&lt;script&gt;alert(&#39;original&#39;)&lt;/script&gt;&lt;p&gt;Hola&lt;/p&gt;");
            assert !html.contains("<script>alert('original')</script>");
            assert html.contains("mail-compose-body");
            assert html.contains("id=\"mail-html-editor\"");
            assert html.contains("contenteditable=\"true\"");
            assert html.contains("name=\"format\"");
            assert html.contains("id=\"mail-format-html\"");
            assert html.contains(">HTML</button>");
            assert html.contains("name=\"format\" value=\"html\"");
            assert html.contains("placeholder=\"Escribe tu mensaje con Markdown…\"");
            assert html.indexOf("id=\"mail-format-html\"") < html.indexOf("id=\"mail-format-markdown\"");
            assert html.contains("data-md=\"link\"");
            assert html.contains("data-md=\"table\"");
            assert html.contains("id=\"mail-insert-image\"");
            assert html.contains("class=\"mail-compose-form\" method=\"post\" action=\"/gator-mail/mail\"");
            assert html.contains("enctype=\"multipart/form-data\"");
            assert html.contains("name=\"attachments\"");
            assert html.contains("Adjuntar archivos (ZIP, TAR y otros)");
            assert html.contains("Insertar imágenes");
            assert html.contains("name=\"images\"");
            assert html.contains("name=\"sourceFolder\" value=\"INBOX\"");
            assert html.contains("name=\"sourceUid\" value=\"1\"");
            assert html.contains("Adjuntos conservados");
            assert html.contains("name=\"sourceAttachment\" value=\"2\" checked");
            assert html.contains("title=\"Abrir documento.pdf\"");
            assert html.contains("documento.pdf");
            assert html.contains("title=\"Descargar documento.pdf\"");
            assert html.contains("Reunión de proyecto");
            assert html.contains("Agenda completa");
            assert html.contains("https://example.com/reunion");
            assert html.contains("demo@example.com");
            assert html.contains("value=\"inviteReply\"");
            assert html.contains("value=\"accepted\"");
            assert html.contains("Aceptaste esta invitación.");
            assert html.contains("Sesión cerrada correctamente");
            assert html.contains(">Responder a todos</span>");
            assert html.contains(">Reenviar</span>");
            assert html.contains("id=\"mail-print-message\"");
            assert html.contains(">Imprimir</span>");
            assert html.contains("href=\"mail?action=print&amp;folder=INBOX&amp;uid=1\" target=\"_blank\" rel=\"noopener noreferrer\"");
            assert html.contains("class=\"mail-message-delete-form\"");
            assert html.contains(">Eliminar</span>");
            assert html.contains("Guardar borrador");
            assert html.contains("value=\"sendMessage\"");
            assert html.contains(">Enviar</span>");
            assert html.contains("name=\"cc\"");
            assert html.contains("name=\"bcc\"");
            assert html.contains("data-contact-email=\"uno@example.com\"");
            assert html.contains("No hay contactos disponibles. Agrégalos en Configuración &gt; Contactos.");
            assert html.contains(">Contactos</span>");
            assert html.contains(">Configuración</span>");
            assert html.contains(">Filtros de correo</span>");
            assert html.contains(">Mis carpetas</span>");
            assert html.contains("value=\"filterSave\"");
            assert html.indexOf("id=\"mail-new-filter\"") < html.indexOf("class=\"mail-filter-tabs\"");
            assert html.contains("name=\"listQuery\"");
            assert html.contains("name=\"listSize\"");
            assert html.contains("aria-label=\"Páginas del listado\"");
            assert html.contains("value=\"spamGlobalDelete\"");
            assert html.contains("Revisando 2 buzones");
            assert html.contains(">Desbloquear</button>");
            assert html.contains("value=\"X-Spam-Flag\" selected");
            assert html.contains("value=\"From\">Remitente</option>");
            assert html.contains("value=\"To\">Destinatario</option>");
            assert html.contains(">Detección de spam</option>");
            assert html.contains("value=\"Authentication-Results\"");
            assert html.contains(">Resultado de autenticación</option>");
            assert html.contains("Facturas");
            assert html.contains("Última revisión: 2026-07-24 10:00:00");
            assert html.contains("value=\"folderCreate\"");
            assert html.contains("3 mensajes");
            assert html.contains(">Correo</span>");
            assert html.contains(">Carpetas personales</span>");
            assert html.contains("href=\"/gator-mail/mail?folder=INBOX\"");
            assert html.contains("class=\"mail-folder");
            assert html.contains(">Calendario</span>");
            assert html.contains(">Evento Uno</a>");
            assert html.contains("Próximos eventos");
            assert html.contains("Tu día, en orden.");
            assert html.contains("Para revisar");
            assert html.contains("Quién te escribe");
            assert html.split("class=\"gm-card gm-stat\"", -1).length - 1 == 4;
            assert html.contains("id=\"mail-dashboard-events\"");
            assert html.contains("id=\"mail-events-page-size\"");
            assert html.contains(">Anterior</button>");
            assert html.contains(">Mensajes en Entrada</small>");
            assert html.contains("Últimos 7 días");
            assert html.contains("reciente@example.com");
            assert html.contains("Histórico");
            assert html.contains("historico@example.com");
            assert html.contains("class=\"gm-meter\" value=\"12\" max=\"12\"");
            assert html.contains(">Julio 2026</h1>");
            assert html.contains("value=\"eventSave\"");
            assert html.contains("value=\"eventComplete\"");
            assert html.contains(">Marcar como concluido</span>");
            assert html.contains("class=\"mail-event-form\" method=\"post\" action=\"/gator-mail/mail\"");
            assert html.contains("name=\"guests\"");
            assert html.contains("data-contact-target=\"mail-event-guests\"");
            assert html.contains("value=\"7dc5dfc8-756b-4d35-b6db-dba287f46d71\"");
            assert html.contains("event.ics");
            assert html.contains("no pudo sincronizarse con el calendario externo");
            assert html.contains("class=\"mail-agenda-day is-today\"");
            assert html.contains("value=\"userSave\"");
            assert html.contains("value=\"userCreate\"");
            assert html.contains("Directorio de usuarios");
            assert html.contains("1 activos de 1 usuarios");
            assert html.contains("mail-recipient-input");
            assert html.contains("value=\"userReset\"");
            assert html.contains("value=\"userGrant\"");
            assert html.contains("value=\"userStatus\"");
            assert html.contains("Conceder acceso a esta aplicación");
            assert html.contains("Retirar buzón");
            assert html.contains("name=\"phone\"");
            assert html.contains("name=\"sessionTimeoutMinutes\"");
            assert html.contains("value=\"+525512345678\"");
            assert html.contains("value=\"userSafeList\"");
            assert html.contains(">En Global Safe List</span>");
            assert html.contains("value=\"userDelete\"");
            assert html.contains("value=\"revision\"");
            assert html.contains("class=\"form-select form-select-sm\" name=\"destination\">");
            assert !html.contains("data-user=");
            assert html.contains("class=\"mail-admin-row mail-admin-user\" method=\"post\" action=\"/gator-mail/mail\"");
            assert html.contains("Contraseña temporal: Abcd_1234-Efgh_5678-Ijkl");
            assert html.contains("value=\"contactSave\"");
            assert html.contains("class=\"mail-admin-row mail-admin-contact mail-admin-new\" method=\"post\" action=\"/gator-mail/mail\"");
            assert html.contains("data-message-uid=\"1\"");
            assert html.contains("mail-message-row is-unread");
            assert html.contains("class=\"d-none mail-swal mail-swal-success\"");
            assert html.contains("id=\"mail-select-all\"");
            assert html.contains("value=\"messageDelete\"");
            assert html.contains("id=\"mail-folder-menu\"");
            assert html.contains("id=\"mail-contact-menu\"");
            assert html.contains("id=\"mail-spam-address\"");
            assert html.contains("id=\"mail-spam-domain\"");
            assert html.contains("Spam global actualizado");
            assert html.contains("data-contact-email=\"equipo@example.com\"");
            assert html.contains("value=\"urgente\"");
            assert html.contains("class=\"pager\"");
            assert html.contains("id=\"limit\"");
            assert html.contains("class=\"bulk\"");
            assert html.contains("form=\"mail-bulk-form\"");
            assert html.contains("Por página");
            assert html.contains("gm-account-password");
            assert html.contains("type=\"search\"");
            assert html.contains("Opciones de usuario");
            assert html.contains("Firma del usuario");
            assert html.contains("id=\"mail-signature-form\"");
            assert html.contains("value=\"signatureSave\"");
            assert html.contains("value=\"signatureDelete\"");
            assert html.contains("name=\"includeSignature\" checked");
            assert html.contains("mail?action=signatureImage");
            assert html.contains("Solicitar clave por SMS al iniciar sesión");
            assert html.contains("value=\"optionsSave\"");
            assert html.contains("title=\"Redactar correo\"");
            assert !html.contains("mail-layout");
            assert !html.contains("mail-main");
            assert html.contains("mail-theme-choice");
            assert html.contains("value=\"blue\"");
            assert html.contains("value=\"green\"");
            assert html.contains("id=\"mail-list-panel\"");
            assert html.contains("id=\"mail-bulk-form\" method=\"post\" action=\"/gator-mail/mail\"");
            assert html.contains("id=\"mail-reader-panel\"");
            assert html.contains("Ver encabezados");
            assert html.contains("id=\"mail-message-headers\"");
            assert html.contains("Received: from relay.example");
            assert html.contains("Received: from sender.example");
            assert html.contains("&lt;script&gt;alert(");
            assert !html.contains("<script>alert('header')</script>");
            assert !html.contains("Private body");
            assert html.contains("id=\"mail-account-key\"");
            assert html.contains("id=\"preferences\"");
            assert html.contains("softgator-v04.png");
            assert html.contains("mail-v04.css");
            assert html.contains("mail-v04.js");
            assert html.contains("mail-filtros-v05.css");
            for (String field : byField.keySet()) assert html.contains("name=\"" + field + "\"");
            assert html.contains("data-mode=\"c\"");
            assert html.contains("id=\"v-filter\"");
            assert html.contains("data-do=\"move\"");
            assert html.contains("data-do=\"star\"");
            if (args.length == 1) writeUiFixtures(model, java.nio.file.Path.of(args[0]));
            model.put("eventFormView", false);
            model.put("eventReadOnlyView", true);
            String readOnlyEvent = new GatorJsonView().renderResource("gator-mail/screens/mail.json", model);
            assert readOnlyEvent.contains("Calendario · Solo lectura");
            assert readOnlyEvent.contains(">Invitados</dt>");
            assert !readOnlyEvent.contains("value=\"eventSave\"");
            model.put("configurationAdminAvailable", false);
            String regularUser = new GatorJsonView().renderResource("gator-mail/screens/mail.json", model);
            assert regularUser.contains(">Contactos</span>");
            assert regularUser.contains("value=\"contactSave\"");
            assert !regularUser.contains(">Usuario propietario</small>");
            model.put("smsAdminAvailable", false);
            String withoutSms = new GatorJsonView().renderResource("gator-mail/screens/mail.json", model);
            assert !withoutSms.contains("value=\"userSafeList\"");
            assert !withoutSms.contains("value=\"+525512345678\"");
            Map<String, Object> mobileModel = new HashMap<>(model);
            mobileModel.put("challenge", true);
            mobileModel.put("mobileChallenge", true);
            mobileModel.put("codeChallenge", false);
            mobileModel.put("phoneCorrection", false);
            mobileModel.put("resendChallenge", false);
            mobileModel.put("noticeVisible", false);
            mobileModel.put("token", "mobile-token");
            String mobileChallenge = new GatorJsonView().renderResource("gator-mail/screens/mail.json", mobileModel);
            assert mobileChallenge.contains("id=\"mail-mobile-challenge\"");
            assert mobileChallenge.contains("class=\"spinner-border\"");
            assert mobileChallenge.contains("Esperando autorización en Gator Mobile…");
            assert mobileChallenge.contains("name=\"format\" value=\"json\"");
            assert mobileChallenge.contains("name=\"action\" value=\"cancelMobile\"");
            assert mobileChallenge.contains("Cancelar y usar SMS");
            assert !mobileChallenge.contains("Comprobar autorización");
            mobileModel.put("mobileChallenge", false);
            mobileModel.put("factorChoice", true);
            mobileModel.put("mobileRetryAvailable", true);
            mobileModel.put("resendChallenge", true);
            String factorChoice = new GatorJsonView().renderResource("gator-mail/screens/mail.json", mobileModel);
            assert factorChoice.contains("Elige cómo continuar");
            assert factorChoice.contains("name=\"action\" value=\"retryMobile\"");
            assert factorChoice.contains("Intentar autorización en el iPhone");
            assert factorChoice.contains("name=\"action\" value=\"resend\"");
            assert factorChoice.contains("Enviar clave por SMS");
            model.put("logoutTitle", "Tu sesión expiró");
            model.put("logoutCopy", "Por seguridad terminamos la sesión.");
            String expired = new GatorJsonView().renderResource("gator-mail/screens/mail.json", model);
            assert expired.contains("Tu sesión expiró");
            assert expired.contains("Por seguridad terminamos la sesión.");
        } catch (Exception error) {
            throw new AssertionError(error);
        }
        Map<String, String> responseHeaders = new java.util.HashMap<>();
        var testResponse = (jakarta.servlet.http.HttpServletResponse) java.lang.reflect.Proxy.newProxyInstance(
                AccessCodeSelfCheck.class.getClassLoader(), new Class<?>[]{jakarta.servlet.http.HttpServletResponse.class},
                (proxy, method, values) -> {
                    if (method.getName().equals("setHeader")) responseHeaders.put((String) values[0], (String) values[1]);
                    return null;
                });
        MailServlet.prepare(testResponse);
        Map<String, List<String>> policy = new java.util.HashMap<>();
        for (String directive : responseHeaders.get("Content-Security-Policy").split(";")) {
            List<String> tokens = List.of(directive.trim().split("\\s+"));
            policy.put(tokens.getFirst(), tokens.subList(1, tokens.size()));
        }
        assert policy.getOrDefault("img-src", policy.get("default-src")).contains("data:")
                : "El lector hereda una CSP que bloquea las firmas incrustadas";
        assert policy.get("default-src").equals(List.of("'self'"));
        assert policy.get("script-src").equals(List.of("'self'"));
        MailServlet.prepareHtmlContent(testResponse);
        String contentPolicy = responseHeaders.get("Content-Security-Policy");
        assert contentPolicy.contains("style-src 'unsafe-inline'");
        assert contentPolicy.contains("img-src 'self' data:");
        assert contentPolicy.contains("script-src 'none'") && contentPolicy.contains("form-action 'none'");
        assert contentPolicy.contains("sandbox") && !contentPolicy.contains("allow-same-origin");
        assert responseHeaders.get("Referrer-Policy").equals("no-referrer");
        String source = "https://images.example/banner.png?token=a&b=c";
        String imageLink = MailServlet.imageSource("/gator-mail", source);
        Map<String, String> imageParameters = new HashMap<>();
        for (String parameter : java.net.URI.create(imageLink).getRawQuery().split("&")) {
            String[] pair = parameter.split("=", 2);
            imageParameters.put(pair[0], java.net.URLDecoder.decode(pair[1], java.nio.charset.StandardCharsets.UTF_8));
        }
        assert MailServlet.validImageLink(source, imageParameters.get("expires"), imageParameters.get("signature"));
        assert !MailServlet.validImageLink(source + "x", imageParameters.get("expires"), imageParameters.get("signature"));
        assert !MailServlet.validImageLink(source, "0", imageParameters.get("signature"));
        assert MailServlet.imageSource("/gator-mail", "javascript:alert(1)").isEmpty();
        assert MailServlet.imageSource("/gator-mail", "data:image/svg+xml;base64,PHN2Zy8+").isEmpty();
        String print = MailServlet.printDocument("/gator-mail", new ImapMailbox.Mail(
                "autor@example.com", "autor@example.com", "destino@example.com", "copia@example.com",
                "Asunto de impresión", Instant.parse("2026-08-05T15:00:00Z"),
                "<p style=\"color:#123456\">Contenido completo</p>", "Contenido completo", "", "", true,
                List.of(new ImapMailbox.Attachment("2", "documento.pdf", "application/pdf", 1024)), null, false));
        assert print.contains("Asunto de impresión");
        assert print.contains("autor@example.com");
        assert print.contains("destino@example.com");
        assert print.contains("copia@example.com");
        assert print.contains("Contenido completo");
        assert print.contains("documento.pdf");
        assert print.contains("gator-mail-print.css?v=1");
    }
    private static void writeUiFixtures(Map<String, Object> original, java.nio.file.Path directory) throws Exception {
        java.nio.file.Files.createDirectories(directory);
        MailHtmlSelfCheck.writeFixture(directory);
        Map<String, List<String>> screens = Map.ofEntries(
                Map.entry("inbox", List.of("mailboxView")),
                Map.entry("sent", List.of("mailboxView")),
                Map.entry("message", List.of("mailboxView", "messageView")),
                Map.entry("preview", List.of("mailboxView", "messageView")),
                Map.entry("compose", List.of("composeView")),
                Map.entry("dashboard", List.of("dashboardView")),
                Map.entry("calendar", List.of("calendarView")),
                Map.entry("event", List.of("eventFormView")),
                Map.entry("contacts", List.of("configurationContactsView")),
                Map.entry("users", List.of("configurationUsersView")),
                Map.entry("filters", List.of("configurationFiltersView")),
                Map.entry("folders", List.of("configurationFoldersView")),
                Map.entry("options", List.of("configurationOptionsView")),
                Map.entry("challenge", List.of("challenge", "codeChallenge")),
                Map.entry("logout", List.of("loggedOut")));
        for (var screen : screens.entrySet()) {
            Map<String, Object> sample = new HashMap<>(original);
            sample.replaceAll((key, value) -> key.endsWith("View") || List.of("challenge", "codeChallenge",
                    "mobileChallenge", "factorChoice", "phoneCorrection", "loggedOut", "pending", "error").contains(key)
                    ? false : value);
            screen.getValue().forEach(key -> sample.put(key, true));
            if ("filters".equals(screen.getKey())) {
                sample.put("filterRulesView", true);
                sample.put("filterRulesTabClass", "active");
                filterFixture(sample, "rules", "", "1", "10");
            }
            boolean authenticated = !List.of("challenge", "logout").contains(screen.getKey());
            sample.put("mailContent", authenticated);
            sample.put("loadDetails", screen.getValue().contains("messageView"));
            sample.put("contentClass", authenticated ? "mail-content" : "container py-4");
            sample.put("layoutClass", authenticated ? "mail-workspace" : "container-fluid");
            sample.put("empty", false);
            sample.put("userAdminNotice", false);
            sample.put("passwordReset", false);
            sample.put("signatureAvailable", false);
            sample.put("signatureSaved", false);
            sample.put("senderName", "Mariana López");
            sample.put("senderAddress", "<mariana@example.com>");
            sample.put("senderInitials", "ML");
            sample.put("shortDate", "Hoy, 10:42");
            sample.put("correspondentLabel", "Remitente");
            sample.put("visibleRange", "1–20 de 43");
            sample.put("pages", List.of(Map.of("page",1,"css","active","href","mail?page=1")));
            sample.put("invitationAvailable",false);
            sample.put("mailHtml", false);
            sample.put("mailText", true);
            sample.put("originalHtmlAvailable",false);
            sample.put("configurationFiltersClass", "filters".equals(screen.getKey()) ? "active" : "");
            sample.put("sendNotice", false);
            sample.put("spamGlobalNotice", false);
            sample.put("filterNotice", false);
            sample.put("eventCreated", false);
            sample.put("eventUpdated", false);
            sample.put("eventCompleted", false);
            sample.put("eventSyncFailed", false);
            sample.put("mailNavigationOnly", false);
            sample.put("configurationOptionsClass", "options".equals(screen.getKey()) ? "active" : "");
            sample.put("configurationUsersClass", "users".equals(screen.getKey()) ? "active" : "");
            sample.put("calendarClass", "");
            sample.put("folderLabel", "Entrada");
            sample.put("subject", "Propuesta comercial · revisión final");
            sample.put("from", "Mariana López <mariana@example.com>");
            sample.put("to", "Alex Campos <demo@example.com>");
            sample.put("sent", "09/09/2026 10:42");
            sample.put("body", "<p>Hola, Alex:</p><p>Te comparto la versión actualizada para nuestra reunión.</p><p>Gracias por tus comentarios.<br>Mariana</p>");
            sample.put("query", "");
            sample.put("folderMenus", MailServlet.folderMenus(List.of(
                new ImapMailbox.FolderInfo("INBOX", "Entrada", "", "INBOX", 0, 3, 5),
                new ImapMailbox.FolderInfo("Sent", "Enviados", "", "Sent", 0, 0, 0),
                new ImapMailbox.FolderInfo("Drafts", "Borradores", "", "Drafts", 0, 1, 1),
                new ImapMailbox.FolderInfo("Spam", "Spam", "", "Spam", 0, 0, 0),
                new ImapMailbox.FolderInfo("Trash", "Papelera", "", "Trash", 0, 0, 0)), "INBOX", 60));
            sample.put("accountName", "Alex Campos");
            sample.put("accountInitials", "AC");
            sample.put("dashboardDate", "Miércoles 9 de septiembre de 2026");
            sample.put("dashboardMonth", "Septiembre de 2026");
            sample.put("mailTotal", 5);
            sample.put("mailUnread", 3);
            sample.put("mailRead", 2);
            sample.put("eventsCount", 3);
            sample.put("eventsPagination", false);
            sample.put("eventsEmpty", false);
            sample.put("reviewEmpty", false);
            sample.put("events", List.of(
                Map.of("startDate", "10 SEP", "startTime", "11:00", "summary", "Coordinación de proyecto", "place", "Sala Norte", "status", "Por confirmar", "statusClass", "is-next", "href", "mail?action=eventOpen&id=1"),
                Map.of("startDate", "15 SEP", "startTime", "09:30", "summary", "Revisión de entregables", "place", "Videollamada", "status", "Organizas", "statusClass", "is-done", "href", "mail?action=eventOpen&id=2"),
                Map.of("startDate", "24 SEP", "startTime", "16:00", "summary", "Cierre de septiembre", "place", "Sala principal", "status", "Organizas", "statusClass", "is-done", "href", "mail?action=eventOpen&id=3")));
            sample.put("reviewMessages", List.of(
                Map.of("from", "Mariana López", "subject", "Propuesta comercial · revisión final", "sent", "10:42", "href", "mail?folder=INBOX&uid=1"),
                Map.of("from", "Diego Torres", "subject", "Invitación: coordinación de proyecto", "sent", "10:18", "href", "mail?folder=INBOX&uid=2"),
                Map.of("from", "Facturación", "subject", "Documentación de septiembre", "sent", "09:35", "href", "mail?folder=INBOX&uid=3")));
            List<Map<String, Object>> people = List.of(
                Map.of("sender", "Mariana López", "initials", "ML", "count", 1, "max", 1),
                Map.of("sender", "Diego Torres", "initials", "DT", "count", 1, "max", 1),
                Map.of("sender", "Facturación", "initials", "F", "count", 1, "max", 1),
                Map.of("sender", "Lucía Méndez", "initials", "LM", "count", 1, "max", 1));
            sample.put("recentSenders", people);
            sample.put("historicSenders", people);
            sample.put("mailbox", "demo@example.com");
            sample.put("sessionActive", true);
            if ("sent".equals(screen.getKey())) {
                sample.put("selectedFolder", "Sent");
                sample.put("folderLabel", "Enviados");
                sample.put("messages", List.of(Map.ofEntries(
                        Map.entry("href", "mail?folder=Sent&uid=7"), Map.entry("uid", 7L),
                        Map.entry("folder", "Sent"), Map.entry("subject", "Propuesta anual"),
                        Map.entry("from", "Para: Ana <ana@cliente.test> · CC: equipo@copias.test · CCO: archivo@privado.test"),
                        Map.entry("addressTitle", "Para: Ana <ana@cliente.test> · CC: equipo@copias.test · CCO: archivo@privado.test · De: demo@example.com"),
                        Map.entry("sent", "02/11/2026 12:00"), Map.entry("state", "Leído"),
                        Map.entry("stateClass", "is-read"), Map.entry("icon", "fa-envelope-open"),
                        Map.entry("contactEmail", "ana@cliente.test"), Map.entry("contactName", "Ana"))));
            }
            if ("preview".equals(screen.getKey())) {
                sample.put("mailHtml", true);
                sample.put("mailText", false);
                sample.put("previewUnread", true);
            }
            if (screen.getValue().contains("mailboxView") && !"sent".equals(screen.getKey())) {
                sample.put("body", "Hola, Alex.\n\nTe comparto la versión actualizada para nuestra reunión.");
                List<Map<String, Object>> mailRows = new java.util.ArrayList<>();
                for (int i = 1; i <= 20; i++) {
                    mailRows.add(Map.ofEntries(Map.entry("uid", i), Map.entry("epoch", 1000 - i), Map.entry("folder", "INBOX"),
                            Map.entry("href", "mail?folder=INBOX&uid=" + i), Map.entry("initials", "ML"),
                            Map.entry("displayName", "Mariana López"), Map.entry("shortDate", "Hoy, 10:42"),
                            Map.entry("contactName", "Mariana López"), Map.entry("subject", "Propuesta comercial " + i),
                            Map.entry("stateClass", i == 1 && !Boolean.TRUE.equals(sample.get("messageView")) ? "is-unread" : i == 1 ? "is-read is-selected" : i < 6 ? "is-unread" : "is-read")));
                }
                sample.put("messages", mailRows);
            }
            if (List.of("contacts", "folders", "users").contains(screen.getKey())) {
                String key = screen.getValue().getFirst().replace("View", "");
                @SuppressWarnings("unchecked")
                var rows = (List<Map<String, Object>>) sample.get(key);
                MailServlet.filterListModel(sample, rows, "", "1", "10", screen.getKey());
                sample.put(key, sample.get("filterList"));
                sample.put(key + "Class", "active");
            }
            MailServlet.workspace(sample);
            java.nio.file.Files.writeString(directory.resolve(screen.getKey() + ".html"),
                    new GatorJsonView().renderResource("gator-mail/screens/mail.json", sample));
            if ("contacts".equals(screen.getKey())) {
                sample.put("configurationAdminAvailable", false);
                java.nio.file.Files.writeString(directory.resolve("contacts-personal.html"),
                        new GatorJsonView().renderResource("gator-mail/screens/mail.json", sample));
            }
            if ("preview".equals(screen.getKey())) {
                sample.put("mailboxView", false);
                MailServlet.workspace(sample);
                String panel = new GatorJsonView().renderResource("gator-mail/screens/mail.json", sample);
                assert panel.contains("id=\"mail-reader-panel\"") && !panel.contains("id=\"mail-list-panel\"");
                java.nio.file.Files.writeString(directory.resolve("panel.html"), panel);
            }
            if ("filters".equals(screen.getKey())) {
                for (String tab : List.of("rules", "spam", "activity")) {
                    for (String variant : List.of("first", "next", "last", "search", "empty", "size")) {
                        Map<String, Object> listing = new HashMap<>(sample);
                        listing.put("filterTab", tab);
                        listing.put("filterRulesView", "rules".equals(tab));
                        listing.put("filterSpamView", "spam".equals(tab));
                        listing.put("filterActivityView", "activity".equals(tab));
                        listing.put("filterRulesTabClass", "rules".equals(tab) ? "active" : "");
                        listing.put("filterSpamTabClass", "spam".equals(tab) ? "active" : "");
                        listing.put("filterActivityTabClass", "activity".equals(tab) ? "active" : "");
                        filterFixture(listing, tab, "search".equals(variant) ? "REMITENTE26"
                                        : "empty".equals(variant) ? "ausente" : "",
                                "next".equals(variant) ? "2" : "last".equals(variant) ? "99" : "1",
                                "size".equals(variant) ? "25" : "10");
                        java.nio.file.Files.writeString(directory.resolve("filters-" + tab + "-" + variant + ".html"),
                                new GatorJsonView().renderResource("gator-mail/screens/mail.json", listing));
                    }
                }
            }
        }
    }

    private static void filterFixture(Map<String, Object> sample, String tab, String query, String page, String size) {
        String key = "spam".equals(tab) ? "globalSpam" : "activity".equals(tab) ? "filterAudit" : "filterRules";
        @SuppressWarnings("unchecked")
        var row = ((List<Map<String, Object>>) sample.get(key)).getFirst();
        var rows = java.util.stream.IntStream.rangeClosed(1, 26).mapToObj(i -> {
            Map<String, Object> item = new HashMap<>(row);
            item.put("id", i);
            item.put("name", "Filtro " + i);
            item.put("value", "remitente" + i + "@example.com");
            return item;
        }).toList();
        MailServlet.filterListModel(sample, rows, query, page, size, tab);
        sample.put(key, sample.get("filterList"));
    }

}
