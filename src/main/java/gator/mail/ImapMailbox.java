package gator.mail;

import com.google.gson.JsonObject;
import com.google.gson.JsonArray;
import jakarta.mail.Address;
import jakarta.mail.BodyPart;
import jakarta.mail.Folder;
import jakarta.mail.FetchProfile;
import jakarta.mail.Flags;
import jakarta.mail.Message;
import jakarta.mail.Multipart;
import jakarta.mail.Session;
import jakarta.mail.Store;
import jakarta.mail.Transport;
import jakarta.mail.UIDFolder;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeBodyPart;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.internet.MimeMultipart;
import jakarta.mail.internet.MimeUtility;
import jakarta.mail.util.ByteArrayDataSource;
import java.io.ByteArrayInputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.nio.charset.StandardCharsets;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.imageio.ImageIO;
import org.eclipse.angus.mail.imap.IMAPFolder;
import org.eclipse.angus.mail.imap.protocol.BODY;
import org.eclipse.angus.mail.imap.protocol.BODYSTRUCTURE;
import org.eclipse.angus.mail.imap.protocol.FetchResponse;
import org.eclipse.angus.mail.imap.protocol.FLAGS;
import org.eclipse.angus.mail.imap.protocol.MessageSet;
import org.eclipse.angus.mail.imap.protocol.RFC822SIZE;
import org.eclipse.angus.mail.imap.protocol.UID;

import org.owasp.html.HtmlPolicyBuilder;
import org.owasp.html.HtmlSanitizer;
import org.owasp.html.HtmlStreamEventReceiverWrapper;
import org.owasp.html.HtmlStreamRenderer;
import org.owasp.html.PolicyFactory;
import org.owasp.html.Sanitizers;
import jakarta.mail.search.BodyTerm;
import jakarta.mail.search.FromStringTerm;
import jakarta.mail.search.OrTerm;
import jakarta.mail.search.RecipientStringTerm;
import jakarta.mail.search.SearchTerm;
import jakarta.mail.search.SubjectTerm;

final class ImapMailbox {
    private static final Logger LOG = Logger.getLogger(ImapMailbox.class.getName());
    private static final PolicyFactory HTML = Sanitizers.FORMATTING.and(Sanitizers.BLOCKS)
            .and(Sanitizers.TABLES).and(Sanitizers.STYLES).and(new HtmlPolicyBuilder()
                    .allowElements((name, attributes) -> {
                        attributes.add("target");
                        attributes.add("_blank");
                        return name;
                    }, "a")
                    .allowAttributes("href").onElements("a")
                    .allowAttributes("target").matching("_blank"::equals).onElements("a")
                    .allowStandardUrlProtocols().requireRelsOnLinks("noopener", "noreferrer")
                    .allowElements("img").allowAttributes("src", "alt", "title", "width", "height")
                    .onElements("img").allowUrlProtocols("cid").toFactory());
    private static final int MAX_FILE_BYTES = 25 * 1024 * 1024;
    record FolderInfo(String name, String label, String parent, String root, int depth, int unread, int total,
            long uidValidity, long uidNext) {
        FolderInfo(String name, String label, String parent, String root, int depth, int unread, int total) {
            this(name, label, parent, root, depth, unread, total, 0, 0);
        }
    }

    record Summary(long uid, String from, String to, String cc, String bcc, String subject, Instant sent, boolean seen) {
        String correspondents(boolean outgoing) {
            if (!outgoing) return from;
            List<String> recipients = new ArrayList<>();
            if (!to.isBlank()) recipients.add("Para: " + to);
            if (!cc.isBlank()) recipients.add("CC: " + cc);
            if (!bcc.isBlank()) recipients.add("CCO: " + bcc);
            return recipients.isEmpty() ? "(Sin destinatarios)" : String.join(" · ", recipients);
        }

        String contact(boolean outgoing) {
            if (!outgoing) return from;
            if (!to.isBlank()) return to;
            return cc.isBlank() ? bcc : cc;
        }
    }

    record MessagePage(List<Summary> messages, int total, int page, int size, boolean recipientsCached) {
    }

    record CacheState(long uidValidity, long uidNext, long modSeq, int cached, int unread) { }

    record MessageSync(long uidValidity, long uidNext, long modSeq, int total, int unread,
            boolean reset, List<Summary> messages) { }

    record Attachment(String part, String name, String type, long size) { }

    record Upload(String name, String type, byte[] data, boolean inline) { }

    record Download(String name, byte[] data) { }

    record Mail(String from, String replyTo, String to, String cc, String subject, Instant sent, String body,
            String plain, String originalHtml, String headers, boolean html,
            List<Attachment> attachments, ICalendar.Invite invitation, boolean invitationTrusted) {
    }

    record InvitationResponse(ICalendar.Invite invitation, String status) { }

    private record InlineImage(String cid, String type, byte[] data) { }

    private static final class Parsed {
        String html = "";
        String originalHtml = "";
        String plain = "";
        final List<Attachment> attachments = new ArrayList<>();
        final List<InlineImage> images = new ArrayList<>();
        ICalendar.Invite invitation;
    }

    private final String host = env("GATOR_MAIL_IMAP_HOST", "mail.soft-gator.com");
    private final int port = Integer.parseInt(env("GATOR_MAIL_IMAP_PORT", "993"));
    private final String smtpHost = env("GATOR_MAIL_SMTP_HOST", "mail.soft-gator.com");
    private final int smtpPort = Integer.parseInt(env("GATOR_MAIL_SMTP_PORT", "465"));

    List<FolderInfo> folders(String mailbox, String accessToken, boolean interactive) throws Exception {
        try (Store store = connect(mailbox, accessToken)) {
            if (interactive) promoteSpam(store);
            List<FolderInfo> result = new ArrayList<>();
            for (Folder folder : store.getDefaultFolder().list("*")) {
                if ((folder.getType() & Folder.HOLDS_MESSAGES) == 0) continue;
                String name = folder.getFullName();
                char separator = folder.getSeparator();
                result.add(new FolderInfo(name, label(part(name, separator)), parent(name, separator),
                        root(name, separator),
                        depth(name, separator),
                        Math.max(0, folder.getUnreadMessageCount()), Math.max(0, folder.getMessageCount())));
            }
            result.sort(Comparator.comparingInt((FolderInfo folder) -> priority(folder.name()))
                    .thenComparing(FolderInfo::label, String.CASE_INSENSITIVE_ORDER));
            return result;
        }
    }

    private static void promoteSpam(Store store) {
        try {
            for (Folder source : store.getDefaultFolder().list("*")) {
                String targetName = promotedName(source.getFullName(), source.getSeparator());
                if (targetName.isEmpty()) continue;
                Folder target = store.getFolder(targetName);
                if (!target.exists()) rename(source, target);
                return;
            }
        } catch (Exception error) {
            LOG.log(Level.WARNING, "No fue posible mover Spam al nivel principal", error);
        }
    }

    static String promotedName(String name, char separator) {
        if (!parent(name, separator).equalsIgnoreCase("INBOX")) return "";
        String child = part(name, separator);
        if (child.equalsIgnoreCase("Junk")) return "Junk";
        return child.equalsIgnoreCase("Spam") ? "Spam" : "";
    }

