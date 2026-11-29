package io.jgw.web.ui;

import io.jgw.batch.Actor;
import io.jgw.batch.BatchStore;
import io.jgw.batch.BatchStoreUnavailableException;
import io.jgw.batch.CartService;
import io.jgw.batch.BatchJournal;
import io.jgw.batch.Confirmation;
import io.jgw.batch.DamagedRunException;
import io.jgw.batch.DelayDefaults;
import io.jgw.batch.DraftService;
import io.jgw.batch.DriftCheck;
import io.jgw.batch.DriftReport;
import io.jgw.batch.LaunchForms;
import io.jgw.batch.LaunchNote;
import io.jgw.batch.LaunchPlan;
import io.jgw.batch.LaunchService;
import io.jgw.batch.ParameterMerge;
import io.jgw.batch.RerunKind;
import io.jgw.batch.RerunService;
import io.jgw.batch.TemplateRecord;
import io.jgw.batch.TemplateService;
import io.jgw.core.ErrorCode;
import io.jgw.core.GatewayException;
import io.jgw.core.JobDefinition;
import io.jgw.core.JobName;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.View;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * The launch form (GET {@code /launch} for one job or the cart) and the launch itself (POST {@code /launch}). The
 * form shows the current Jenkins definitions; the launch reads them again and refuses a form whose structure changed
 * (nothing launched, the form comes back with the new definitions). A launch needs the master password or an active
 * launch confirmation window ({@link LaunchConfirmation}, decision H5); it is not limited by the agent policy, but its
 * runs go through the concurrency gate. Values are posted as {@code v.<field id>} and per-run overrides as
 * {@code o.<position>.<field id>}; a boolean is a hidden {@code false} followed by a checkbox {@code true} (the last
 * value wins).
 *
 * <p>The same form serves two more purposes (decision H11): a <b>rerun</b> with changes ({@code ?rerun=41&scope=...}),
 * pre-filled with the values the rerun proposes and every change in Jenkins since the source batch marked next to its
 * field; and a <b>draft</b> of the agent ({@code ?draft=42}), pre-filled with the stored values and listing the checks
 * they failed. The posted form carries {@code rerunOf}, {@code rerunKind} and the source position of each run
 * ({@code rerunRun}), or {@code draft}; the server selects the source runs again and checks that they match.
 *
 * <p>A <b>template</b> ({@code ?template=7}) opens the form with the template's jobs; the cart is not touched and the
 * batch records the template. {@code &fill=last} pre-fills the values of the newest batch launched from the template,
 * compared with the current definitions like a rerun (changes marked next to their fields); the template itself has no
 * values. The posted form carries {@code template}; the server checks that the template still has exactly the posted
 * jobs.
 *
 * <p>Every mode of the form has the "Delay between runs" control ({@link LaunchDelay}); the posted choice is checked
 * before anything is stored or sent, and an invalid one shows the form again (400) with the posted state.
 */
@Controller
public class LaunchController {

    static final String OPERATION = "batch.launch";
    /** Most per-run override inputs one form renders (servlet containers cap the number of parameters). */
    static final int MAX_OVERRIDE_INPUTS = 800;
    static final String VALUE_PREFIX = "v.";
    static final String OVERRIDE_PREFIX = "o.";

    private final LaunchForms forms;
    private final LaunchService launches;
    private final CartService cart;
    private final LaunchConfirmation confirmation;
    private final AdminSessions sessions;
    private final UiJournal journal;
    private final RerunService reruns;
    private final DraftService drafts;
    private final TemplateService templates;
    private final BatchStore store;

    public LaunchController(LaunchForms forms, LaunchService launches, CartService cart, LaunchConfirmation confirmation,
                            AdminSessions sessions, UiJournal journal, RerunService reruns, DraftService drafts,
                            TemplateService templates, BatchStore store) {
        this.store = store;
        this.templates = templates;
        this.forms = forms;
        this.launches = launches;
        this.cart = cart;
        this.confirmation = confirmation;
        this.sessions = sessions;
        this.journal = journal;
        this.reruns = reruns;
        this.drafts = drafts;
    }

    /** A change in Jenkins shown next to a field: caption, CSS class, and the new default for "Use new default". */
    public record Mark(String caption, String css, String newDefault) {
    }

    /** One line of the rerun's change summary; {@code anchor} is the id of the field it belongs to, or {@code null}. */
    public record ChangeLine(String job, String caption, String css, String anchor) {
    }

    /**
     * A parameter that Jenkins no longer has (decision H11): shown struck through in its job's section with
     * the value the run had, never as a form field, so it is never sent.
     *
     * @param id       element id (the summary links to it)
     * @param name     parameter name
     * @param oldValue the value the run was launched with, or {@code null}
     * @param caption  "Removed in Jenkins (was: x)"
     */
    public record RemovedParam(String id, String name, String oldValue, String caption) {
    }

