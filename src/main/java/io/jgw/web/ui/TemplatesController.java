package io.jgw.web.ui;

import io.jgw.batch.BatchJournal;
import io.jgw.batch.BatchStore;
import io.jgw.batch.BatchStoreUnavailableException;
import io.jgw.batch.CartService;
import io.jgw.batch.JobBrowser;
import io.jgw.batch.LaunchForms;
import io.jgw.batch.TemplateRecord;
import io.jgw.batch.TemplateService;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JobName;
import io.jgw.core.Limits;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.View;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * The Templates screen and the template editor. Templates are named job lists without parameter values; they are
 * never edited (a clone is a new template) and are created and deleted with the admin session alone: a template is
 * neither policy nor a request that changes anything in Jenkins (the forms are CSRF-protected and journaled as
 * {@code template.create} / {@code template.delete}). Launching a template goes through the launch form
 * ({@code /launch?template=}) and its confirmation.
 *
 * <p>The editor works without JavaScript: one form carries the name, the description and the job list as hidden
 * inputs; its buttons move or remove a job, search the Jenkins jobs by name and add one, or save. Only "save" stores
 * anything. The jobs' state in Jenkins (missing, disabled, unsupported) is checked per template on request, because
 * it needs one Jenkins read per job: with JavaScript the screen loads these checks by itself.
 *
 * <p>An editor opened from the cart ("Save as template") also carries the cart as it was then ({@code cartJob}).
 * After the template is saved, the cart is emptied with the guard of a cart launch
 * ({@link CartService#clearIfUnchanged}): a cart changed meanwhile, for example in another tab, is kept.
 */
@Controller
public class TemplatesController {

    /** Longest search text. */
    static final int MAX_QUERY_LENGTH = 200;
    /** Most job entries one editor form may post (the store's hard cap plus one being added). */
    static final int MAX_POSTED_JOBS = Limits.MAX_MAX_BATCH_RUNS + 1;

    private final TemplateService templates;
    private final CartService cart;
    private final JobBrowser browser;
    private final UiJournal journal;

    public TemplatesController(TemplateService templates, CartService cart, JobBrowser browser, UiJournal journal) {
        this.templates = templates;
        this.cart = cart;
        this.browser = browser;
        this.journal = journal;
    }

    /** The jobs of a template checked against Jenkins, or why the check failed. */
    public record Check(List<TemplateService.JobWarning> warnings, UiMessage error) {
    }

    @GetMapping("/templates")
    String list(@RequestParam(defaultValue = "") String q, @RequestParam(required = false) Long check, Model model,
                HttpServletResponse response) {
        model.addAttribute("active", "templates");
        String text = query(q);
        model.addAttribute("q", text);
        model.addAttribute("checkedId", check);
        model.addAttribute("badges", BatchesController.Badges.INSTANCE);
        try {
            List<TemplateService.Overview> rows = templates.overview(text.isEmpty() ? null : text);
            model.addAttribute("rows", rows);
            model.addAttribute("damagedRows", templates.damaged(text.isEmpty() ? null : text));
            if (check != null) {
                rows.stream().filter(o -> o.template().id() == check).findFirst()
                        .ifPresent(o -> model.addAttribute("check", check(o.template())));
            }
        } catch (BatchStoreUnavailableException e) {
            model.addAttribute("rows", List.of());
            model.addAttribute("damagedRows", List.of());
            model.addAttribute("storeError", e.getMessage());
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        }
        model.addAttribute("maxTemplates", TemplateService.MAX_TEMPLATES);
        return "templates";
    }

    /** The Jenkins check of one template's jobs (htmx fragment of the Templates screen). */
    @GetMapping("/templates/{id}/check")
    String checkFragment(@PathVariable long id, Model model, HttpServletResponse response) {
        model.addAttribute("tid", id);
        TemplateRecord t;
        try {
            t = templates.require(id); // a damaged template is never checked in Jenkins
        } catch (BatchStoreUnavailableException e) {
            model.addAttribute("check", new Check(List.of(), UiMessage.plain(e.getMessage())));
            return "fragments/template-check :: check";
        } catch (GatewayException e) {
            if (e.code() == ErrorCode.VAULT_LOCKED) {
                throw e;
            }
            response.setStatus(e.code() == ErrorCode.NOT_FOUND ? HttpServletResponse.SC_NOT_FOUND
                    : HttpServletResponse.SC_BAD_REQUEST);
            model.addAttribute("check", new Check(List.of(), UiMessage.plain(e.code() == ErrorCode.NOT_FOUND
                    ? "There is no such template." : e.getMessage())));
            return "fragments/template-check :: check";
        }
        model.addAttribute("check", check(t));
        return "fragments/template-check :: check";
    }

    private Check check(TemplateRecord t) {
        try {
            return new Check(templates.check(t), null);
        } catch (GatewayException e) {
            if (e.code() == ErrorCode.VAULT_LOCKED) {
                throw e;
            }
            return new Check(List.of(), HomeController.message(e).prefixed("Could not check the jobs in Jenkins: "));
        }
    }

    /** The editor of a new template: from the cart, from a batch, or as a clone of a template. */
    @GetMapping("/templates/new")
    String editor(@RequestParam(defaultValue = "") String from, @RequestParam(required = false) Long batch,
                  @RequestParam(required = false) Long clone, Model model, HttpServletResponse response) {
        model.addAttribute("active", "templates");
        TemplateService.Draft draft;
        try {
            if (clone != null) {
                draft = templates.cloneOf(clone);
            } else if (batch != null) {
                draft = templates.fromBatch(batch);
            } else if ("cart".equals(from)) {
                List<JobName> collected = cart.cart().jobs();
                draft = TemplateService.fromJobs(collected);
                model.addAttribute("cartJobs", collected.stream().map(JobName::fullName).toList());
            } else {
                draft = TemplateService.fromJobs(List.of());
            }
        } catch (GatewayException e) {
            if (e.code() == ErrorCode.VAULT_LOCKED) {
                throw e;
            }
            response.setStatus(e.code() == ErrorCode.NOT_FOUND ? HttpServletResponse.SC_NOT_FOUND
                    : HttpServletResponse.SC_BAD_REQUEST);
            model.addAttribute("editorError", e.getMessage());
            return "template-edit";
        } catch (BatchStoreUnavailableException e) {
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            model.addAttribute("editorError", e.getMessage());
            return "template-edit";
        }
        fillEditor(model, draft, "");
        return "template-edit";
    }

    /**
     * The editor form. {@code op} = {@code save} stores the template; {@code up-<i>}, {@code down-<i>},
     * {@code remove-<i>} change the job list; {@code add} (a job name) appends a job after checking it in Jenkins;
     * anything else redisplays the editor (with the search results for {@code q}). Only "save" changes anything.
     */
    @PostMapping("/templates/create")
    String create(@RequestParam(defaultValue = "") String name, @RequestParam(defaultValue = "") String description,
                  @RequestParam(name = "job", required = false) List<String> jobs,
                  @RequestParam(required = false) Long clonedFrom, @RequestParam(defaultValue = "") String op,
                  @RequestParam(defaultValue = "") String add, @RequestParam(defaultValue = "") String q,
                  @RequestParam(name = "cartJob", required = false) List<String> cartJobs,
                  HttpServletRequest request, HttpServletResponse response, Model model, RedirectAttributes flash) {
        model.addAttribute("active", "templates");
        long start = System.nanoTime();
        List<JobName> list = parseJobs(jobs, "job");
        // the cart as the editor was opened from it ("Save as template" in the dock); empty for a batch or a clone
        List<JobName> fromCart = clonedFrom == null ? parseJobs(cartJobs, "cartJob") : List.of();
        if (!fromCart.isEmpty()) {
            model.addAttribute("cartJobs", fromCart.stream().map(JobName::fullName).toList());
            model.addAttribute("currentPage", "/templates/new?from=cart");
        }
        TemplateService.Draft draft = new TemplateService.Draft(name, LaunchController.normalize(description), list,
                clonedFrom, null);
        String search = query(q);
        if (!add.isBlank()) {
            try {
                JobName job = JobName.parse(add.strip(), "job");
                int max = cart.cart().max();
                if (list.size() >= max) {
                    throw new GatewayException(ErrorCode.LIMIT_EXCEEDED, LaunchForms.tooManyRuns(max), "job", null);
                }
                templates.requireAddable(job);
                List<JobName> more = new ArrayList<>(list);
                more.add(job);
                draft = draft.withJobs(more);
                model.addAttribute("notice", "Added " + job.fullName() + ".");
            } catch (GatewayException e) {
                if (e.code() == ErrorCode.VAULT_LOCKED) {
                    throw e;
                }
                fillEditor(model, draft, search);
                new FormRejected(new UiError("add", message(e).prefixed("Not added: "))).apply(model, response, "template");
                return "template-edit";
            } catch (BatchStoreUnavailableException e) {
                fillEditor(model, draft, search);
                new FormRejected(new UiError("add", "Not added: " + e.getMessage()), HttpServletResponse.SC_SERVICE_UNAVAILABLE)
                        .apply(model, response, "template");
                return "template-edit";
            }
            fillEditor(model, draft, search);
            return "template-edit";
        }
        if (!op.equals("save")) {
            draft = draft.withJobs(move(list, op));
            fillEditor(model, draft, search);
            return "template-edit";
        }
        TemplateRecord saved;
        try {
            saved = templates.create(draft);
        } catch (GatewayException e) {
            if (e.code() == ErrorCode.VAULT_LOCKED) {
                throw e;
            }
            if (e.code() == ErrorCode.LIMIT_EXCEEDED && "name".equals(e.field())) {
                journal.failure(BatchJournal.TEMPLATE_CREATE, null, e.code(), e.getMessage(), start);
            }
            fillEditor(model, draft, search);
            new FormRejected(new UiError(e.field(), "Not saved: " + e.getMessage())).apply(model, response, "template");
            return "template-edit";
        } catch (BatchStoreUnavailableException e) {
            journal.failure(BatchJournal.TEMPLATE_CREATE, null, ErrorCode.UPSTREAM_ERROR,
                    "Batch storage unavailable.", start);
            fillEditor(model, draft, search);
            new FormRejected(new UiError(null, "Not saved: " + e.getMessage()), HttpServletResponse.SC_SERVICE_UNAVAILABLE)
                    .apply(model, response, "template");
            return "template-edit";
        }
        boolean emptied = false;
        if (!fromCart.isEmpty()) {
            try {
                emptied = cart.clearIfUnchanged(fromCart);
            } catch (RuntimeException e) {
                flash.addFlashAttribute("warning", "The template was saved, but the batch could not be emptied.");
            }
        }
        flash.addFlashAttribute("notice", "Template " + saved.name() + " was saved."
                + (emptied ? " The batch was emptied." : ""));
        request.setAttribute(View.RESPONSE_STATUS_ATTRIBUTE, HttpStatus.SEE_OTHER);
        return "redirect:/templates";
    }

    /** Posted job names ({@code job} or {@code cartJob}); a malformed list is a 400 like a malformed form. */
    private static List<JobName> parseJobs(List<String> posted, String field) {
        List<JobName> list = new ArrayList<>();
        if (posted == null) {
            return list;
        }
        if (posted.size() > MAX_POSTED_JOBS) {
            throw GatewayException.invalidArgument(field, "The form is malformed. Reload the page and try again.");
        }
        try {
            for (String j : posted) {
                list.add(JobName.parse(j, field));
            }
        } catch (GatewayException e) {
            throw GatewayException.invalidArgument(field, "The form is malformed. Reload the page and try again.");
        }
        return list;
    }

    /** Deletes a template, also one that failed the integrity check; batches launched from it keep its name. */
    @PostMapping("/templates/{id}/delete")
    String delete(@PathVariable long id, HttpServletRequest request, RedirectAttributes flash) {
        long start = System.nanoTime();
        try {
            Optional<TemplateRecord> deleted = templates.delete(id);
            Optional<BatchStore.DamagedTemplate> damaged = deleted.isPresent() ? Optional.empty()
                    : templates.deleteDamaged(id);
            if (damaged.isPresent()) {
                flash.addFlashAttribute("notice", "Damaged template " + damaged.get().name() + " was deleted.");
            } else if (deleted.isEmpty()) {
                flash.addFlashAttribute("warning", "There is no such template (anymore).");
            } else {
                flash.addFlashAttribute("notice", "Template " + deleted.get().name() + " was deleted. Batches "
                        + "launched from it keep its name.");
            }
        } catch (BatchStoreUnavailableException e) {
            journal.failure(BatchJournal.TEMPLATE_DELETE, "template " + id, ErrorCode.UPSTREAM_ERROR,
                    "Batch storage unavailable.", start);
            flash.addFlashAttribute("warning", "Nothing was deleted: " + e.getMessage());
        }
        request.setAttribute(View.RESPONSE_STATUS_ATTRIBUTE, HttpStatus.SEE_OTHER);
        return "redirect:/templates";
    }

    // ================================================================================================ model

    private void fillEditor(Model model, TemplateService.Draft draft, String q) {
        model.addAttribute("draft", draft);
        model.addAttribute("q", q);
        String sourceName = null;
        boolean sourceGone = false;
        boolean sourceDamaged = false;
        if (draft.clonedFrom() != null) {
            try {
                Optional<TemplateRecord> source = templates.find(draft.clonedFrom());
                sourceName = source.map(TemplateRecord::name).orElse(null);
                // a source that fails the integrity check is not "deleted": it cannot be verified, and the save
                // refuses a clone of it
                sourceDamaged = source.isEmpty() && templates.isDamaged(draft.clonedFrom());
                sourceGone = source.isEmpty() && !sourceDamaged;
            } catch (BatchStoreUnavailableException e) {
                sourceGone = true;
            }
        }
        model.addAttribute("sourceName", sourceName);
        model.addAttribute("sourceGone", sourceGone);
        model.addAttribute("sourceDamaged", sourceDamaged);
        int max;
        try {
            max = cart.cart().max();
        } catch (BatchStoreUnavailableException e) {
            max = Limits.DEFAULT_MAX_BATCH_RUNS;
        }
        model.addAttribute("maxRuns", max);
        model.addAttribute("tooMany", draft.jobs().size() > max);
        model.addAttribute("full", draft.jobs().size() >= max);
        if (!q.isEmpty()) {
            try {
                model.addAttribute("search", browser.search(q, false));
            } catch (GatewayException e) {
                if (e.code() == ErrorCode.VAULT_LOCKED) {
                    throw e;
                }
                model.addAttribute("searchError", HomeController.message(e));
            } catch (BatchStoreUnavailableException e) {
                model.addAttribute("searchError", e.getMessage());
            }
        }
    }

    /** The job list after an editor button ({@code up-<i>}, {@code down-<i>}, {@code remove-<i>}, 1-based). */
    static List<JobName> move(List<JobName> jobs, String op) {
        int dash = op.lastIndexOf('-');
        if (dash < 1 || dash == op.length() - 1 || op.length() - dash > 4) {
            return jobs;
        }
        int i;
        try {
            i = Integer.parseInt(op.substring(dash + 1)) - 1;
        } catch (NumberFormatException e) {
            return jobs;
        }
        if (i < 0 || i >= jobs.size()) {
            return jobs;
        }
        List<JobName> out = new ArrayList<>(jobs);
        switch (op.substring(0, dash)) {
            case "up" -> {
                if (i > 0) {
                    out.add(i - 1, out.remove(i));
                }
            }
            case "down" -> {
                if (i < out.size() - 1) {
                    out.add(i + 1, out.remove(i));
                }
            }
            case "remove" -> out.remove(i);
            default -> {
                return jobs;
            }
        }
        return out;
    }

    private static String query(String q) {
        String text = q == null ? "" : q.strip();
        return text.length() > MAX_QUERY_LENGTH ? text.substring(0, MAX_QUERY_LENGTH) : text;
    }

    private static UiMessage message(GatewayException e) {
        return switch (e.code()) {
            case NOT_FOUND, UNSUPPORTED_OBJECT, INVALID_ARGUMENT, LIMIT_EXCEEDED -> UiMessage.plain(e.getMessage());
            default -> HomeController.message(e);
        };
    }
}
