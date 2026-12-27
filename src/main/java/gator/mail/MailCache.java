package gator.mail;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonDeserializer;
import com.google.gson.JsonPrimitive;
import com.google.gson.JsonSerializer;
import gator.lib.db.ADO;
import gator.lib.db.dbms.PostgresDB;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import javax.naming.InitialContext;
import javax.naming.NamingException;
import javax.sql.DataSource;

/** Rebuildable content. A UID by itself is never a mailbox identity. */
final class MailCache {
    private static final Gson JSON = new GsonBuilder()
            .registerTypeAdapter(Instant.class, (JsonSerializer<Instant>) (i, type, ctx) -> new JsonPrimitive(i.toString()))
            .registerTypeAdapter(Instant.class, (JsonDeserializer<Instant>) (j, type, ctx) -> Instant.parse(j.getAsString()))
            .disableHtmlEscaping().create();
    private static final int INLINE = 1024 * 1024;
    private static final String SCOPE = """
            from public.mail_mensajes_resumen r join public.mail_carpetas c using (carpeta_id)
            where c.carpeta_activa and lower(concat(c.usuario_id,'@',c.mail_domain))=lower(?)
              and c.carpeta_imap=? and c.carpeta_uidvalidity=r.mensaje_uidvalidity
            """;
    private static final String CURRENT = "select r.mensaje_resumen_id,r.mensaje_uidvalidity,r.mensaje_leido "
            + SCOPE + " and r.mensaje_uid=?";
    interface Connections { Connection open() throws SQLException; }
    record Key(String mailbox, String folder, long uid) { }
    record Entry(long id, long validity, boolean seen, ImapMailbox.Mail mail) { }
    record Pending(long id, long validity, long uid) { }

    private final Connections database;
    private final Path directory;

    MailCache(Connections database, Path directory) {
        this.database = database;
        this.directory = directory;
    }

    static MailCache configured(String config) {
        String root = System.getenv("GATOR_MAIL_ATTACHMENT_DIR");
        // The sign-in redirect must work before the mailbox database is configured.
        var source = new Connections() {
            private volatile Connections pool;
            public Connection open() throws SQLException {
                if (pool == null) pool = connections(config);
                return pool.open();
            }
        };
        return new MailCache(source, root == null || root.isBlank()
                ? Path.of(System.getProperty("java.io.tmpdir"), "gator-mail-attachments") : Path.of(root));
    }

    private static Connections connections(String config) {
        if (config == null || config.isBlank())
            return () -> { throw new SQLException("Missing mail database configuration"); };
        var info = new ADO(config, true).getDbInfo();
        try {
            DataSource ds = InitialContext.doLookup("java:/comp/env/" + info.getSID());
            return ds::getConnection;
        } catch (NamingException missingPool) {
            return () -> {
                Connection c = new PostgresDB(info.getServer(), info.getPortNumber(), info.getSID(),
                        info.getSSL(), info.getUser(), info.getSecret()).connect();
                if (c == null) throw new SQLException("Mail database unavailable");
                return c;
            };
        }
    }

    private static void bind(java.sql.PreparedStatement p, Key key) throws SQLException {
        p.setString(1, key.mailbox());
        p.setString(2, key.folder());
        p.setLong(3, key.uid());
    }

    Entry lookup(Key key) throws SQLException {
        String sql = "select k.*,b.contenido from (" + CURRENT + ") k left join public.mail_mensajes_contenido b using (mensaje_resumen_id)";
        try (var c = database.open(); var p = c.prepareStatement(sql)) {
            bind(p, key);
            try (var r = p.executeQuery()) {
                if (!r.next()) return null;
                return new Entry(r.getLong(1), r.getLong(2), r.getBoolean(3),
                        JSON.fromJson(r.getString(4), ImapMailbox.Mail.class));
            }
        }
    }

    boolean complete(String mailbox, ImapMailbox.FolderInfo folder) throws SQLException {
        String sql = "select count(*) " + SCOPE + """
                 and r.mensaje_uidvalidity=? and exists (
                    select from public.mail_mensajes_contenido b where b.mensaje_resumen_id=r.mensaje_resumen_id)
                """;
        try (var c = database.open(); var p = c.prepareStatement(sql)) {
            p.setString(1, mailbox);
            p.setString(2, folder.name());
            p.setLong(3, folder.uidValidity());
            try (var r = p.executeQuery()) {
                return r.next() && r.getLong(1) == folder.total();
            }
        }
    }

    List<Pending> missing(String mailbox, String folder, int limit) throws SQLException {
        String sql = "select r.mensaje_resumen_id,r.mensaje_uidvalidity,r.mensaje_uid " + SCOPE + """
                 and not exists (select from public.mail_mensajes_contenido b where b.mensaje_resumen_id=r.mensaje_resumen_id)
                 order by r.mensaje_uid desc limit ?
                """;
        List<Pending> result = new ArrayList<>();
        try (var c = database.open(); var p = c.prepareStatement(sql)) {
            p.setString(1, mailbox);
            p.setString(2, folder);
            p.setInt(3, limit);
            try (var r = p.executeQuery()) {
                while (r.next()) result.add(new Pending(r.getLong(1), r.getLong(2), r.getLong(3)));
            }
        }
        return result;
    }