    record PoolDetails(boolean starred, boolean files, long bytes, String excerpt) { }

    // A single read-only, bounded PEEK per page. Only return data for the requested UIDs.
    Map<Long, PoolDetails> poolDetails(String mailbox, String name, long[] ids, String token) throws Exception {
        try (Store store = connect(mailbox, token); Folder raw = folder(store, name)) {
            raw.open(Folder.READ_ONLY);
            IMAPFolder opened = (IMAPFolder) raw;
            int[] numbers = Arrays.stream(opened.getMessagesByUID(ids)).filter(java.util.Objects::nonNull)
                    .mapToInt(Message::getMessageNumber).distinct().sorted().toArray();
            var result = new LinkedHashMap<Long, PoolDetails>();
            if (numbers.length == 0) return result;
            opened.doCommand(protocol -> {
                var replies = protocol.fetch(MessageSet.createMessageSets(numbers),
                        "UID FLAGS RFC822.SIZE BODYSTRUCTURE BODY.PEEK[TEXT]<0.1536>");
                for (var response : replies) {
                    if (!(response instanceof FetchResponse row)) continue;
                    UID uid = row.getItem(UID.class);
                    FLAGS flags = row.getItem(FLAGS.class);
                    var size = row.getItem(RFC822SIZE.class);
                    BODYSTRUCTURE structure = row.getItem(BODYSTRUCTURE.class);
                    if (uid == null || flags == null || structure == null || size == null
                            || Arrays.stream(ids).noneMatch(id -> id == uid.uid)) continue;
                    result.put(uid.uid, new PoolDetails(flags.contains(Flags.Flag.FLAGGED),
                            hasFiles(structure), size.size, excerpt(structure, row.getItem(BODY.class))));
                }
                protocol.handleResult(replies[replies.length - 1]);
                return null;
            });
            return result;
        }
    }

    private static boolean hasFiles(BODYSTRUCTURE part) {
        if ("attachment".equalsIgnoreCase(part.disposition)
                || part.dParams != null && part.dParams.get("filename") != null
                || part.cParams != null && part.cParams.get("name") != null) return true;
        return part.bodies != null && Arrays.stream(part.bodies).anyMatch(ImapMailbox::hasFiles);
    }

    private static String excerpt(BODYSTRUCTURE part, BODY body) {
        if (body == null || body.getByteArray() == null) return "";
        try {
            byte[] data = body.getByteArrayInputStream().readNBytes(1536);
            String raw = new String(data, java.nio.charset.StandardCharsets.ISO_8859_1);
            while (part.isMulti() && part.bodies != null && part.bodies.length > 0) {
                String boundary = part.cParams == null ? null : part.cParams.get("boundary");
                if (boundary == null) return "";
                int start = raw.indexOf("--" + boundary);
                int text = start < 0 ? -1 : raw.indexOf("\r\n\r\n", start);
                if (text < 0) return "";
                int end = raw.indexOf("\r\n--" + boundary, text + 4);
                raw = raw.substring(text + 4, end < 0 ? raw.length() : end);
                part = part.bodies[0];
            }
            if (!"text".equalsIgnoreCase(part.type) || hasFiles(part)
                    || !("plain".equalsIgnoreCase(part.subtype) || "html".equalsIgnoreCase(part.subtype))) return "";
            String charset = part.cParams == null ? null : part.cParams.get("charset");
            var input = new ByteArrayInputStream(raw.getBytes(java.nio.charset.StandardCharsets.ISO_8859_1));
            var decoded = part.encoding == null ? input : MimeUtility.decode(input, part.encoding);
            String text = new String(decoded.readNBytes(1536), charset == null ? "UTF-8" : charset);
            if ("html".equalsIgnoreCase(part.subtype)) text = text.replaceAll("(?s)<[^>]*>"," ");
            text = text.replaceAll("[\\s\\p{Cntrl}]+", " ").strip();
            return text.substring(0, Math.min(160, text.length()));
        } catch (Exception invalidOrPartialMime) {
            return "";
        }
    }

    void setFlag(String mailbox, String name, long[] ids, boolean star, boolean value, String token, long validity) throws Exception {
        try (Store store = connect(mailbox, token); Folder raw = folder(store, name)) {
            raw.open(Folder.READ_WRITE);
            checkValidity(raw, validity);
            Message[] matches = ((UIDFolder) raw).getMessagesByUID(ids);
            if (matches.length != ids.length || Arrays.asList(matches).contains(null))
                throw new IllegalArgumentException("Mensaje inexistente");
            raw.setFlags(matches, new Flags(star ? Flags.Flag.FLAGGED : Flags.Flag.SEEN), value);
        }
    }


    MessagePage messages(String mailbox, FolderInfo cached, String query, int requestedPage, int size,
            String accessToken, SearchTerm filter) throws Exception {
        try (Store store = connect(mailbox, accessToken); Folder folder = folder(store, cached.name())) {
            folder.open(Folder.READ_ONLY);
            IMAPFolder imap = (IMAPFolder) folder;
            if (imap.getUIDValidity() != cached.uidValidity()) return new MessagePage(List.of(), 0, 1, size, true);
            SearchTerm search = filter;
            if (!query.isBlank()) {
                SearchTerm text = new OrTerm(new SearchTerm[]{new FromStringTerm(query), new SubjectTerm(query),
                        new RecipientStringTerm(Message.RecipientType.TO, query),
                        new RecipientStringTerm(Message.RecipientType.CC, query),
                        new RecipientStringTerm(Message.RecipientType.BCC, query), new BodyTerm(query)});
                search = new jakarta.mail.search.AndTerm(text, filter);
            }
            Message[] matches = folder.search(search);
            int total = matches.length;
            // SEARCH returns matches in sequence order. Exclude arrivals since the last explicit refresh.
            if (total > 0 && imap.getUIDNext() > cached.uidNext()) {
                Message[] arrivals = imap.getMessagesByUID(cached.uidNext(), UIDFolder.LASTUID);
                if (arrivals.length > 0 && arrivals[0] != null && imap.getUID(arrivals[0]) >= cached.uidNext()) {
                    int first = arrivals[0].getMessageNumber();
                    while (total > 0 && matches[total - 1].getMessageNumber() >= first) total--;
                }
            }
            int page = Math.min(requestedPage, Math.max(1, (total + size - 1) / size));
            int end = total - (page - 1) * size;
            Message[] messages = Arrays.copyOfRange(matches, Math.max(0, end - size), end);
            FetchProfile profile = new FetchProfile();
            profile.add(FetchProfile.Item.ENVELOPE);
            profile.add(FetchProfile.Item.FLAGS);
            profile.add(UIDFolder.FetchProfileItem.UID);
            folder.fetch(messages, profile);
            List<Summary> result = summaries((UIDFolder) folder, messages);
            java.util.Collections.reverse(result);
            return new MessagePage(result, total, page, size, true);
        }
    }

