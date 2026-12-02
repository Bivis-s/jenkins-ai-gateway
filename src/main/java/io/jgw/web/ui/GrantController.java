package io.jgw.web.ui;

import io.jgw.batch.AccessGrants;
import io.jgw.batch.BatchRecord;
import io.jgw.batch.BatchStore;
import io.jgw.batch.BatchStoreUnavailableException;
import io.jgw.batch.JobBrowser;
import io.jgw.batch.RunRecord;
import io.jgw.batch.TemplateRecord;
import io.jgw.batch.TemplateService;
import io.jgw.core.AllowRule;
import io.jgw.core.Allowlist;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JobName;
import io.jgw.vault.VaultAdminService;
import io.jgw.vault.VaultConflictException;
import io.jgw.vault.VaultView;
import jakarta.servlet.http.HttpServletResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * "Grant access" (decision H11): proposes the allowlist rules that give the agent the rights it lacks on the jobs of a
 * batch (read; read and trigger for a draft), of a template (read and trigger) or on given jobs, and adds the chosen
 * option. The stop right is granted together with trigger (decision H25). This is a policy change: it needs the master password every time and the form's vault revision; the launch
 * confirmation window never applies. The proposal is computed again from the current allowlist when the form is
 * posted, and the posted fingerprint must match, so exactly the rules shown are stored. The vault checks again that a
 * new rule keeps the parameter constraints of the rule it takes over from ({@code VaultAdminService.addRules}).
 */
@Controller
public class GrantController {

    static final String OPERATION = "admin.rule.grant";
    /** Most jobs one grant looks at (the largest batch has fewer runs). */
    static final int MAX_JOBS = 200;

    private final VaultAdminService vault;
    private final AdminActions actions;
    private final BatchStore store;
    private final JobBrowser browser;
    private final UiJournal journal;

    public GrantController(VaultAdminService vault, AdminActions actions, BatchStore store, JobBrowser browser,
                           UiJournal journal) {
        this.vault = vault;
        this.actions = actions;
        this.store = store;
        this.browser = browser;
        this.journal = journal;
    }

    /** One rule of an option as the page shows it. */
    public record RuleView(AllowRule rule, boolean replaces, String rights, String constraintsText) {
    }

    /** One option as the page shows it. */
    public record OptionView(AccessGrants.Option option, String title, List<RuleView> rules) {
    }

    /** Added to the context of a trigger need: what is granted besides what is missing (decision H25). */
    static final String STOP_WITH_TRIGGER = " The stop right is granted with trigger so that it can stop what it starts.";

    /** What the agent needs and why. */
    private record Request(String context, List<AccessGrants.Need> needs, String back) {
    }

    @GetMapping("/agent/access/grant")
    String page(@RequestParam(required = false) Long batch, @RequestParam(required = false) Long template,
                @RequestParam(name = "job", required = false) List<String> jobs,
                @RequestParam(defaultValue = "read") String need, Model model, HttpServletResponse response) {
        model.addAttribute("active", "access");
        Request req;
        try {
            req = request(batch, template, jobs, need);
        } catch (GatewayException e) {
            if (e.code() == ErrorCode.VAULT_LOCKED) {
                throw e;
            }
            response.setStatus(e.code() == ErrorCode.NOT_FOUND ? HttpServletResponse.SC_NOT_FOUND
                    : HttpServletResponse.SC_BAD_REQUEST);
            model.addAttribute("grantError", e.getMessage());
            return "jobs-grant";
        } catch (BatchStoreUnavailableException e) {
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            model.addAttribute("grantError", e.getMessage());
            return "jobs-grant";
        }
        fill(model, req, batch, template, jobs, need, true);
        return "jobs-grant";
    }

