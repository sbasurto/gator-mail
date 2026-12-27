package gator.mail;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/** Run against a disposable PostgreSQL database with the canonical Mail schema and two fixture users. */
public final class HybridMailSelfCheck {
    public static void main(String[] args) throws Exception {
        if (!HybridMailSelfCheck.class.desiredAssertionStatus()) throw new IllegalStateException("Enable assertions");
        checkRefresh();
        MailCache.Connections db = () -> DriverManager.getConnection(args[0],
                System.getenv("PGUSER"), System.getenv("PGPASSWORD"));
        Path files = Files.createTempDirectory("mail-cache-test");
        var cache = new MailCache(db, files);
        String folder = "test-" + UUID.randomUUID();
        var key = new MailCache.Key("first@test.invalid", folder, 21);
        var second = new MailCache.Key("second@test.invalid", folder, 21);
        try (var connection = db.open(); var stmt = connection.createStatement()) {
            try {
                int users = stmt.executeUpdate("""
                        insert into mail_carpetas(usuario_id,mail_domain,carpeta_imap,carpeta_nombre,carpeta_uidvalidity,
                            carpeta_total,carpeta_no_leidos) select usuario_id,mail_domain,'%s','Test',100,1,1
                        from app_usuario_mail where usuario_id in ('first','second') and mail_domain='test.invalid'
                        """.formatted(folder));
                assert users == 2;
                stmt.executeUpdate("""
                        insert into mail_mensajes_resumen(usuario_id,mail_domain,carpeta_id,mensaje_uidvalidity,mensaje_uid,mensaje_fecha)
                        select usuario_id,mail_domain,carpeta_id,100,21,now() from mail_carpetas where carpeta_imap='%s'
                        """.formatted(folder));
                var mail = new ImapMailbox.Mail("first", "", "team", "", "Order", Instant.now(),
                        "<p>Mercanc&#237;a 123</p>", "text", "<p>Mercancía 123</p>", "X: y", true,
                        List.of(new ImapMailbox.Attachment("1","test.pdf","application/pdf",42)), null, false);
                var row = cache.lookup(key);
                assert row.mail() == null && !row.seen() && row.validity() == 100;
                assert cache.missing(key.mailbox(), folder, 5).getFirst().id() == row.id();
                cache.save(row.id(), mail);
                cache.save(row.id(), mail);
                assert cache.lookup(key).mail().equals(mail);
                assert cache.lookup(second).mail() == null;
                var info = new ImapMailbox.FolderInfo(folder,"Test","","",0,1,1,100,22);
                assert cache.complete(key.mailbox(), info);
                assert !cache.complete(second.mailbox(), info);
                assert new MailReader(cache, new ImapMailbox()).read(key.mailbox(), folder, 21, "", true).equals(mail);
                try (var p = connection.prepareStatement(MailServlet.FILTERED_HEADERS)) {
                    var filters = new com.google.gson.JsonObject();
                    filters.addProperty("email",key.mailbox());
                    filters.addProperty("folder",folder);
                    for (String field : List.of("matchFrom","matchTo","matchCc","matchBcc","matchSubject","query"))
                        filters.addProperty(field,"");
                    filters.addProperty("matchBody",MailCache.normalize("MERCANCÍA"));
                    p.setString(1,filters.toString());
                    p.setInt(2,1);
                    for (int i=3;i<=6;i++) p.setInt(i,20);
                    try (var rows=p.executeQuery()) { assert rows.next() && rows.getInt("total")==1; }
                    filters.addProperty("email",second.mailbox());
                    p.setString(1,filters.toString());
                    try (var rows=p.executeQuery()) { assert rows.next() && rows.getInt("total")==0; }
                }
                assert cache.missing(key.mailbox(), folder, 1).isEmpty();
                assert cache.lookup(new MailCache.Key(key.mailbox(), "other", 21)) == null;
                for (int n : new int[]{42,1048576,1048577}) {
                    byte[] bytes = new byte[n];
                    bytes[n-1] = 123;
                    cache.saveAttachment(row.id(),"1",new ImapMailbox.Download("../../other",bytes));
                    assert Arrays.equals(cache.attachment(key,"1").data(),bytes);
                    assert cache.attachment(second,"1") == null;
                    try (var paths = Files.list(files)) {
                        assert paths.count() == (n > 1048576 ? 1 : 0);
                    }
                }
                Path saved;
                try (var paths = Files.list(files)) { saved = paths.findFirst().orElseThrow(); }
                Files.write(saved,new byte[1048577]);
                assert cache.attachment(key,"1") == null;
                Files.delete(saved);
                assert cache.attachment(key,"1") == null;
                cache.saveAttachment(row.id(),"1",new ImapMailbox.Download("recovered",new byte[1048577]));
                Path unrelated = Files.createFile(files.resolve(UUID.randomUUID() + ".blob"));
                cache.collect(Instant.now().plusSeconds(1));
                Files.delete(unrelated);
                assert cache.attachment(key,"1").name().equals("recovered");
                stmt.executeUpdate("update mail_carpetas set carpeta_uidvalidity=101 where carpeta_imap='"+folder+"'");
                assert cache.lookup(key) == null && cache.attachment(key,"1") == null;
                stmt.executeUpdate("update mail_carpetas set carpeta_uidvalidity=100 where carpeta_imap='"+folder+"'");
                stmt.executeUpdate("""
                        insert into mail_carpetas(usuario_id,mail_domain,carpeta_imap,carpeta_nombre)
                        values ('first','test.invalid','%s-dest','dest')
                        """.formatted(folder));
                try (var p = connection.prepareStatement(MailServlet.SELECTION_SQL)) {
                    p.setString(1,key.mailbox());
                    p.setString(2,folder);
                    p.setString(3,"");
                    p.setString(4,"[21,21,999]");
                    p.setString(5,folder+"-dest");
                    try (var rows=p.executeQuery()) { assert rows.next() && rows.next() && !rows.next(); }
                    try (var rows=p.executeQuery()) { assert !rows.next(); }
                }
                try (var rows=stmt.executeQuery("select carpeta_total, carpeta_no_leidos from mail_carpetas "
                        + "where usuario_id='first' and carpeta_imap in ('"+folder+"','"+folder+"-dest') order by carpeta_imap")) {
                    assert rows.next() && rows.getInt(1)==0 && rows.getInt(2)==0;
                    assert rows.next() && rows.getInt(1)==1 && rows.getInt(2)==1;
                }
                assert cache.lookup(key)==null && cache.lookup(second)!=null;
            } finally {
                stmt.executeUpdate("delete from mail_carpetas where carpeta_imap in ('"+folder+"','"+folder+"-dest')");
                cache.collect(Instant.now().plusSeconds(1));
                Files.delete(files);
            }
        }
        System.out.println("PASS Mail cache, UIDVALIDITY, isolation, inline/file attachments, integrity and cleanup");
    }

