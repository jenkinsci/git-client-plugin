package org.jenkinsci.plugins.gitclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

import hudson.EnvVars;
import hudson.Launcher;
import hudson.model.TaskListener;
import hudson.plugins.git.GitAPI;
import hudson.plugins.git.GitException;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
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

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "\n", "not-an-object-id", "12345", "a\nb"})
    void rejectsMissingAndMalformedCommandOutput(String output) throws Exception {
        CliGitAPIImpl git = spy(new CliGitAPIImpl("git", repository, TaskListener.NULL, env));
        doReturn(output).when(git).launchCommand(eq("rev-parse"), eq("--verify"), anyString());
        assertThrows(GitException.class, () -> git.revParseObjectId("HEAD"));
    }

    @Test
    void legacyFacadeUsesConfiguredJGitBackend() throws Exception {
        repository = Files.createDirectory(repository.toPath().resolve("repository with spaces"))
                .toFile();
        runGit("init");
        commitFixture();
        String expected = runGit("rev-parse", "HEAD");
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
                .filter(argument -> argument.startsWith("-javaagent:") && argument.contains("jacoco"))
                .forEach(command::add);
        command.add("-D" + Git.class.getName() + ".useCLI=false");
        command.add("-cp");
        command.add(System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")));
        command.add(JGitBackend.class.getName());
        command.add(repository.getAbsolutePath());
        Path arguments = repository.toPath().resolve("jgit backend arguments");
        Files.writeString(
                arguments,
                String.join(
                        "\n",
                        command.subList(1, command.size()).stream()
                                .map(argument -> "\""
                                        + argument.replace("\\", "\\\\")
                                                .replace("\"", "\\\"")
                                                .replace("\n", "\\n")
                                                .replace("\r", "\\r")
                                        + "\"")
                                .toList()));
        Path output = repository.toPath().resolve("jgit-backend-output");
        Path error = repository.toPath().resolve("jgit-backend-error");
        Process process = new ProcessBuilder(command.get(0), "@" + arguments)
                .redirectOutput(output.toFile())
                .redirectError(error.toFile())
                .start();
        try {
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "JGit backend process timed out");
            String result = Files.readString(output);
            assertEquals(0, process.exitValue(), result + Files.readString(error));
            assertEquals(expected, result.trim());
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    public static class JGitBackend {
        @SuppressWarnings("deprecation")
        public static void main(String[] arguments) throws Exception {
            GitAPI git = new GitAPI(
                    "git-executable-must-not-be-used", new File(arguments[0]), TaskListener.NULL, new EnvVars());
            System.err.println("Resolving HEAD through JGit");
            System.out.println(git.revParseObjectId("HEAD").name());
        }
    }
}
