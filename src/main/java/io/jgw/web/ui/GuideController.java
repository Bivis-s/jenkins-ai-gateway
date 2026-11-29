package io.jgw.web.ui;

import io.jgw.core.OperationCatalog;
import io.jgw.vault.VaultAdminService;
import io.jgw.vault.VaultView;
import io.jgw.web.GatewayProperties;
import io.jgw.web.help.AgentHelp;
import java.util.List;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

/**
 * Agent guide screen: exactly the text {@code GET /api/v1/help} returns for the current policy
 * ({@link AgentHelp#index}) and the {@code CLAUDE.md} snippet ({@link AgentHelp#claudeMdSnippet(String)}), both with
 * the configured public base URL ({@code gateway.public-base-url}).
 */
@Controller
public class GuideController {

    private final VaultAdminService vault;
    private final String apiBaseUrl;

    public GuideController(VaultAdminService vault, GatewayProperties properties) {
        this.vault = vault;
        this.apiBaseUrl = properties.apiBaseUrl();
    }

    @GetMapping("/agent/guide")
    String page(Model model) {
        List<String> enabled = vault.view().operations().stream().filter(VaultView.OperationView::enabled)
                .map(VaultView.OperationView::id).toList();
        model.addAttribute("helpIndex", AgentHelp.index(enabled, apiBaseUrl));
        model.addAttribute("claudeMd", AgentHelp.claudeMdSnippet(apiBaseUrl));
        model.addAttribute("tokenEnv", OperationCatalog.TOKEN_ENV);
        model.addAttribute("baseUrl", apiBaseUrl);
        model.addAttribute("active", "guide");
        return "guide";
    }
}
