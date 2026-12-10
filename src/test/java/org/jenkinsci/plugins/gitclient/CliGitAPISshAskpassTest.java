package org.jenkinsci.plugins.gitclient;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Runs the generated SSH askpass script against the passphrase prompt OpenSSH prints.
 *
 * <p>OpenSSH formats that prompt as {@code "Enter passphrase for key '%.100s': "}
 * ({@code sshconnect2.c}), so a key file path longer than 100 characters appears truncated.
 * The key file is written below the workspace temporary directory, whose path easily exceeds
 * that length.
 *
 * @see <a href="https://github.com/jenkinsci/git-client-plugin/issues/1813">issue 1813</a>
 */
class CliGitAPISshAskpassTest {

    private static final String PASSPHRASE = "key-passphrase-4e8d";

    @TempDir
    private File tempDir;

    private CliGitAPIImpl cliGit;
    private Path passphraseFile;

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(File.pathSeparatorChar == ':', "generated shell script requires a POSIX shell");
        cliGit = new CliGitAPIImpl("git", tempDir, null, null);
        passphraseFile = new File(tempDir, "passphrase").toPath();
        Files.writeString(passphraseFile, PASSPHRASE + "\n", StandardCharsets.UTF_8);
    }

    @Test
    void shortKeyPathIsAnswered() throws Exception {
        Path key = keyPath(40);
        assertServed(key, openSshPrompt(key));
    }

    @Test
    void keyPathOfExactlyMaximumLengthIsAnswered() throws Exception {
        Path key = keyPath(CliGitAPIImpl.SSH_PROMPT_KEY_PATH_MAX_LENGTH);
        assertServed(key, openSshPrompt(key));
    }

    @Test
    void longKeyPathIsAnsweredWithTruncatedPrompt() throws Exception {
        Path key = keyPath(CliGitAPIImpl.SSH_PROMPT_KEY_PATH_MAX_LENGTH + 1);
        assertServed(key, openSshPrompt(key));
        key = keyPath(180);
        assertServed(key, openSshPrompt(key));
    }

    @Test
    void otherPromptsAreWithheld() throws Exception {
        Path key = keyPath(180);
        assertWithheld(key, "git@example.com's password: ");
        assertWithheld(key, "Password for 'https://example.com': ");
        assertWithheld(key, openSshPrompt(Path.of("/tmp/some-other-key")));
    }

    // ------------------------------------------------------------------------------------ helpers

    /** The prompt OpenSSH prints, formatted as {@code sshconnect2.c} does. */
    private static String openSshPrompt(Path key) {
        return String.format("Enter passphrase for key '%.100s': ", key.toAbsolutePath());
    }

    /** An absolute key file path of exactly {@code length} characters; the file need not exist. */
    private static Path keyPath(int length) {
        String suffix = "/jenkins-gitclient-ssh.key";
        Path key = Path.of("/" + "d".repeat(length - suffix.length() - 1) + suffix);
        assertThat(key.toAbsolutePath().toString().length(), is(length));
        return key;
    }

    private void assertServed(Path key, String prompt) throws Exception {
        assertThat("must answer the key prompt: " + prompt, run(key, prompt), containsString(PASSPHRASE));
    }

    private void assertWithheld(Path key, String prompt) throws Exception {
        assertThat("must withhold for: " + prompt, run(key, prompt), not(containsString(PASSPHRASE)));
    }

    private String run(Path key, String prompt) throws Exception {
        Path askpass = cliGit.createUnixSshAskpass(null, passphraseFile, key);
        ProcessBuilder pb = new ProcessBuilder(askpass.toAbsolutePath().toString(), prompt);
        pb.redirectErrorStream(true);
        Process process = pb.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat("askpass must not hang", process.waitFor(30, TimeUnit.SECONDS), is(true));
        return output;
    }
}