    static String normalize(String text) {
        return text.replace('\0',' ').toLowerCase(java.util.Locale.ROOT);
    }

    void save(long id, ImapMailbox.Mail mail) throws SQLException {
        // Plain text and visible HTML are searchable. Do not index tags or embedded base64 images.
        String text = mail.plain();
        if (mail.html()) text += "\n" + org.owasp.html.Encoding.decodeHtml(mail.body().replaceAll("<[^>]*>", " "), false);
        try (var c = database.open(); var p = c.prepareStatement("""
                insert into public.mail_mensajes_contenido(mensaje_resumen_id,contenido,texto)
                select mensaje_resumen_id,?,? from public.mail_mensajes_resumen
                where mensaje_resumen_id=? on conflict do nothing
                """)) {
            p.setString(1, JSON.toJson(mail));
            p.setString(2, normalize(text));
            p.setLong(3, id);
            p.executeUpdate();
        }
    }

    ImapMailbox.Download attachment(Key key, String part) throws Exception {
        String sql = "select nombre, datos, archivo, longitud, sha256 from (" + CURRENT + ") k"
                + " join public.mail_mensajes_adjuntos using (mensaje_resumen_id) where parte=?";
        try (var c = database.open(); var p = c.prepareStatement(sql)) {
            bind(p, key);
            p.setString(4, part);
            try (var r = p.executeQuery()) {
                if (!r.next()) return null;
                int size = r.getInt("longitud");
                byte[] data = r.getBytes("datos");
                if (data == null) {
                    Path path = file(r.getObject("archivo", UUID.class));
                    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) return null;
                    try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                        data = input.readNBytes(size + 1);
                    }
                }
                if (data.length != size || !MessageDigest.isEqual(digest(data), r.getBytes("sha256"))) return null;
                return new ImapMailbox.Download(r.getString("nombre"), data);
            }
        }
    }

    private static byte[] digest(byte[] bytes) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(bytes);
    }

    private Path file(UUID id) throws IOException {
        if (!directory.isAbsolute() || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                || !Files.getOwner(directory, LinkOption.NOFOLLOW_LINKS).getName().equals(System.getProperty("user.name"))
                || !PosixFilePermissions.toString(Files.getPosixFilePermissions(directory)).equals("rwx------"))
            throw new IOException("Directorio de adjuntos no privado");
        return directory.resolve("mail-" + id + ".blob");
    }

    void saveAttachment(long id, String part, ImapMailbox.Download download) throws Exception {
        byte[] data = download.data();
        UUID ref = null;
        Path created = null;
        boolean stored = false;
        try {
            if (data.length > INLINE) {
                Files.createDirectories(directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
                if (Files.getFileStore(directory).getUsableSpace() < data.length + (1L << 30)) return;
                ref = UUID.randomUUID();
                created = Files.createFile(file(ref), PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
                Files.write(created, data, LinkOption.NOFOLLOW_LINKS);
            }
            try (var c = database.open(); var p = c.prepareStatement("""
                    insert into public.mail_mensajes_adjuntos(mensaje_resumen_id,parte,nombre,datos,archivo,longitud,sha256)
                    select mensaje_resumen_id,?,?,?,?,?,? from public.mail_mensajes_resumen where mensaje_resumen_id=?
                    on conflict (mensaje_resumen_id,parte) do update set nombre=excluded.nombre,
                        datos=excluded.datos,archivo=excluded.archivo,longitud=excluded.longitud,sha256=excluded.sha256
                    """)) {
                p.setString(1, part);
                p.setString(2, download.name());
                p.setBytes(3, ref == null ? data : null);
                p.setObject(4, ref);
                p.setInt(5, data.length);
                p.setBytes(6, digest(data));
                p.setLong(7, id);
                stored = p.executeUpdate() == 1;
            }
        } finally {
            if (!stored && created != null) Files.deleteIfExists(created);
        }
    }

    // Wait for concurrent writes. Only collect our own objects, after checking the database.
    void collect(Instant before) throws Exception {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return;
        var candidates = new HashSet<UUID>();
        try (var files = Files.newDirectoryStream(directory, "mail-*.blob")) {
            for (Path path : files) {
                String name = path.getFileName().toString();
                if (name.matches("mail-[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}[.]blob")
                        && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                        && Files.getLastModifiedTime(path).toInstant().isBefore(before))
                    candidates.add(UUID.fromString(name.substring(5, 41)));
            }
        }
        if (candidates.isEmpty()) return;
        try (var c = database.open(); var p = c.prepareStatement(
                "select archivo from public.mail_mensajes_adjuntos where archivo is not null");
                var rows = p.executeQuery()) {
            while (rows.next()) candidates.remove(rows.getObject(1, UUID.class));
        }
        for (UUID ref : candidates) Files.deleteIfExists(file(ref));
    }
}
