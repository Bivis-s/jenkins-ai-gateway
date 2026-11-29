package io.jgw.web.ui;

import io.jgw.core.JobName;
import io.jgw.vault.VaultView;
import java.util.Optional;

/**
 * Links from the admin UI to Jenkins pages (decision H3). The base is the browser URL when one is set, otherwise the
 * connection URL. Links are only rendered; the gateway never requests them. Paths are built from
 * {@link JobName#toJenkinsPath()} (each segment encoded), never from text Jenkins returned. Templates open them in a
 * new tab with {@code rel="noopener noreferrer"}.
 *
 * @param base Jenkins address without a trailing slash, or {@code null} when Jenkins is not configured
 */
public record JenkinsLinks(String base) {

    /** Links for the current vault view. */
    static JenkinsLinks of(VaultView view) {
        String url = view.browserUrl() != null ? view.browserUrl()
                : view.jenkins().configured() ? view.jenkins().url() : null;
        if (url == null) {
            return new JenkinsLinks(null);
        }
        String b = url.strip();
        while (b.endsWith("/")) {
            b = b.substring(0, b.length() - 1);
        }
        return new JenkinsLinks(b);
    }

    /** {@code true} if links can be built. */
    public boolean available() {
        return base != null;
    }

    /** The Jenkins page of a job or folder, or {@code null} when Jenkins is not configured. */
    public String job(JobName name) {
        return base == null ? null : base + name.toJenkinsPath() + "/";
    }

    /** The Jenkins page of a build, or {@code null} when Jenkins is not configured or there is no build number. */
    public String build(JobName name, Integer number) {
        return base == null || number == null || number < 1 ? null : job(name) + number + "/";
    }

    /** The console page of a build in Jenkins, or {@code null} like {@link #build}. */
    public String console(JobName name, Integer number) {
        String b = build(name, number);
        return b == null ? null : b + "console";
    }

    /** The Jenkins page of a folder, or of the Jenkins root for an empty folder. */
    public String folder(Optional<JobName> folder) {
        if (base == null) {
            return null;
        }
        return folder.map(this::job).orElse(base + "/");
    }
}
