package io.jgw.web.ui;

import io.jgw.batch.JobBrowser;
import io.jgw.core.AllowRule;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.OperationCatalog;
import io.jgw.core.Permission;
import io.jgw.vault.VaultAdminService;
import io.jgw.vault.VaultView;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * Job access screen (Agent menu): the allowlist rules with add, edit and delete forms. Every change needs the master
 * password and the form's revision; the rule itself is validated by {@link AllowRule} and the vault. Rule coverage
 * (how many Jenkins items each rule decides about) is read from Jenkins only on request and changes nothing.
 *
 * <p>Saving a readable {@code **} rule (all jobs) also needs {@code allJobsConfirmed} (decision B8), checked by the
 * vault. With JavaScript it is set by a separate confirmation dialog (app.js) on each submit; without it a refused form
 * is re-rendered with the warning and a confirmation checkbox. The flag is never carried into the re-rendered form.
 */
@Controller
public class JobsController {

    /** Value of the form's {@code access} radio that gives the ticked rights. */
    static final String ALLOW = "allow";
    /** Value of the form's {@code access} radio that stores the rule without rights (an exclusion). */
    static final String HIDE = "hide";

    /**
     * Rule form values (also used to re-render the form after an error). {@code access} is the explicit choice between
     * {@value #ALLOW} and {@value #HIDE}; a form without it (an older page) counts as {@value #ALLOW}, which never
     * creates an exclusion by accident: "Allow" without any right ticked is refused.
     */
    public record RuleForm(String pattern, String access, boolean read, boolean trigger, boolean stop,
                           String constraints, String note) {

        static RuleForm blank() {
            return new RuleForm("", ALLOW, true, false, false, "", "");
        }

        static RuleForm of(AllowRule r) {
            // trigger and stop require read, so a rule without read has no rights at all: an exclusion
            return new RuleForm(r.pattern(), r.read() ? ALLOW : HIDE, r.read(), r.trigger(), r.stop(),
                    ParameterConstraintsFormat.format(r.parameterConstraints()), r.note());
        }

        /** {@code true} if "Hide these jobs from the agent" is chosen. */
        public boolean hide() {
            return HIDE.equals(access);
        }

        /**
         * {@code true} if the form would save a readable {@code **} rule (all jobs): saving it needs the separate
         * confirmation {@code allJobsConfirmed} (decision B8). Display only; the vault decides from the saved rule.
         */
        public boolean allJobs() {
            return AllowRule.ALL_JOBS.equals(pattern == null ? null : pattern.strip()) && !hide() && read;
        }

        /**
         * The rule to store, decided here on the server: "Hide" stores the rule without rights whatever boxes are
         * ticked; "Allow" stores the ticked rights and needs at least one. {@link AllowRule} and the vault validate
         * the result as before.
         *
         * @throws io.jgw.core.GatewayException INVALID_ARGUMENT for an unknown choice or "Allow" without a right
         */
        AllowRule toRule() {
            boolean hidden;
            if (HIDE.equals(access)) {
                hidden = true;
            } else if (ALLOW.equals(access)) {
                hidden = false;
            } else {
                throw GatewayException.invalidArgument("access", "Choose \"Allow\" or \"Hide these jobs from the agent\".");
            }
            if (!hidden && !read && !trigger && !stop) {
                throw GatewayException.invalidArgument("rights", "Tick at least one right for \"Allow\", or choose "
                        + "\"Hide these jobs from the agent\".");
            }
            return new AllowRule(pattern.strip(), !hidden && read, !hidden && trigger, !hidden && stop,
                    ParameterConstraintsFormat.parse(constraints), note.strip());
        }
    }

    /**
     * Notes next to the rights of the rule form: a right whose operation is disabled has no effect for the agent yet.
     *
     * @param noReadOperation no operation that uses the read right is enabled
     * @param triggerDisabled {@code builds.trigger} is disabled
     * @param stopDisabled    {@code builds.stop} is disabled
     */
    public record RightNotes(boolean noReadOperation, boolean triggerDisabled, boolean stopDisabled) {

        static RightNotes of(VaultView view) {
            Set<String> enabled = view.operations().stream().filter(VaultView.OperationView::enabled)
                    .map(VaultView.OperationView::id).collect(Collectors.toSet());
            boolean read = enabled.stream().anyMatch(id -> OperationCatalog.find(id)
                    .map(d -> d.requiredPermission() == Permission.READ).orElse(false));
            return new RightNotes(!read, !enabled.contains(TRIGGER_OPERATION), !enabled.contains(STOP_OPERATION));
        }
    }

    static final String TRIGGER_OPERATION = "builds.trigger";
    static final String STOP_OPERATION = "builds.stop";

    /** A rule as listed in the table. */
    public record RuleRow(AllowRule rule, String constraintsText) {
    }

    private final VaultAdminService vault;
    private final AdminActions actions;
    private final JobBrowser browser;

    public JobsController(VaultAdminService vault, AdminActions actions, JobBrowser browser) {
        this.vault = vault;
        this.actions = actions;
        this.browser = browser;
    }

    @GetMapping("/agent/access")
    String page(@RequestParam(defaultValue = "false") boolean coverage, Model model) {
        if (coverage) {
            addCoverage(model);
        }
        return listView(model, RuleForm.blank());
    }

    /** Rule coverage alone (HTMX). */
    @GetMapping("/agent/access/coverage")
    String coverage(Model model) {
        addCoverage(model);
        return "fragments/rule-coverage :: coverage";
    }