    MessageSync syncMessages(String mailbox, String folderName, CacheState state, String accessToken)
            throws Exception {
        try (Store store = connect(mailbox, accessToken); Folder raw = folder(store, folderName)) {
            IMAPFolder folder = (IMAPFolder) raw;
            folder.open(Folder.READ_ONLY);
            long uidValidity = folder.getUIDValidity();
            long uidNext = folder.getUIDNext();
            long modSeq = modSeq(folder);
            int total = folder.getMessageCount();
            int unread = Math.max(0, folder.getUnreadMessageCount());
            boolean reset = state == null || state.uidValidity() != uidValidity || state.uidNext() <= 0;
            Message[] selected;
            if (reset) {
                selected = folder.getMessages();
            } else {
                Message[] added = uidNext > state.uidNext()
                        ? folder.getMessagesByUID(state.uidNext(), UIDFolder.LASTUID) : new Message[0];
                if (state.cached() + added.length != total || uidNext < state.uidNext()
                        || (modSeq == 0 && unread != state.unread())) {
                    reset = true;
                    selected = folder.getMessages();
                } else {
                    try {
                        Message[] changed = modSeq > state.modSeq() && state.modSeq() > 0
                                ? folder.getMessagesByUIDChangedSince(1, Math.max(1, state.uidNext() - 1),
                                        state.modSeq())
                                : new Message[0];
                        selected = distinct(folder, added, changed);
                    } catch (Exception unsupportedCondstore) {
                        reset = true;
                        selected = folder.getMessages();
                    }
                }
            }
            FetchProfile profile = new FetchProfile();
            profile.add(FetchProfile.Item.ENVELOPE);
            profile.add(FetchProfile.Item.FLAGS);
            profile.add(UIDFolder.FetchProfileItem.UID);
            folder.fetch(selected, profile);
            return new MessageSync(uidValidity, uidNext, modSeq, total, unread, reset,
                    summaries(folder, selected));
        }
    }

    private static Message[] distinct(UIDFolder folder, Message[] first, Message[] second) throws Exception {
        Map<Long, Message> result = new LinkedHashMap<>();
        for (Message message : first) if (message != null) result.put(folder.getUID(message), message);
        for (Message message : second) if (message != null) result.put(folder.getUID(message), message);
        return result.values().toArray(Message[]::new);
    }

    private static List<Summary> summaries(UIDFolder folder, Message[] messages) throws Exception {
        List<Summary> result = new ArrayList<>(messages.length);
        for (Message message : messages) if (message != null)
            result.add(summary(folder.getUID(message), message));
        return result;
    }

    static Summary summary(long uid, Message message) throws Exception {
        return new Summary(uid, addresses(message.getFrom()),
                addresses(message.getRecipients(Message.RecipientType.TO)),
                addresses(message.getRecipients(Message.RecipientType.CC)),
                addresses(message.getRecipients(Message.RecipientType.BCC)),
                text(message.getSubject(), "(Sin asunto)"),
                message.getSentDate() == null ? Instant.EPOCH : message.getSentDate().toInstant(),
                message.isSet(Flags.Flag.SEEN));
    }

    private static long modSeq(IMAPFolder folder) {
        try { return Math.max(0, folder.getHighestModSeq()); }
        catch (Exception unsupportedCondstore) { return 0; }
    }

    private static void checkValidity(Folder folder, long expected) throws Exception {
        if (expected > 0 && ((UIDFolder) folder).getUIDValidity() != expected)
            throw new IllegalArgumentException("La carpeta cambió, actualiza el listado");
    }

    Mail read(String mailbox, String folderName, long uid, String accessToken, boolean peek, long validity)
            throws Exception {
        try (Store store = connect(mailbox, accessToken); Folder folder = folder(store, folderName)) {
            folder.open(peek ? Folder.READ_ONLY : Folder.READ_WRITE);
            checkValidity(folder, validity);
            Message message = ((UIDFolder) folder).getMessageByUID(uid);
            if (message == null) return null;
            if (peek) ((org.eclipse.angus.mail.imap.IMAPMessage) message).setPeek(true);
            Mail mail = content(message);
            if (!peek) message.setFlag(Flags.Flag.SEEN, true);
            return mail;
        }
    }

    void prefetch(String mailbox, String name, String token, MailCache cache) throws Exception {
        var pending = cache.missing(mailbox, name, 8);
        if (pending.isEmpty()) return;
        try (Store store = connect(mailbox, token); Folder folder = folder(store, name)) {
            folder.open(Folder.READ_ONLY);
            checkValidity(folder, pending.getFirst().validity());
            var messages = ((UIDFolder) folder).getMessagesByUID(pending.stream().mapToLong(MailCache.Pending::uid).toArray());
            for (int i = 0; i < messages.length; i++) {
                if (Thread.currentThread().isInterrupted()) return;
                if (messages[i] == null || ((UIDFolder) folder).getUID(messages[i]) != pending.get(i).uid()) continue;
                var message = (org.eclipse.angus.mail.imap.IMAPMessage) messages[i];
                message.setPeek(true);
                try {
                    cache.save(pending.get(i).id(), content(message));
                } catch (Exception invalid) {
                    LOG.warning("No se pudo almacenar un mensaje de la tanda: " + invalid.getClass().getSimpleName());
                }
            }
        }
    }

    static Mail content(Message message) throws Exception {
        Parsed parsed = parse(message);
        String body = parsed.html.isBlank() ? parsed.plain : inlineImages(parsed.html, parsed.images);
        return new Mail(addresses(message.getFrom()), addresses(message.getReplyTo()),
                addresses(message.getRecipients(Message.RecipientType.TO)),
                addresses(message.getRecipients(Message.RecipientType.CC)), text(message.getSubject(), "(Sin asunto)"),
                message.getSentDate() == null ? Instant.EPOCH : message.getSentDate().toInstant(),
                body, parsed.plain, parsed.originalHtml, headers((MimeMessage) message), !parsed.originalHtml.isBlank(),
                List.copyOf(parsed.attachments), parsed.invitation,
                parsed.invitation != null && address(message.getFrom(), parsed.invitation.organizer()));
    }

    static String headers(MimeMessage message) throws jakarta.mail.MessagingException {
        return String.join("\r\n", java.util.Collections.list(message.getAllHeaderLines()));
    }

    Download download(String mailbox, String folderName, long uid, String path, String accessToken, long validity) throws Exception {
        if (path == null || !path.matches("[0-9]+(?:\\.[0-9]+)*"))
            throw new IllegalArgumentException("Adjunto inválido");
        try (Store store = connect(mailbox, accessToken); Folder folder = folder(store, folderName)) {
            folder.open(Folder.READ_ONLY);
            checkValidity(folder, validity);
            Message message = ((UIDFolder) folder).getMessageByUID(uid);
            if (message == null) throw new IllegalArgumentException("Mensaje inexistente");
            jakarta.mail.Part part = part(message, path);
            if (part.getFileName() == null && !jakarta.mail.Part.ATTACHMENT.equalsIgnoreCase(part.getDisposition()))
                throw new IllegalArgumentException("Adjunto inválido");
            byte[] data = part.getInputStream().readNBytes(MAX_FILE_BYTES + 1);
            if (data.length > MAX_FILE_BYTES) throw new IllegalArgumentException("El adjunto excede 25 MB");
            return new Download(fileName(part), data);
        }
    }