    /**
     * The rerun part of the form.
     *
     * @param source          the source batch
     * @param sourceRunning   whether the source batch is still running
     * @param kind            the kind of rerun ({@code all}, {@code failed}, {@code run}, {@code changes})
     * @param sourcePositions source position of each run of the form, in order
     * @param summary         "3 changes in Jenkins since batch #41 (...)", or {@code null} without changes
     * @param changes         every change and skipped run
     * @param removeLinks     per form position, the link that removes that run ({@code changes} only, empty
     *                        otherwise or when one run is left)
     * @param removed         number of runs removed so far
     * @param resetLink       link that brings the removed runs back, or {@code null}
     */
    public record RerunView(long source, boolean sourceRunning, String kind, List<Integer> sourcePositions, String summary,
                            List<ChangeLine> changes, Map<Integer, String> removeLinks, int removed, String resetLink) {
    }

    /** The draft part of the form: its number, who saved it, and the checks its stored values failed. */
    public record DraftView(long number, String source, List<String> problems) {
    }

    /**
     * The template part of the form.
     *
     * @param id          template id
     * @param name        template name
     * @param fillLink    link that fills the values of the last launch, or {@code null} (none, or already filled)
     * @param fillLabel   "Fill from last launch (#57)", or {@code null}
     * @param filledFrom  the batch whose values fill the form, or {@code null}
     * @param fillSummary what changed in Jenkins since that batch, or {@code null}
     * @param changes     every change and skipped run since that batch
     * @param fillError   why the values could not be filled, or {@code null}
     */
    public record TemplateView(long id, String name, String fillLink, String fillLabel, Long filledFrom,
                               String fillSummary, List<ChangeLine> changes, String fillError) {
    }

    /** What the form is for besides a plain launch. */
    private record Mode(RerunService.RerunSelection full, RerunService.RerunSelection kept, DriftReport drift,
                        DraftService.Draft draft, List<String> problems, TemplateRecord template, DriftReport fill,
                        Long lastLaunch, String fillError) {
        static final Mode PLAIN = new Mode(null, null, null, null, List.of(), null, null, null, null);

        static Mode template(TemplateRecord t, Long lastLaunch, DriftReport fill, String fillError) {
            return new Mode(null, null, null, null, List.of(), t, fill, lastLaunch, fillError);
        }

        String source(String plain) {
            return kept != null ? "rerun" : draft != null ? "draft" : template != null ? "template" : plain;
        }

        /** The comparison whose changes are marked on the form: the rerun's or the filled launch's. */
        DriftReport marked() {
            return kept != null ? drift : fill;
        }
    }

    /** One field as the template renders it. */
    public record FieldView(String id, String name, ParameterMerge.Field field, String value, List<OverrideView> overrides,
                            long custom) {

        /** "1 custom", or empty. */
        public String customText() {
            return custom > 0 ? custom + " custom" : "";
        }
    }

    /** One per-run override input. */
    public record OverrideView(int position, String job, String name, String value) {
    }

    @GetMapping("/launch")
    String form(@RequestParam(required = false) String job, @RequestParam(defaultValue = "false") boolean cart,
                @RequestParam(required = false) Long rerun, @RequestParam(defaultValue = "all") String scope,
                @RequestParam(required = false) Integer run, @RequestParam(required = false) List<Integer> drop,
                @RequestParam(required = false) Long draft, @RequestParam(required = false) Long template,
                @RequestParam(defaultValue = "") String fill, HttpServletRequest request, HttpServletResponse response,
                Model model) {
        model.addAttribute("active", "launch");
        if (template != null) {
            return templateForm(template, "last".equals(fill), request, response, model);
        }
        if (draft != null) {
            return draftForm(draft, request, response, model);
        }
        if (rerun != null) {
            return rerunForm(rerun, scope, run, drop, request, response, model);
        }
        List<JobName> jobs;
        try {
            jobs = cart ? this.cart.cart().jobs() : List.of(JobName.parse(job == null ? "" : job, "job"));
        } catch (BatchStoreUnavailableException e) {
            model.addAttribute("formError", e.getMessage());
            return "launch";
        } catch (GatewayException e) {
            rethrowLocked(e);
            model.addAttribute("formError", e.getMessage());
            return "launch";
        }
        if (jobs.isEmpty()) {
            model.addAttribute("formError", "The batch is empty. Add jobs on the Jobs screen.");
            return "launch";
        }
        LaunchForms.Prepared prepared;
        try {
            prepared = forms.prepare(jobs);
        } catch (GatewayException e) {
            rethrowLocked(e);
            model.addAttribute("formError", HomeController.message(e));
            return "launch";
        }
        render(model, request, prepared, cart ? "cart" : "job", "", ParameterMerge.initialValues(prepared.form()),
                Mode.PLAIN, null);
        return "launch";
    }

