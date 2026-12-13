package org.jenkinsci.plugins.gitclient;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import hudson.EnvVars;
import hudson.model.TaskListener;
import hudson.plugins.git.GitException;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPInputStream;
import org.eclipse.jgit.internal.storage.pack.PackWriter;
import org.eclipse.jgit.lib.Constants;
import org.eclipse.jgit.lib.NullProgressMonitor;
import org.eclipse.jgit.lib.ObjectId;
import org.eclipse.jgit.lib.Ref;
import org.eclipse.jgit.lib.RefUpdate;
import org.eclipse.jgit.lib.Repository;
import org.eclipse.jgit.lib.StoredConfig;
import org.eclipse.jgit.revwalk.RevCommit;
import org.eclipse.jgit.revwalk.RevObject;
import org.eclipse.jgit.revwalk.RevWalk;
import org.eclipse.jgit.storage.file.FileRepositoryBuilder;
import org.eclipse.jgit.transport.PacketLineOut;
import org.eclipse.jgit.transport.RefAdvertiser;
import org.eclipse.jgit.transport.RefSpec;
import org.eclipse.jgit.transport.URIish;
import org.eclipse.jgit.transport.UploadPack;
import org.eclipse.jgit.treewalk.TreeWalk;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.Parameter;
import org.junit.jupiter.params.ParameterizedClass;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Verifies that non-shallow JGit fetch and clone reject packs with missing parent commits
 * before creating or updating remote-tracking refs, while shallow operations still succeed.
 * Covers GitHub issue #1812.
 */
@ParameterizedClass(name = "{0}")
@MethodSource("gitImplementations")
class JGitFetchConnectivityTest {

    private static final String REMOTE_REF = "refs/remotes/origin/main";
    private static final String SOURCE_REF = "refs/heads/main";
    private static final RefSpec MAIN_REFSPEC = new RefSpec("+" + SOURCE_REF + ":" + REMOTE_REF);

    @TempDir
    private Path tempDir;

    @Parameter(0)
    private String gitImplName;

    private HttpServer server;
    private Repository completeOriginRepo;
    private ObjectId incompleteTipCommitId;
    private byte[] incompletePackBytes;
    private String incompleteUrl;
    private String completeUrl;
    private final AtomicInteger incompletePackServed = new AtomicInteger();

    static List<Arguments> gitImplementations() {
        return List.of(Arguments.of("git"), Arguments.of("jgit"), Arguments.of("jgitapache"));
    }

    @BeforeEach
    void setUp() throws Exception {
        Path completeDir = Files.createDirectory(tempDir.resolve("complete-origin"));
        completeOriginRepo = createTwoCommitOrigin(completeDir);

        Path incompleteDir = Files.createDirectory(tempDir.resolve("incomplete-origin"));
        try (Repository incompleteOrigin = createTwoCommitOrigin(incompleteDir)) {
            Ref mainRef = incompleteOrigin.exactRef(SOURCE_REF);
            assertThat(mainRef, is(notNullValue()));
            incompleteTipCommitId = mainRef.getObjectId();
            incompletePackBytes = buildPackWithoutParent(incompleteOrigin, incompleteTipCommitId);
        }

        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/incomplete.git", this::handleIncompleteRepo);
        server.createContext("/complete.git", this::handleCompleteRepo);
        server.start();

        int port = server.getAddress().getPort();
        InetAddress address = server.getAddress().getAddress();
        String host = address instanceof Inet6Address ? "[" + address.getHostAddress() + "]" : address.getHostAddress();
        incompleteUrl = "http://" + host + ":" + port + "/incomplete.git";
        completeUrl = "http://" + host + ":" + port + "/complete.git";
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
        if (completeOriginRepo != null) {
            completeOriginRepo.close();
        }
    }

    @Test
    void testFetchRejectsCommitWithMissingParent() throws Exception {
        Path clientDir = Files.createDirectory(tempDir.resolve("client-fetch"));
        GitClient client = createClient(clientDir.toFile());
        client.init_().workspace(clientDir.toString()).execute();

        assertThrows(
                GitException.class,
                () -> client.fetch_()
                        .from(new URIish(incompleteUrl), Collections.singletonList(MAIN_REFSPEC))
                        .tags(false)
                        .execute());

        assertThat(incompletePackServed.get(), is(greaterThan(0)));
        assertThat(readRefObjectId(clientDir, REMOTE_REF), is(nullValue()));
    }

    @Test
    void testCloneRejectsCommitWithMissingParent() throws Exception {
        Path clientDir = Files.createDirectory(tempDir.resolve("client-clone"));
        GitClient client = createClient(clientDir.toFile());

        assertThrows(
                GitException.class,
                () -> client.clone_()
                        .url(incompleteUrl)
                        .repositoryName("origin")
                        .tags(false)
                        .execute());

        assertThat(incompletePackServed.get(), is(greaterThan(0)));
        assertThat(readRefObjectId(clientDir, REMOTE_REF), is(nullValue()));
    }

