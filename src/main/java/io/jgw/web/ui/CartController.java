package io.jgw.web.ui;

import io.jgw.batch.BatchStoreUnavailableException;
import io.jgw.batch.CartService;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JobName;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Locale;
import java.util.Set;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.FlashMap;
import org.springframework.web.servlet.FlashMapManager;
import org.springframework.web.servlet.View;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;
import org.springframework.web.servlet.support.RequestContextUtils;

/**
 * The cart of jobs for one batch launch (stored in the batch store). Changing it needs only the admin session
 * (CSRF-protected forms): it launches nothing. Launching the cart goes through the launch form and its confirmation.
 *
 * <p>The page the form came from stays. The dock forms carry that page as {@code back}
 * (rendered by the server from its own request, {@link UiModelAdvice}); "Add to batch" carries the folder, search and
 * view of the home screen. {@code back} is used only after {@link LocalRedirects#page(String)}: a known GET page of
 * this UI with a re-encoded query, otherwise {@code /}.
 * <ul>
 *   <li>Without JavaScript: 303 to that page, with the flash attribute {@code cartOpen} (the dock is rendered open)
 *       and the notice or warning.</li>
 *   <li>With htmx ({@code HX-Request: true}): the dock alone, open, with the new count and the message, swapped in
 *       place. A page that shows the cart itself (the launch form of the cart, the template editor started from the
 *       cart) is loaded again ({@code HX-Redirect} to it); the home screen is reloaded ({@code HX-Refresh}) when the
 *       cart became full or stopped being full, because its "Add to batch" buttons depend on that. A reload carries
 *       {@code cartOpen} and the message as a flash attribute for that path.</li>
 * </ul>
 */
@Controller
public class CartController {

    static final String DOCK = "fragments/cart :: dock";
    private static final Set<String> TRUE = Set.of("true", "1", "on", "yes");

    private final CartService cart;

    public CartController(CartService cart) {
        this.cart = cart;
    }

    /** The cart panel alone (HTMX). */
    @GetMapping("/cart/panel")
    String panel(Model model) {
        try {
            model.addAttribute("cart", cart.cart());
        } catch (BatchStoreUnavailableException e) {
            model.addAttribute("cart", null);
        }
        return "fragments/cart :: panel";
    }

    @PostMapping("/cart/add")
    String add(@RequestParam(defaultValue = "") String job, @RequestParam(required = false) String folder,
               @RequestParam(defaultValue = "false") boolean asAgent, @RequestParam(required = false) String q,
               HttpServletRequest request, HttpServletResponse response, Model model, RedirectAttributes flash) {
        LocalRedirects.Page back = LocalRedirects.page(HomeController.homeUrl(folder, asAgent, q));
        Boolean fullBefore = full();
        Outcome outcome;
        try {
            JobName name = JobName.parse(job, "job");
            cart.add(name);
            outcome = Outcome.notice("Added " + name.fullName() + " to the batch (" + cart.cart().count() + ").");
        } catch (GatewayException e) {
            if (e.code() == ErrorCode.VAULT_LOCKED) {
                throw e;
            }
            outcome = Outcome.warning(HomeController.message(e).prefixed("Not added: "));
        } catch (BatchStoreUnavailableException e) {
            outcome = Outcome.warning("Not added: " + e.getMessage());
        }
        return answer(back, fullBefore, outcome, request, response, model, flash);
    }

    @PostMapping("/cart/remove")
    String remove(@RequestParam(defaultValue = "0") int position, @RequestParam(defaultValue = "") String back,
                  HttpServletRequest request, HttpServletResponse response, Model model, RedirectAttributes flash) {
        Boolean fullBefore = full();
        Outcome outcome = Outcome.NONE;
        try {
            if (!cart.remove(position)) {
                outcome = Outcome.warning("That entry is no longer in the batch.");
            }
        } catch (BatchStoreUnavailableException e) {
            outcome = Outcome.warning("Not changed: " + e.getMessage());
        }
        return answer(LocalRedirects.page(back), fullBefore, outcome, request, response, model, flash);
    }

    @PostMapping("/cart/duplicate")
    String duplicate(@RequestParam(defaultValue = "0") int position, @RequestParam(defaultValue = "") String back,
                     HttpServletRequest request, HttpServletResponse response, Model model, RedirectAttributes flash) {
        Boolean fullBefore = full();
        Outcome outcome = Outcome.NONE;
        try {
            if (!cart.duplicate(position)) {
                outcome = Outcome.warning("That entry is no longer in the batch.");
            }
        } catch (GatewayException e) {
            if (e.code() == ErrorCode.VAULT_LOCKED) {
                throw e;
            }
            outcome = Outcome.warning("Not added: " + e.getMessage());
        } catch (BatchStoreUnavailableException e) {
            outcome = Outcome.warning("Not changed: " + e.getMessage());
        }
        return answer(LocalRedirects.page(back), fullBefore, outcome, request, response, model, flash);
    }