    private String rerunForm(long source, String scope, Integer run, List<Integer> drop, HttpServletRequest request,
                             HttpServletResponse response, Model model) {
        model.addAttribute("active", "batches");
        Mode mode;
        LaunchForms.Prepared prepared;
        try {
            RerunKind kind = kind(scope);
            RerunService.RerunSelection full = reruns.select(source, kind, run);
            RerunService.RerunSelection kept = kind == RerunKind.CHANGES && drop != null && !drop.isEmpty()
                    ? full.without(new LinkedHashSet<>(drop)) : full;
            prepared = forms.prepare(kept.jobs());
            mode = new Mode(full, kept, drift(kept, prepared), null, List.of(), null, null, null, null);
        } catch (GatewayException e) {
            return formError(e, response, model);
        } catch (BatchStoreUnavailableException e) {
            model.addAttribute("formError", e.getMessage());
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            return "launch";
        }
        render(model, request, prepared, "rerun", "", startValues(prepared, mode), mode, null);
        return "launch";
    }

    private String draftForm(long number, HttpServletRequest request, HttpServletResponse response, Model model) {
        model.addAttribute("active", "batches");
        Mode mode;
        LaunchForms.Prepared prepared;
        try {
            DraftService.Draft d = drafts.draft(number);
            prepared = forms.prepare(d.jobs());
            mode = new Mode(null, null, null, d, DraftService.problems(prepared, d), null, null, null, null);
        } catch (GatewayException e) {
            return formError(e, response, model);
        } catch (BatchStoreUnavailableException e) {
            model.addAttribute("formError", e.getMessage());
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            return "launch";
        }
        render(model, request, prepared, "draft", mode.draft().batch().name(), startValues(prepared, mode), mode,
                null);
        return "launch";
    }

    private String templateForm(long id, boolean fill, HttpServletRequest request, HttpServletResponse response,
                                Model model) {
        model.addAttribute("active", "templates");
        Mode mode;
        LaunchForms.Prepared prepared;
        try {
            TemplateRecord t = templates.require(id);
            prepared = forms.prepare(t.jobs());
            mode = templateMode(t, prepared, fill);
        } catch (GatewayException e) {
            return formError(e, response, model);
        } catch (BatchStoreUnavailableException e) {
            model.addAttribute("formError", e.getMessage());
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            return "launch";
        }
        render(model, request, prepared, "template", "", startValues(prepared, mode), mode, null);
        return "launch";
    }

    /** The template mode; with {@code fill} the values of the last launch, compared with {@code prepared}. */
    private Mode templateMode(TemplateRecord t, LaunchForms.Prepared prepared, boolean fill) {
        Long last = templates.lastLaunch(t.id()).map(b -> b.number()).orElse(null);
        if (!fill || last == null) {
            return Mode.template(t, last, null, fill ? "The template has not been launched yet." : null);
        }
        try {
            RerunService.RerunSelection values = templates.lastLaunchValues(t);
            return Mode.template(t, values.source().number(), drift(values, prepared), null);
        } catch (GatewayException e) {
            rethrowLocked(e);
            return Mode.template(t, last, null, e.getMessage());
        }
    }

    private static String formError(GatewayException e, HttpServletResponse response, Model model) {
        rethrowLocked(e);
        response.setStatus(e.code() == ErrorCode.NOT_FOUND ? HttpServletResponse.SC_NOT_FOUND
                : e.code() == ErrorCode.INVALID_ARGUMENT ? HttpServletResponse.SC_BAD_REQUEST
                : HttpServletResponse.SC_BAD_GATEWAY);
        model.addAttribute("formError", HomeController.message(e));
        return "launch";
    }