    String rename(String mailbox, String folderName, String newName, String accessToken) throws Exception {
        try (Store store = connect(mailbox, accessToken)) {
            Folder source = mutableFolder(store, folderName);
            String destination = destination(folderName, parent(folderName, source.getSeparator()), newName,
                    source.getSeparator());
            rename(source, store.getFolder(destination));
            return destination;
        }
    }

    String create(String mailbox, String parentName, String name, String accessToken) throws Exception {
        try (Store store = connect(mailbox, accessToken)) {
            String parent = parentName == null ? "" : parentName.strip();
            Folder root = parent.isEmpty() ? store.getDefaultFolder() : store.getFolder(parent);
            if (!parent.isEmpty() && !root.exists()) throw new IllegalArgumentException("La carpeta padre no existe");
            String destination = destination("", parent, name, root.getSeparator());
            Folder folder = store.getFolder(destination);
            if (folder.exists()) throw new IllegalArgumentException("Ya existe una carpeta con ese nombre");
            if (!folder.create(Folder.HOLDS_MESSAGES))
                throw new IllegalStateException("El servidor IMAP rechazó la creación");
            return destination;
        }
    }

    String move(String mailbox, String folderName, String parentName, String accessToken) throws Exception {
        try (Store store = connect(mailbox, accessToken)) {
            Folder source = mutableFolder(store, folderName);
            char separator = source.getSeparator();
            String parent = parentName == null ? "" : parentName.strip();
            if (!parent.isEmpty()) {
                Folder target = store.getFolder(parent);
                if (!target.exists()) throw new IllegalArgumentException("La carpeta destino no existe");
            }
            String destination = destination(folderName, parent, part(folderName, separator), separator);
            rename(source, store.getFolder(destination));
            return destination;
        }
    }

    void delete(String mailbox, String folderName, String accessToken) throws Exception {
        try (Store store = connect(mailbox, accessToken)) {
            if (!mutableFolder(store, folderName).delete(true))
                throw new IllegalStateException("El servidor IMAP rechazó la eliminación");
        }
    }

    void moveMessages(String mailbox, String sourceName, String destinationName, long[] uids, String accessToken)
            throws Exception {
        if (uids == null || uids.length == 0 || uids.length > 100 || Arrays.stream(uids).anyMatch(uid -> uid <= 0)
                || sourceName == null || destinationName == null || sourceName.equals(destinationName))
            throw new IllegalArgumentException("El mensaje o la carpeta destino no son válidos");
        try (Store store = connect(mailbox, accessToken)) {
            Folder source = folder(store, sourceName);
            Folder destination = folder(store, destinationName);
            source.open(Folder.READ_WRITE);
            try {
                Message[] messages = Arrays.stream(((UIDFolder) source).getMessagesByUID(uids))
                        .filter(message -> message != null).toArray(Message[]::new);
                if (messages.length == 0) return;
                ((IMAPFolder) source).moveMessages(messages, destination);
            } finally {
                if (source.isOpen()) source.close(false);
            }
        }
    }

    String deleteMessages(String mailbox, String folderName, long[] uids, String accessToken) throws Exception {
        if (uids == null || uids.length == 0 || uids.length > 100 || Arrays.stream(uids).anyMatch(uid -> uid <= 0))
            throw new IllegalArgumentException("Selecciona entre 1 y 100 mensajes");
        try (Store store = connect(mailbox, accessToken)) {
            Folder source = folder(store, folderName);
            Folder trash = trash(store);
            source.open(Folder.READ_WRITE);
            boolean expunge = source.getFullName().equalsIgnoreCase(trash.getFullName());
            try {
                Message[] messages = Arrays.stream(((UIDFolder) source).getMessagesByUID(uids))
                        .filter(message -> message != null).toArray(Message[]::new);
                if (messages.length == 0) return folderName;
                if (expunge) source.setFlags(messages, new Flags(Flags.Flag.DELETED), true);
                else ((IMAPFolder) source).moveMessages(messages, trash);
            } finally {
                if (source.isOpen()) source.close(expunge);
            }
            return expunge ? folderName : trash.getFullName();
        }
    }

    int emptyTrash(String mailbox, String folderName, String accessToken) throws Exception {
        try (Store store = connect(mailbox, accessToken)) {
            Folder trash = trash(store);
            if (folderName == null || !trash.getFullName().equalsIgnoreCase(folderName))
                throw new IllegalArgumentException("Sólo se puede vaciar la Papelera");
            trash.open(Folder.READ_WRITE);
            try {
                Message[] messages = trash.getMessages();
                if (messages.length > 0) trash.setFlags(messages, new Flags(Flags.Flag.DELETED), true);
                return messages.length;
            } finally {
                if (trash.isOpen()) trash.close(true);
            }
        }
    }

    static String draftId(String value) {
        if (value == null || !UUID.fromString(value).toString().equals(value))
            throw new IllegalArgumentException("Borrador inválido");
        return value;
    }

    static MimeMessage draftMessage(String mailbox, String id, String to, String cc, String bcc,
            String subject, String plain, String html, List<Upload> uploads) throws Exception {
        draftId(id);
        MimeMessage message = message(Session.getInstance(new Properties()), mailbox, "", "", "", subject,
                plain, html, uploads, true);
        message.setHeader("X-Gator-Draft-Id", id);
        String[] values = {to, cc, bcc};
        String[] names = {"To", "Cc", "Bcc"};
        for (int i = 0; i < names.length; i++) {
            String value = values[i] == null ? "" : values[i];
            if (value.length() > 10_000) throw new IllegalArgumentException("Destinatarios demasiado largos");
            message.setHeader("X-Gator-Draft-" + names[i], Base64.getEncoder()
                    .encodeToString(value.getBytes(StandardCharsets.UTF_8)));
            // Preserve unfinished addresses separately; only valid addresses belong in MIME headers.
            try { message.setHeader(names[i], InternetAddress.toString(addresses(value, names[i]))); }
            catch (IllegalArgumentException unfinished) { }
        }
        message.setFlag(Flags.Flag.DRAFT, true);
        message.saveChanges();
        return message;
    }

    String saveDraft(String mailbox, String id, String recipients, String cc, String bcc, String subject,
            String plain, String html, List<Upload> uploads, boolean includeSignature, String accessToken) throws Exception {
        MimeMessage message = draftMessage(mailbox, id, recipients, cc, bcc, subject, plain, html, uploads);
        message.setHeader("X-Gator-Draft-Signature", Boolean.toString(includeSignature));
        message.saveChanges();
        try (Store store = connect(mailbox, accessToken)) {
            Folder sent = sent(store);
            sent.open(Folder.READ_ONLY);
            try {
                if (sent.search(new jakarta.mail.search.HeaderTerm("X-Gator-Draft-Id", id)).length > 0)
                    throw new IllegalArgumentException("Este borrador ya fue enviado");
            } finally { sent.close(false); }
            Folder folder = drafts(store);
            folder.open(Folder.READ_WRITE);
            try {
                Message[] previous = draftMessages(folder, id);
                folder.appendMessages(new Message[]{message});
                removeDraftMessages(folder, previous);
                return folder.getFullName();
            } finally { folder.close(false); }
        }
    }

