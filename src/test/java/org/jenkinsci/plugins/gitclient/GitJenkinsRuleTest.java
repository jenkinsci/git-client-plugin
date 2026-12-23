package org.jenkinsci.plugins.gitclient;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import hudson.EnvVars;
import hudson.FilePath;
import hudson.model.TaskListener;
import hudson.slaves.DumbSlave;
import hudson.util.ArgumentListBuilder;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import org.hamcrest.core.IsInstanceOf;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

@WithJenkins
class GitJenkinsRuleTest {

    private JenkinsRule r;

    @BeforeEach
    void setUp(JenkinsRule rule) {
        r = rule;
    }

    @Test
    void testMockClient() throws Exception {
        System.setProperty(Git.class.getName() + ".mockClient", MyMockGitClient.class.getName());
        try {
            Git git = new Git(null, null).in(new File(".")).using("Hello World");
            final GitClient client = git.getClient();
            assertThat(client, IsInstanceOf.instanceOf(MyMockGitClient.class));
            MyMockGitClient c = (MyMockGitClient) client;
            assertEquals("Hello World", c.exe);
        } finally {
            System.clearProperty(Git.class.getName() + ".mockClient");
        }
    }

    @Test
    void resolvesSha256ObjectIdFromAgent() throws Exception {
        CliGitAPIImpl local = (CliGitAPIImpl) Git.with(TaskListener.NULL, new EnvVars())
                .in(new File("."))
                .using("git")
                .getClient();
        assumeTrue(local.isAtLeastVersion(2, 29, 0, 0), "SHA-256 repositories require Git 2.29 or later");

        DumbSlave agent = r.createOnlineSlave();
        FilePath repository = agent.getRootPath().child("object-id-repository");
        repository.mkdirs();
        runGit(agent, repository, "init", "--object-format=sha256");
        runGit(
                agent,
                repository,
                "-c",
                "user.name=Git object ID test",
                "-c",
                "user.email=object-id@example.invalid",
                "-c",
                "commit.gpgsign=false",
                "commit",
                "--allow-empty",
                "-m",
                "commit fixture");

        GitClient git = Git.with(TaskListener.NULL, new EnvVars())
                .in(repository)
                .using("git")
                .getClient();
        assertInstanceOf(RemoteGitImpl.class, git);
        GitObjectId expected = new GitObjectId(runGit(agent, repository, "rev-parse", "HEAD"));
        assertEquals(64, expected.name().length());
        assertEquals(expected, git.revParseObjectId("HEAD"));
    }

    private String runGit(DumbSlave agent, FilePath repository, String... arguments) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ArgumentListBuilder command = new ArgumentListBuilder("git");
        command.add(arguments);
        int status = agent.createLauncher(TaskListener.NULL)
                .launch()
                .cmds(command)
                .pwd(repository)
                .stdout(output)
                .stderr(output)
                .start()
                .joinWithTimeout(1, TimeUnit.MINUTES, TaskListener.NULL);
        String result = output.toString(StandardCharsets.UTF_8).trim();
        assertEquals(0, status, result);
        return result;
    }

    public static class MyMockGitClient extends JGitAPIImpl {

        final String exe;
        final EnvVars env;

        public MyMockGitClient(String exe, EnvVars env, File workspace, TaskListener listener) {
            super(workspace, listener);
            this.exe = exe;
            this.env = env;
        }
    }
}