    @Test
    void testDeprecatedFetchRejectsCommitWithMissingParent() throws Exception {
        Path clientDir = Files.createDirectory(tempDir.resolve("client-deprecated-fetch"));
        GitClient client = createClient(clientDir.toFile());
        client.init_().workspace(clientDir.toString()).execute();
        try (Repository repo = openRepo(clientDir)) {
            StoredConfig config = repo.getConfig();
            config.setString("remote", "origin", "url", incompleteUrl);
            config.setString("remote", "origin", "fetch", MAIN_REFSPEC.toString());
            config.save();
        }

        assertThrows(GitException.class, () -> client.fetch("origin", MAIN_REFSPEC));

        assertThat(incompletePackServed.get(), is(greaterThan(0)));
        assertThat(readRefObjectId(clientDir, REMOTE_REF), is(nullValue()));
    }

    @Test
    void testShallowFetchSucceedsOverHttp() throws Exception {
        Path clientDir = Files.createDirectory(tempDir.resolve("client-shallow-fetch"));
        GitClient client = createClient(clientDir.toFile());
        client.init_().workspace(clientDir.toString()).execute();

        client.fetch_()
                .from(new URIish(completeUrl), Collections.singletonList(MAIN_REFSPEC))
                .shallow(true)
                .depth(1)
                .tags(false)
                .execute();

        Ref expectedTip = completeOriginRepo.exactRef(SOURCE_REF);
        assertThat(expectedTip, is(notNullValue()));
        assertThat(readRefObjectId(clientDir, REMOTE_REF), is(expectedTip.getObjectId()));
        assertThat(Files.isRegularFile(clientDir.resolve(Constants.DOT_GIT).resolve("shallow")), is(true));
    }

    @Test
    void testShallowCloneSucceedsOverHttp() throws Exception {
        Path clientDir = Files.createDirectory(tempDir.resolve("client-shallow-clone"));
        GitClient client = createClient(clientDir.toFile());

        client.clone_()
                .url(completeUrl)
                .repositoryName("origin")
                .shallow(true)
                .depth(1)
                .tags(false)
                .execute();

        Ref expectedTip = completeOriginRepo.exactRef(SOURCE_REF);
        assertThat(expectedTip, is(notNullValue()));
        assertThat(readRefObjectId(clientDir, REMOTE_REF), is(expectedTip.getObjectId()));
        assertThat(Files.isRegularFile(clientDir.resolve(Constants.DOT_GIT).resolve("shallow")), is(true));
    }

    private GitClient createClient(File workspace) throws Exception {
        return Git.with(TaskListener.NULL, new EnvVars())
                .in(workspace)
                .using(gitImplName)
                .getClient();
    }

    private static Repository createTwoCommitOrigin(Path repoDir) throws Exception {
        try (org.eclipse.jgit.api.Git jgit = org.eclipse.jgit.api.Git.init()
                .setDirectory(repoDir.toFile())
                .setInitialBranch("main")
                .call()) {
            Path file = repoDir.resolve("file.txt");
            Files.writeString(file, "first version\n", StandardCharsets.UTF_8);
            jgit.add().addFilepattern("file.txt").call();
            jgit.commit()
                    .setAuthor("Test", "test@example.com")
                    .setMessage("first commit")
                    .call();

            Files.writeString(file, "second version\n", StandardCharsets.UTF_8);
            jgit.add().addFilepattern("file.txt").call();
            RevCommit second = jgit.commit()
                    .setAuthor("Test", "test@example.com")
                    .setMessage("second commit")
                    .call();

            Repository repo = jgit.getRepository();
            RefUpdate head = repo.updateRef(Constants.HEAD);
            head.link(SOURCE_REF);
            RefUpdate main = repo.updateRef(SOURCE_REF);
            main.setNewObjectId(second.getId());
            main.forceUpdate();
            repo.incrementOpen();
            return repo;
        }
    }

    private static byte[] buildPackWithoutParent(Repository repo, ObjectId tipCommitId) throws IOException {
        try (RevWalk revWalk = new RevWalk(repo);
                TreeWalk treeWalk = new TreeWalk(repo);
                PackWriter packWriter = new PackWriter(repo);
                ByteArrayOutputStream packOut = new ByteArrayOutputStream()) {
            RevCommit tipCommit = revWalk.parseCommit(tipCommitId);
            treeWalk.addTree(tipCommit.getTree());
            treeWalk.setRecursive(true);
            if (!treeWalk.next()) {
                throw new IllegalStateException("Expected file.txt in commit tree");
            }
            RevObject blob = revWalk.parseAny(treeWalk.getObjectId(0));
            List<RevObject> objects = List.of(tipCommit, tipCommit.getTree(), blob);
            packWriter.preparePack(objects.iterator());
            packWriter.writePack(NullProgressMonitor.INSTANCE, NullProgressMonitor.INSTANCE, packOut);
            return packOut.toByteArray();
        }
    }

