package io.jgw.web.ui;

import io.jgw.core.VaultLockListener;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionEvent;
import jakarta.servlet.http.HttpSessionListener;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.context.SecurityContextHolderStrategy;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.stereotype.Component;

/**
 * Registry of signed-in admin sessions (decisions E12, E13) and bound on anonymous sessions.
 *
 * <ul>
 *   <li>{@link #signIn} is the <b>only</b> way an admin session comes into existence. It is called by the UI
 *       only after the vault accepted the master password ({@code setup} or {@code unlock}). The previous session
 *       (if any) is invalidated and a new one created, so the session id always changes on sign-in (session
 *       fixation protection) and nothing set before sign-in (including the CSRF token) survives.</li>
 *   <li>{@link #onLock()}: locking the vault invalidates <b>every</b> admin session.</li>
 *   <li>An admin session ends after {@code server.servlet.session.timeout} (15 min) of inactivity and, regardless
 *       of activity, {@value #MAX_ADMIN_LIFETIME_MINUTES} minutes after sign-in (absolute lifetime, enforced by
 *       {@link #isActive} on every request through {@link AdminSessionGuardFilter}; decision E12). Neither locks
 *       the vault.</li>
 *   <li><b>Anonymous sessions</b> (created when the setup/unlock page renders its CSRF token) idle out after
 *       {@value #ANONYMOUS_IDLE_SECONDS} s, and at most {@value #DEFAULT_MAX_ANONYMOUS} exist at a time: when a
 *       new one would exceed the cap, the oldest anonymous session is invalidated. So cookie-less page views by
 *       a local process cannot grow the heap without bound, and the newest sign-in page always keeps its
 *       session (decision E13).</li>
 * </ul>
 * The master password is never stored in the session or anywhere else.
 *
 * <h2>Launch confirmation window (decision H5)</h2>
 * After the master password was typed for a launch, further launches of the same admin session need no password
 * until the window ends. The window is only a point in time kept in this registry (process memory; never a session
 * attribute or cookie). It is never extended by actions and ends on its timer, with End now, on sign-out, on a vault
 * lock, when the session expires (idle or absolute lifetime) and on a restart. Each end is journaled once as
 * {@value #WINDOW_OPERATION}; an end by the timer is noticed later (next page view of the session, sign-out, lock or
 * session end) and journaled with the time the window ran out. A restart loses the window without a record; the
 * record of its opening names its planned end.
 */
@Component
public class AdminSessions implements VaultLockListener, HttpSessionListener {

    static final String PRINCIPAL = "admin";
    static final int MAX_ADMIN_LIFETIME_MINUTES = 60;
    static final Duration MAX_ADMIN_LIFETIME = Duration.ofMinutes(MAX_ADMIN_LIFETIME_MINUTES);
    static final int ANONYMOUS_IDLE_SECONDS = 120;
    static final int DEFAULT_MAX_ANONYMOUS = 2000;

    static final String WINDOW_OPERATION = "admin.launch-window";

    /** A signed-in session and its launch confirmation window. */
    private static final class Registered {
        private final HttpSession session;
        private final Instant signedInAt;
        private volatile Instant launchConfirmedUntil;

        Registered(HttpSession session, Instant signedInAt) {
            this.session = session;
            this.signedInAt = signedInAt;
        }

        HttpSession session() {
            return session;
        }

        Instant signedInAt() {
            return signedInAt;
        }

        /** Clears the window and returns its end, or {@code null} if there was none (exactly once per window). */
        synchronized Instant takeWindow() {
            Instant until = launchConfirmedUntil;
            launchConfirmedUntil = null;
            return until;
        }
    }

    private final Map<String, Registered> sessions = new ConcurrentHashMap<>();
    /** Anonymous sessions in creation order (oldest first). Guarded by itself. */
    private final LinkedHashMap<String, HttpSession> anonymous = new LinkedHashMap<>();
    private final HttpSessionSecurityContextRepository contextRepository;
    private final SecurityContextHolderStrategy holder = SecurityContextHolder.getContextHolderStrategy();
    private final int adminIdleSeconds;
    private volatile Clock clock = Clock.systemUTC();
    private volatile int maxAnonymous = DEFAULT_MAX_ANONYMOUS;
    private final ObjectProvider<UiJournal> journal;