    private static Message[] draftMessages(Folder folder, String id) throws Exception {
        draftId(id);
        List<Message> matches = new ArrayList<>();
        for (Message message : folder.search(new jakarta.mail.search.HeaderTerm("X-Gator-Draft-Id", id))) {
            String[] header = message.getHeader("X-Gator-Draft-Id");
            if (message.isSet(Flags.Flag.DRAFT) && header != null && header.length == 1 && id.equals(header[0]))
                matches.add(message);
        }
        return matches.toArray(Message[]::new);
    }

    private static void removeDraftMessages(Folder folder, Message[] messages) throws Exception {
        if (messages.length == 0) return;
        folder.setFlags(messages, new Flags(Flags.Flag.DELETED), true);
        ((IMAPFolder) folder).expunge(messages);
    }

    String discardDraft(String mailbox, String id, String accessToken) throws Exception {
        try (Store store = connect(mailbox, accessToken)) {
            Folder folder = drafts(store);
            folder.open(Folder.READ_WRITE);
            try {
                removeDraftMessages(folder, draftMessages(folder, id));
                return folder.getFullName();
            } finally { folder.close(false); }
        }
    }

    JsonObject readDraft(String mailbox, String id, long uid, String accessToken) throws Exception {
        try (Store store = connect(mailbox, accessToken)) {
            Folder folder = drafts(store);
            folder.open(Folder.READ_WRITE);
            try {
                Message[] matches = id == null || id.isBlank() ? new Message[0] : draftMessages(folder, id);
                Message message = id == null || id.isBlank() ? ((UIDFolder) folder).getMessageByUID(uid)
                        : matches.length == 0 ? null : matches[matches.length - 1];
                if (message == null || !message.isSet(Flags.Flag.DRAFT))
                    throw new IllegalArgumentException("Borrador inexistente");
                if (message.getHeader("X-Gator-Draft-Id") == null) {
                    MimeMessage copy = new MimeMessage((MimeMessage) message);
                    copy.setHeader("X-Gator-Draft-Id", UUID.randomUUID().toString());
                    copy.setFlag(Flags.Flag.DRAFT, true);
                    copy.saveChanges();
                    folder.appendMessages(new Message[]{copy});
                    removeDraftMessages(folder, new Message[]{message});
                    return draftData(copy);
                }
                return draftData(message);
            } finally { folder.close(false); }
        }
    }

    static JsonObject draftData(Message message) throws Exception {
        JsonObject result = new JsonObject();
        result.addProperty("draftId", draftId(message.getHeader("X-Gator-Draft-Id")[0]));
        for (String name : List.of("To", "Cc", "Bcc")) {
            String[] saved = message.getHeader("X-Gator-Draft-" + name);
            String value = saved == null ? addresses(message.getRecipients(
                    name.equals("To") ? Message.RecipientType.TO : name.equals("Cc")
                            ? Message.RecipientType.CC : Message.RecipientType.BCC))
                    : new String(Base64.getDecoder().decode(saved[0]), StandardCharsets.UTF_8);
            result.addProperty(name.toLowerCase(java.util.Locale.ROOT), value);
        }
        result.addProperty("subject", text(message.getSubject(), ""));
        String[] signature = message.getHeader("X-Gator-Draft-Signature");
        result.addProperty("includeSignature", signature == null || Boolean.parseBoolean(signature[0]));
        Parsed parsed = parse(message, true);
        String body = parsed.html.isBlank() ? escape(parsed.plain).replace("\n", "<br>") : parsed.html;
        JsonArray uploads = new JsonArray();
        long total = 0;
        int inlineIndex = 0;
        for (Attachment attachment : parsed.attachments) {
            var part = part(message, attachment.part());
            String type = part.getContentType().split(";", 2)[0].toLowerCase(java.util.Locale.ROOT);
            byte[] data;
            try (var input = part.getInputStream()) { data = input.readNBytes(MAX_FILE_BYTES + 1); }
            if (uploads.size() >= 10 || (total += data.length) > MAX_FILE_BYTES)
                throw new IllegalArgumentException("Máximo 10 archivos y 25 MB en total");
            String cid = contentId(part);
            boolean inline = !cid.isBlank() && safeImage(type, data);
            if (inline) body = body.replace("cid:" + cid, "cid:" + inlineCid(inlineIndex++));
            addDraftUpload(uploads, attachment.name(), type, data, inline);
        }
        result.addProperty("body", body);
        result.add("uploads", uploads);
        return result;
    }

    private static void addDraftUpload(JsonArray uploads, String name, String type, byte[] data, boolean inline) {
        if (data.length > MAX_FILE_BYTES) throw new IllegalArgumentException("Adjunto demasiado grande");
        JsonObject upload = new JsonObject();
        upload.addProperty("name", name);
        upload.addProperty("type", type);
        upload.addProperty("data", Base64.getEncoder().encodeToString(data));
        upload.addProperty("inline", inline);
        uploads.add(upload);
    }

    String send(String mailbox, String recipients, String cc, String bcc, String subject, String plain,
            String html, List<Upload> uploads, String accessToken) throws Exception {
        return send(mailbox, null, recipients, cc, bcc, subject, plain, html, uploads, accessToken);
    }

    String send(String mailbox, String id, String recipients, String cc, String bcc, String subject, String markdown,
            String html, List<Upload> uploads, String accessToken) throws Exception {
        MimeMessage message = message(Session.getInstance(smtpProperties()), mailbox, recipients, cc, bcc, subject,
                markdown, html, uploads);
        if (id != null) message.setHeader("X-Gator-Draft-Id", draftId(id));
        Transport.send(message);
        try (Store store = connect(mailbox, accessToken)) {
            Folder sent = sent(store);
            message.setFlag(Flags.Flag.SEEN, true);
            sent.appendMessages(new Message[]{message});
            return sent.getFullName();
        } catch (Exception error) {
            LOG.log(Level.WARNING, "El mensaje se envió, pero no pudo guardarse en Enviados", error);
            return "INBOX";
        }
    }

