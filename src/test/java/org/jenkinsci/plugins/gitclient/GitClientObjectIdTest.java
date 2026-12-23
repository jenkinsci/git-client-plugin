package org.jenkinsci.plugins.gitclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import hudson.EnvVars;
import hudson.Launcher;
import hudson.model.TaskListener;
import hudson.plugins.git.GitException;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.concurrent.TimeUnit;
import org.eclipse.jgit.errors.InvalidObjectIdException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

class GitClientObjectIdTest {
    @TempDir
    private File repository;

    private final EnvVars env = new EnvVars("GIT_DEFAULT_HASH", "sha1");

    private GitClient client(String implementation) throws Exception {
        return Git.with(TaskListener.NULL, env)
                .in(repository)
                .using(implementation)
                .getClient();
    }

    private String runGit(String... arguments) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        String[] command = new String[arguments.length + 1];
        command[0] = "git";
        System.arraycopy(arguments, 0, command, 1, arguments.length);
        int status = new Launcher.LocalLauncher(TaskListener.NULL)
                .launch()
                .cmds(command)
                .envs(env)
                .pwd(repository)
                .stdout(output)
                .stderr(output)
                .start()
                .joinWithTimeout(1, TimeUnit.MINUTES, TaskListener.NULL);
        String result = output.toString(StandardCharsets.UTF_8).trim();
        assertEquals(0, status, result);
        return result;
    }

    private void commitFixture() throws Exception {
        runGit("config", "user.name", "Git object ID test");
        runGit("config", "user.email", "object-id@example.invalid");
        runGit("config", "commit.gpgsign", "false");
        runGit("config", "tag.gpgSign", "false");
        Files.writeString(repository.toPath().resolve("fixture"), "commit fixture\n");
        runGit("add", "fixture");
        runGit("commit", "-m", "commit fixture");
    }

    @ParameterizedTest
    @ValueSource(strings = {"git", "jgit", "jgitapache"})
    void resolvesSha1WithoutChangingLegacyApi(String implementation) throws Exception {
        runGit("init");
        commitFixture();
        GitClient git = client(implementation);
        GitObjectId expected = new GitObjectId(runGit("rev-parse", "HEAD"));
        assertEquals(expected, git.revParseObjectId("HEAD"));
        assertEquals(expected.name(), git.revParse("HEAD").name());
        assertEquals(expected, new RemoteGitImpl(git).revParseObjectId("HEAD"));
    }

    @Test
    void resolvesCompleteSha256IdsAndAnnotatedTagsThroughRemoteClient() throws Exception {
        CliGitAPIImpl git = (CliGitAPIImpl) client("git");
        assumeTrue(git.isAtLeastVersion(2, 29, 0, 0), "SHA-256 repositories require Git 2.29 or later");
        runGit("init", "--object-format=sha256");
        commitFixture();
        runGit("tag", "-a", "release", "-m", "annotated tag");
        GitObjectId expected = new GitObjectId(runGit("rev-parse", "HEAD"));
        assertEquals(64, expected.name().length());
        assertEquals(expected, git.revParseObjectId("HEAD"));
        assertEquals(expected, git.revParseObjectId("release"));
        assertEquals(expected, new RemoteGitImpl(git).revParseObjectId("release"));
        assertThrows(InvalidObjectIdException.class, () -> git.revParse("HEAD"));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "--help", "--git-dir=/tmp", "-q"})
    void rejectsEmptyReferencesAndCommandOptions(String reference) throws Exception {
        GitClient git = client("git");
        assertThrows(GitException.class, () -> git.revParseObjectId(reference));
    }

    @Test
    void rejectsMissingReferencesAndNonCommitObjects() throws Exception {
        runGit("init");
        commitFixture();
        GitClient git = client("git");
        assertThrows(GitException.class, () -> git.revParseObjectId("refs/heads/missing"));
        assertThrows(GitException.class, () -> git.revParseObjectId("HEAD:fixture"));
    }
}
