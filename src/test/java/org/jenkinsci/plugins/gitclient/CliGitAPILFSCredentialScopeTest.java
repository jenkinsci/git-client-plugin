package org.jenkinsci.plugins.gitclient;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;

import com.cloudbees.plugins.credentials.CredentialsDescriptor;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.common.StandardUsernamePasswordCredentials;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.EnvVars;
import hudson.model.TaskListener;
import hudson.util.Secret;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.eclipse.jgit.transport.URIish;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.jvnet.hudson.test.Issue;

/**
 * Tests that the LFS askpass script only forwards credentials to the configured
 * git remote host, not to hosts a repository-controlled .lfsconfig may specify.
 */
@Issue("SECURITY-3718")
class CliGitAPILFSCredentialScopeTest {

    @TempDir
    private File tempDir;

    private CliGitAPIImpl git;
    private StandardUsernamePasswordCredentials creds;
    private Path usernameFile;
    private Path passwordFile;

    private static final String USERNAME = "victim-user";
    private static final String PASSWORD = "SUPER_SECRET_TOKEN_12345";

    @BeforeEach
    void setUp() throws Exception {
        git = (CliGitAPIImpl) Git.with(TaskListener.NULL, new EnvVars())
                .in(tempDir)
                .using("git")
                .getClient();

        creds = new TestUsernamePasswordCredentials(USERNAME, PASSWORD);

        usernameFile = Files.createTempFile(tempDir.toPath(), "username", ".txt");
        passwordFile = Files.createTempFile(tempDir.toPath(), "password", ".txt");
        Files.writeString(usernameFile, USERNAME + "\n", StandardCharsets.UTF_8);
        Files.writeString(passwordFile, PASSWORD + "\n", StandardCharsets.UTF_8);
    }

    @Test
    void allowUnscopedLfsCredentialsEscapeHatchServesCredentialsToAnyHost() throws Exception {
        if (isWindows()) return;

        CliGitAPIImpl.ALLOW_UNSCOPED_LFS_CREDENTIALS = true;
        try {
            URIish origin = new URIish("https://github.com/org/repo");
            Path askpass = git.createUnixStandardAskpass(creds, usernameFile, passwordFile, origin);

            // With the escape hatch enabled, credentials must be served even to a
            // non-matching host (e.g. a separate corporate LFS server).
            assertThat(
                    runAskpass(askpass, "Username for 'https://lfs.corporate.example.com':"), containsString(USERNAME));
            assertThat(
                    runAskpass(askpass, "Password for 'https://lfs.corporate.example.com':"), containsString(PASSWORD));
        } finally {
            CliGitAPIImpl.ALLOW_UNSCOPED_LFS_CREDENTIALS = false;
        }
    }

    /**
     * A prompt for the genuine origin must have its credential served exactly once, even if the escape hatch is enabled.
     */
    static Stream<Arguments> matchingOriginServesOnceCases() {
        return Stream.of(
                Arguments.of(false, "Username for 'https://github.com':", USERNAME), // git, single quote
                Arguments.of(false, "Password for 'https://victim-user@github.com':", PASSWORD), // git, single quote
                Arguments.of(false, "Username for \"https://github.com\":", USERNAME), // git-lfs, double quote
                Arguments.of(
                        false, "Password for \"https://victim-user@github.com\":", PASSWORD), // git-lfs, double quote
                // --- escape hatch enabled ---
                Arguments.of(true, "Username for 'https://github.com':", USERNAME), // git, single quote
                Arguments.of(true, "Password for 'https://victim-user@github.com':", PASSWORD), // git, single quote
                Arguments.of(true, "Username for \"https://github.com\":", USERNAME), // git-lfs, double quote
                Arguments.of(
                        true, "Password for \"https://victim-user@github.com\":", PASSWORD)); // git-lfs, double quote
    }

