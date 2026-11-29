package io.jgw.web.ui;

import io.jgw.core.OperationCatalog;
import io.jgw.core.OperationDescriptor;
import io.jgw.core.RiskClass;
import io.jgw.vault.VaultAdminService;
import io.jgw.vault.VaultView;
import jakarta.servlet.http.HttpServletResponse;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Operations screen: every catalog operation with its description, risk class and state; one
 * enable/disable form per operation; bulk "Enable selected" / "Disable selected", "Enable all read operations" and
 * "Disable all operations" (MUTATE operations are only ever enabled one by one, next to a consequence warning).
 * Every change needs the master password (asked in a dialog by the UI) and the form's revision.
 */
@Controller
public class OperationsController {

    /** Consequence warning shown next to {@code builds.trigger} (docs/security.md). */
    static final String TRIGGER_WARNING = "Triggering a build runs whatever the job does with the allowed parameters. "
            + "If the agent can change the Jenkinsfile or build scripts in the job's repository, a triggered build "
            + "executes that code on the Jenkins agents. Grant the 'trigger' right only on jobs you trust in that sense.";
    /** Consequence warning shown next to {@code builds.stop}. */
    static final String STOP_WARNING = "Stops ANY running build of a job with the 'stop' right, including builds the "
            + "agent did not start (builds started by people, schedules or other jobs).";
    static final String GENERIC_MUTATE_WARNING = "This operation changes Jenkins state.";

    /** One row of the table. */
    public record OperationRow(String id, RiskClass riskClass, String summary, String description, String route,
                               boolean enabled, String warning) {
        public boolean mutating() {
            return riskClass == RiskClass.MUTATE;
        }
    }

    private final VaultAdminService vault;
    private final AdminActions actions;

    public OperationsController(VaultAdminService vault, AdminActions actions) {
        this.vault = vault;
        this.actions = actions;
    }

    @GetMapping("/agent/operations")
    String page(Model model) {
        return view(model);
    }

    @PostMapping("/agent/operations/toggle")
    String toggle(@RequestParam String operationId, @RequestParam boolean enabled, @RequestParam long revision,
                  @RequestParam(defaultValue = "") String masterPassword, HttpServletResponse response, Model model,
                  RedirectAttributes flash) {
        try {
            actions.policyChange(enabled ? "admin.operation.enable" : "admin.operation.disable", operationId,
                    masterPassword, pw -> vault.setOperationEnabled(pw, revision, operationId, enabled));
        } catch (FormRejected e) {
            e.apply(model, response, "op:" + operationId);
            return view(model);
        }
        flash.addFlashAttribute("notice", "Operation " + operationId + (enabled ? " enabled." : " disabled."));
        return "redirect:/agent/operations";
    }

    @PostMapping("/agent/operations/enable-read")
    String enableAllRead(@RequestParam long revision, @RequestParam(defaultValue = "") String masterPassword,
                         HttpServletResponse response, Model model, RedirectAttributes flash) {
        try {
            actions.policyChange("admin.operation.enable-all-read", null, masterPassword,
                    pw -> vault.enableAllReadOperations(pw, revision));
        } catch (FormRejected e) {
            e.apply(model, response, "enable-read");
            return view(model);
        }
        flash.addFlashAttribute("notice", "All read operations enabled. Mutating operations were not changed.");
        return "redirect:/agent/operations";
    }

    /**
     * "Enable selected" / "Disable selected": one change for all ticked operations. Enabling refuses mutating
     * operations (they are enabled only one by one, next to their warning); the vault enforces that as well.
     */
    @PostMapping("/agent/operations/bulk")
    String bulk(@RequestParam(name = "operationIds", required = false) List<String> operationIds,
                @RequestParam boolean enabled, @RequestParam long revision,
                @RequestParam(defaultValue = "") String masterPassword, HttpServletResponse response, Model model,
                RedirectAttributes flash) {
        List<String> ids = operationIds == null ? List.of() : operationIds.stream().distinct().toList();
        try {
            if (ids.isEmpty()) {
                throw new FormRejected(new UiError("operationIds", "Select at least one operation."));
            }
            actions.policyChange(enabled ? "admin.operation.enable-selected" : "admin.operation.disable-selected",
                    String.join(",", ids), masterPassword, pw -> vault.setOperationsEnabled(pw, revision, ids, enabled));
        } catch (FormRejected e) {
            e.apply(model, response, "bulk");
            model.addAttribute("selected", Set.copyOf(ids));
            return view(model);
        }
        flash.addFlashAttribute("notice", ids.size() + (ids.size() == 1 ? " operation " : " operations ")
                + (enabled ? "enabled: " : "disabled: ") + String.join(", ", ids) + ".");
        return "redirect:/agent/operations";
    }

    /** "Disable all operations": a policy change like any other (master password and revision, invariant 2). */
    @PostMapping("/agent/operations/disable-all")
    String disableAll(@RequestParam long revision, @RequestParam(defaultValue = "") String masterPassword,
                      HttpServletResponse response, Model model, RedirectAttributes flash) {
        try {
            actions.policyChange("admin.operation.disable-all", null, masterPassword,
                    pw -> vault.disableAllOperations(pw, revision));
        } catch (FormRejected e) {
            e.apply(model, response, "disable-all");
            return view(model);
        }
        flash.addFlashAttribute("notice", "All operations disabled. Agent calls other than help and status are refused.");
        return "redirect:/agent/operations";
    }

    private String view(Model model) {
        VaultView view = vault.view();
        if (!model.containsAttribute("selected")) {
            model.addAttribute("selected", Set.of());
        }
        List<OperationRow> rows = view.operations().stream().map(OperationsController::row).toList();
        model.addAttribute("revision", view.revision());
        model.addAttribute("rows", rows);
        model.addAttribute("active", "operations");
        return "operations";
    }

    private static OperationRow row(VaultView.OperationView o) {
        OperationDescriptor d = OperationCatalog.get(o.id());
        String warning = switch (o.id()) {
            case "builds.trigger" -> TRIGGER_WARNING;
            case "builds.stop" -> STOP_WARNING;
            default -> o.riskClass() == RiskClass.MUTATE ? GENERIC_MUTATE_WARNING : null;
        };
        return new OperationRow(o.id(), o.riskClass(), o.summary(), d.description(), d.method() + " " + d.fullPath(),
                o.enabled(), warning);
    }
}