    @PostMapping("/agent/access/grant")
    String grant(@RequestParam(required = false) Long batch, @RequestParam(required = false) Long template,
                 @RequestParam(name = "job", required = false) List<String> jobs,
                 @RequestParam(defaultValue = "read") String need, @RequestParam(defaultValue = "") String option,
                 @RequestParam(defaultValue = "") String key, @RequestParam(defaultValue = "-1") long revision,
                 @RequestParam(defaultValue = "") String masterPassword, HttpServletResponse response, Model model,
                 RedirectAttributes flash) {
        model.addAttribute("active", "access");
        long start = System.nanoTime();
        String subject = subject(batch, template);
        List<AllowRule> granted = new ArrayList<>();
        try {
            actions.policyChange(OPERATION, subject, masterPassword, pw -> {
                Request req = request(batch, template, jobs, need);
                AccessGrants.Proposal proposal = AccessGrants.propose(Allowlist.of(vault.view().rules()), req.needs(),
                        null, false);
                Optional<AccessGrants.Option> match = proposal.option(option).filter(o -> o.key().equals(key));
                if (match.isEmpty()) {
                    // the password and the revision are checked first (a wrong password is never answered with 409)
                    vault.verifyPolicyChange(pw, revision);
                    throw new VaultConflictException(revision, vault.view().revision());
                }
                AccessGrants.Option chosen = match.get();
                long next = vault.addRules(pw, revision, chosen.add(), chosen.replace());
                granted.addAll(chosen.rules());
                return next;
            });
        } catch (FormRejected e) {
            Request req;
            try {
                req = request(batch, template, jobs, need);
            } catch (GatewayException | BatchStoreUnavailableException x) {
                if (x instanceof GatewayException g && g.code() == ErrorCode.VAULT_LOCKED) {
                    throw g;
                }
                model.addAttribute("grantError", x.getMessage());
                response.setStatus(e.status());
                return "jobs-grant";
            }
            fill(model, req, batch, template, jobs, need, false);
            e.apply(model, response, "grant-" + (AccessGrants.PREFIX.equals(option) ? AccessGrants.PREFIX : AccessGrants.EXACT));
            return "jobs-grant";
        } catch (BatchStoreUnavailableException e) {
            journal.failure(OPERATION, subject, ErrorCode.UPSTREAM_ERROR, "Batch storage unavailable.", start);
            model.addAttribute("grantError", e.getMessage());
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            return "jobs-grant";
        }
        flash.addFlashAttribute("notice", "Access granted: " + String.join(", ",
                granted.stream().map(AllowRule::pattern).toList()) + ".");
        return "redirect:/agent/access";
    }

    // ================================================================================================ model

    private void fill(Model model, Request req, Long batch, Long template, List<String> jobs, String need,
                      boolean readIndex) {
        VaultView view = vault.view();
        List<JobName> index = null;
        boolean truncated = false;
        if (readIndex && view.jenkins().configured()) {
            try {
                JobBrowser.ItemNames names = browser.itemNames();
                index = names.names();
                truncated = names.truncated();
            } catch (GatewayException e) {
                if (e.code() == ErrorCode.VAULT_LOCKED) {
                    throw e;
                }
                model.addAttribute("indexError", HomeController.message(e));
            }
        }
        AccessGrants.Proposal proposal = AccessGrants.propose(Allowlist.of(view.rules()), req.needs(), index, truncated);
        List<OptionView> options = new ArrayList<>();
        for (AccessGrants.Option o : proposal.options()) {
            List<RuleView> rules = new ArrayList<>();
            for (AllowRule r : o.rules()) {
                rules.add(new RuleView(r, o.replaces(r), rights(r),
                        ParameterConstraintsFormat.format(r.parameterConstraints())));
            }
            options.add(new OptionView(o, o.id().equals(AccessGrants.EXACT)
                    ? (rules.size() == 1 ? "One exact rule" : "One exact rule per job")
                    : "One folder rule", rules));
        }
        model.addAttribute("context", req.context());
        model.addAttribute("back", req.back());
        model.addAttribute("needs", req.needs());
        model.addAttribute("missing", proposal.missing());
        model.addAttribute("grantsStop", proposal.missing().stream().anyMatch(AccessGrants.Need::trigger));
        model.addAttribute("options", options);
        model.addAttribute("revision", view.revision());
        model.addAttribute("batchParam", batch);
        model.addAttribute("templateParam", template);
        model.addAttribute("jobParams", batch == null && template == null && jobs != null ? jobs : List.of());
        model.addAttribute("needParam", "trigger".equals(need) ? "trigger" : "read");
    }