    @Autowired
    public AdminSessions(HttpSessionSecurityContextRepository uiSecurityContextRepository,
                         @Value("${server.servlet.session.timeout:15m}") Duration adminIdle,
                         ObjectProvider<UiJournal> journal) {
        this.contextRepository = uiSecurityContextRepository;
        this.journal = journal;
        this.adminIdleSeconds = (int) Math.clamp(adminIdle.toSeconds(), 60, MAX_ADMIN_LIFETIME.toSeconds());
    }

    /** Establishes a fresh admin session for this request (new session id). */
    public void signIn(HttpServletRequest request, HttpServletResponse response) {
        HttpSession old = request.getSession(false);
        if (old != null) {
            invalidate(old);
        }
        HttpSession session = request.getSession(true);
        forgetAnonymous(session.getId());
        session.setMaxInactiveInterval(adminIdleSeconds);
        Authentication auth = UsernamePasswordAuthenticationToken.authenticated(PRINCIPAL, null,
                List.of(new SimpleGrantedAuthority(UiSecurityConfig.ADMIN_AUTHORITY)));
        SecurityContext context = holder.createEmptyContext();
        context.setAuthentication(auth);
        holder.setContext(context);
        contextRepository.saveContext(context, request, response);
        sessions.put(session.getId(), new Registered(session, clock.instant()));
    }

