package io.jgw.web.ui;

import io.jgw.core.GatewayException;
import io.jgw.core.OperationCatalog;
import io.jgw.vault.CreatedAgentToken;
import io.jgw.vault.VaultAdminService;
import io.jgw.vault.VaultView;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Agent tokens screen: create (the plaintext is rendered exactly once, directly in the POST response;
 * it is never put into the session, a flash attribute or a log), list, revoke. Create and revoke need the master
 * password and the form's revision; create also needs the confirmation that the agent has no access to Docker.
 */
@Controller
public class TokensController {

    private final VaultAdminService vault;
    private final AdminActions actions;

    public TokensController(VaultAdminService vault, AdminActions actions) {
        this.vault = vault;
        this.actions = actions;
    }

    @GetMapping("/agent/tokens")
    String page(Model model) {
        return view(model, "", "");
    }

    @PostMapping("/agent/tokens/create")
    String create(@RequestParam(defaultValue = "") String name, @RequestParam(defaultValue = "") String expiresOn,
                  @RequestParam long revision, @RequestParam(defaultValue = "") String masterPassword,
                  @RequestParam(defaultValue = "false") boolean dockerConfirmed,
                  HttpServletResponse response, Model model) {
        CreatedAgentToken created;
        try {
            created = actions.policyChange("admin.token.create", name.strip(), masterPassword,
                    pw -> vault.createAgentToken(pw, revision, name, parseExpiry(expiresOn), dockerConfirmed));
        } catch (FormRejected e) {
            e.apply(model, response, "create");
            return view(model, name, expiresOn);
        }
        // Rendered once, right here; the page is no-store (HostFilter) and the token is not kept anywhere.
        response.setHeader("Cache-Control", "no-store");
        model.addAttribute("created", created);
        model.addAttribute("tokenEnv", OperationCatalog.TOKEN_ENV);
        model.addAttribute("active", "tokens");
        return "token-created";
    }

    @PostMapping("/agent/tokens/revoke")
    String revoke(@RequestParam String tokenId, @RequestParam long revision,
                  @RequestParam(defaultValue = "") String masterPassword, HttpServletResponse response, Model model,
                  RedirectAttributes flash) {
        String name = vault.view().agentTokens().stream().filter(t -> t.id().equals(tokenId))
                .map(VaultView.AgentTokenView::name).findFirst().orElse(null);
        try {
            actions.policyChange("admin.token.revoke", name, masterPassword,
                    pw -> vault.revokeAgentToken(pw, revision, tokenId));
        } catch (FormRejected e) {
            e.apply(model, response, "revoke:" + tokenId);
            return view(model, "", "");
        }
        flash.addFlashAttribute("notice", "Token " + (name == null ? "" : name + " ") + "revoked. It stops working on the next request.");
        return "redirect:/agent/tokens";
    }

    /** {@code yyyy-MM-dd} (UTC): the token is valid through that day and expires at the start of the next one. */
    static Instant parseExpiry(String expiresOn) {
        if (expiresOn == null || expiresOn.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(expiresOn.strip()).plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant();
        } catch (DateTimeParseException e) {
            throw GatewayException.invalidArgument("expiresAt", "Enter the expiry date as YYYY-MM-DD.");
        }
    }

    private String view(Model model, String name, String expiresOn) {
        VaultView view = vault.view();
        model.addAttribute("revision", view.revision());
        model.addAttribute("tokens", view.agentTokens());
        model.addAttribute("name", name);
        model.addAttribute("expiresOn", expiresOn);
        model.addAttribute("tokenEnv", OperationCatalog.TOKEN_ENV);
        model.addAttribute("active", "tokens");
        return "tokens";
    }
}