    @PostMapping("/launch")
    String launch(@RequestParam(defaultValue = "") String source, @RequestParam(name = "run", required = false) List<String> runs,
                  @RequestParam(defaultValue = "") String formKey, @RequestParam(defaultValue = "") String name,
                  @RequestParam(required = false) String masterPassword,
                  @RequestParam(required = false) Long rerunOf, @RequestParam(defaultValue = "") String rerunKind,
                  @RequestParam(name = "rerunRun", required = false) List<Integer> rerunRuns,
                  @RequestParam(required = false) Long draft, @RequestParam(required = false) Long template,
                  HttpServletRequest request, HttpServletResponse response, Model model, RedirectAttributes flash) {
        model.addAttribute("active", rerunOf != null || draft != null ? "batches" : template != null ? "templates"
                : "launch");
        long start = System.nanoTime();
        List<JobName> jobs = new ArrayList<>();
        try {
            for (String r : runs == null ? List.<String>of() : runs) {
                jobs.add(JobName.parse(r, "run"));
            }
        } catch (GatewayException e) {
            throw GatewayException.invalidArgument("run", "The form is malformed. Reload the page and try again.");
        }
        if (jobs.isEmpty()) {
            throw GatewayException.invalidArgument("run", "The form is malformed. Reload the page and try again.");
        }
        if ((rerunOf != null ? 1 : 0) + (draft != null ? 1 : 0) + (template != null ? 1 : 0) > 1) {
            throw GatewayException.invalidArgument("run", "The form is malformed. Reload the page and try again.");
        }
        String operation = rerunOf != null ? BatchJournal.RERUN : OPERATION;
        RerunService.RerunSelection full = null;
        RerunService.RerunSelection kept = null;
        DraftService.Draft drafted = null;
        TemplateRecord fromTemplate = null;
        try {
            if (rerunOf != null) {
                RerunKind kind;
                try {
                    kind = RerunKind.ofLabel(rerunKind);
                } catch (IllegalArgumentException e) {
                    throw GatewayException.invalidArgument("run", "The form is malformed. Reload the page and try again.");
                }
                List<Integer> positions = rerunRuns == null ? List.of() : rerunRuns;
                full = reruns.select(rerunOf, kind, kind == RerunKind.RUN && !positions.isEmpty() ? positions.getFirst()
                        : null);
                kept = RerunService.matchPosted(full, positions, jobs);
            } else if (draft != null) {
                drafted = drafts.draft(draft);
            } else if (template != null) {
                fromTemplate = templates.require(template);
                if (!fromTemplate.jobs().equals(jobs)) {
                    throw GatewayException.invalidArgument("run", "The form does not match the template. Reload the "
                            + "page and try again.");
                }
            }
        } catch (GatewayException e) {
            rethrowLocked(e);
            model.addAttribute("formError", HomeController.message(e).prefixed("Nothing was launched: "));
            response.setStatus(e.code() == ErrorCode.NOT_FOUND ? HttpServletResponse.SC_NOT_FOUND
                    : HttpServletResponse.SC_BAD_REQUEST);
            return "launch";
        } catch (BatchStoreUnavailableException e) {
            model.addAttribute("formError", "Nothing was launched: " + e.getMessage());
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            return "launch";
        }
        // confirmed before Jenkins is read: without the password (or the window) nothing is requested from Jenkins
        Confirmation confirmedBy;
        try {
            confirmedBy = confirmation.confirm(request, masterPassword, operation);
        } catch (FormRejected e) {
            model.addAttribute("resubmit", resubmit(request));
            model.addAttribute("formError", "Nothing was launched: " + e.error().message());
            e.apply(model, response, "launch");
            return "launch";
        }
        LaunchForms.Prepared prepared;
        try {
            prepared = forms.prepare(jobs);
        } catch (GatewayException e) {
            rethrowLocked(e);
            model.addAttribute("formError", HomeController.message(e).prefixed("Nothing was launched: "));
            response.setStatus(HttpServletResponse.SC_BAD_GATEWAY);
            return "launch";
        }
        Mode mode = kept != null ? new Mode(full, kept, drift(kept, prepared), null, List.of(), null, null, null, null)
                : drafted != null ? new Mode(null, null, null, drafted, DraftService.problems(prepared, drafted), null,
                null, null, null)
                : fromTemplate != null ? Mode.template(fromTemplate,
                templates.lastLaunch(fromTemplate.id()).map(b -> b.number()).orElse(null), null, null)
                : Mode.PLAIN;
        String src = mode.source("cart".equals(source) ? "cart" : "job");
        ParameterMerge.FormValues values = values(request, prepared.form());
        LaunchDelay delay = LaunchDelay.posted(request, delayDefaults());
        if (!prepared.formKey().equals(formKey)) {
            render(model, request, prepared, src, name, startValues(prepared, mode), mode, delay);
            model.addAttribute("warning", "The jobs changed in Jenkins since the form was opened. Nothing was "
                    + "launched; check the values and launch again.");
            response.setStatus(HttpServletResponse.SC_CONFLICT);
            return "launch";
        }
        Integer delaySeconds;
        try {
            delaySeconds = delay.chosen();
        } catch (GatewayException e) {
            render(model, request, prepared, src, name, values, mode, delay);
            new FormRejected(new UiError(LaunchDelay.FIELD, "Nothing was launched: " + e.getMessage()))
                    .apply(model, response, "launch");
            return "launch";
        }
        LaunchPlan plan;
        try {
            plan = forms.plan(prepared, values, name).withDelay(delaySeconds);
        } catch (ParameterMerge.IncompleteFormException e) {
            render(model, request, prepared, src, name, values, mode, delay);
            new FormRejected(new UiError(null, "Nothing was launched: " + e.getMessage())).apply(model, response, "launch");
            return "launch";
        } catch (LaunchForms.InvalidValuesException e) {
            render(model, request, prepared, src, name, values, mode, delay);
            new FormRejected(new UiError(e.field(), "Nothing was launched: " + e.getMessage())).apply(model, response, "launch");
            return "launch";
        }
        long number;
        String subject = rerunOf != null ? "#" + rerunOf : draft != null ? "#" + draft
                : template != null ? "template " + template : null;
        try {
            Actor.Ui actor = new Actor.Ui(confirmedBy);
            if (kept != null) {
                LaunchPlan rerunPlan = new LaunchPlan(plan.name(), plan.runs(), rerunOf, kept.kind(), null, null,
                        plan.delaySeconds());
                Set<Integer> keptPositions = new LinkedHashSet<>(kept.positions());
                List<RerunService.SelectedRun> removed = full.runs().stream()
                        .filter(r -> !keptPositions.contains(r.sourcePosition())).toList();
                number = launches.launchFromUi(rerunPlan, actor, LaunchNote.rerun(RerunService.note(mode.drift(),
                        kept.kind(), kept.positions(), rerunPlan, removed)));
            } else if (drafted != null) {
                number = launches.launchDraftFromUi(draft, plan, actor);
            } else if (fromTemplate != null) {
                number = launches.launchFromUi(new LaunchPlan(plan.name(), plan.runs(), null, null, fromTemplate.id(),
                        fromTemplate.name(), plan.delaySeconds()), actor);
            } else {
                number = launches.launchFromUi(plan, actor);
            }
        } catch (GatewayException e) {
            rethrowLocked(e);
            journal.failure(operation, subject, e.code(), e.getMessage(), start);
            render(model, request, prepared, src, name, values, mode, delay);
            new FormRejected(new UiError(null, "Nothing was launched: " + e.getMessage())).apply(model, response, "launch");
            return "launch";
        } catch (BatchStoreUnavailableException e) {
            journal.failure(operation, subject, ErrorCode.UPSTREAM_ERROR, "Batch storage unavailable.", start);
            render(model, request, prepared, src, name, values, mode, delay);
            new FormRejected(new UiError(null, "Nothing was launched: " + e.getMessage())).apply(model, response, "launch");
            return "launch";
        } catch (DamagedRunException e) {
            journal.failure(operation, subject, ErrorCode.INVALID_ARGUMENT,
                    "Stored batch data failed the integrity check.", start);
            render(model, request, prepared, src, name, values, mode, delay);
            new FormRejected(new UiError(null, "Nothing was launched: the stored data of the draft failed the "
                    + "integrity check.")).apply(model, response, "launch");
            return "launch";
        }
        if (src.equals("cart")) {
            try {
                cart.clearIfUnchanged(jobs);
            } catch (RuntimeException e) {
                flash.addFlashAttribute("warning", "The batch was launched, but the cart could not be cleared.");
            }
        }
        flash.addFlashAttribute("notice", kept != null ? "Batch #" + number + " was launched (rerun of #" + rerunOf
                + ")." : drafted != null ? "Draft #" + number + " was launched."
                : fromTemplate != null ? "Batch #" + number + " was launched from template " + fromTemplate.name() + "."
                : "Batch #" + number + " was launched.");
        request.setAttribute(View.RESPONSE_STATUS_ATTRIBUTE, HttpStatus.SEE_OTHER);
        return "redirect:/batches/" + number;
    }

