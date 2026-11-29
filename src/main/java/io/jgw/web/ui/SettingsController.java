package io.jgw.web.ui;

import io.jgw.core.Limits;
import io.jgw.vault.VaultAdminService;
import io.jgw.vault.VaultManager;
import io.jgw.vault.VaultView;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Arrays;
import java.util.Map;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Settings screen: protective limits (in display units with their bounds) together with the launch
 * confirmation window, and the master password change. Both need the (current) master password and the form's
 * revision.
 */
@Controller
public class SettingsController {

    private final VaultAdminService vault;
    private final AdminActions actions;

    public SettingsController(VaultAdminService vault, AdminActions actions) {
        this.vault = vault;
        this.actions = actions;
    }

    @GetMapping("/settings")
    String page(Model model) {
        return view(model, null);
    }

    @PostMapping("/settings/limits")
    String limits(@RequestParam Map<String, String> form, @RequestParam long revision,
                  @RequestParam(defaultValue = "") String masterPassword, HttpServletResponse response, Model model,
                  RedirectAttributes flash) {
        try {
            actions.policyChange("admin.limits.update", null, masterPassword,
                    pw -> vault.updateLimits(pw, revision, LimitsForm.parse(form), LimitsForm.parseLaunchWindow(form)));
        } catch (FormRejected e) {
            e.apply(model, response, "limits");
            return view(model, form);
        }
        flash.addFlashAttribute("notice", "Limits saved.");
        return "redirect:/settings";
    }

    @PostMapping("/settings/password")
    String changePassword(@RequestParam(defaultValue = "") String currentPassword,
                          @RequestParam(defaultValue = "") String newPassword,
                          @RequestParam(defaultValue = "") String confirmPassword, @RequestParam long revision,
                          HttpServletResponse response, Model model, RedirectAttributes flash) {
        if (!newPassword.equals(confirmPassword)) {
            new FormRejected(new UiError("confirmPassword", "The new passwords do not match.")).apply(model, response, "password");
            return view(model, null);
        }
        char[] fresh = newPassword.toCharArray();
        try {
            actions.policyChange("admin.password.change", null, currentPassword,
                    pw -> vault.changeMasterPassword(pw, revision, fresh));
        } catch (FormRejected e) {
            UiError err = e.error();
            if (err.is("masterPassword")) {
                err = new UiError("currentPassword", err.message());
            } else if (err.is("newMasterPassword")) {
                err = new UiError("newPassword", err.message());
            }
            new FormRejected(err, e.status()).apply(model, response, "password");
            return view(model, null);
        } finally {
            Arrays.fill(fresh, '\0');
        }
        flash.addFlashAttribute("notice", "Master password changed. Use the new password from now on; there is no recovery.");
        return "redirect:/settings";
    }

    /** One row of the limits table, with the current (or re-submitted) value. */
    public record LimitRow(String name, String label, String unit, long min, long max, long def, String value) {
    }

    private String view(Model model, Map<String, String> submitted) {
        VaultView view = vault.view();
        Limits limits = view.limits();
        model.addAttribute("limitRows", LimitsForm.ROWS.stream().map(r -> new LimitRow(r.name(), r.label(), r.unit(),
                r.min(), r.max(), r.def(), submitted != null && submitted.get(r.name()) != null
                ? submitted.get(r.name()) : Long.toString(r.value(limits)))).toList());
        LimitsForm.Row w = LimitsForm.LAUNCH_WINDOW;
        model.addAttribute("launchWindowRow", new LimitRow(w.name(), w.label(), w.unit(), w.min(), w.max(), w.def(),
                submitted != null && submitted.get(w.name()) != null ? submitted.get(w.name())
                        : Integer.toString(view.settings().launchConfirmWindowMinutes())));
        model.addAttribute("revision", view.revision());
        model.addAttribute("minPasswordLength", VaultManager.MIN_MASTER_PASSWORD_LENGTH);
        model.addAttribute("active", "settings");
        return "settings";
    }
}