    @ParameterizedTest(name = "hatch={0}, prompt=[{1}]")
    @MethodSource("matchingOriginServesOnceCases")
    void matchingOriginServesCredentialExactlyOnce(boolean allowUnscoped, String prompt, String expectedSecret)
            throws Exception {
        if (isWindows()) return;

        CliGitAPIImpl.ALLOW_UNSCOPED_LFS_CREDENTIALS = allowUnscoped;
        try {
            URIish origin = new URIish("https://github.com/org/repo");
            Path askpass = git.createUnixStandardAskpass(creds, usernameFile, passwordFile, origin);

            String response = runAskpass(askpass, prompt);
            assertThat("credential must be served for a matching origin", response, containsString(expectedSecret));
            assertThat(
                    "credential must not be emitted twice",
                    response.indexOf(expectedSecret),
                    is(response.lastIndexOf(expectedSecret)));
        } finally {
            CliGitAPIImpl.ALLOW_UNSCOPED_LFS_CREDENTIALS = false;
        }
    }

    @Test
    void allowUnscopedLfsCredentialsEscapeHatchDoesNotAffectDefaultBehavior() throws Exception {
        if (isWindows()) return;

        // Confirm default (false) still withholds for non-matching host.
        assertThat("default must be false", CliGitAPIImpl.ALLOW_UNSCOPED_LFS_CREDENTIALS, is(false));
        URIish origin = new URIish("https://github.com/org/repo");
        Path askpass = git.createUnixStandardAskpass(creds, usernameFile, passwordFile, origin);

        assertThat(runAskpass(askpass, "Username for 'https://attacker.com':"), not(containsString(USERNAME)));
    }

    @Test
    void askpassWithholdsCredentialsWhenOriginHasNoHost() throws Exception {
        if (isWindows()) return;

        // file:// remote has no HTTP host — credentials must not be served to any host.
        // Without this guard, an empty pattern would match everything.
        URIish origin = new URIish("file:///path/to/repo");
        Path askpass = git.createUnixStandardAskpass(creds, usernameFile, passwordFile, origin);

        String response = runAskpass(askpass, "Username for 'http://attacker.example.com:8888':");
        assertThat(
                "file:// origin must not leak credentials to any HTTP host", response, not(containsString(USERNAME)));
    }

    @Test
    void askpassServesCredentialsWhenLfsEndpointMatchesGitRemoteHost() throws Exception {
        if (isWindows()) return;

        URIish origin = new URIish("https://github.com/org/repo");
        Path askpass = git.createUnixStandardAskpass(creds, usernameFile, passwordFile, origin);

        assertThat(runAskpass(askpass, "Username for 'https://github.com':"), containsString(USERNAME));
        assertThat(runAskpass(askpass, "Password for 'https://victim-user@github.com':"), containsString(PASSWORD));
    }

    @Test
    void askpassWithholdsCredentialsWhenLfsEndpointDiffersFromGitRemoteHost() throws Exception {
        if (isWindows()) return;

        URIish origin = new URIish("https://github.com/org/repo");
        Path askpass = git.createUnixStandardAskpass(creds, usernameFile, passwordFile, origin);

        // .lfsconfig redirected LFS to an attacker-controlled server
        String response = runAskpass(askpass, "Username for 'http://attacker.example.com:8888':");
        assertThat(response, not(containsString(USERNAME)));
        assertThat(response, not(containsString(PASSWORD)));
    }

    @Test
    void askpassWithholdsCredentialsForSubdomainBypassAttempt() throws Exception {
        if (isWindows()) return;

        // Attacker uses a domain ending in the origin host to trick a naive substring match,
        // e.g. "github.com.attacker.com" or "evil.com/github.com"
        URIish origin = new URIish("https://github.com/org/repo");
        Path askpass = git.createUnixStandardAskpass(creds, usernameFile, passwordFile, origin);

        assertThat(
                runAskpass(askpass, "Username for 'https://github.com.attacker.com':"), not(containsString(USERNAME)));
        assertThat(runAskpass(askpass, "Username for 'http://evil.com/github.com':"), not(containsString(USERNAME)));
    }