    private static void checkRefresh() throws Exception {
        var calls = new java.util.concurrent.LinkedBlockingQueue<String>();
        var attributes = new java.util.concurrent.ConcurrentHashMap<String, Object>();
        attributes.put("oidc.subject", "test");
        attributes.put("oidc.expires", System.currentTimeMillis() + 120_000);
        attributes.put("oidc.access", "test-token");
        attributes.put("mail.challenge.verified", true);
        try (var worker = new MailRefresh((user, folder, token, cycle) ->
                calls.add(user + "/" + folder + "/" + token + "/" + cycle))) {
            var loggedOut = new java.util.HashMap<>(attributes);
            worker.watch("logged-out", "INBOX", session(loggedOut));
            loggedOut.remove("oidc.access");
            var expired = new java.util.HashMap<>(attributes);
            expired.put("oidc.expires", 1L);
            worker.watch("expired", "INBOX", session(expired));
            var session = session(attributes);
            worker.watch("first", "INBOX", session);
            worker.prioritize("first", "Trash", session);
            worker.watch("first", "INBOX", session);
            assert "first/Trash/test-token/0".equals(calls.poll(6, java.util.concurrent.TimeUnit.SECONDS));
            assert calls.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS) == null;
        }
    }

    private static jakarta.servlet.http.HttpSession session(java.util.Map<String, Object> values) {
        var type = jakarta.servlet.http.HttpSession.class;
        return (jakarta.servlet.http.HttpSession) java.lang.reflect.Proxy.newProxyInstance(type.getClassLoader(),
                new Class<?>[]{type}, (proxy, method, args) -> values.get(args[0]));
    }
}