    /** One posted form value, carried unchanged into the confirmation form. */
    public record Posted(String name, String value) {
    }

    /**
     * The posted values of a launch refused for its confirmation, without the password and the CSRF token (the page
     * adds a fresh one): the confirmation form sends them again unchanged, so nothing is lost and Jenkins is not read
     * to show the form again.
     */
    static List<Posted> resubmit(HttpServletRequest request) {
        List<Posted> out = new ArrayList<>();
        request.getParameterMap().forEach((n, vs) -> {
            if (!"masterPassword".equals(n) && !"_csrf".equals(n)) {
                for (String v : vs) {
                    out.add(new Posted(n, v));
                }
            }
        });
        return out;
    }

    /** Ends the launch confirmation window of this session (End now). */
    @PostMapping("/launch-window/end")
    String endWindow(HttpServletRequest request, RedirectAttributes flash) {
        boolean ended = sessions.endLaunchWindow(request.getSession(false));
        flash.addFlashAttribute("notice", ended ? "Launches need the master password again."
                : "No launch confirmation was active.");
        return "redirect:/";
    }

    /**
     * Fills the form. {@code delay} is the posted state of the delay control, or {@code null} for a form that opens
     * (then {@link LaunchDelay#initial}: the draft's stored delay, else the threshold rule).
     */
    private void render(Model model, HttpServletRequest request, LaunchForms.Prepared prepared, String source,
                        String name, ParameterMerge.FormValues values, Mode mode, LaunchDelay delay) {
        model.addAttribute("prepared", prepared);
        Integer requested = mode.draft() == null ? null : mode.draft().batch().delaySeconds();
        model.addAttribute("delay", delay != null ? delay
                : LaunchDelay.initial(prepared.runs().size(), delayDefaults(), requested));
        model.addAttribute("agentDelay", requested);
        model.addAttribute("source", source);
        if ("cart".equals(source)) {
            // also after a POST: a cart change in the dock loads the cart's launch form again (CartController)
            model.addAttribute("currentPage", "/launch?cart=1");
        }
        model.addAttribute("name", name);
        long overrideInputs = prepared.form().fields().stream().filter(ParameterMerge.Field::overridable)
                .mapToLong(f -> f.runs().size()).sum();
        boolean overrides = overrideInputs <= MAX_OVERRIDE_INPUTS;
        model.addAttribute("overridesShown", overrides);
        Map<String, FieldView> views = new LinkedHashMap<>();
        int n = 0;
        for (ParameterMerge.Field f : prepared.form().fields()) {
            n++;
            String value = values.fields().getOrDefault(f.id(), f.initial());
            List<OverrideView> ov = new ArrayList<>();
            Map<Integer, String> posted = values.overrides().getOrDefault(f.id(), Map.of());
            if (overrides && f.overridable()) {
                for (ParameterMerge.RunRef r : f.runs()) {
                    ov.add(new OverrideView(r.position(), r.job().fullName(), OVERRIDE_PREFIX + r.position() + "." + f.id(),
                            posted.getOrDefault(r.position(), "")));
                }
            }
            long custom = ov.stream().filter(o -> !o.value().isEmpty()).count();
            views.put(f.id(), new FieldView("f" + n, VALUE_PREFIX + f.id(), f, value, ov, custom));
        }
        model.addAttribute("fields", views);
        Map<Integer, Map<String, String>> resolved;
        try {
            resolved = ParameterMerge.resolve(prepared.form(), values);
        } catch (ParameterMerge.IncompleteFormException e) {
            resolved = ParameterMerge.resolve(prepared.form(), ParameterMerge.initialValues(prepared.form()));
        }
        model.addAttribute("identical", ParameterMerge.identicalRunWarnings(prepared.formRuns(), resolved));
        Long window = confirmation.minutesLeft(request).orElse(null);
        model.addAttribute("windowMinutes", window);
        // the navbar shows the same state: a password that was accepted in this request may just have opened it
        model.addAttribute("launchWindowMinutesLeft", window);
        Map<String, List<RemovedParam>> removed = mode.marked() == null ? Map.of() : removedParams(mode.marked());
        model.addAttribute("removedParams", removed);
        if (mode.marked() != null) {
            model.addAttribute("marks", marks(prepared, mode.marked(), views));
        }
        if (mode.kept() != null) {
            model.addAttribute("rerun", rerunView(prepared, mode, views, removed));
        }
        if (mode.template() != null) {
            model.addAttribute("template", templateView(prepared, mode, views, removed));
        }
        if (mode.draft() != null) {
            model.addAttribute("draft", new DraftView(mode.draft().batch().number(), mode.draft().batch().source(),
                    mode.problems()));
        }
    }

