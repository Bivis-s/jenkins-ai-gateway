package io.jgw.web.ui;

import io.jgw.batch.BatchStore;
import io.jgw.batch.CartService;
import io.jgw.batch.DelayedSending;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ModelAttribute;

/**
 * Model attributes every UI page can use: {@code adminSignedIn} (navbar with Lock/Sign out) and {@code fmt}; for a
 * signed-in administrator also {@code cart} (the cart dock, {@code null} when unavailable), {@code currentPage} (see
 * {@link #currentPage}) and
 * {@code launchWindowMinutesLeft} (minutes left in the launch confirmation window, {@code null} when inactive) and, on
 * full pages, {@code delayedSending} (the number of batches with a delay that are still being sent, shown next to Lock
 * and Sign out; {@code null} when there is none or it cannot be read).
 */
@ControllerAdvice(basePackageClasses = UiModelAdvice.class)
public class UiModelAdvice {

    private final ObjectProvider<CartService> cart;
    private final ObjectProvider<LaunchConfirmation> confirmation;
    private final ObjectProvider<BatchStore> store;

    public UiModelAdvice(ObjectProvider<CartService> cart, ObjectProvider<LaunchConfirmation> confirmation,
                         ObjectProvider<BatchStore> store) {
        this.cart = cart;
        this.confirmation = confirmation;
        this.store = store;
    }

    @ModelAttribute
    void common(Model model, HttpServletRequest request) {
        boolean admin = isAdmin(SecurityContextHolder.getContext().getAuthentication());
        model.addAttribute("adminSignedIn", admin);
        model.addAttribute("fmt", UiFormat.INSTANCE);
        if (admin) {
            model.addAttribute("cart", cart(request));
            model.addAttribute("currentPage", currentPage(request));
            LaunchConfirmation c = confirmation.getIfAvailable();
            model.addAttribute("launchWindowMinutesLeft", c == null ? null : c.minutesLeft(request).orElse(null));
            model.addAttribute("delayedSending", delayedSending(request));
        }
    }

    /**
     * The number of batches with a delay that are still being sent, for the hint next to Lock and Sign out; read only
     * for a full page (a GET that is not an htmx request), {@code null} when there is none or the store cannot be read.
     */
    private Integer delayedSending(HttpServletRequest request) {
        BatchStore s = store.getIfAvailable();
        if (s == null || !"GET".equals(request.getMethod()) || request.getHeader("HX-Request") != null) {
            return null;
        }
        try {
            int n = DelayedSending.count(s, Instant.now());
            return n > 0 ? n : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * The page the dock forms return to without JavaScript ({@code back}): for a GET its own path and query, validated
     * and re-encoded by {@link LocalRedirects#page(String, String)}; {@code /} otherwise (a page rendered for a POST,
     * unless its controller sets a better one). Never taken from the {@code Referer} header.
     */
    static String currentPage(HttpServletRequest request) {
        if (!"GET".equals(request.getMethod())) {
            return LocalRedirects.HOME.url();
        }
        return LocalRedirects.page(request.getRequestURI(), request.getQueryString()).url();
    }

    /** The cart for the dock of every signed-in page; {@code null} when it cannot be read (store or vault). */
    private CartService.Cart cart(HttpServletRequest request) {
        CartService c = cart.getIfAvailable();
        if (c == null) {
            return null;
        }
        try {
            return c.cart();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** {@code true} for an authenticated admin session authentication. */
    static boolean isAdmin(Authentication auth) {
        if (auth == null || !auth.isAuthenticated()) {
            return false;
        }
        for (GrantedAuthority a : auth.getAuthorities()) {
            if (UiSecurityConfig.ADMIN_AUTHORITY.equals(a.getAuthority())) {
                return true;
            }
        }
        return false;
    }
}
