package org.jenkinsci.plugins.gitclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import hudson.EnvVars;
import hudson.model.TaskListener;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class CliGitAPIWindowsSshTest {

    @TempDir
    private Path tempDir;

    @ParameterizedTest
    @ValueSource(strings = {"ucrt64", "mingw64", "mingw32", "clangarm64"})
    void findSshNearMsysSubsystemGitInUsrBin(String subsystem) throws IOException {
        Path root = tempDir.resolve(subsystem + "-usr-bin");
        Path gitExe = createEmptyFile(root.resolve(subsystem).resolve("bin").resolve("git.exe"));
        Path expectedSsh = createEmptyFile(root.resolve("usr").resolve("bin").resolve("ssh.exe"));

        CliGitAPIImpl cliGit = new CliGitAPIImpl("git", root.toFile(), TaskListener.NULL, new EnvVars());
        assertEquals(expectedSsh.toFile(), cliGit.findSSHExecutableNearGitPath(gitExe.toString()));
        assertEquals(
                expectedSsh.toFile(),
                cliGit.findSSHExecutableNearGitPath(gitExe.toString().replace('\\', '/')));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ucrt64", "mingw64", "mingw32", "clangarm64"})
    void findSshNearMsysSubsystemGitInBin(String subsystem) throws IOException {
        Path root = tempDir.resolve(subsystem + "-bin");
        Path gitExe = createEmptyFile(root.resolve(subsystem).resolve("bin").resolve("git.exe"));
        Path expectedSsh = createEmptyFile(root.resolve("bin").resolve("ssh.exe"));

        CliGitAPIImpl cliGit = new CliGitAPIImpl("git", root.toFile(), TaskListener.NULL, new EnvVars());
        assertEquals(expectedSsh.toFile(), cliGit.findSSHExecutableNearGitPath(gitExe.toString()));
    }

    @Test
    void findSshNearCmdAndBinGit() throws IOException {
        Path cmdRoot = tempDir.resolve("cmd-git");
        Path cmdGit = createEmptyFile(cmdRoot.resolve("cmd").resolve("git.exe"));
        Path cmdUsrBinSsh =
                createEmptyFile(cmdRoot.resolve("usr").resolve("bin").resolve("ssh.exe"));

        CliGitAPIImpl cliGit = new CliGitAPIImpl("git", tempDir.toFile(), TaskListener.NULL, new EnvVars());
        assertEquals(cmdUsrBinSsh.toFile(), cliGit.findSSHExecutableNearGitPath(cmdGit.toString()));

        Path binRoot = tempDir.resolve("bin-git");
        Path binGit = createEmptyFile(binRoot.resolve("bin").resolve("git.exe"));
        Path binUsrBinSsh =
                createEmptyFile(binRoot.resolve("usr").resolve("bin").resolve("ssh.exe"));
        assertEquals(binUsrBinSsh.toFile(), cliGit.findSSHExecutableNearGitPath(binGit.toString()));
    }

    @Test
    void findSshReturnsNullWhenAbsent() throws IOException {
        Path root = tempDir.resolve("missing-ssh");
        Path gitExe = createEmptyFile(root.resolve("ucrt64").resolve("bin").resolve("git.exe"));

        CliGitAPIImpl cliGit = new CliGitAPIImpl("git", root.toFile(), TaskListener.NULL, new EnvVars());
        assertNull(cliGit.findSSHExecutableNearGitPath(gitExe.toString()));
    }

    @Test
    void getSshExecutableIsNonNullOnWindows() {
        if (File.pathSeparatorChar != ';') {
            return;
        }
        CliGitAPIImpl cliGit = new CliGitAPIImpl("git", tempDir.toFile(), TaskListener.NULL, new EnvVars());
        assertNotNull(cliGit.getSSHExecutable());
    }

    private static Path createEmptyFile(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        return Files.createFile(file);
    }
}
