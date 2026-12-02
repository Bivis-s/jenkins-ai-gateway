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
 * Operations screen: every catalog operation with its description, risk class and state, in two sections (read and
 * mutating operations, shown as two columns on wide screens); one enable/disable form per operation; per section a
 * bulk "Enable selected" / "Disable selected" form whose request names the section's risk class (decision E25: the
 * vault refuses an id of the other class); "Disable all operations" as a quick action at the top (decision E26). There
 * is no "enable all" action. The mutating section carries an always visible consequence warning. Every change needs
 * the master password (asked in a dialog by the UI) and the form's revision.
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
    /**
     * Note shown next to {@code batches.draft} (decision C26): a read operation that sends nothing to Jenkins but stores
     * drafts in the gateway.
     */
    static final String DRAFT_WARNING = "Sends nothing to Jenkins, but stores the agent's batch as a draft in the "
            + "gateway for you to review. A draft you launch runs with your authority and the values the agent chose: its trigger right and parameter restrictions do not limit it.";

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

    /**
     * "Enable selected" / "Disable selected" of one section: one change for all ticked operations of that section.
     * {@code group} is the section's risk class ({@code READ} or {@code MUTATE}); the vault refuses any id of the other
     * class, so read and mutating operations are never changed in one request (decision E25).
     */
    @PostMapping("/agent/operations/bulk")
    String bulk(@RequestParam(name = "operationIds", required = false) List<String> operationIds,
                @RequestParam(defaultValue = "") String group, @RequestParam boolean enabled,
                @RequestParam long revision, @RequestParam(defaultValue = "") String masterPassword,
                HttpServletResponse response, Model model, RedirectAttributes flash) {
        List<String> ids = operationIds == null ? List.of() : operationIds.stream().distinct().toList();
        RiskClass riskClass = parseGroup(group);
        try {
            if (riskClass == null) {
                throw new FormRejected(new UiError("operationIds", "Choose read or mutating operations."));
            }
            if (ids.isEmpty()) {
                throw new FormRejected(new UiError("operationIds", "Select at least one operation."));
            }
            actions.policyChange(enabled ? "admin.operation.enable-selected" : "admin.operation.disable-selected",
                    String.join(",", ids), masterPassword,
                    pw -> vault.setOperationsEnabled(pw, revision, riskClass, ids, enabled));
        } catch (FormRejected e) {
            e.apply(model, response, bulkForm(riskClass));
            model.addAttribute("selected", Set.copyOf(ids));
            model.addAttribute("retryEnabled", enabled); // which button was pressed: the password dialog asks again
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

    /** The risk class named by a bulk form, or {@code null} for anything else. */
    private static RiskClass parseGroup(String group) {
        return switch (group) {
            case "READ" -> RiskClass.READ;
            case "MUTATE" -> RiskClass.MUTATE;
            default -> null;
        };
    }

    /** Id of the bulk form of a section (also the name of its master password field, {@code mp-<form>}). */
    static String bulkForm(RiskClass riskClass) {
        return riskClass == RiskClass.MUTATE ? "bulk-mutate" : "bulk-read";
    }

    private String view(Model model) {
        VaultView view = vault.view();
        if (!model.containsAttribute("selected")) {
            model.addAttribute("selected", Set.of());
        }
        List<OperationRow> rows = view.operations().stream().map(OperationsController::row).toList();
        model.addAttribute("revision", view.revision());
        model.addAttribute("readRows", rows.stream().filter(r -> !r.mutating()).toList());
        model.addAttribute("mutatingRows", rows.stream().filter(OperationRow::mutating).toList());
        model.addAttribute("active", "operations");
        return "operations";
    }

    private static OperationRow row(VaultView.OperationView o) {
        OperationDescriptor d = OperationCatalog.get(o.id());
        String warning = switch (o.id()) {
            case "builds.trigger" -> TRIGGER_WARNING;
            case "builds.stop" -> STOP_WARNING;
            case "batches.draft" -> DRAFT_WARNING;
            default -> o.riskClass() == RiskClass.MUTATE ? GENERIC_MUTATE_WARNING : null;
        };
        return new OperationRow(o.id(), o.riskClass(), o.summary(), d.description(), d.method() + " " + d.fullPath(),
                o.enabled(), warning);
    }
}
