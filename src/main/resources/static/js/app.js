// Jenkins AI Gateway admin UI. Loaded as a local file: the CSP (default-src 'self') forbids inline scripts.
(function () {
    'use strict';

    function meta(name) {
        var el = document.querySelector('meta[name="' + name + '"]');
        return el ? el.getAttribute('content') : null;
    }

    // CSRF token for HTMX requests (forms also carry it as a hidden field).
    document.addEventListener('htmx:configRequest', function (event) {
        var token = meta('csrf-token');
        var header = meta('csrf-header');
        if (token && header) {
            event.detail.headers[header] = token;
        }
    });

    // Confirmation for destructive forms: <form data-confirm="Text">, or on one submit button only: <button
    // data-confirm="Text">. A button may add data-confirm-list="name": the text then lists, one per line, the
    // data-confirm-line of every ticked checkbox with that name that belongs to the form (also through its form
    // attribute). Runs before the master password dialog. A declined confirmation also stops the event here (capture
    // phase on the document), because htmx sends an hx-post form from its own submit listener on the form even when
    // the default action was prevented.
    function confirmText(form, submitter) {
        if (submitter && submitter.dataset && submitter.dataset.confirm) {
            var text = submitter.dataset.confirm;
            var list = submitter.dataset.confirmList;
            if (list && form.elements) {
                Array.prototype.forEach.call(form.elements, function (e) {
                    if (e.type === 'checkbox' && e.name === list && e.checked) {
                        text += '\n- ' + (e.getAttribute('data-confirm-line') || e.value);
                    }
                });
            }
            return text;
        }
        return form.dataset ? form.dataset.confirm : null;
    }

    document.addEventListener('submit', function (event) {
        var form = event.target;
        var text = form ? confirmText(form, event.submitter || null) : null;
        if (text && !window.confirm(text)) {
            event.preventDefault();
            event.stopPropagation();
        }
    }, true);

    // ---------------------------------------------------------------------------------------------------------
    // Master password dialog. A policy-changing form carries the "confirm" fragment: a hidden revision and an
    // <input class="mp-field" name="masterPassword">. With JavaScript the inline field is hidden and the password is
    // asked for in this dialog when the form is submitted; the server still checks it (the dialog is convenience,
    // not a control). Without JavaScript the inline field stays visible and required.
    // ---------------------------------------------------------------------------------------------------------
    var dialog = null;
    var pending = null; // {form, field, submitter}

    function el(tag, attrs, text) {
        var e = document.createElement(tag);
        Object.keys(attrs || {}).forEach(function (k) {
            e.setAttribute(k, attrs[k]);
        });
        if (text) {
            e.textContent = text;
        }
        return e;
    }

    function buildDialog() {
        dialog = el('dialog', {'class': 'mp-dialog', 'aria-labelledby': 'mp-dialog-title'});
        var box = el('form', {'method': 'dialog', 'class': 'card', 'autocomplete': 'off'});
        var body = el('div', {'class': 'card-body'});
        body.appendChild(el('h2', {'class': 'h6 mb-1', 'id': 'mp-dialog-title'}, 'Confirm with the master password'));
        body.appendChild(el('p', {'class': 'small text-muted mb-2', 'id': 'mp-dialog-action'}));
        body.appendChild(el('label', {'class': 'form-label small mb-1', 'for': 'mp-dialog-input'}, 'Master password'));
        var input = el('input', {'type': 'password', 'id': 'mp-dialog-input', 'class': 'form-control',
            'autocomplete': 'off', 'required': 'required'});
        body.appendChild(input);
        body.appendChild(el('div', {'class': 'invalid-feedback d-block', 'id': 'mp-dialog-error', 'role': 'alert'}));
        var buttons = el('div', {'class': 'd-flex justify-content-end gap-2 mt-3'});
        var cancel = el('button', {'type': 'button', 'class': 'btn btn-outline-secondary btn-sm', 'value': 'cancel'}, 'Cancel');
        var ok = el('button', {'type': 'submit', 'class': 'btn btn-primary btn-sm', 'value': 'ok', 'id': 'mp-dialog-ok'}, 'Confirm');
        buttons.appendChild(cancel);
        buttons.appendChild(ok);
        body.appendChild(buttons);
        box.appendChild(body);
        dialog.appendChild(box);
        document.body.appendChild(dialog);

        cancel.addEventListener('click', function () {
            input.value = '';
            pending = null;
            dialog.close();
        });
        dialog.addEventListener('cancel', function () { // Escape key
            input.value = '';
            pending = null;
        });
        box.addEventListener('submit', function (event) {
            event.preventDefault();
            if (!pending || !input.value) {
                return;
            }
            var p = pending;
            pending = null;
            p.field.value = input.value;
            input.value = '';
            dialog.close();
            // form.submit() sends no submitter: carry a named submit button (e.g. enabled=true) as a hidden field.
            var carried = p.form.querySelector('input[data-mp-submitter]');
            if (carried) {
                carried.remove();
            }
            if (p.submitter && p.submitter.name) {
                var hidden = el('input', {'type': 'hidden', 'name': p.submitter.name, 'data-mp-submitter': ''});
                hidden.value = p.submitter.value;
                p.form.appendChild(hidden);
            }
            p.form.submit(); // no second submit event: neither data-confirm nor this dialog runs again
        });
    }

    function actionText(form, submitter) {
        var label = submitter ? submitter.textContent.trim() : '';
        if (!label) {
            var b = form.querySelector('button[type="submit"]:not([data-mp-skip])');
            label = b ? b.textContent.trim() : '';
        }
        return label ? 'Action: ' + label : '';
    }

    function openDialog(form, field, submitter, error) {
        if (!dialog) {
            buildDialog();
        }
        pending = {form: form, field: field, submitter: submitter};
        document.getElementById('mp-dialog-action').textContent = actionText(form, submitter);
        document.getElementById('mp-dialog-error').textContent = error || '';
        var input = document.getElementById('mp-dialog-input');
        input.classList.toggle('is-invalid', !!error);
        if (typeof dialog.showModal === 'function') {
            dialog.showModal();
        } else {
            dialog.setAttribute('open', 'open');
        }
        input.focus();
    }

    // "All jobs" confirmation (decision B8). Saving a readable "**" rule from a rule form (one with [data-rule-rights])
    // first opens a separate dialog with the warning of <template id="all-jobs-dialog-template">; the paragraphs of rights
    // the rule does not have are hidden there. Confirming sets allJobsConfirmed=true for this submit and then opens the
    // master password dialog; cancelling saves nothing. The flag is cleared before every submit, so it is never carried
    // over to another rule or another choice of rights. The vault checks the flag itself.
    function allJobsRights(form) {
        if (!form.querySelector('[data-rule-rights]')) {
            return null;
        }
        var pattern = form.querySelector('input[name="pattern"]');
        if (!pattern || pattern.value.trim() !== '**'
            || form.querySelector('input[name="access"][value="hide"]:checked')) {
            return null;
        }
        var rights = [];
        ['read', 'trigger', 'stop'].forEach(function (name) {
            var box = form.querySelector('input[name="' + name + '"]');
            if (box && box.checked) {
                rights.push(name);
            }
        });
        return rights.indexOf('read') >= 0 ? rights : null;
    }

    function setAllJobsFlag(form, value) {
        var box = form.querySelector('input[name="allJobsConfirmed"]');
        if (box && box.type === 'checkbox') {
            box.checked = value;
        } else if (box && !value) {
            box.remove();
        } else if (!box && value) {
            box = el('input', {'type': 'hidden', 'name': 'allJobsConfirmed', 'value': 'true'});
            form.appendChild(box);
        }
    }

    function confirmAllJobs(form, rights, next) {
        var template = document.getElementById('all-jobs-dialog-template');
        if (!template) {
            next(); // the vault refuses without the flag and the page shows the confirmation checkbox
            return;
        }
        var dialog = el('dialog', {'class': 'mp-dialog all-jobs-dialog', 'aria-labelledby': 'all-jobs-dialog-title'});
        var box = el('form', {'method': 'dialog', 'class': 'card', 'autocomplete': 'off'});
        box.appendChild(template.content.cloneNode(true));
        dialog.appendChild(box);
        document.body.appendChild(dialog);
        box.querySelectorAll('[data-all-jobs-right]').forEach(function (p) {
            p.hidden = rights.indexOf(p.getAttribute('data-all-jobs-right')) < 0;
        });
        var list = box.querySelector('[data-all-jobs-rights]');
        if (list) {
            list.textContent = rights.join(', ');
        }
        dialog.addEventListener('close', function () {
            dialog.remove();
        });
        var cancel = box.querySelector('[data-all-jobs-cancel]');
        cancel.addEventListener('click', function () {
            dialog.close();
        });
        box.addEventListener('submit', function (event) {
            event.preventDefault();
            dialog.close();
            setAllJobsFlag(form, true);
            next();
        });
        if (typeof dialog.showModal === 'function') {
            dialog.showModal();
        } else {
            dialog.setAttribute('open', 'open');
        }
        cancel.focus();
    }

    // Opens the master password dialog, after the "all jobs" confirmation when the form needs it.
    function askPassword(form, field, submitter, error) {
        setAllJobsFlag(form, false);
        var rights = allJobsRights(form);
        if (rights) {
            confirmAllJobs(form, rights, function () {
                openDialog(form, field, submitter, error);
            });
        } else {
            openDialog(form, field, submitter, error);
        }
    }

    function setUpPasswordDialog() {
        var fields = document.querySelectorAll('input.mp-field');
        if (!fields.length) {
            return;
        }
        document.documentElement.classList.add('js-mp');
        fields.forEach(function (f) {
            f.removeAttribute('required');
        });
        document.addEventListener('submit', function (event) {
            var form = event.target;
            if (event.defaultPrevented || !form || !form.querySelector) {
                return;
            }
            var field = form.querySelector('input.mp-field');
            var submitter = event.submitter || null;
            if (!field || (submitter && submitter.hasAttribute('data-mp-skip'))) {
                return;
            }
            event.preventDefault();
            askPassword(form, field, submitter, null);
        }, true);
        // After a wrong password the server re-renders the page with the error on that form: ask again. A form that
        // depends on which named button was pressed is asked again only when the server marked that button
        // (data-mp-retry); otherwise the choice is not known after the re-render.
        var failed = document.querySelector('input.mp-field[data-mp-error]');
        if (failed) {
            var form = failed.form;
            var pressed = form ? form.querySelector('button[type="submit"][name][data-mp-retry]') : null;
            if (form && (pressed || !form.querySelector('button[type="submit"][name]'))) {
                askPassword(form, failed, pressed, failed.getAttribute('data-mp-error'));
            }
        }
    }

    // "Select all" checkbox: <input type="checkbox" data-select-all="name"> toggles every checkbox with that name; inside
    // a form, only those that belong to that form (also through their form attribute).
    document.addEventListener('change', function (event) {
        var box = event.target;
        if (!box || !box.matches || !box.matches('input[data-select-all]')) {
            return;
        }
        var name = box.getAttribute('data-select-all');
        document.querySelectorAll('input[type="checkbox"][name="' + name + '"]').forEach(function (c) {
            if (!box.form || c.form === box.form) {
                c.checked = box.checked;
            }
        });
    });

    // Job access rule form: the rights [data-rule-rights] apply only to "Allow" (radio name="access"), so they are
    // hidden while "Hide these jobs from the agent" is chosen. Display only: without JavaScript they stay visible and
    // the server stores a "Hide" rule without rights whatever is ticked.
    function updateRuleRights() {
        document.querySelectorAll('[data-rule-rights]').forEach(function (box) {
            var form = box.closest('form');
            box.hidden = !!(form && form.querySelector('input[name="access"][value="hide"]:checked'));
        });
    }

    document.addEventListener('change', function (event) {
        if (event.target && event.target.name === 'access') {
            updateRuleRights();
        }
    });
    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', updateRuleRights);
    } else {
        updateRuleRights();
    }

    // Job access rule form: <input type="checkbox" data-also-check="name"> also ticks the checkbox with that name in the
    // same form when the administrator ticks it ("Start builds" ticks "Stop builds", decision H25). Only on a change by
    // the user, never on page load, so an existing rule opens unchanged; unticking does not untick the other box, and
    // it can be unticked afterwards. Convenience only: the server stores exactly the boxes that are posted.
    document.addEventListener('change', function (event) {
        var box = event.target;
        if (!box || box.type !== 'checkbox' || !box.checked || !box.getAttribute('data-also-check') || !box.form) {
            return;
        }
        var other = box.form.querySelector('input[type="checkbox"][name="' + box.getAttribute('data-also-check') + '"]');
        if (other && !other.disabled) {
            other.checked = true;
        }
    });

    // Jenkins connection screen: warn while the URL is http:// and plain HTTP is not allowed.
    function setUpPlainHttpHint() {
        var url = document.getElementById('url');
        var allow = document.getElementById('allowPlainHttp');
        var hint = document.getElementById('plain-http-hint');
        if (!url || !allow || !hint) {
            return;
        }
        function update() {
            hint.hidden = !(/^http:\/\//i.test(url.value.trim()) && !allow.checked);
        }
        url.addEventListener('input', update);
        allow.addEventListener('change', update);
        update();
    }

    // "Copy" buttons: <button data-copy-target="elementId">.
    document.addEventListener('click', function (event) {
        var button = event.target.closest ? event.target.closest('[data-copy-target]') : null;
        if (!button || !navigator.clipboard) {
            return;
        }
        var source = document.getElementById(button.getAttribute('data-copy-target'));
        if (source) {
            navigator.clipboard.writeText(source.textContent.trim()).then(function () {
                button.textContent = 'Copied';
            });
        }
    });

    // "Use new default" buttons on the launch form: <button data-set-value="v" data-set-target="fieldId" hidden>.
    // Hidden without JavaScript (the value can be typed); a checkbox is checked for "true".
    function setUpSetValue() {
        document.querySelectorAll('button[data-set-value]').forEach(function (b) {
            b.hidden = false;
        });
    }

    // "Delay between runs" on the launch form and the rerun confirmation: the seconds field is disabled while the box
    // is unticked. Convenience only: the server ignores the field when the box is unticked, and without JavaScript the
    // field stays enabled.
    function updateDelayField() {
        var box = document.getElementById('delay-on');
        var field = document.getElementById('delay-seconds');
        if (box && field) {
            field.disabled = !box.checked;
        }
    }

    document.addEventListener('change', function (event) {
        if (event.target && event.target.id === 'delay-on') {
            updateDelayField();
        }
    });
    // the browser restores the box when the page comes back from its cache (Back button)
    window.addEventListener('pageshow', updateDelayField);

    document.addEventListener('click', function (event) {
        var button = event.target.closest ? event.target.closest('button[data-set-value]') : null;
        if (!button) {
            return;
        }
        var target = document.getElementById(button.getAttribute('data-set-target'));
        if (!target) {
            return;
        }
        var value = button.getAttribute('data-set-value');
        if (target.type === 'checkbox') {
            target.checked = value === 'true';
        } else {
            target.value = value;
        }
        target.dispatchEvent(new Event('change', {bubbles: true}));
    });

    // Launch confirmation window: <span data-countdown-minutes="7"> counts down once a minute. Display only: the server
    // decides whether the window is active.
    function setUpCountdown() {
        var spans = document.querySelectorAll('[data-countdown-minutes]');
        if (!spans.length) {
            return;
        }
        window.setInterval(function () {
            spans.forEach(function (span) {
                var left = parseInt(span.getAttribute('data-countdown-minutes'), 10) - 1;
                if (isNaN(left) || left < 1) {
                    span.textContent = 'ending';
                    return;
                }
                span.setAttribute('data-countdown-minutes', String(left));
                span.textContent = left + ' min left';
            });
        }, 60000);
    }

    // Batch page: the detail row under each run of the stage grid (#batch-grid). Without JavaScript every detail row is
    // shown (app.css). Here <html> gets js-run-details, so a detail row is shown only with data-open; the toggle
    // <button class="run-toggle" aria-controls="run-detail-N"> opens and closes it. While the batch runs, htmx replaces
    // the whole grid with rows that carry no data-open (collapsed by the CSS rule at once); the open runs are kept here,
    // in memory for this page, by position, and opened again right after each swap. data-open and aria-expanded are
    // not among the attributes htmx settles, so the settle step cannot undo this.
    var openRuns = {};

    function showRunDetail(button, open) {
        var row = document.getElementById(button.getAttribute('aria-controls'));
        if (!row) {
            return;
        }
        button.setAttribute('aria-expanded', open ? 'true' : 'false');
        if (open) {
            row.setAttribute('data-open', '');
        } else {
            row.removeAttribute('data-open');
        }
    }

    function restoreRunDetails() {
        document.querySelectorAll('#batch-grid button.run-toggle').forEach(function (b) {
            showRunDetail(b, openRuns[b.getAttribute('aria-controls')] === true);
        });
    }

    document.addEventListener('click', function (event) {
        var button = event.target.closest ? event.target.closest('#batch-grid button.run-toggle') : null;
        if (!button) {
            return;
        }
        var key = button.getAttribute('aria-controls');
        openRuns[key] = button.getAttribute('aria-expanded') !== 'true';
        showRunDetail(button, openRuns[key]);
    });

    ['htmx:afterSwap', 'htmx:afterSettle'].forEach(function (name) {
        document.addEventListener(name, function (event) {
            if (event.target && event.target.id === 'batch-grid') {
                restoreRunDetails();
            }
        });
    });

    function setUpRunDetails() {
        if (document.getElementById('batch-grid')) {
            document.documentElement.classList.add('js-run-details');
            restoreRunDetails();
        }
    }

    // Download table of a batch: cells <input name="c" data-dl-cell="row:col">, row checkboxes [data-dl-row],
    // column checkboxes [data-dl-col], quick buttons [data-dl-preset], path filter [data-dl-filter], counter
    // [data-dl-count]. Without JavaScript the cells alone work; the extras are hidden until this runs. A row or column
    // with only some cells selected gets the class dl-partial (and aria-checked="mixed"). On submit, a fully selected
    // row is sent as one row=<id> field instead of its cells, so large selections stay small.
    function setUpDownloadTable() {
        var table = document.getElementById('download-table');
        if (!table) {
            return;
        }
        var form = table.closest('form');
        var count = form.querySelector('[data-dl-count]');
        var filter = form.querySelector('[data-dl-filter]');
        form.querySelectorAll('[data-dl-tools], input[data-dl-row], input[data-dl-col]').forEach(function (e) {
            e.hidden = false;
        });

        function cells() {
            return Array.prototype.slice.call(table.querySelectorAll('input[data-dl-cell]'));
        }

        function part(cell, i) {
            return cell.getAttribute('data-dl-cell').split(':')[i];
        }

        function shown(cell) {
            return !cell.closest('tr').hidden;
        }

        function setState(box, list) {
            var n = list.filter(function (c) {
                return c.checked;
            }).length;
            var partial = n > 0 && n < list.length;
            box.checked = list.length > 0 && n === list.length;
            box.disabled = list.length === 0;
            box.classList.toggle('dl-partial', partial);
            if (partial) {
                box.setAttribute('aria-checked', 'mixed');
            } else {
                box.removeAttribute('aria-checked');
            }
        }

        function update() {
            var all = cells();
            table.querySelectorAll('input[data-dl-row]').forEach(function (box) {
                var id = box.getAttribute('data-dl-row');
                setState(box, all.filter(function (c) {
                    return part(c, 0) === id;
                }));
            });
            table.querySelectorAll('input[data-dl-col]').forEach(function (box) {
                var id = box.getAttribute('data-dl-col');
                setState(box, all.filter(function (c) {
                    return part(c, 1) === id && shown(c);
                }));
            });
            if (count) {
                count.textContent = String(all.filter(function (c) {
                    return c.checked;
                }).length);
            }
        }

        table.addEventListener('change', function (event) {
            var box = event.target;
            if (box.matches('input[data-dl-row]')) {
                var row = box.getAttribute('data-dl-row');
                cells().forEach(function (c) {
                    if (part(c, 0) === row) {
                        c.checked = box.checked;
                    }
                });
            } else if (box.matches('input[data-dl-col]')) {
                var col = box.getAttribute('data-dl-col');
                cells().forEach(function (c) {
                    if (part(c, 1) === col && shown(c)) {
                        c.checked = box.checked;
                    }
                });
            }
            update();
        });

        form.addEventListener('click', function (event) {
            var button = event.target.closest ? event.target.closest('[data-dl-preset]') : null;
            if (!button) {
                return;
            }
            var preset = button.getAttribute('data-dl-preset');
            cells().forEach(function (c) {
                var log = part(c, 0) === 'log';
                if (preset === 'logs') {
                    c.checked = log;
                } else if (preset === 'artifacts') {
                    c.checked = !log && shown(c);
                } else if (preset === 'all') {
                    c.checked = log || shown(c);
                } else {
                    c.checked = false;
                }
            });
            update();
        });

        if (filter) {
            filter.addEventListener('input', function () {
                var q = filter.value.trim().toLowerCase();
                table.querySelectorAll('tr[data-dl-path]').forEach(function (tr) {
                    tr.hidden = q !== '' && tr.getAttribute('data-dl-path').toLowerCase().indexOf(q) < 0;
                });
                update();
            });
        }

        function restore() {
            form.querySelectorAll('input[data-dl-added]').forEach(function (e) {
                e.remove();
            });
            cells().forEach(function (c) {
                c.disabled = false;
            });
        }

        form.addEventListener('submit', function () {
            restore();
            table.querySelectorAll('input[data-dl-row]').forEach(function (box) {
                if (!box.checked) {
                    return;
                }
                var id = box.getAttribute('data-dl-row');
                var hidden = document.createElement('input');
                hidden.type = 'hidden';
                hidden.name = 'row';
                hidden.value = id;
                hidden.setAttribute('data-dl-added', '');
                form.appendChild(hidden);
                cells().forEach(function (c) {
                    if (part(c, 0) === id) {
                        c.disabled = true;
                    }
                });
            });
            // the form data is built right after this event; the page stays (the archive is an attachment)
            window.setTimeout(restore, 0);
        });
        window.addEventListener('pageshow', function () {
            restore();
            update();
        });
        update();
    }

    function init() {
        setUpPasswordDialog();
        setUpPlainHttpHint();
        setUpCountdown();
        setUpSetValue();
        updateDelayField();
        setUpRunDetails();
        setUpDownloadTable();
    }

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', init);
    } else {
        init();
    }
})();
