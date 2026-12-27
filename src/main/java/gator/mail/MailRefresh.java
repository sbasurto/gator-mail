package gator.mail;

import jakarta.servlet.http.HttpSession;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;

/** One recurring task per active mailbox. Never store OAuth tokens or extend a session. */
final class MailRefresh implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(MailRefresh.class.getName());
    private final ScheduledExecutorService workers = Executors.newScheduledThreadPool(2,
            Thread.ofPlatform().daemon().name("mail-refresh-", 0).factory());
    private final ConcurrentHashMap<String, Watch> active = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> destinations = new ConcurrentHashMap<>();
    private final Refresh work;

    @FunctionalInterface
    interface Refresh {
        void run(String mailbox, String folder, String token, int cycle) throws Exception;
    }

    private record Watch(HttpSession session, String subject, String folder) {
        String token() {
            try {
                synchronized (session) {
                    if (!subject.equals(session.getAttribute("oidc.subject"))
                            || !Boolean.TRUE.equals(session.getAttribute("mail.challenge.verified"))
                            || !(session.getAttribute("oidc.expires") instanceof Number expires)
                            || expires.longValue() <= System.currentTimeMillis() + 30_000) return null;
                    return (String) session.getAttribute("oidc.access");
                }
            } catch (IllegalStateException expired) { return null; }
        }
    }

    MailRefresh(Refresh work) { this.work = work; }

    void watch(String mailbox, String folder, HttpSession session) {
        if (!(session.getAttribute("oidc.subject") instanceof String subject)) return;
        if (active.put(mailbox, new Watch(session, subject, folder)) == null)
            workers.schedule(() -> tick(mailbox, 0), 2, TimeUnit.SECONDS);
    }

    void prioritize(String mailbox, String destination, HttpSession session) {
        destinations.put(mailbox, destination);
        watch(mailbox, destination, session);
    }

    private void tick(String mailbox, int cycle) {
        var watch = active.get(mailbox);
        if (watch == null) return;
        String token = watch.token();
        String destination = destinations.remove(mailbox);
        if (token == null && active.remove(mailbox, watch)) return;
        try {
            if (token != null) work.run(mailbox, destination == null ? watch.folder() : destination, token, cycle);
        } catch (Exception error) {
            LOG.warning("Se reintentará la sincronización de correo: " + error.getClass().getSimpleName());
        } finally {
            if (!workers.isShutdown()) workers.schedule(() -> tick(mailbox, cycle + 1), 60, TimeUnit.SECONDS);
        }
    }

    void collect(MailCache cache) {
        workers.scheduleWithFixedDelay(() -> {
            try { cache.collect(java.time.Instant.now().minusSeconds(3600)); }
            catch (Exception error) { LOG.warning("No se pudo depurar la caché de adjuntos"); }
        }, 1, 60, TimeUnit.MINUTES);
    }

    @Override public void close() {
        active.clear();
        destinations.clear();
        workers.shutdownNow();
    }
}
