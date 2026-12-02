package org.jenkinsci.plugins.gitclient;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.impl.UsernamePasswordCredentialsImpl;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.eclipse.jgit.transport.URIish;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.Issue;

/**
 * Runs the <strong>generated askpass script</strong> against the prompt strings the real tools
 * emit, for every remote shape the plugin supports.
 *
 * <p>The sibling {@link CliGitAPILFSCredentialScopeTest} asserts on the generated script's text.
 * That is useful but it cannot catch a prompt shape nobody thought of, which is exactly what
 * happened here: the original gate matched only git's single-quoted prompt, git-lfs uses double
 * quotes, and the script-text assertions all passed while every HTTPS "LFS pull after checkout"
 * silently received no credential. Three further shapes had the same effect -- a mixed-case host,
 * an explicit default port, and a path from {@code credential.useHttpPath} -- and are covered
 * below.
 *
 * <p>Prompt shapes, measured from git 2.43.0 and git-lfs 3.4.1:
 *
 * <pre>
 * git      Username for 'https://host':      Password for 'https://user@host':
 * git-lfs  Username for "https://host"       Password for "https://user@host"
 * </pre>
 *
 * Neither tool folds host case, and both reproduce the port exactly as the remote URL wrote it.
 */
@Issue("SECURITY-3807")
class CliGitAPIPromptShapeTest {

    private static final String USERNAME = "scoped-user-9f3a";
    private static final String PASSWORD = "scoped-pass-b71c";

    @TempDir
    private File tempDir;