    /** The delay defaults of Settings, Batches; the built-in ones while the batch store is unavailable. */
    private DelayDefaults delayDefaults() {
        return LaunchDelay.defaults(store);
    }

    /**
     * The values the form starts with: the proposals of the rerun or of the filled last launch, the draft's stored
     * values, else the defaults.
     */
    private static ParameterMerge.FormValues startValues(LaunchForms.Prepared prepared, Mode mode) {
        if (mode.marked() != null) {
            Map<Integer, Map<String, String>> proposed = new LinkedHashMap<>();
            List<DriftCheck.RunDrift> runs = mode.marked().runs();
            for (int i = 0; i < runs.size(); i++) {
                proposed.put(i + 1, runs.get(i).proposed());
            }
            return LaunchForms.prefill(prepared.form(), proposed);
        }
        if (mode.draft() != null) {
            return LaunchForms.prefill(prepared.form(), DraftService.formValues(prepared, mode.draft()));
        }
        return ParameterMerge.initialValues(prepared.form());
    }

    /** The comparison of the kept runs with the definitions the form was prepared from (no second Jenkins read). */
    private static DriftReport drift(RerunService.RerunSelection kept, LaunchForms.Prepared prepared) {
        Map<JobName, Optional<JobDefinition>> defs = new HashMap<>();
        prepared.runs().forEach(r -> defs.putIfAbsent(r.job(), r.definition()));
        return RerunService.drift(kept, j -> defs.getOrDefault(j, Optional.empty()));
    }