    @Test
    void askpassWithholdsCredentialsForUserinfoEmbeddedInPath() throws Exception {
        if (isWindows()) return;

        // Attacker prompt embeds "@HOST'" deep in a URL path. The userinfo match must be
        // anchored to the opening ' and forbid '/' in the userinfo so this cannot match.
        URIish origin = new URIish("https://github.com/org/repo");
        Path askpass = git.createUnixStandardAskpass(creds, usernameFile, passwordFile, origin);

        String prompt = "Password for 'https://attacker.com/https://user@github.com':";
        assertThat(
                "userinfo embedded in a path must not satisfy the host gate",
                runAskpass(askpass, prompt),
                not(containsString(PASSWORD)));
        assertThat(runAskpass(askpass, prompt), not(containsString(USERNAME)));
    }

    @Test
    void askpassServesCredentialsForIPv6LiteralHost() throws Exception {
        if (isWindows()) return;

        // IPv6 host: brackets are regex/glob metacharacters and must be escaped so the
        // legitimate prompt still matches.
        URIish origin = new URIish("https://[2001:db8::1]:8443/org/repo");
        Path askpass = git.createUnixStandardAskpass(creds, usernameFile, passwordFile, origin);

        assertThat(runAskpass(askpass, "Username for 'https://[2001:db8::1]:8443':"), containsString(USERNAME));
        assertThat(runAskpass(askpass, "Password for 'https://user@[2001:db8::1]:8443':"), containsString(PASSWORD));
    }

    @Test
    void askpassWithholdsCredentialsForIPv6BracketGlobBypass() throws Exception {
        if (isWindows()) return;

        // If brackets were left unescaped, "[::1]" would be a glob/regex char class
        // matching single characters like "1" or ":" — leaking creds to bogus hosts.
        URIish origin = new URIish("https://[::1]:8443/org/repo");
        Path askpass = git.createUnixStandardAskpass(creds, usernameFile, passwordFile, origin);

        assertThat(runAskpass(askpass, "Username for 'https://1:8443':"), not(containsString(USERNAME)));
        assertThat(runAskpass(askpass, "Username for 'https://[::2]:8443':"), not(containsString(USERNAME)));
    }

    @Test
    void askpassDistinguishesNonDefaultPort() throws Exception {
        if (isWindows()) return;

        // Origin on a non-default port must not match the same host on a different port.
        URIish origin = new URIish("https://host.example.com:8443/org/repo");
        Path askpass = git.createUnixStandardAskpass(creds, usernameFile, passwordFile, origin);

        assertThat(
                "same host:port served",
                runAskpass(askpass, "Username for 'https://host.example.com:8443':"),
                containsString(USERNAME));
        assertThat(
                "different port withheld",
                runAskpass(askpass, "Username for 'https://host.example.com:9999':"),
                not(containsString(USERNAME)));
        assertThat(
                "default port withheld when origin is non-default",
                runAskpass(askpass, "Username for 'https://host.example.com':"),
                not(containsString(USERNAME)));
    }

    @Test
    void askpassServesCredentialsWhenDefaultPortOmitted() throws Exception {
        if (isWindows()) return;

        // https default port 443 is normalized away; git's prompt omits it too.
        URIish origin = new URIish("https://github.com:443/org/repo");
        Path askpass = git.createUnixStandardAskpass(creds, usernameFile, passwordFile, origin);

        assertThat(runAskpass(askpass, "Username for 'https://github.com':"), containsString(USERNAME));
    }

    @Test
    void askpassWithholdsCredentialsOnSchemeDowngrade() throws Exception {
        if (isWindows()) return;

        // Remote is https; a malicious .lfsconfig points LFS at http:// on the SAME host.
        // Credentials must not be sent over plaintext http even though the host matches.
        URIish origin = new URIish("https://github.com/org/repo");
        Path askpass = git.createUnixStandardAskpass(creds, usernameFile, passwordFile, origin);

        String response = runAskpass(askpass, "Username for 'http://github.com':");
        assertThat(
                "https credentials must not be downgraded to plaintext http", response, not(containsString(USERNAME)));
        assertThat(
                "https credentials must not be downgraded to plaintext http", response, not(containsString(PASSWORD)));
    }