    private void addCoverage(Model model) {
        if (!vault.view().jenkins().configured()) {
            model.addAttribute("coverageError", "Jenkins is not configured.");
            return;
        }
        try {
            model.addAttribute("coverage", browser.ruleCoverage());
        } catch (GatewayException e) {
            if (e.code() == ErrorCode.VAULT_LOCKED) {
                throw e;
            }
            model.addAttribute("coverageError", HomeController.message(e));
        }
    }

    @PostMapping("/agent/access/add")
    String add(@RequestParam(defaultValue = "") String pattern, @RequestParam(defaultValue = ALLOW) String access,
               @RequestParam(defaultValue = "false") boolean read,
               @RequestParam(defaultValue = "false") boolean trigger, @RequestParam(defaultValue = "false") boolean stop,
               @RequestParam(defaultValue = "") String constraints, @RequestParam(defaultValue = "") String note,
               @RequestParam(defaultValue = "false") boolean allJobsConfirmed,
               @RequestParam long revision, @RequestParam(defaultValue = "") String masterPassword,
               HttpServletResponse response, Model model, RedirectAttributes flash) {
        RuleForm form = new RuleForm(pattern, access, read, trigger, stop, constraints, note);
        try {
            actions.policyChange("admin.rule.add", pattern.strip(), masterPassword,
                    pw -> vault.addRule(pw, revision, form.toRule(), allJobsConfirmed));
        } catch (FormRejected e) {
            e.apply(model, response, "add");
            return listView(model, form);
        }
        flash.addFlashAttribute("notice", "Rule " + pattern.strip() + " added.");
        return "redirect:/agent/access";
    }

    @GetMapping("/agent/access/edit")
    String edit(@RequestParam String pattern, Model model, RedirectAttributes flash) {
        Optional<AllowRule> rule = find(vault.view(), pattern);
        if (rule.isEmpty()) {
            flash.addFlashAttribute("warning", "That rule no longer exists.");
            return "redirect:/agent/access";
        }
        return editView(model, pattern, RuleForm.of(rule.get()));
    }

    @PostMapping("/agent/access/update")
    String update(@RequestParam String existingPattern, @RequestParam(defaultValue = "") String pattern,
                  @RequestParam(defaultValue = ALLOW) String access,
                  @RequestParam(defaultValue = "false") boolean read,
                  @RequestParam(defaultValue = "false") boolean trigger,
                  @RequestParam(defaultValue = "false") boolean stop,
                  @RequestParam(defaultValue = "") String constraints, @RequestParam(defaultValue = "") String note,
                  @RequestParam(defaultValue = "false") boolean allJobsConfirmed,
                  @RequestParam long revision, @RequestParam(defaultValue = "") String masterPassword,
                  HttpServletResponse response, Model model, RedirectAttributes flash) {
        RuleForm form = new RuleForm(pattern, access, read, trigger, stop, constraints, note);
        try {
            actions.policyChange("admin.rule.update", existingPattern, masterPassword,
                    pw -> vault.updateRule(pw, revision, existingPattern, form.toRule(), allJobsConfirmed));
        } catch (FormRejected e) {
            e.apply(model, response, "update");
            return editView(model, existingPattern, form);
        }
        flash.addFlashAttribute("notice", "Rule " + pattern.strip() + " saved.");
        return "redirect:/agent/access";
    }

    @PostMapping("/agent/access/delete")
    String delete(@RequestParam String pattern, @RequestParam long revision,
                  @RequestParam(defaultValue = "") String masterPassword, HttpServletResponse response, Model model,
                  RedirectAttributes flash) {
        try {
            actions.policyChange("admin.rule.delete", pattern, masterPassword,
                    pw -> vault.deleteRule(pw, revision, pattern));
        } catch (FormRejected e) {
            e.apply(model, response, "delete");
            Optional<AllowRule> rule = find(vault.view(), pattern);
            if (rule.isEmpty()) {
                return listView(model, RuleForm.blank());
            }
            return editView(model, pattern, RuleForm.of(rule.get()));
        }
        flash.addFlashAttribute("notice", "Rule " + pattern + " deleted.");
        return "redirect:/agent/access";
    }

    private String listView(Model model, RuleForm addForm) {
        VaultView view = vault.view();
        model.addAttribute("revision", view.revision());
        model.addAttribute("rules", view.rules().stream()
                .map(r -> new RuleRow(r, ParameterConstraintsFormat.format(r.parameterConstraints()))).toList());
        model.addAttribute("form", addForm);
        model.addAttribute("active", "access");
        model.addAttribute("triggerWarning", OperationsController.TRIGGER_WARNING);
        model.addAttribute("rightNotes", RightNotes.of(view));
        return "jobs";
    }

    private String editView(Model model, String existingPattern, RuleForm form) {
        VaultView view = vault.view();
        model.addAttribute("revision", view.revision());
        model.addAttribute("existingPattern", existingPattern);
        model.addAttribute("form", form);
        model.addAttribute("active", "access");
        model.addAttribute("triggerWarning", OperationsController.TRIGGER_WARNING);
        model.addAttribute("rightNotes", RightNotes.of(view));
        return "job-edit";
    }

    private static Optional<AllowRule> find(VaultView view, String pattern) {
        return view.rules().stream().filter(r -> r.pattern().equals(pattern)).findFirst();
    }
}
