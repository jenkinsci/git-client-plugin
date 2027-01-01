package org.jenkinsci.plugins.gitclient;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;

import hudson.EnvVars;
import hudson.model.TaskListener;
import java.io.File;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.util.Locale;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.ObjectId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The JGit changelog must write the same Gregorian dates as command line git,
 * whatever the default locale.
 */
class JGitChangelogDateTest {

    /* Parses the date written by the JGit changelog, for example 2023-11-15T03:43:20+0530 */
    private static final DateTimeFormatter CHANGELOG_DATE = new DateTimeFormatterBuilder()
            .append(DateTimeFormatter.ISO_LOCAL_DATE_TIME)
            .appendOffset("+HHMM", "+0000")
            .toFormatter(Locale.ROOT);

    private GitClient gitClient;

    @TempDir
    private File repoRoot;

    @BeforeEach
    void createRepository() throws Exception {
        gitClient = Git.with(TaskListener.NULL, new EnvVars())
                .in(repoRoot)
                .using("jgit")
                .getClient();
        gitClient.init_().workspace(repoRoot.getAbsolutePath()).execute();
        new CliGitCommand(gitClient).initializeRepository();
    }

    @ParameterizedTest
    @ValueSource(strings = {"en-US", "th-TH", "ja-JP-u-ca-japanese"})
    void changelogDatesIgnoreDefaultLocaleCalendar(String languageTag) throws Exception {
        try (PrintWriter writer = new PrintWriter(new File(repoRoot, "file.txt"), StandardCharsets.UTF_8)) {
            writer.println("content");
        }
        gitClient.add("file.txt");
        gitClient.commit("Add file");
        ObjectId head = gitClient.revParse(Constants.HEAD);
        long commitTime = gitClient.withRepository((repo, channel) ->
                repo.parseCommit(head).getAuthorIdent().getWhenAsInstant().getEpochSecond());

        StringWriter changelog = new StringWriter();
        Locale defaultLocale = Locale.getDefault();
        try {
            Locale.setDefault(Locale.forLanguageTag(languageTag));
            gitClient.changelog().includes(head).to(changelog).execute();
        } finally {
            Locale.setDefault(defaultLocale);
        }

        String authorLine = changelog
                .toString()
                .lines()
                .filter(line -> line.startsWith("author "))
                .findFirst()
                .orElseThrow();
        String date = authorLine.substring(authorLine.lastIndexOf("> ") + 2);
        assertThat(
                "author date " + date + " with default locale " + languageTag,
                OffsetDateTime.parse(date, CHANGELOG_DATE).toEpochSecond(),
                is(commitTime));
    }
}