    @PostMapping("/cart/clear")
    String clear(@RequestParam(defaultValue = "") String back, HttpServletRequest request,
                 HttpServletResponse response, Model model, RedirectAttributes flash) {
        Boolean fullBefore = full();
        Outcome outcome;
        try {
            cart.clear();
            outcome = Outcome.notice("The batch was cleared.");
        } catch (BatchStoreUnavailableException e) {
            outcome = Outcome.warning("Not changed: " + e.getMessage());
        }
        return answer(LocalRedirects.page(back), fullBefore, outcome, request, response, model, flash);
    }

    /** A message for the administrator: at most one of notice and warning. */
    record Outcome(String notice, UiMessage warning) {
        static final Outcome NONE = new Outcome(null, null);

        static Outcome notice(String text) {
            return new Outcome(text, null);
        }

        static Outcome warning(String text) {
            return warning(UiMessage.plain(text));
        }

        static Outcome warning(UiMessage message) {
            return new Outcome(null, message);
        }
    }

    /** {@code true} when the cart is full, {@code null} when it cannot be read. */
    private Boolean full() {
        try {
            return cart.cart().full();
        } catch (BatchStoreUnavailableException e) {
            return null;
        }
    }

    private String answer(LocalRedirects.Page back, Boolean fullBefore, Outcome outcome, HttpServletRequest request,
                          HttpServletResponse response, Model model, RedirectAttributes flash) {
        if (!"true".equals(request.getHeader("HX-Request"))) {
            flash.addFlashAttribute("cartOpen", true);
            if (outcome.notice() != null) {
                flash.addFlashAttribute("notice", outcome.notice());
            }
            if (outcome.warning() != null) {
                flash.addFlashAttribute("warning", outcome.warning().value());
            }
            request.setAttribute(View.RESPONSE_STATUS_ATTRIBUTE, HttpStatus.SEE_OTHER);
            return "redirect:" + back.url();
        }
        CartService.Cart now;
        try {
            now = cart.cart();
        } catch (BatchStoreUnavailableException e) {
            now = null;
        }
        if (showsTheCart(back)) {
            reloadFlash(back, outcome, request, response);
            response.setHeader("HX-Redirect", back.url());
        } else if (back.path().equals("/") && (now == null || fullBefore == null || now.full() != fullBefore)) {
            reloadFlash(back, outcome, request, response);
            response.setHeader("HX-Refresh", "true");
        }
        model.addAttribute("cart", now);
        model.addAttribute("cartOpen", true);
        model.addAttribute("cartNotice", outcome.notice());
        model.addAttribute("cartWarning", outcome.warning() == null ? null : outcome.warning().value());
        model.addAttribute("currentPage", back.url());
        return DOCK;
    }

    /**
     * {@code true} for a page that shows the cart's jobs: the launch form of the cart and the template editor started
     * from the cart. A change made there loads the page again.
     */
    static boolean showsTheCart(LocalRedirects.Page page) {
        return switch (page.path()) {
            case "/launch" -> page.param("cart").map(v -> TRUE.contains(v.toLowerCase(Locale.ROOT))).orElse(false)
                    && page.param("template").isEmpty() && page.param("draft").isEmpty()
                    && page.param("rerun").isEmpty();
            case "/templates/new" -> page.param("from").filter("cart"::equals).isPresent()
                    && page.param("clone").isEmpty() && page.param("batch").isEmpty();
            default -> false;
        };
    }

    /** The dock state for the page htmx loads again: a flash map bound to its path (any query). */
    private static void reloadFlash(LocalRedirects.Page back, Outcome outcome, HttpServletRequest request,
                                    HttpServletResponse response) {
        FlashMap map = new FlashMap();
        map.put("cartOpen", true);
        if (outcome.notice() != null) {
            map.put("notice", outcome.notice());
        }
        if (outcome.warning() != null) {
            map.put("warning", outcome.warning().value());
        }
        map.setTargetRequestPath(back.path());
        FlashMapManager manager = RequestContextUtils.getFlashMapManager(request);
        if (manager != null) {
            manager.saveOutputFlashMap(map, request, response);
        }
    }
}