    private Request request(Long batch, Long template, List<String> jobs, String need) {
        int given = (batch != null ? 1 : 0) + (template != null ? 1 : 0) + (jobs != null && !jobs.isEmpty() ? 1 : 0);
        if (given != 1) {
            throw GatewayException.invalidArgument("job", "Choose a batch, a template or jobs to grant access to.");
        }
        List<AccessGrants.Need> needs = new ArrayList<>();
        if (batch != null) {
            BatchStore.AuthenticatedBatch a = (batch > 0 ? store.authenticatedBatch(batch)
                    : Optional.<BatchStore.AuthenticatedBatch>empty())
                    .orElseThrow(() -> new GatewayException(ErrorCode.NOT_FOUND, "Unknown batch.", "batch", null));
            BatchRecord b = a.batch();
            if (!a.intact()) {
                // the job names are authenticated only together with the encrypted data (decision H10): never offer
                // rights on job names that may have been edited in batches.db; the names offered are the ones
                // authenticated in this one read
                throw GatewayException.invalidArgument("batch", "Stored data of batch #" + batch
                        + " failed the integrity check; access cannot be granted from it.");
            }
            for (RunRecord r : a.runs()) {
                needs.add(new AccessGrants.Need(r.job(), b.isDraft()));
            }
            return new Request((b.isDraft() ? "Draft #" : "Batch #") + batch + ": the agent needs "
                    + (b.isDraft() ? "read and trigger rights to launch it." + STOP_WITH_TRIGGER
                    : "read rights to see it."), needs,
                    "/batches/" + batch);
        }
        if (template != null) {
            // only a template whose tag verifies (decision H10): never offer rights on job names that may have been
            // edited in batches.db
            TemplateRecord t = store.template(template).orElseThrow(() -> template > 0
                    && store.damagedTemplate(template).isPresent() ? TemplateService.damaged(template)
                    : new GatewayException(ErrorCode.NOT_FOUND, "Unknown template.", "template", null));
            for (JobName j : t.jobs()) {
                needs.add(new AccessGrants.Need(j, true));
            }
            return new Request("Template " + t.name() + ": the agent needs read and trigger rights to launch it."
                    + STOP_WITH_TRIGGER, needs, "/templates");
        }
        if (jobs.size() > MAX_JOBS) {
            throw GatewayException.invalidArgument("job", "At most " + MAX_JOBS + " jobs.");
        }
        boolean trigger = "trigger".equals(need);
        for (String j : jobs) {
            needs.add(new AccessGrants.Need(JobName.parse(j, "job"), trigger));
        }
        return new Request("The agent needs " + (trigger ? "read and trigger rights" : "read rights") + " on these jobs."
                + (trigger ? STOP_WITH_TRIGGER : ""), needs, "/agent/access");
    }

    private static String subject(Long batch, Long template) {
        return batch != null ? "#" + batch : template != null ? "template " + template : null;
    }

    /** The rights in the words of the rule form ("hidden" for a rule without rights). */
    static String rights(AllowRule r) {
        if (!r.read()) {
            return "hidden";
        }
        List<String> parts = new ArrayList<>(List.of("See jobs and builds (read)"));
        if (r.trigger()) {
            parts.add("Start builds (trigger)");
        }
        if (r.stop()) {
            parts.add("Stop builds (stop)");
        }
        return String.join(", ", parts);
    }
}