    private static Map<String, List<Mark>> marks(LaunchForms.Prepared prepared, DriftReport drift,
                                                 Map<String, FieldView> views) {
        Map<String, List<Mark>> marks = new LinkedHashMap<>();
        for (ParameterMerge.Field f : prepared.form().fields()) {
            Map<String, Mark> unique = new LinkedHashMap<>();
            for (ParameterMerge.RunRef r : f.runs()) {
                DriftCheck.RunDrift d = drift.runs().get(r.position() - 1);
                for (DriftCheck.ParamChange c : d.changesOf(f.def().name())) {
                    String newDefault = c.kind() == DriftCheck.Kind.DEFAULT_CHANGED && c.newDefault() != null
                            && !c.newDefault().equals(views.get(f.id()).value()) ? c.newDefault() : null;
                    unique.putIfAbsent(c.caption(), new Mark(c.caption(), css(c.kind()), newDefault));
                }
            }
            if (!unique.isEmpty()) {
                marks.put(f.id(), List.copyOf(unique.values()));
            }
        }
        return marks;
    }

    /** Per job (full name), the removed parameters of its runs, once per name and caption, in run order. */
    private static Map<String, List<RemovedParam>> removedParams(DriftReport drift) {
        Map<String, Map<String, RemovedParam>> byJob = new LinkedHashMap<>();
        int n = 0;
        for (DriftCheck.RunDrift d : drift.runs()) {
            for (DriftCheck.ParamChange c : d.changes()) {
                if (c.kind() != DriftCheck.Kind.REMOVED) {
                    continue;
                }
                Map<String, RemovedParam> unique = byJob.computeIfAbsent(d.job().fullName(), k -> new LinkedHashMap<>());
                String key = c.name() + "|" + c.caption();
                if (!unique.containsKey(key)) {
                    unique.put(key, new RemovedParam("removed-" + (++n), c.name(), c.oldValue(), c.caption()));
                }
            }
        }
        Map<String, List<RemovedParam>> out = new LinkedHashMap<>();
        byJob.forEach((job, params) -> out.put(job, List.copyOf(params.values())));
        return out;
    }

    private static TemplateView templateView(LaunchForms.Prepared prepared, Mode mode, Map<String, FieldView> views,
                                             Map<String, List<RemovedParam>> removed) {
        TemplateRecord t = mode.template();
        DriftReport fill = mode.fill();
        String link = fill == null && mode.lastLaunch() != null && mode.fillError() == null
                ? "/launch?template=" + t.id() + "&fill=last" : null;
        return new TemplateView(t.id(), t.name(), link,
                mode.lastLaunch() == null ? null : TemplateService.fillLabel(mode.lastLaunch()),
                fill == null ? null : fill.sourceBatch(),
                fill == null || fill.isEmpty() ? null : fill.summary(ZoneId.systemDefault()),
                fill == null ? List.of() : changeLines(prepared, fill, views, removed), mode.fillError());
    }