    InvitationResponse replyInvitation(String mailbox, String folderName, long uid, String status,
            String accessToken) throws Exception {
        if (!List.of("ACCEPTED", "TENTATIVE", "DECLINED").contains(status))
            throw new IllegalArgumentException("Respuesta de invitación inválida");
        ICalendar.Invite invite;
        try (Store store = connect(mailbox, accessToken); Folder folder = folder(store, folderName)) {
            folder.open(Folder.READ_ONLY);
            Message original = ((UIDFolder) folder).getMessageByUID(uid);
            if (original == null) throw new IllegalArgumentException("Mensaje inexistente");
            invite = parse(original).invitation;
            if (invite == null || !invite.canReply(mailbox) || !address(original.getFrom(), invite.organizer()))
                throw new IllegalArgumentException("La invitación no puede responderse de forma segura");
        }

        MimeMessage reply = new MimeMessage(Session.getInstance(smtpProperties()));
        reply.setFrom(new InternetAddress(mailbox));
        reply.setRecipient(Message.RecipientType.TO, new InternetAddress(invite.organizer()));
        reply.setSubject("Respuesta: " + text(invite.summary(), "Invitación"), "UTF-8");
        reply.setSentDate(new Date());
        MimeBodyPart plain = new MimeBodyPart();
        plain.setText(switch (status) {
            case "ACCEPTED" -> "Acepté la invitación.";
            case "TENTATIVE" -> "Respondí como tentativa.";
            default -> "Rechacé la invitación.";
        }, "UTF-8");
        MimeBodyPart calendar = new MimeBodyPart();
        calendar.setDataHandler(new jakarta.activation.DataHandler(new ByteArrayDataSource(
                ICalendar.reply(invite, mailbox, status), "text/calendar; method=REPLY; charset=UTF-8")));
        calendar.setHeader("Content-Class", "urn:content-classes:calendarmessage");
        MimeMultipart content = new MimeMultipart("alternative");
        content.addBodyPart(plain);
        content.addBodyPart(calendar);
        reply.setContent(content);
        reply.saveChanges();
        Transport.send(reply);
        try (Store store = connect(mailbox, accessToken)) {
            Folder sent = sent(store);
            reply.setFlag(Flags.Flag.SEEN, true);
            sent.appendMessages(new Message[]{reply});
        } catch (Exception error) {
            LOG.log(Level.WARNING, "La respuesta se envió, pero no pudo guardarse en Enviados", error);
        }
        return new InvitationResponse(invite, status);
    }

    private static MimeMessage message(Session session, String mailbox, String recipients, String cc, String bcc,
            String subject, String markdown, String html, List<Upload> uploads) throws Exception {
        return message(session, mailbox, recipients, cc, bcc, subject, markdown, html, uploads, false);
    }

    private static MimeMessage message(Session session, String mailbox, String recipients, String cc, String bcc,
            String subject, String markdown, String html, List<Upload> uploads, boolean draft) throws Exception {
        if (subject == null || subject.length() > 200 || subject.chars().anyMatch(Character::isISOControl)
                || markdown == null || (!draft && markdown.isBlank()))
            throw new IllegalArgumentException("El asunto o el contenido no son válidos");
        InternetAddress[][] recipientsByType = draft ? new InternetAddress[][] {new InternetAddress[0],
                new InternetAddress[0], new InternetAddress[0]} : validateRecipients(recipients, cc, bcc);
        InternetAddress[] to = recipientsByType[0];
        InternetAddress[] copies = recipientsByType[1];
        InternetAddress[] hiddenCopies = recipientsByType[2];

        MimeMessage message = new MimeMessage(session);
        message.setFrom(new InternetAddress(mailbox));
        message.setRecipients(Message.RecipientType.TO, to);
        if (copies.length > 0) message.setRecipients(Message.RecipientType.CC, copies);
        if (hiddenCopies.length > 0) message.setRecipients(Message.RecipientType.BCC, hiddenCopies);
        message.setSubject(subject.strip(), "UTF-8");
        message.setSentDate(new Date());
        MimeBodyPart plain = new MimeBodyPart();
        plain.setText(markdown, "UTF-8");
        List<Upload> files = uploads == null ? List.of() : uploads;
        StringBuilder richBody = new StringBuilder(html);
        List<String> inlineCids = new ArrayList<>();
        for (Upload upload : files) if (upload.inline()) {
            String cid = inlineCid(inlineCids.size());
            inlineCids.add(cid);
            if (richBody.indexOf("cid:" + cid) < 0)
                richBody.append("<p><img src=\"cid:").append(cid).append("\" alt=\"")
                        .append(escape(upload.name())).append("\"></p>");
        }
        MimeBodyPart rich = new MimeBodyPart();
        rich.setContent(richBody.toString(), "text/html; charset=UTF-8");
        MimeMultipart content = new MimeMultipart("alternative");
        content.addBodyPart(plain);
        MimeMultipart related = new MimeMultipart("related");
        related.addBodyPart(rich);
        int inlineIndex = 0;
        for (Upload upload : files) if (upload.inline()) {
            MimeBodyPart image = new MimeBodyPart();
            image.setDataHandler(new jakarta.activation.DataHandler(new ByteArrayDataSource(upload.data(), upload.type())));
            if (draft) image.setFileName(MimeUtility.encodeText(upload.name(), "UTF-8", null));
            image.setDisposition(jakarta.mail.Part.INLINE);
            image.setHeader("Content-ID", "<" + inlineCids.get(inlineIndex++) + ">");
            related.addBodyPart(image);
        }
        MimeBodyPart relatedBody = new MimeBodyPart();
        relatedBody.setContent(related);
        relatedBody.setHeader("Content-Type", related.getContentType() + "; type=\"text/html\"");
        content.addBodyPart(inlineIndex > 0 ? relatedBody : rich);
        if (files.stream().anyMatch(upload -> !upload.inline())) {
            MimeMultipart mixed = new MimeMultipart("mixed");
            MimeBodyPart body = new MimeBodyPart();
            body.setContent(content);
            mixed.addBodyPart(body);
            for (Upload upload : files) if (!upload.inline()) mixed.addBodyPart(upload(upload));
            message.setContent(mixed);
        } else message.setContent(content);
        message.saveChanges();
        return message;
    }

    static String inlineCid(int index) {
        return "inline-" + (index + 1) + "@gator-mail";
    }

    static InternetAddress[][] validateRecipients(String to, String cc, String bcc) {
        InternetAddress[][] result = {addresses(to, "Para"), addresses(cc, "CC"), addresses(bcc, "CCO")};
        if (result[0].length == 0) throw new IllegalArgumentException("Para: agrega al menos un destinatario.");
        if (result[0].length + result[1].length + result[2].length > 100)
            throw new IllegalArgumentException("No se permiten más de 100 destinatarios.");
        return result;
    }

    private static InternetAddress[] addresses(String value, String field) {
        if (value == null || value.isBlank()) return new InternetAddress[0];
        try {
            InternetAddress[] result = InternetAddress.parse(recipientSeparators(value), false);
            for (InternetAddress address : result) address.validate();
            return result;
        } catch (jakarta.mail.internet.AddressException error) {
            String invalid = error.getRef() == null ? value : error.getRef();
            invalid = invalid.replaceAll("[\\p{Cntrl}]", " ");
            if (invalid.length() > 120) invalid = invalid.substring(0, 120) + "…";
            throw new IllegalArgumentException(field + ": revisa «" + invalid
                    + "». Usa direcciones completas, por ejemplo ana@empresa.com. Puedes separarlas con comas, punto y coma o espacios.");
        }
    }

    private static String recipientSeparators(String value) {
        StringBuilder result = new StringBuilder();
        boolean quoted = false, escaped = false, angle = false, group = false;
        int comments = 0;
        for (char c : value.toCharArray()) {
            if (escaped) { result.append(c); escaped = false; continue; }
            if (c == '\\' && (quoted || comments > 0)) { result.append(c); escaped = true; continue; }
            if (c == '"' && comments == 0) quoted = !quoted;
            if (!quoted) {
                if (c == '(') comments++;
                else if (c == ')' && comments > 0) comments--;
                if (comments == 0) {
                    if (c == '<') angle = true;
                    else if (c == '>') angle = false;
                    if (!angle) {
                        if (c == ':') group = true;
                        if (c == ';') {
                            if (!group) c = ',';
                            group = false;
                        }
                    }
                }
            }
            result.append(c);
        }
        return result.toString();
    }

