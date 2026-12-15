package org.jenkinsci.plugins.gitclient;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.cloudbees.jenkins.plugins.sshcredentials.SSHUserPrivateKey;
import hudson.model.TaskListener;
import hudson.slaves.WorkspaceList;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Runs the generated SSH askpass script against the passphrase prompt OpenSSH prints.
 *
 * <p>OpenSSH formats that prompt as {@code "Enter passphrase for key '%.100s': "}
 * ({@code sshconnect2.c}), so it cuts a key file path longer than 100 bytes short. The key file
 * is normally written below the workspace temporary directory, whose path easily exceeds that
 * length; the key must then be written somewhere shorter, so that the prompt still shows the
 * complete path, including the random file name the askpass relies on.
 *
 * @see <a href="https://github.com/jenkinsci/git-client-plugin/issues/1813">issue 1813</a>
 */
class CliGitAPISshAskpassTest {

    private static final String PASSPHRASE = "key-passphrase-4e8d";

    @TempDir
    private File tempDir;

    private Path passphraseFile;
    private SSHUserPrivateKey credential;
    private final List<Path> keys = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        assumeTrue(File.pathSeparatorChar == ':', "generated shell script requires a POSIX shell");
        passphraseFile = new File(tempDir, "passphrase").toPath();
        Files.writeString(passphraseFile, PASSPHRASE + "\n", StandardCharsets.UTF_8);
        credential = mock(SSHUserPrivateKey.class);
        when(credential.getPrivateKeys()).thenReturn(List.of("not a real key"));
    }

    @AfterEach
    void deleteKeys() throws Exception {
        for (Path key : keys) {
            Files.deleteIfExists(key);
        }
    }

    @Test
    void keyFromShortWorkspaceStaysInWorkspaceTemp() throws Exception {
        File workspace = new File(tempDir, "ws");
        // Leave room for "@tmp/jenkins-gitclient-ssh", a random number of up to 20 digits and ".key"
        assumeTrue(
                workspace.getAbsolutePath().length() + 54 <= CliGitAPIImpl.SSH_PROMPT_KEY_PATH_MAX_BYTES,
                "temporary directory path is too long");
        Path key = createKey(workspace);
        assertThat(key.getParent(), is(workspaceTemp(workspace)));
        assertServed(key, openSshPrompt(key));
    }

    @Test
    void keyFromLongWorkspaceIsWrittenToShorterPath() throws Exception {
        File workspace = longWorkspace();
        Path key = createKey(workspace);
        assertThat(key.getParent(), is(systemTempDir()));
        if (key.toAbsolutePath().toString().getBytes(StandardCharsets.UTF_8).length
                <= CliGitAPIImpl.SSH_PROMPT_KEY_PATH_MAX_BYTES) {
            // Not when the system temporary directory itself has a long path, as on some CI agents
            assertServed(key, openSshPrompt(key));
        }
    }

    @Test
    void otherPromptsAreWithheld() throws Exception {
        File workspace = longWorkspace();
        Path key = createKey(workspace);
        assertWithheld(key, "git@example.com's password: ");
        assertWithheld(key, "Password for 'https://example.com': ");
        assertWithheld(key, openSshPrompt(Path.of("/tmp/some-other-key")));
        // What a server could predict if the key stayed below the workspace: no random file name.
        assertWithheld(key, openSshPrompt(workspaceTemp(workspace).resolve("jenkins-gitclient-ssh")));
    }

    // ------------------------------------------------------------------------------------ helpers

    /** The prompt OpenSSH prints, formatted as {@code sshconnect2.c} does (ASCII paths only). */
    private static String openSshPrompt(Path key) {
        return String.format("Enter passphrase for key '%.100s': ", key.toAbsolutePath());
    }

    private File longWorkspace() {
        File workspace = new File(tempDir, "w".repeat(CliGitAPIImpl.SSH_PROMPT_KEY_PATH_MAX_BYTES));
        assertThat(workspace.getAbsolutePath().length(), is(greaterThan(CliGitAPIImpl.SSH_PROMPT_KEY_PATH_MAX_BYTES)));
        return workspace;
    }

    /**
     * Where {@link Files#createTempFile} puts files. Not necessarily {@code java.io.tmpdir} as
     * set by the build, because the JDK reads that property once at startup.
     */
    private static Path systemTempDir() throws Exception {
        Path probe = Files.createTempFile("probe", null);
        Files.delete(probe);
        return probe.getParent();
    }

    private static Path workspaceTemp(File workspace) {
        return Path.of(workspace.getAbsolutePath() + WorkspaceList.TMP_DIR_SUFFIX);
    }

    private Path createKey(File workspace) throws Exception {
        CliGitAPIImpl cliGit = new CliGitAPIImpl("git", workspace, TaskListener.NULL, null);
        Path key = cliGit.createSshKeyFile(credential);
        keys.add(key);
        return key;
    }

    private void assertServed(Path key, String prompt) throws Exception {
        assertThat("must answer the key prompt: " + prompt, run(key, prompt), containsString(PASSPHRASE));
    }

    private void assertWithheld(Path key, String prompt) throws Exception {
        assertThat("must withhold for: " + prompt, run(key, prompt), not(containsString(PASSPHRASE)));
    }

    private String run(Path key, String prompt) throws Exception {
        CliGitAPIImpl cliGit = new CliGitAPIImpl("git", tempDir, TaskListener.NULL, null);
        Path askpass = cliGit.createUnixSshAskpass(credential, passphraseFile, key);
        ProcessBuilder pb = new ProcessBuilder(askpass.toAbsolutePath().toString(), prompt);
        pb.redirectErrorStream(true);
        Process process = pb.start();
        try {
            // The output is a single line, so waiting before reading cannot fill the pipe.
            assertThat("askpass must not hang", process.waitFor(30, TimeUnit.SECONDS), is(true));
            return new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        } finally {
            process.destroyForcibly();
        }
    }
}