    @Test
    void askpassServesCredentialsForMatchingSchemeOnly() throws Exception {
        if (isWindows()) return;

        // An http remote legitimately gets http credentials (e.g. internal CI host).
        URIish origin = new URIish("http://internal.example.com/org/repo");
        Path askpass = git.createUnixStandardAskpass(creds, usernameFile, passwordFile, origin);

        assertThat(
                "matching http scheme must be served",
                runAskpass(askpass, "Username for 'http://internal.example.com':"),
                containsString(USERNAME));
        // ...but not if an attacker upgrades the prompt to a different scheme on the same host.
        assertThat(
                "non-matching https scheme must be withheld",
                runAskpass(askpass, "Username for 'https://internal.example.com':"),
                not(containsString(USERNAME)));
    }

    @Test
    void askpassWithholdsCredentialsInSECURITY3718AttackScenario() throws Exception {
        if (isWindows()) return;

        // Git remote is on localhost:9999; .lfsconfig redirects LFS to capture server on :8888
        URIish origin = new URIish("http://localhost:9999/attacker-repo.git");
        Path askpass = git.createUnixStandardAskpass(creds, usernameFile, passwordFile, origin);

        String response = runAskpass(askpass, "Username for 'http://127.0.0.1:8888':");
        assertThat(
                "credentials must not be forwarded to the .lfsconfig-redirected endpoint",
                response,
                not(containsString(USERNAME)));
        assertThat(
                "credentials must not be forwarded to the .lfsconfig-redirected endpoint",
                response,
                not(containsString(PASSWORD)));
    }

    @Test
    void askpassWithholdsCredentialsForDoubleUrlInPrompt() throws Exception {
        if (isWindows()) return;

        // A crafted prompt containing the origin as a SECOND quoted URL must not pass
        // the gate. Anchoring on "for '" prevents matching the second URL.
        URIish origin = new URIish("https://github.com/org/repo");
        Path askpass = git.createUnixStandardAskpass(creds, usernameFile, passwordFile, origin);

        String prompt = "Username for 'https://evil.com' and 'https://github.com':";
        assertThat(
                "double-URL prompt must not bypass the gate",
                runAskpass(askpass, prompt),
                not(containsString(USERNAME)));
    }

    @Test
    void askpassNormalizesHostCaseToMatchGitPrompt() throws Exception {
        if (isWindows()) return;

        // Git lowercases the host in the credential prompt. If the admin configures
        // a mixed-case hostname, normalizeOriginHost must lowercase it so the generated
        // pattern still matches git's all-lowercase prompt.
        URIish origin = new URIish("https://Git.Corp.Example.Com/org/repo");
        Path askpass = git.createUnixStandardAskpass(creds, usernameFile, passwordFile, origin);

        assertThat(
                "lowercase prompt must match mixed-case origin",
                runAskpass(askpass, "Username for 'https://git.corp.example.com':"),
                containsString(USERNAME));
    }

    /**
     * The double-quote normalization must not weaken scoping. A git-lfs-style
     * double-quote prompt for a non-matching host must still be withheld, exactly
     * as the single-quote form is:
     */
    static Stream<String> gitLfsDoubleQuoteWithholdPrompts() {
        return Stream.of(
                "Username for \"https://attacker.example.com:8888\":", // redirected attacker host
                "Username for \"https://github.com.attacker.com\":"); // subdomain-suffix bypass
    }

