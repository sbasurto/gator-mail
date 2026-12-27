package gator.mail;

import java.util.logging.Logger;

/** Only authenticated callers supply mailbox and token. Cache errors never retry a mutation. */
final class MailReader {
    private static final Logger LOG = Logger.getLogger(MailReader.class.getName());
    private final MailCache cache;
    private final ImapMailbox imap;

    MailReader(MailCache cache, ImapMailbox imap) {
        this.cache = cache;
        this.imap = imap;
    }

    private static void failure(Exception error) {
        LOG.warning("Caché de correo no disponible: " + error.getClass().getSimpleName());
    }

    private MailCache.Entry lookup(MailCache.Key key) {
        try { return cache.lookup(key); }
        catch (Exception error) { failure(error); return null; }
    }

    ImapMailbox.Mail read(String mailbox, String folder, long uid, String token, boolean peek) throws Exception {
        var entry = lookup(new MailCache.Key(mailbox, folder, uid));
        if (entry != null && entry.mail() != null) {
            if (!peek && !entry.seen())
                imap.setFlag(mailbox, folder, new long[]{uid}, false, true, token, entry.validity());
            return entry.mail();
        }
        var mail = imap.read(mailbox, folder, uid, token, peek, entry == null ? 0 : entry.validity());
        if (entry != null && mail != null) {
            try { cache.save(entry.id(), mail); }
            catch (Exception error) { failure(error); }
        }
        return mail;
    }

    ImapMailbox.Download download(String mailbox, String folder, long uid, String part, String token) throws Exception {
        var key = new MailCache.Key(mailbox, folder, uid);
        try {
            var hit = cache.attachment(key, part);
            if (hit != null) return hit;
        } catch (Exception error) { failure(error); }
        var entry = lookup(key);
        var result = imap.download(mailbox, folder, uid, part, token, entry == null ? 0 : entry.validity());
        if (entry != null) {
            try { cache.saveAttachment(entry.id(), part, result); }
            catch (Exception error) { failure(error); }
        }
        return result;
    }

    boolean localSearch(String mailbox, ImapMailbox.FolderInfo folder) {
        if (folder.uidValidity() <= 0) return false;
        try { return cache.complete(mailbox, folder); }
        catch (Exception error) { failure(error); return false; }
    }
}