    /** Ends the current admin session only; the vault stays unlocked. */
    public void signOut(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            endWindow(session, "signed out");
            invalidate(session);
        }
        holder.clearContext();
    }

    /**
     * {@code true} if the session was created by {@link #signIn}, is still registered and is younger than the
     * absolute lifetime. An over-age session is unregistered here (the caller invalidates it).
     */
    public boolean isActive(HttpSession session) {
        if (session == null) {
            return false;
        }
        String id;
        try {
            id = session.getId();
        } catch (IllegalStateException invalid) {
            return false;
        }
        Registered r = sessions.get(id);
        if (r == null) {
            return false;
        }
        if (!clock.instant().isBefore(r.signedInAt().plus(MAX_ADMIN_LIFETIME))) {
            if (sessions.remove(id, r)) {
                windowGone(r, "session expired");
            }
            return false;
        }
        return true;
    }

    // ------------------------------------------------------------------ launch confirmation window

    /** Time left in the launch confirmation window of an active admin session; empty when there is none. */
    public Optional<Duration> launchWindowLeft(HttpSession session) {
        Registered r = registered(session);
        if (r == null) {
            return Optional.empty();
        }
        Instant until = r.launchConfirmedUntil;
        Instant now = clock.instant();
        if (until == null) {
            return Optional.empty();
        }
        if (!now.isBefore(until)) {
            // an elapsed window is gone for good, even if the clock is later set back
            windowGone(r, "timer");
            return Optional.empty();
        }
        return Optional.of(Duration.between(now, until));
    }

    /**
     * Opens (or restarts) the window of an active admin session for {@code length} from now; called only after the
     * vault accepted the master password. Nothing happens for a non-positive length or an unknown session.
     *
     * @return {@code true} if a window was opened
     */
    public boolean openLaunchWindow(HttpSession session, Duration length) {
        Registered r = registered(session);
        if (r == null || length == null || length.isZero() || length.isNegative()) {
            return false;
        }
        Instant previous = r.takeWindow();
        if (previous != null && !clock.instant().isBefore(previous)) {
            // an earlier window ran out unnoticed: journal its end before the new one starts
            UiJournal j = journal.getIfAvailable();
            if (j != null) {
                j.successAt(WINDOW_OPERATION, "ended: timer", previous);
            }
        }
        Instant until = clock.instant().plus(length);
        Instant sessionEnd = r.signedInAt().plus(MAX_ADMIN_LIFETIME);
        r.launchConfirmedUntil = until.isAfter(sessionEnd) ? sessionEnd : until;
        return true;
    }

    /**
     * Ends the window of the session (End now).
     *
     * @return {@code true} if a window was active
     */
    public boolean endLaunchWindow(HttpSession session) {
        return endWindow(session, "ended by the administrator");
    }

    private boolean endWindow(HttpSession session, String reason) {
        Registered r = registered(session);
        return r != null && windowGone(r, reason);
    }

    /**
     * Clears the window and journals its end once: now with {@code reason} if it was still active, else as ended by
     * its timer at the time it ran out (noticed later, for example on the next page view or when the session ends).
     *
     * @return {@code true} if the window was still active
     */
    private boolean windowGone(Registered r, String reason) {
        Instant until = r.takeWindow();
        if (until == null) {
            return false;
        }
        boolean active = clock.instant().isBefore(until);
        UiJournal j = journal.getIfAvailable();
        if (j != null) {
            if (active) {
                j.success(WINDOW_OPERATION, "ended: " + reason, System.nanoTime());
            } else {
                j.successAt(WINDOW_OPERATION, "ended: timer", until);
            }
        }
        return active;
    }

    private Registered registered(HttpSession session) {
        if (session == null || !isActive(session)) {
            return null;
        }
        try {
            return sessions.get(session.getId());
        } catch (IllegalStateException invalid) {
            return null;
        }
    }

    /** Number of registered admin sessions (diagnostics/tests). */
    public int count() {
        return sessions.size();
    }

    /** Number of tracked anonymous (not signed-in) sessions (diagnostics/tests). */
    public int anonymousCount() {
        synchronized (anonymous) {
            return anonymous.size();
        }
    }

    @Override
    public void onLock() {
        for (Registered r : new ArrayList<>(sessions.values())) {
            windowGone(r, "vault locked");
            invalidate(r.session());
        }
        sessions.clear();
    }

    /** Every new session starts anonymous: short idle timeout, counted against the cap. */
    @Override
    public void sessionCreated(HttpSessionEvent event) {
        HttpSession session = event.getSession();
        List<HttpSession> evicted = new ArrayList<>();
        try {
            session.setMaxInactiveInterval(ANONYMOUS_IDLE_SECONDS);
            synchronized (anonymous) {
                anonymous.put(session.getId(), session);
                Iterator<Map.Entry<String, HttpSession>> it = anonymous.entrySet().iterator();
                while (anonymous.size() > Math.max(1, maxAnonymous) && it.hasNext()) {
                    Map.Entry<String, HttpSession> oldest = it.next();
                    if (oldest.getValue() == session) {
                        continue;
                    }
                    it.remove();
                    evicted.add(oldest.getValue());
                }
            }
        } catch (IllegalStateException alreadyInvalid) {
            // fine
        }
        for (HttpSession s : evicted) {
            invalidateQuietly(s);
        }
    }

    @Override
    public void sessionDestroyed(HttpSessionEvent event) {
        String id = event.getSession().getId();
        Registered r = sessions.remove(id);
        if (r != null) {
            windowGone(r, "session expired");
        }
        forgetAnonymous(id);
    }

    private void forgetAnonymous(String id) {
        synchronized (anonymous) {
            anonymous.remove(id);
        }
    }

    private void invalidate(HttpSession session) {
        try {
            sessions.remove(session.getId());
            forgetAnonymous(session.getId());
        } catch (IllegalStateException alreadyInvalid) {
            // fine
        }
        invalidateQuietly(session);
    }

    private static void invalidateQuietly(HttpSession session) {
        try {
            session.invalidate();
        } catch (IllegalStateException alreadyInvalid) {
            // fine
        }
    }

    // ------------------------------------------------------------------ tests

    void clock(Clock clock) {
        this.clock = clock;
    }

    void maxAnonymous(int max) {
        this.maxAnonymous = max;
    }
}