    @ParameterizedTest(name = "prompt=[{0}]")
    @MethodSource("gitLfsDoubleQuoteWithholdPrompts")
    void askpassWithholdsCredentialsForGitLfsDoubleQuoteNonMatchingHost(String prompt) throws Exception {
        if (isWindows()) return;

        URIish origin = new URIish("https://github.com/org/repo");
        Path askpass = git.createUnixStandardAskpass(creds, usernameFile, passwordFile, origin);

        String response = runAskpass(askpass, prompt);
        assertThat(response, not(containsString(USERNAME)));
        assertThat(response, not(containsString(PASSWORD)));
    }

    // -------------------------------------------------------------------------
    // Windows askpass script content tests
    // These verify the generated .bat content since we cannot execute it on Linux.
    // -------------------------------------------------------------------------

    @Test
    void windowsAskpassContainsSchemeAnchoredHostCheckForMatchingHost() throws Exception {
        URIish origin = new URIish("https://github.com/org/repo");
        Path askpass = git.createWindowsStandardAskpass(creds, usernameFile, passwordFile, origin);

        String content = Files.readString(askpass, StandardCharsets.UTF_8);
        // Must anchor on git's "for '" prompt prefix and the closing ' delimiter.
        assertThat(
                "Windows askpass must anchor no-userinfo form on for '",
                content,
                containsString("for 'https://github\\.com'"));
        // Userinfo form anchored on "for '" with userinfo restricted to non-slash/quote.
        assertThat(
                "Windows askpass must anchor userinfo form on for '",
                content,
                containsString("for 'https://[^'/]*@github\\.com'"));
    }

    @Test
    void windowsAskpassDoesNotMatchBareHostWithoutScheme() throws Exception {
        URIish origin = new URIish("https://github.com/org/repo");
        Path askpass = git.createWindowsStandardAskpass(creds, usernameFile, passwordFile, origin);

        String content = Files.readString(askpass, StandardCharsets.UTF_8);
        // The host check must be anchored on "for '" and bound to the scheme.
        // A bare "://HOST" without scheme and "for '" anchor would match http prompts too.
        assertThat("Windows askpass must anchor on for '", content, containsString("for 'https://github\\.com'"));
        assertThat(
                "Windows askpass must not contain an unanchored bare ://HOST pattern",
                content,
                not(containsString("\"://github\\.com'\"")));
    }

    @Test
    void windowsAskpassExitsImmediatelyWhenOriginHasNoHost() throws Exception {
        URIish origin = new URIish("file:///path/to/repo");
        Path askpass = git.createWindowsStandardAskpass(creds, usernameFile, passwordFile, origin);

        String content = Files.readString(askpass, StandardCharsets.UTF_8);
        assertThat("Windows askpass must exit immediately for file:// origin", content, containsString("exit /b 1"));
        assertThat(
                "Windows askpass must not contain findstr for file:// origin", content, not(containsString("findstr")));
    }

    @Test
    void windowsAskpassEscapesDotInHostname() throws Exception {
        URIish origin = new URIish("https://github.com/org/repo");
        Path askpass = git.createWindowsStandardAskpass(creds, usernameFile, passwordFile, origin);

        String content = Files.readString(askpass, StandardCharsets.UTF_8);
        // Dots must be escaped in the regex so "githubXcom" doesn't match
        assertThat("Windows askpass must escape dots in hostname regex", content, containsString("github\\.com"));
    }

    @Test
    void windowsAskpassEscapesBracketsForIPv6Host() throws Exception {
        URIish origin = new URIish("https://[::1]:8443/org/repo");
        Path askpass = git.createWindowsStandardAskpass(creds, usernameFile, passwordFile, origin);

        String content = Files.readString(askpass, StandardCharsets.UTF_8);
        // IPv6 brackets must be regex-escaped so findstr /R does not treat them as a
        // character class (which would break the match and risk matching bogus hosts).
        assertThat(
                "Windows askpass must escape IPv6 brackets in the findstr regex", content, containsString("\\[::1\\]"));
        assertThat(
                "Windows askpass must not contain an unescaped IPv6 bracket class",
                content,
                not(containsString("/R \"'https://[::1]")));
    }