    private CliGitAPIImpl cliGit;
    private Path usernameFile;
    private Path passwordFile;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(File.pathSeparatorChar == ':', "generated shell script requires a POSIX shell");
        cliGit = new CliGitAPIImpl("git", tempDir, null, null);
        usernameFile = write("username", USERNAME);
        passwordFile = write("password", PASSWORD);
    }

    // ------------------------------------------------------------------------------------- served

    @Test
    void bothToolsAuthenticateAgainstTheConfiguredOrigin() throws Exception {
        String remote = "https://github.com/owner/repo.git";
        assertServed(remote, "dummy", "Username for 'https://github.com': ");
        assertServed(remote, "dummy", "Password for 'https://dummy@github.com': ");
        assertServed(remote, "dummy", "Username for \"https://github.com\"");
        assertServed(remote, "dummy", "Password for \"https://dummy@github.com\"");
    }

    @Test
    void mixedCaseHostAuthenticates() throws Exception {
        // git echoes the host as the remote URL wrote it; it does not lowercase.
        assertServed("https://GitHub.COM/owner/repo.git", "dummy", "Username for 'https://GitHub.COM': ");
        assertServed("https://GitHub.COM/owner/repo.git", "dummy", "Username for \"https://GitHub.COM\"");
    }

    @Test
    void explicitDefaultPortAuthenticatesInEitherSpelling() throws Exception {
        assertServed("https://github.com:443/owner/repo.git", "dummy", "Username for 'https://github.com:443': ");
        assertServed("https://github.com:443/owner/repo.git", "dummy", "Username for 'https://github.com': ");
        assertServed("https://github.com/owner/repo.git", "dummy", "Username for 'https://github.com:443': ");
        assertServed("http://github.com:80/owner/repo.git", "dummy", "Username for 'http://github.com': ");
    }

    @Test
    void nonDefaultPortAuthenticates() throws Exception {
        assertServed("https://github.com:8443/owner/repo.git", "dummy", "Username for 'https://github.com:8443': ");
    }

    @Test
    void pathBearingPromptAuthenticates() throws Exception {
        // credential.useHttpPath puts the path inside the quotes.
        String remote = "https://github.com/owner/repo.git";
        assertServed(remote, "dummy", "Username for \"https://github.com/owner/repo.git\"");
        assertServed(remote, "dummy", "Password for \"https://dummy@github.com/owner/repo.git/info/lfs\"");
    }

    // ----------------------------------------------------------------------------------- withheld

    @Test
    void otherHostsAreWithheld() throws Exception {
        String remote = "https://github.com/owner/repo.git";
        assertWithheld(remote, "dummy", "Username for \"https://attacker.com\"");
        assertWithheld(remote, "dummy", "Username for 'https://attacker.com': ");
    }

    @Test
    void hostConfusionIsWithheld() throws Exception {
        String remote = "https://github.com/owner/repo.git";
        assertWithheld(remote, "dummy", "Username for \"https://github.com.attacker.com\"");
        assertWithheld(remote, "dummy", "Username for \"https://evilgithub.com\"");
        assertWithheld(remote, "dummy", "Username for \"https://github.com.attacker.com/x\"");
    }

    @Test
    void userinfoConfusionIsWithheld() throws Exception {
        String remote = "https://github.com/owner/repo.git";
        assertWithheld(remote, "dummy", "Username for \"https://github.com@attacker.com\"");
        assertWithheld(remote, "dummy", "Username for \"https://github.com@attacker.com/x\"");
        assertWithheld(remote, "dummy", "Username for \"https://attacker.com/https://github.com/x\"");
    }

    @Test
    void plaintextDowngradeIsWithheld() throws Exception {
        assertWithheld("https://github.com/owner/repo.git", "dummy", "Username for 'http://github.com': ");
    }

    @Test
    void portMismatchIsWithheld() throws Exception {
        // A non-default port names a different endpoint, in both directions.
        assertWithheld("https://github.com/owner/repo.git", "dummy", "Username for \"https://github.com:8443\"");
        assertWithheld("https://github.com:8443/owner/repo.git", "dummy", "Username for \"https://github.com\"");
    }

    @Test
    void aPromptNamingTwoUrlsIsWithheld() throws Exception {
        // Whichever order they appear in.
        String remote = "https://github.com/owner/repo.git";
        assertWithheld(remote, "dummy", "Username for 'https://evil.com' and 'https://github.com': ");
        assertWithheld(remote, "dummy", "Username for \"https://github.com/x and https://attacker.com/y\"");
    }

    @Test
    void withheldCasesAreNotVacuous() throws Exception {
        // The refusals above are because the prompt names another host, not because the script
        // refuses everything: pointing the remote at that host serves it.
        assertServed("https://attacker.com/owner/repo.git", "dummy", "Username for \"https://attacker.com\"");
    }

    // ------------------------------------------------------------------------------------ helpers

    private void assertServed(String remote, String user, String prompt) throws Exception {
        String response = run(remote, user, prompt);
        assertThat(
                "must authenticate against its own origin: " + prompt,
                response,
                containsString(prompt.startsWith("Username") ? USERNAME : PASSWORD));
    }

    private void assertWithheld(String remote, String user, String prompt) throws Exception {
        String response = run(remote, user, prompt);
        assertThat("must withhold for: " + prompt, response, not(containsString(USERNAME)));
        assertThat("must withhold for: " + prompt, response, not(containsString(PASSWORD)));
    }

    private String run(String remote, String user, String prompt) throws Exception {
        UsernamePasswordCredentialsImpl creds =
                new UsernamePasswordCredentialsImpl(CredentialsScope.GLOBAL, "id", "desc", user, PASSWORD);
        Path askpass = cliGit.createUnixStandardAskpass(creds, usernameFile, passwordFile, new URIish(remote));
        ProcessBuilder pb = new ProcessBuilder(askpass.toAbsolutePath().toString(), prompt);
        pb.redirectErrorStream(true);
        Process process = pb.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat("askpass must not hang", process.waitFor(30, TimeUnit.SECONDS), is(true));
        return output;
    }

    private Path write(String name, String content) throws IOException {
        Path file = new File(tempDir, name).toPath();
        Files.writeString(file, content + "\n", StandardCharsets.UTF_8);
        return file;
    }
}