    private void handleIncompleteRepo(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String query = exchange.getRequestURI().getQuery();
        if ("GET".equalsIgnoreCase(exchange.getRequestMethod())
                && path.endsWith("/info/refs")
                && "service=git-upload-pack".equals(query)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            PacketLineOut pckOut = new PacketLineOut(out);
            pckOut.writeString("# service=git-upload-pack\n");
            pckOut.end();
            pckOut.writeString(incompleteTipCommitId.name()
                    + " HEAD\0multi_ack_detailed side-band-64k ofs-delta symref=HEAD:" + SOURCE_REF
                    + " agent=git/2.45.0\n");
            pckOut.writeString(incompleteTipCommitId.name() + " " + SOURCE_REF + "\n");
            pckOut.end();
            sendBytes(exchange, "application/x-git-upload-pack-advertisement", out.toByteArray());
            return;
        }

        if ("POST".equalsIgnoreCase(exchange.getRequestMethod()) && path.endsWith("/git-upload-pack")) {
            String requestText = new String(readRequestBody(exchange), StandardCharsets.UTF_8);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            PacketLineOut pckOut = new PacketLineOut(out);
            pckOut.writeString("NAK\n");
            if (requestText.contains("done")) {
                incompletePackServed.incrementAndGet();
                if (requestText.contains("side-band-64k") || requestText.contains("side-band")) {
                    writePackOnSideBand(pckOut, incompletePackBytes);
                    pckOut.end();
                } else {
                    out.writeBytes(incompletePackBytes);
                }
            }
            sendBytes(exchange, "application/x-git-upload-pack-result", out.toByteArray());
            return;
        }

        exchange.sendResponseHeaders(404, -1);
        exchange.close();
    }

    private void handleCompleteRepo(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String query = exchange.getRequestURI().getQuery();
        if ("GET".equalsIgnoreCase(exchange.getRequestMethod())
                && path.endsWith("/info/refs")
                && "service=git-upload-pack".equals(query)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            PacketLineOut pckOut = new PacketLineOut(out);
            pckOut.writeString("# service=git-upload-pack\n");
            pckOut.end();
            try (UploadPack uploadPack = new UploadPack(completeOriginRepo)) {
                uploadPack.setBiDirectionalPipe(false);
                uploadPack.sendAdvertisedRefs(new RefAdvertiser.PacketLineOutRefAdvertiser(pckOut));
            }
            sendBytes(exchange, "application/x-git-upload-pack-advertisement", out.toByteArray());
            return;
        }

        if ("POST".equalsIgnoreCase(exchange.getRequestMethod()) && path.endsWith("/git-upload-pack")) {
            byte[] reqBytes = readRequestBody(exchange);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (UploadPack uploadPack = new UploadPack(completeOriginRepo);
                    InputStream in = new ByteArrayInputStream(reqBytes)) {
                uploadPack.setBiDirectionalPipe(false);
                uploadPack.upload(in, out, null);
            }
            sendBytes(exchange, "application/x-git-upload-pack-result", out.toByteArray());
            return;
        }

        exchange.sendResponseHeaders(404, -1);
        exchange.close();
    }

    private static void writePackOnSideBand(PacketLineOut pckOut, byte[] packBytes) throws IOException {
        int maxChunk = 32768;
        int offset = 0;
        while (offset < packBytes.length) {
            int len = Math.min(maxChunk, packBytes.length - offset);
            byte[] packet = new byte[1 + len];
            packet[0] = 1;
            System.arraycopy(packBytes, offset, packet, 1, len);
            pckOut.writePacket(packet);
            offset += len;
        }
    }

    private static byte[] readRequestBody(HttpExchange exchange) throws IOException {
        String encoding = exchange.getRequestHeaders().getFirst("Content-Encoding");
        try (InputStream raw = exchange.getRequestBody();
                InputStream body = "gzip".equalsIgnoreCase(encoding) ? new GZIPInputStream(raw) : raw) {
            return body.readAllBytes();
        }
    }

    private static void sendBytes(HttpExchange exchange, String contentType, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.getResponseHeaders().set("Cache-Control", "no-cache");
        exchange.sendResponseHeaders(200, body.length);
        try (OutputStream resp = exchange.getResponseBody()) {
            resp.write(body);
        }
    }

    private static Repository openRepo(Path workspaceDir) throws IOException {
        return new FileRepositoryBuilder()
                .setGitDir(workspaceDir.resolve(Constants.DOT_GIT).toFile())
                .build();
    }

    private static ObjectId readRefObjectId(Path workspaceDir, String refName) throws IOException {
        Path gitDir = workspaceDir.resolve(Constants.DOT_GIT);
        if (!Files.isDirectory(gitDir)) {
            return null;
        }
        try (Repository repo =
                new FileRepositoryBuilder().setGitDir(gitDir.toFile()).build()) {
            Ref ref = repo.exactRef(refName);
            return ref != null ? ref.getObjectId() : null;
        }
    }
}
