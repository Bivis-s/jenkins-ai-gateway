package io.jgw.web.ui;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.web.util.UriUtils;

/**
 * Local redirect targets; nothing else is ever used as a redirect, so none of them can become an open redirect.
 *
 * <ul>
 *   <li>{@link #safe(String)}: the post-sign-in target ({@code next}), one of the fixed {@link #SCREENS} without a
 *       query; anything else (absolute URLs, protocol-relative {@code //host}, backslashes, query strings, unknown
 *       paths) is {@code /}.</li>
 *   <li>{@link #page(String)}: the page a cart form came from ({@code back}), a known GET page of the UI with its
 *       query string re-encoded; anything else is {@code /}. See {@link #page(String)} for the exact rules.</li>
 * </ul>
 */
final class LocalRedirects {

    static final Set<String> SCREENS = Set.of("/", "/settings/jenkins", "/agent/operations", "/agent/access",
            "/agent/tokens", "/history", "/agent/guide", "/settings");

    /** The GET pages of the UI (full HTML pages, not fragments or downloads) a cart form can return to. */
    static final Set<String> PAGES = Set.of("/", "/launch", "/batches", "/templates", "/templates/new", "/history",
            "/history/details", "/agent/operations", "/agent/access", "/agent/access/edit", "/agent/access/grant",
            "/agent/tokens", "/agent/guide", "/settings", "/settings/jenkins", "/settings/batches", "/settings/journal",
            "/settings/display");

    /** A batch page, its rerun selection and its download page. */
    private static final Pattern BATCH_PAGE = Pattern.compile("/batches/[1-9][0-9]{0,17}(/rerun|/download)?");

    /** The longest accepted {@code back} value (path and query, as sent). */
    static final int MAX_PAGE_LENGTH = 2048;
    /** At most this many query parameters. */
    static final int MAX_PARAMS = 32;
    private static final Pattern PARAM_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_.-]{0,39}");

    /** The home screen without a query: the fallback of {@link #page(String)}. */
    static final Page HOME = new Page("/", List.of());

    private LocalRedirects() {
    }

    static boolean isAllowed(String path) {
        return path != null && SCREENS.contains(path);
    }

    /** {@code next} if it is one of the known screens, otherwise {@code /}. */
    static String safe(String next) {
        return isAllowed(next) ? next : "/";
    }

    /** A validated local page: a known path and its decoded query parameters, in order. */
    record Page(String path, List<Param> params) {

        Page {
            params = List.copyOf(params);
        }

        /** The path and the re-encoded query: only unreserved characters and {@code %XX} escapes after the path. */
        String url() {
            if (params.isEmpty()) {
                return path;
            }
            StringBuilder b = new StringBuilder(path).append('?');
            for (int i = 0; i < params.size(); i++) {
                if (i > 0) {
                    b.append('&');
                }
                b.append(params.get(i).name()).append('=')
                        .append(UriUtils.encode(params.get(i).value(), StandardCharsets.UTF_8));
            }
            return b.toString();
        }

        /** The first value of the parameter {@code name}. */
        Optional<String> param(String name) {
            return params.stream().filter(p -> p.name().equals(name)).map(Param::value).findFirst();
        }
    }

    /** One query parameter (name as sent, value decoded). */
    record Param(String name, String value) {
    }

    /** The page of a request: {@link #page(String)} of its raw path and raw query string. */
    static Page page(String rawPath, String rawQuery) {
        if (rawPath == null) {
            return HOME;
        }
        return page(rawQuery == null ? rawPath : rawPath + "?" + rawQuery);
    }

    /**
     * {@code value} as a local page of this UI, or {@link #HOME}. Accepted only when all of these hold:
     * <ul>
     *   <li>at most {@link #MAX_PAGE_LENGTH} characters, all printable ASCII ({@code 0x21-0x7E}: no control
     *       characters, CR/LF, spaces or non-ASCII), and none of {@code \}, {@code #} or {@code //};</li>
     *   <li>the path (before the first {@code ?}) is exactly one of {@link #PAGES} or a batch page
     *       ({@code /batches/<n>}, {@code /rerun}, {@code /download}): so it starts with exactly one {@code /}, has no
     *       scheme, no host and no percent escape;</li>
     *   <li>the query is {@code name=value} pairs separated by {@code &}: at most {@link #MAX_PARAMS}, each name
     *       {@code [A-Za-z][A-Za-z0-9_.-]{0,39}}, each value valid form-encoded UTF-8 that decodes to text without
     *       control characters.</li>
     * </ul>
     * The result never repeats the query as sent: {@link Page#url()} encodes the decoded values again.
     */
    static Page page(String value) {
        if (value == null || value.isEmpty() || value.length() > MAX_PAGE_LENGTH) {
            return HOME;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x21 || c > 0x7E || c == '\\' || c == '#') {
                return HOME;
            }
        }
        if (value.contains("//")) {
            return HOME;
        }
        int q = value.indexOf('?');
        String path = q < 0 ? value : value.substring(0, q);
        if (!PAGES.contains(path) && !BATCH_PAGE.matcher(path).matches()) {
            return HOME;
        }
        List<Param> params = new ArrayList<>();
        if (q >= 0 && q < value.length() - 1) {
            String[] pairs = value.substring(q + 1).split("&", -1);
            if (pairs.length > MAX_PARAMS) {
                return HOME;
            }
            for (String pair : pairs) {
                int eq = pair.indexOf('=');
                String name = eq < 0 ? pair : pair.substring(0, eq);
                if (!PARAM_NAME.matcher(name).matches()) {
                    return HOME;
                }
                String decoded;
                try {
                    decoded = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                } catch (IllegalArgumentException e) {
                    return HOME;
                }
                if (decoded.chars().anyMatch(Character::isISOControl) || decoded.indexOf('�') >= 0) {
                    return HOME;
                }
                params.add(new Param(name, decoded));
            }
        }
        return new Page(path, params);
    }
}