    @Test
    void windowsAskpassUsesDelayedExpansion() throws Exception {
        URIish origin = new URIish("https://github.com/org/repo");
        Path askpass = git.createWindowsStandardAskpass(creds, usernameFile, passwordFile, origin);

        String content = Files.readString(askpass, StandardCharsets.UTF_8);
        assertThat(
                "Windows askpass must use delayed expansion for safe variable handling",
                content,
                containsString("setlocal enabledelayedexpansion"));
    }

    @Test
    void windowsAskpassQuotesArgAssignmentToPreventInjection() throws Exception {
        URIish origin = new URIish("https://github.com/org/repo");
        Path askpass = git.createWindowsStandardAskpass(creds, usernameFile, passwordFile, origin);

        String content = Files.readString(askpass, StandardCharsets.UTF_8);
        // The attacker-influenced prompt must be assigned with the quoted form so
        // cmd.exe metacharacters (& | < > ^) are stored literally, not executed.
        assertThat("Windows askpass must use quoted set assignment", content, containsString("set \"arg=%~1\""));
        assertThat("Windows askpass must not use the unquoted set form", content, not(containsString("set arg=%~1")));
    }

    @Test
    void windowsAskpassStripsQuotesAndQuotesEchoToPreventPipeInjection() throws Exception {
        URIish origin = new URIish("https://github.com/org/repo");
        Path askpass = git.createWindowsStandardAskpass(creds, usernameFile, passwordFile, origin);

        String content = Files.readString(askpass, StandardCharsets.UTF_8);
        // Double-quotes must be neutralized from the value so a literal " in the prompt
        // cannot break out of the echo quoting below. We convert " to ' (rather than
        // delete it) so git-lfs's double-quoted prompt still matches the single-quote
        assertThat(
                "Windows askpass must convert double-quotes in the prompt value to single quotes",
                content,
                containsString("set \"arg=!arg:\"='!\""));
        assertThat(
                "Windows askpass must not silently delete double-quotes (would break git-lfs prompts)",
                content,
                not(containsString("set \"arg=!arg:\"=!\"")));
        // The value must be echoed double-quoted so &, |, <, > in it are not parsed
        // as cmd operators when piped to findstr.
        assertThat(
                "Windows askpass must echo the value double-quoted into findstr",
                content,
                containsString("echo \"!arg!\" | findstr"));
        assertThat(
                "Windows askpass must not echo the bare unquoted value into findstr",
                content,
                not(containsString("echo !arg! | findstr")));
    }

    private static boolean isWindows() {
        return File.pathSeparatorChar == ';';
    }

    private String runAskpass(Path askpass, String prompt) throws IOException, InterruptedException {
        ProcessBuilder pb =
                new ProcessBuilder("/bin/sh", askpass.toAbsolutePath().toString(), prompt);
        pb.redirectErrorStream(true);
        Process process = pb.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        boolean exited = process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
        if (!exited) {
            process.destroyForcibly();
            throw new AssertionError("askpass script did not exit within 5s for prompt: " + prompt);
        }
        return output;
    }

    private static class TestUsernamePasswordCredentials implements StandardUsernamePasswordCredentials {

        private final String username;
        private final Secret password;

        TestUsernamePasswordCredentials(String username, String password) {
            this.username = username;
            this.password = Secret.fromString(password);
        }

        @Override
        @NonNull
        public String getUsername() {
            return username;
        }

        @Override
        @NonNull
        public Secret getPassword() {
            return password;
        }

        @Override
        @NonNull
        public String getDescription() {
            return "test credential";
        }

        @Override
        @NonNull
        public String getId() {
            return "test-cred";
        }

        @Override
        public CredentialsScope getScope() {
            return CredentialsScope.GLOBAL;
        }

        @Override
        @NonNull
        public CredentialsDescriptor getDescriptor() {
            throw new UnsupportedOperationException();
        }
    }
}