    private static Folder drafts(Store store) throws Exception {
        for (Folder folder : store.getDefaultFolder().list("*"))
            if (label(part(folder.getFullName(), folder.getSeparator())).equals("Borradores")) return folder;
        Folder drafts = store.getFolder("Drafts");
        if (!drafts.exists() && !drafts.create(Folder.HOLDS_MESSAGES))
            throw new IllegalStateException("No fue posible crear la carpeta Borradores");
        return drafts;
    }

    private static Folder sent(Store store) throws Exception {
        for (Folder folder : store.getDefaultFolder().list("*"))
            if (label(part(folder.getFullName(), folder.getSeparator())).equals("Enviados")) return folder;
        Folder sent = store.getFolder("Sent");
        if (!sent.exists() && !sent.create(Folder.HOLDS_MESSAGES))
            throw new IllegalStateException("No fue posible crear la carpeta Enviados");
        return sent;
    }

    private static Folder trash(Store store) throws Exception {
        for (Folder folder : store.getDefaultFolder().list("*"))
            if (label(part(folder.getFullName(), folder.getSeparator())).equals("Papelera")) return folder;
        Folder trash = store.getFolder("Trash");
        if (!trash.exists() && !trash.create(Folder.HOLDS_MESSAGES))
            throw new IllegalStateException("No fue posible crear la carpeta Papelera");
        return trash;
    }