    /** Every change and skipped run of {@code drift}, each once per job. */
    private static List<ChangeLine> changeLines(LaunchForms.Prepared prepared, DriftReport drift,
                                                Map<String, FieldView> views, Map<String, List<RemovedParam>> removed) {
        List<ChangeLine> lines = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < drift.runs().size(); i++) {
            DriftCheck.RunDrift d = drift.runs().get(i);
            String job = d.job().fullName();
            if (d.fate().skipped() && seen.add(job + "|fate")) {
                lines.add(new ChangeLine(job, d.fateText(), "drift-blocking", null));
            }
            for (DriftCheck.ParamChange c : d.changes()) {
                if (seen.add(job + "|" + c.name() + "|" + c.caption())) {
                    String anchor = c.kind() == DriftCheck.Kind.REMOVED
                            ? removed.getOrDefault(job, List.of()).stream().filter(r -> r.name().equals(c.name())
                                    && r.caption().equals(c.caption())).map(RemovedParam::id).findFirst().orElse(null)
                            : anchor(prepared, i + 1, c.name(), views);
                    lines.add(new ChangeLine(job, c.name() + ": " + c.caption(), css(c.kind()), anchor));
                }
            }
        }
        return lines;
    }

    private static RerunView rerunView(LaunchForms.Prepared prepared, Mode mode, Map<String, FieldView> views,
                                       Map<String, List<RemovedParam>> removed) {
        DriftReport drift = mode.drift();
        RerunService.RerunSelection kept = mode.kept();
        List<ChangeLine> lines = changeLines(prepared, drift, views, removed);
        Map<Integer, String> removeLinks = new LinkedHashMap<>();
        Set<Integer> dropped = new LinkedHashSet<>(mode.full().positions());
        dropped.removeAll(kept.positions());
        String base = "/launch?rerun=" + kept.source().number() + "&scope=" + RerunKind.CHANGES.label();
        if (kept.kind() == RerunKind.CHANGES && kept.runs().size() > 1) {
            for (int i = 0; i < kept.runs().size(); i++) {
                Set<Integer> more = new LinkedHashSet<>(dropped);
                more.add(kept.runs().get(i).sourcePosition());
                removeLinks.put(i + 1, base + more.stream().map(p -> "&drop=" + p).collect(Collectors.joining()));
            }
        }
        return new RerunView(kept.source().number(), kept.source().finished() == null, kept.kind().label(),
                kept.positions(),
                drift.isEmpty() ? null : drift.summary(ZoneId.systemDefault()), lines, removeLinks, dropped.size(),
                dropped.isEmpty() ? null : base);
    }

    private static String anchor(LaunchForms.Prepared prepared, int position, String parameter,
                                 Map<String, FieldView> views) {
        for (ParameterMerge.Field f : prepared.form().fields()) {
            if (f.def().name().equals(parameter) && f.runs().stream().anyMatch(r -> r.position() == position)) {
                return views.get(f.id()).id();
            }
        }
        return null;
    }

    private static String css(DriftCheck.Kind kind) {
        return switch (kind) {
            case ADDED -> "drift-added";
            case REMOVED -> "drift-removed";
            case DEFAULT_CHANGED -> "drift-default";
            case CHOICES_CHANGED_LOST, UNSUPPORTED_ADDED -> "drift-blocking";
            case CHOICES_CHANGED_KEPT, TYPE_CHANGED_KEPT, TYPE_CHANGED_REPLACED -> "drift-changed";
        };
    }

    private static RerunKind kind(String scope) {
        try {
            return RerunKind.ofLabel(scope);
        } catch (IllegalArgumentException e) {
            throw GatewayException.invalidArgument("scope", "Unknown kind of rerun.");
        }
    }

    /** The posted values: {@code v.<id>} (last value wins) and non-empty {@code o.<position>.<id>}. */
    static ParameterMerge.FormValues values(HttpServletRequest request, ParameterMerge.MergedForm form) {
        Map<String, ParameterMerge.Field> byId = new HashMap<>();
        form.fields().forEach(f -> byId.put(f.id(), f));
        Map<String, String> fields = new LinkedHashMap<>();
        Map<String, Map<Integer, String>> overrides = new LinkedHashMap<>();
        for (Map.Entry<String, String[]> e : request.getParameterMap().entrySet()) {
            String key = e.getKey();
            String[] v = e.getValue();
            if (v == null || v.length == 0) {
                continue;
            }
            String value = normalize(v[v.length - 1]);
            if (key.startsWith(VALUE_PREFIX)) {
                String id = key.substring(VALUE_PREFIX.length());
                if (byId.containsKey(id)) {
                    fields.put(id, value);
                }
            } else if (key.startsWith(OVERRIDE_PREFIX)) {
                String rest = key.substring(OVERRIDE_PREFIX.length());
                int dot = rest.indexOf('.');
                if (dot < 1 || dot > 3 || !rest.substring(0, dot).chars().allMatch(Character::isDigit)) {
                    continue;
                }
                String id = rest.substring(dot + 1);
                if (byId.containsKey(id) && !value.isEmpty()) {
                    overrides.computeIfAbsent(id, x -> new LinkedHashMap<>()).put(Integer.parseInt(rest.substring(0, dot)), value);
                }
            }
        }
        return new ParameterMerge.FormValues(fields, overrides);
    }

    /** Browsers send line breaks of a textarea as CRLF; Jenkins text parameters use LF. */
    static String normalize(String value) {
        return value.replace("\r\n", "\n");
    }

    private static void rethrowLocked(GatewayException e) {
        if (e.code() == ErrorCode.VAULT_LOCKED) {
            throw e;
        }
    }
}