    static String destination(String source, String parent, String name, char separator) {
        String value = name == null ? "" : name.strip();
        if (value.isEmpty() || value.length() > 100 || value.indexOf(separator) >= 0
                || value.chars().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("Nombre de carpeta inválido");
        String target = parent == null || parent.isBlank() ? value : parent + separator + value;
        if (target.equals(source)) throw new IllegalArgumentException("La carpeta ya está en ese destino");
        if (target.startsWith(source + separator))
            throw new IllegalArgumentException("Una carpeta no puede moverse dentro de sí misma");
        return target;
    }

    private static Folder mutableFolder(Store store, String name) throws Exception {
        if (name == null || name.isBlank() || name.equalsIgnoreCase("INBOX"))
            throw new IllegalArgumentException("Esta carpeta no se puede modificar");
        Folder folder = store.getFolder(name);
        if (!folder.exists()) throw new IllegalArgumentException("La carpeta no existe");
        return folder;
    }

    private static void rename(Folder source, Folder destination) throws Exception {
        if (destination.exists()) throw new IllegalArgumentException("Ya existe una carpeta con ese nombre");
        if (!source.renameTo(destination)) throw new IllegalStateException("El servidor IMAP rechazó el cambio");
    }

    static String label(String name) {
        String value = name.toLowerCase(java.util.Locale.ROOT);
        if (value.equals("inbox")) return "Entrada";
        if (value.endsWith("sent") || value.endsWith("sent messages")) return "Enviados";
        if (value.endsWith("drafts")) return "Borradores";
        if (value.endsWith("junk") || value.endsWith("spam")) return "Spam";
        if (value.endsWith("trash") || value.endsWith("deleted")) return "Papelera";
        return name;
    }

    static String part(String name, char separator) {
        int index = name.lastIndexOf(separator);
        return index < 0 ? name : name.substring(index + 1);
    }

    static String parent(String name, char separator) {
        int index = name.lastIndexOf(separator);
        return index <= 0 ? "" : name.substring(0, index);
    }

    static int depth(String name, char separator) {
        return (int) name.chars().filter(value -> value == separator).count();
    }

    static String root(String name, char separator) {
        int index = name.indexOf(separator);
        return index < 0 ? name : name.substring(0, index);
    }

    private static int priority(String name) {
        return switch (label(name)) {
            case "Entrada" -> 0;
            case "Enviados" -> 1;
            case "Borradores" -> 2;
            case "Spam" -> 3;
            case "Papelera" -> 4;
            default -> 5;
        };
    }

    private static Folder folder(Store store, String name) throws Exception {
        Folder folder = store.getFolder(name);
        if (!folder.exists() || (folder.getType() & Folder.HOLDS_MESSAGES) == 0)
            throw new IllegalArgumentException("Carpeta IMAP inválida");
        return folder;
    }

    private Store connect(String mailbox, String accessToken) throws Exception {
        Properties properties = new Properties();
        properties.setProperty("mail.store.protocol", "imaps");
        properties.setProperty("mail.imaps.ssl.enable", "true");
        properties.setProperty("mail.imaps.auth.mechanisms", "XOAUTH2");
        properties.setProperty("mail.imaps.auth.plain.disable", "true");
        properties.setProperty("mail.imaps.auth.login.disable", "true");
        properties.setProperty("mail.imaps.connectiontimeout", "10000");
        properties.setProperty("mail.imaps.timeout", "15000");
        properties.setProperty("mail.imaps.writetimeout", "15000");
        Store store = Session.getInstance(properties).getStore();
        store.connect(host, port, mailbox, accessToken);
        return store;
    }

    private static Parsed parse(jakarta.mail.Part part) throws Exception {
        return parse(part, false);
    }

    private static Parsed parse(jakarta.mail.Part part, boolean draft) throws Exception {
        Parsed parsed = new Parsed();
        parse(part, "", parsed, draft);
        parsed.originalHtml = inlineImages(parsed.html, parsed.images);
        parsed.html = sanitizeHtml(parsed.html);
        return parsed;
    }

    private static void parse(jakarta.mail.Part part, String path, Parsed parsed, boolean draft) throws Exception {
        if (part.isMimeType("multipart/*")) {
            Multipart multipart = (Multipart) part.getContent();
            for (int i = 0; i < multipart.getCount(); i++)
                parse(multipart.getBodyPart(i), path.isEmpty() ? String.valueOf(i) : path + "." + i, parsed, draft);
            return;
        }
        String cid = contentId(part);
        if (part.isMimeType("image/*") && !cid.isBlank()) {
            if (draft) {
                parsed.attachments.add(new Attachment(path, fileName(part), part.getContentType(), part.getSize()));
                return;
            }
            byte[] data = part.getInputStream().readNBytes(5 * 1024 * 1024 + 1);
            String type = part.getContentType().split(";", 2)[0].toLowerCase(java.util.Locale.ROOT);
            long imageBytes = parsed.images.stream().mapToLong(image -> image.data().length).sum();
            if (parsed.images.size() < 10 && imageBytes + data.length <= 15 * 1024 * 1024
                    && data.length <= 5 * 1024 * 1024 && safeImage(type, data))
                parsed.images.add(new InlineImage(cid, type, data));
            return;
        }
        if (part.isMimeType("text/calendar")) {
            byte[] data = part.getInputStream().readNBytes(1_048_577);
            if (parsed.invitation == null) parsed.invitation = ICalendar.parse(data);
            if (jakarta.mail.Part.ATTACHMENT.equalsIgnoreCase(part.getDisposition()) || part.getFileName() != null)
                parsed.attachments.add(new Attachment(path, fileName(part), "text/calendar", part.getSize()));
            return;
        }
        if (jakarta.mail.Part.ATTACHMENT.equalsIgnoreCase(part.getDisposition()) || part.getFileName() != null) {
            parsed.attachments.add(new Attachment(path, fileName(part), "application/octet-stream", part.getSize()));
            return;
        }
        if (part.isMimeType("text/html") && parsed.html.isBlank())
            parsed.html = String.valueOf(part.getContent());
        else if (part.isMimeType("text/plain") && parsed.plain.isBlank())
            parsed.plain = String.valueOf(part.getContent());
    }

    private static jakarta.mail.Part part(jakarta.mail.Part root, String path) throws Exception {
        jakarta.mail.Part current = root;
        for (String value : path.split("\\.")) {
            if (!current.isMimeType("multipart/*")) throw new IllegalArgumentException("Adjunto inválido");
            Multipart multipart = (Multipart) current.getContent();
            int index = Integer.parseInt(value);
            if (index < 0 || index >= multipart.getCount()) throw new IllegalArgumentException("Adjunto inválido");
            current = multipart.getBodyPart(index);
        }
        return current;
    }

    private static MimeBodyPart upload(Upload upload) throws Exception {
        MimeBodyPart part = new MimeBodyPart();
        part.setDataHandler(new jakarta.activation.DataHandler(new ByteArrayDataSource(upload.data(), upload.type())));
        part.setFileName(MimeUtility.encodeText(upload.name(), "UTF-8", null));
        return part;
    }

    private static String inlineImages(String html, List<InlineImage> images) {
        String result = html;
        int replacements = 0;
        int embeddedChars = 0;
        for (InlineImage image : images) {
            String embedded = "data:" + image.type() + ";base64," + Base64.getEncoder().encodeToString(image.data());
            var matcher = java.util.regex.Pattern.compile("(?i:cid:)" + java.util.regex.Pattern.quote(image.cid())
                    + "(?=[\"'\\s)<>]|$)").matcher(result);
            StringBuilder bounded = new StringBuilder();
            while (matcher.find()) {
                String replacement = "";
                if (replacements < 40 && embedded.length() <= 20_000_000 - embeddedChars) {
                    replacement = embedded;
                    replacements++;
                    embeddedChars += embedded.length();
                }
                matcher.appendReplacement(bounded, java.util.regex.Matcher.quoteReplacement(replacement));
            }
            matcher.appendTail(bounded);
            result = bounded.toString();
        }
        return result;
    }

    private static String contentId(jakarta.mail.Part part) throws Exception {
        String[] headers = part.getHeader("Content-ID");
        if (headers == null || headers.length == 0) return "";
        return headers[0].strip().replaceAll("^<|>$", "");
    }

    private static String fileName(jakarta.mail.Part part) throws Exception {
        String name = part.getFileName() == null ? "archivo" : MimeUtility.decodeText(part.getFileName());
        name = name.replace('\\', '/');
        name = name.substring(name.lastIndexOf('/') + 1).replaceAll("[\\p{Cntrl}]", "").strip();
        return name.isEmpty() ? "archivo" : name.substring(0, Math.min(name.length(), 180));
    }

    static boolean safeImage(String type, byte[] data) {
        if (!List.of("image/png", "image/jpeg", "image/gif").contains(type) || data == null || data.length == 0)
            return false;
        try { return ImageIO.read(new ByteArrayInputStream(data)) != null; }
        catch (Exception ignored) { return false; }
    }

    private static String escape(String value) {
        return value.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String addresses(Address[] addresses) {
        if (addresses == null) return "";
        List<String> values = new ArrayList<>(addresses.length);
        for (Address address : addresses)
            values.add(address instanceof InternetAddress internet ? internet.toUnicodeString() : address.toString());
        return String.join(", ", values);
    }

    private static boolean address(Address[] addresses, String expected) {
        if (addresses == null) return false;
        for (Address value : addresses)
            if (value instanceof InternetAddress internet && expected.equalsIgnoreCase(internet.getAddress())) return true;
        return false;
    }

    private Properties smtpProperties() {
        Properties properties = new Properties();
        properties.setProperty("mail.transport.protocol", "smtp");
        properties.setProperty("mail.smtp.host", smtpHost);
        properties.setProperty("mail.smtp.port", String.valueOf(smtpPort));
        properties.setProperty("mail.smtp.ssl.enable", "true");
        properties.setProperty("mail.smtp.ssl.checkserveridentity", "true");
        properties.setProperty("mail.smtp.auth", "false");
        properties.setProperty("mail.smtp.connectiontimeout", "10000");
        properties.setProperty("mail.smtp.timeout", "15000");
        properties.setProperty("mail.smtp.writetimeout", "15000");
        return properties;
    }

    static String sanitizeHtml(String value) {
        // Keep CID references comparable when reusing saved inline images.
        return HTML.sanitize(value).replace("&#64;", "@");
    }

    static String composeHtml(String value, List<Upload> uploads) {
        StringBuilder result = new StringBuilder();
        HtmlSanitizer.sanitize(value, HTML.apply(HtmlStreamRenderer.create(result, ignored -> { })),
                receiver -> new HtmlStreamEventReceiverWrapper(receiver) {
                    @Override public void openTag(String name, List<String> attributes) {
                        if ("img".equals(name)) {
                            attributes = new ArrayList<>(attributes);
                            for (int i = 0; i + 1 < attributes.size(); i += 2) {
                                String source = attributes.get(i + 1);
                                if (!"src".equals(attributes.get(i)) || !source.regionMatches(true, 0, "data:", 0, 5)) continue;
                                int comma = source.indexOf(',');
                                String header = comma < 0 ? "" : source.substring(5, comma).toLowerCase(java.util.Locale.ROOT);
                                if (!List.of("image/png;base64", "image/jpeg;base64", "image/gif;base64").contains(header))
                                    throw new IllegalArgumentException("La imagen incrustada debe ser PNG, JPG o GIF");
                                byte[] data;
                                String encoded = source.substring(comma + 1).replaceAll("\\s", "");
                                if (uploads.size() >= 10 || encoded.length() > 4 * ((MAX_FILE_BYTES + 2) / 3))
                                    throw new IllegalArgumentException("Máximo 10 archivos y 25 MB en total");
                                try { data = Base64.getDecoder().decode(encoded); }
                                catch (IllegalArgumentException invalid) { throw new IllegalArgumentException("La imagen incrustada no es válida", invalid); }
                                String type = header.substring(0, header.indexOf(';'));
                                if (uploads.size() >= 10 || uploads.stream().mapToLong(upload -> upload.data().length).sum() + data.length > MAX_FILE_BYTES)
                                    throw new IllegalArgumentException("Máximo 10 archivos y 25 MB en total");
                                if (!safeImage(type, data)) throw new IllegalArgumentException("La imagen incrustada no es válida");
                                int index = (int) uploads.stream().filter(Upload::inline).count();
                                uploads.add(new Upload("imagen-" + (index + 1) + "." + type.substring(6), type, data, true));
                                attributes.set(i + 1, "cid:" + inlineCid(index));
                            }
                        }
                        super.openTag(name, attributes);
                    }
                });
        return result.toString().replace("&#64;", "@");
    }

    private static String text(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
