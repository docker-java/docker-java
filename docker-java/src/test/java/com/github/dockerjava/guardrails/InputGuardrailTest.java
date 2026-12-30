package com.github.dockerjava.guardrails;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.github.dockerjava.api.model.AuthConfig;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.core.ConfigFixture;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientConfig;
import com.github.dockerjava.core.DockerClientImpl;
import com.github.dockerjava.core.DockerConfigFile;
import com.github.dockerjava.core.NameParser;
import com.github.dockerjava.core.command.FrameReader;
import com.github.dockerjava.core.dockerfile.Dockerfile;
import com.github.dockerjava.core.dockerfile.DockerfileStatement;
import com.github.dockerjava.core.util.CertificateUtils;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;
import org.apache.commons.io.FileUtils;
import org.apache.commons.io.IOUtils;
import org.apache.commons.lang3.SerializationException;
import org.apache.commons.lang3.SerializationUtils;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

/**
 * Everything that we read and that somebody else wrote: files, image names, configuration and output of containers.
 */
public class InputGuardrailTest {

    private static final File CERTIFICATES = new File("../etc/certs");

    private static final ObjectMapper MAPPER = DockerClientConfig.getDefaultObjectMapper();

    @Rule
    public TemporaryFolder temporaryFolder = new TemporaryFolder();

    private static void needsPosixFiles() {
        assumeTrue("Needs symbolic links, permissions and file names that Windows does not have", File.separatorChar == '/');
    }

    @Test
    public void archivesContainFilesAsTheyAre() throws Exception {
        needsPosixFiles();
        // Files remembers the directory of its first use, which must not be the one that this test deletes.
        Path probe = Files.createTempFile("probe", "");
        Files.delete(probe);
        String tmpdir = System.getProperty("java.io.tmpdir");
        File temporaryFiles = temporaryFolder.newFolder("tmp");
        System.setProperty("java.io.tmpdir", temporaryFiles.getPath());
        try {
            Set<Path> before = ourTemporaryFiles(probe.getParent());
            checkArchives();
            Set<Path> leftBehind = ourTemporaryFiles(probe.getParent());
            leftBehind.removeAll(before);
            // Other programs may use docker-java at the same time, but their files don't stay.
            for (int i = 0; i < 600 && !leftBehind.isEmpty(); i++) {
                Thread.sleep(100);
                leftBehind.removeIf(it -> !Files.exists(it));
            }
            assertEquals("temporary files left behind", Collections.emptySet(), leftBehind);
            assertArrayEquals("temporary files left behind", new String[0], temporaryFiles.list());
        } finally {
            System.setProperty("java.io.tmpdir", tmpdir);
        }
    }

    private static Set<Path> ourTemporaryFiles(Path directory) throws IOException {
        try (Stream<Path> files = Files.list(directory)) {
            return files.filter(it -> it.getFileName().toString().startsWith("docker-java")).collect(Collectors.toCollection(TreeSet::new));
        }
    }

    private void checkArchives() throws Exception {
        File directory = temporaryFolder.newFolder("directory");
        FileUtils.write(new File(directory, "Dockerfile"), "FROM scratch\n", UTF_8);
        FileUtils.write(new File(directory, "file"), "content", UTF_8);
        FileUtils.write(new File(directory, "script"), "#!/bin/sh", UTF_8);
        new File(directory, "script").setExecutable(true);
        String longName = "long-" + String.join("", Collections.nCopies(40, "name"));
        FileUtils.write(new File(directory, "nested/" + longName), "long", UTF_8);
        String umlauts = "UTF-8".equals(System.getProperty("sun.jnu.encoding")) ? "\u00fcml\u00e4ut" : "umlaut";
        FileUtils.write(new File(directory, umlauts), "umlaut", UTF_8);
        File old = new File(directory, "old");
        FileUtils.write(old, "old", UTF_8);
        // Does not fit into the classic tar format, like sizes over 8 GB and large user ids.
        Files.setLastModifiedTime(old.toPath(), FileTime.fromMillis(-1000));
        Files.createSymbolicLink(new File(directory, "link").toPath(), Paths.get("file"));
        Files.createSymbolicLink(new File(directory, "directory-link").toPath(), Paths.get("nested"));
        Files.createSymbolicLink(new File(directory, "dangling").toPath(), Paths.get("nowhere"));
        // Directories without content are easily forgotten, the last one in particular.
        new File(directory, "zz-empty").mkdir();

        Map<String, String> expected = new TreeMap<>();
        expected.put("Dockerfile", "- FROM scratch\n");
        expected.put("file", "- content");
        expected.put("script", "x #!/bin/sh");
        expected.put("nested/" + longName, "- long");
        expected.put(umlauts, "- umlaut");
        expected.put("old", "- old");
        expected.put("link", "-> file");
        expected.put("directory-link", "-> nested");
        expected.put("dangling", "-> nowhere");
        expected.put("zz-empty/", "directory");

        RecordingDockerHttpClient httpClient = new RecordingDockerHttpClient(200, "{}");
        DockerClient client = client(httpClient);

        client.buildImageCmd(directory).start().awaitCompletion();
        Map<String, String> context = list(httpClient.take().body);
        context.remove("nested/");
        Set<String> problems = new TreeSet<>();
        if (context.remove("directory-link/" + longName) != null) {
            problems.add("build contexts contain copies of linked directories");
            context.put("directory-link", "-> nested");
        }
        assertEquals(expected, context);
        Baseline.assertMatches("archives", problems);

        CopyArchiveToContainerCmd copy = client.copyArchiveToContainerCmd("container");
        copy.withDirChildrenOnly(true).withHostResource(directory.getPath()).exec();
        Map<String, String> copied = list(httpClient.take().body);
        copied.remove("nested/");
        assertEquals(expected, copied);

        copy.withDirChildrenOnly(false).withHostResource(directory.getPath()).exec();
        Map<String, String> copiedWithDirectory = list(httpClient.take().body);
        assertEquals("- content", copiedWithDirectory.get("directory/file"));
        assertEquals("-> file", copiedWithDirectory.get("directory/link"));

        copy.withHostResource(new File(directory, "zz-empty").getPath()).exec();
        assertEquals(Collections.singletonMap("zz-empty/", "directory"), list(httpClient.take().body));
    }

    private static Map<String, String> list(byte[] archive) throws IOException {
        InputStream in = new ByteArrayInputStream(archive);
        if (archive[0] == 0x1f) {
            in = new GzipCompressorInputStream(in);
        }
        Map<String, String> entries = new TreeMap<>();
        try (TarArchiveInputStream tar = new TarArchiveInputStream(in, "UTF-8")) {
            TarArchiveEntry entry;
            while ((entry = tar.getNextEntry()) != null) {
                if (entry.isSymbolicLink()) {
                    // Docker ignores a slash at the end.
                    entries.put(entry.getName().replaceFirst("/$", ""), "-> " + entry.getLinkName());
                } else if (entry.isDirectory()) {
                    entries.put(entry.getName(), "directory");
                } else {
                    entries.put(entry.getName(), ((entry.getMode() & 0111) != 0 ? "x " : "- ") + IOUtils.toString(tar, UTF_8));
                }
            }
        }
        return entries;
    }

    @Test
    public void ignoredFilesAreTheSameAsForDocker() throws Exception {
        needsPosixFiles();
        Set<String> problems = new TreeSet<>();
        for (String line : IOUtils.readLines(getClass().getResourceAsStream("/guardrails/dockerignore-cases.tsv"), UTF_8)) {
            if (line.startsWith("#")) {
                continue;
            }
            String[] columns = line.split("\t");
            File directory = temporaryFolder.newFolder();
            FileUtils.write(new File(directory, "Dockerfile"), "FROM scratch\n", UTF_8);
            if (columns[1].endsWith("/")) {
                new File(directory, columns[1]).mkdirs();
            } else {
                FileUtils.write(new File(directory, columns[1]), "content", UTF_8);
            }
            FileUtils.write(new File(directory, ".dockerignore"), columns[0].replace(' ', '\n') + "\n!Dockerfile\n", UTF_8);

            String path = Paths.get(columns[1]).normalize() + (columns[1].endsWith("/") ? "/" : "");
            RecordingDockerHttpClient httpClient = new RecordingDockerHttpClient(200, "{}");
            String actual;
            try {
                client(httpClient).buildImageCmd(directory).start().awaitCompletion();
                actual = String.valueOf(!list(httpClient.take().body).containsKey(path));
            } catch (RuntimeException e) {
                actual = e.getClass().getSimpleName();
            }
            if (!actual.equals(columns[2])) {
                problems.add(columns[0] + " excludes " + columns[1] + ": " + actual);
            }
        }
        Baseline.assertMatches("dockerignore", problems);
    }

    /**
     * The Dockerfile may be anywhere, but the paths in .dockerignore start at the build context.
     */
    @Test
    public void ignoredFilesDoNotDependOnTheDockerfile() throws Exception {
        File directory = temporaryFolder.newFolder();
        FileUtils.write(new File(directory, "nested/Dockerfile"), "FROM scratch\n", UTF_8);
        FileUtils.write(new File(directory, "nested/.dockerignore"), "*\n", UTF_8);
        FileUtils.write(new File(directory, "secret"), "content", UTF_8);
        FileUtils.write(new File(directory, ".dockerignore"), "secret\n", UTF_8);

        RecordingDockerHttpClient httpClient = new RecordingDockerHttpClient(200, "{}");
        client(httpClient).buildImageCmd().withBaseDirectory(directory).withDockerfile(new File(directory, "nested/Dockerfile"))
            .start().awaitCompletion();
        Set<String> files = new TreeSet<>(list(httpClient.take().body).keySet());
        files.remove("nested/");
        assertEquals(new TreeSet<>(Arrays.asList(".dockerignore", "nested/.dockerignore", "nested/Dockerfile")), files);
    }

    /**
     * What a Dockerfile means is up to the daemon, whose syntax keeps growing.
     */
    @Test
    public void anyDockerfileReachesTheDaemon() throws Exception {
        Set<String> problems = new TreeSet<>();
        for (String line : Arrays.asList(
            "", " ", "# comment", "#", "\\", "ENV", "ENV A", "ENV A B", "ENV A=B C=D", "ENV A $B", "ENV A ${B} \\", "ENV A C:\\d $1",
            "ARG A=$B", "env a b", "ADD a b", "ADD a b c/", "ADD $A ${B} /$A", "ADD [\"a b\", \"c\"]", "ADD missing b",
            "ADD http://example.com/a b", "ADD --chown=1:1 a* b", "COPY --from=0 /a /b", "COPY <<EOF /a", "ONBUILD ADD a b",
            "RUN echo \"$A\" && \\", "  RUN true", "RUN ['", "FROM a AS b", "UNKNOWN")) {
            // The second statement sees the variable of the first one.
            for (String next : Arrays.asList("", "ADD $A ${A} b\nENV C $A", "COPY ${B} /b")) {
                String content = "FROM scratch\n" + line + "\n" + next + "\n";
                File directory = temporaryFolder.newFolder();
                FileUtils.write(new File(directory, "Dockerfile"), content, UTF_8);
                RecordingDockerHttpClient httpClient = new RecordingDockerHttpClient(200, "{}");
                try {
                    new Dockerfile(new File(directory, "Dockerfile"), directory).getStatements().forEach(DockerfileStatement::toString);
                    client(httpClient).buildImageCmd(directory).start().awaitCompletion();
                    assertEquals("- " + content, list(httpClient.take().body).get("Dockerfile"));
                } catch (RuntimeException e) {
                    problems.add(line + " | " + next.replace('\n', '|'));
                }
            }
        }
        Baseline.assertMatches("dockerfiles", problems);
    }

    /**
     * Without this, a client that should use TLS would go on without it.
     */
    @Test
    public void missingCertificatesAreNoticed() throws Exception {
        assertTrue(CertificateUtils.verifyCertificatesExist(CERTIFICATES.getPath()));
        for (String missing : Arrays.asList("ca.pem", "cert.pem", "key.pem")) {
            File directory = temporaryFolder.newFolder();
            FileUtils.copyDirectory(CERTIFICATES, directory);
            FileUtils.forceDelete(new File(directory, missing));
            assertFalse(missing, CertificateUtils.verifyCertificatesExist(directory.getPath()));
        }
    }

    @Test
    public void imageNamesAreTakenApart() {
        Set<String> problems = new TreeSet<>();
        String digest = "@sha256:" + String.join("", Collections.nCopies(64, "a"));
        for (String host : Arrays.asList("", "localhost/", "localhost:5000/", "registry.example.com/", "registry:5000/")) {
            for (String path : Arrays.asList("repo", "name/repo", "a/b/c/d", "with-dash/re-po", "name/dots.and_under/re__po", "re--po", "a1")) {
                for (String tag : Arrays.asList("", ":1.0", ":latest-SNAPSHOT_1")) {
                    for (String suffix : Arrays.asList("", digest)) {
                        String name = host + path + tag + suffix;
                        try {
                            NameParser.ReposTag reposTag = NameParser.parseRepositoryTag(name);
                            boolean kept = (reposTag.repos + (reposTag.tag.isEmpty() ? "" : ":" + reposTag.tag)).equals(name);
                            // Nobody can pull a tag and a digest, the name stays as it is.
                            String expectedTag = suffix.isEmpty() ? tag : "";
                            boolean split = (reposTag.tag.isEmpty() ? "" : ":" + reposTag.tag).equals(expectedTag);
                            NameParser.HostnameReposName resolved = NameParser.resolveRepositoryName(name);
                            String registry = host.isEmpty() ? AuthConfig.DEFAULT_SERVER_ADDRESS : host.substring(0, host.length() - 1);
                            if (!kept || !split || !resolved.hostname.equals(registry) || !resolved.reposName.equals(path)) {
                                problems.add(host + path);
                            }
                        } catch (RuntimeException e) {
                            problems.add(host + path);
                        }
                    }
                }
            }
        }
        Baseline.assertMatches("image-names", problems);
    }

    /**
     * Docker, Docker Desktop and credential helpers keep adding to this file.
     */
    @Test
    public void anyDockerConfigFileIsAccepted() throws Exception {
        List<String> anything = Arrays.asList("null", "{}", "[]", "\"text\"", "1", "true", "{\"key\":{\"key\":[1]}}");
        List<String> files = new ArrayList<>(Arrays.asList("{}", "{\"auths\":null}", "{\"auths\":{}}"));
        String auth = "\"auth\":\"dXNlcjpwYXNzd29yZA==\"";
        for (String value : anything) {
            files.add("{\"auths\":{\"registry\":{" + auth + "}},\"newSetting\":" + value + "}");
            files.add("{\"auths\":{\"registry\":{" + auth + ",\"newSetting\":" + value + "}}}");
            files.add("{\"newSetting\":" + value + "}");
        }
        for (String entry : Arrays.asList("{}", "{\"auth\":null}", "{\"auth\":\"\"}", "{\"identitytoken\":\"token\"}",
            "{\"auth\":\"\",\"identitytoken\":\"token\"}", "{\"email\":\"me\"}")) {
            files.add("{\"auths\":{\"registry\":" + entry + "}}");
        }

        Set<String> problems = new TreeSet<>();
        for (String content : files) {
            File directory = temporaryFolder.newFolder();
            FileUtils.write(new File(directory, "config.json"), content, UTF_8);
            try {
                DockerConfigFile config = DockerConfigFile.loadConfig(MAPPER, directory.getPath());
                AuthConfig authConfig = config.resolveAuthConfig("registry");
                if (content.contains(auth) && (authConfig == null || !"user".equals(authConfig.getUsername()))) {
                    problems.add(content + " loses the credentials");
                }
                config.getAuthConfigurations();
            } catch (IOException | RuntimeException e) {
                problems.add(content + " fails with " + e.getClass().getSimpleName());
            }
        }
        Baseline.assertMatches("docker-config-files", problems);
    }

    @Test
    public void settingsAreReadFromTheHomeDirectory() throws Exception {
        File home = temporaryFolder.newFolder();
        FileUtils.write(new File(home, ".docker-java.properties"), "registry.username=from-file\n", UTF_8);
        DefaultDockerClientConfig config = ConfigFixture.builder(home).build();
        assertEquals("from-file", config.getRegistryUsername());
    }

    @Test
    public void everySettingIsOptional() throws Exception {
        Set<String> problems = new TreeSet<>();
        for (Method setter : Samples.setters(DefaultDockerClientConfig.Builder.class)) {
            try {
                DefaultDockerClientConfig.Builder builder = ConfigFixture.builder(temporaryFolder.getRoot());
                Commands.invoke(setter, builder, new Object[] {null});
                DefaultDockerClientConfig config = builder.build();
                config.toString();
                config.hashCode();
                config.getAuthConfigurations();
                config.effectiveAuthConfig("registry/image");
            } catch (RuntimeException e) {
                problems.add(setter.getName() + "(" + setter.getParameterTypes()[0].getSimpleName() + ")");
            }
        }
        Baseline.assertMatches("optional-settings", problems);
    }

    /**
     * Some applications send it to other machines.
     */
    @Test
    public void configurationIsSerializable() {
        Set<String> problems = new TreeSet<>();
        try {
            DefaultDockerClientConfig config = ConfigFixture.builder(temporaryFolder.getRoot()).build();
            assertEquals(config.toString(), SerializationUtils.clone(config).toString());
        } catch (SerializationException e) {
            problems.add(e.getCause().getMessage());
        }
        Baseline.assertMatches("serialization", problems);
    }

    /**
     * Output arrives in pieces of any size, in all lengths and with all bytes.
     */
    @Test
    public void containerOutputSurvivesAnyFragmentation() throws Exception {
        List<byte[]> payloads = new ArrayList<>();
        for (int size : new int[] {1, 127, 128, 255, 256, 1023, 1024, 1025, 65_536, 70_000}) {
            byte[] payload = new byte[size];
            for (int i = 0; i < size; i++) {
                payload[i] = (byte) (255 - i - size);
            }
            payloads.add(payload);
        }
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        for (byte[] payload : payloads) {
            stream.write(frame(payload));
            expected.write(payload);
        }

        Set<String> problems = new TreeSet<>();
        for (int fragment : new int[] {1, 3, 7, 8, 1000, 1_000_000}) {
            byte[] actual = concatenate(readOutput(new Fragments(stream.toByteArray(), fragment)));
            if (!Arrays.equals(expected.toByteArray(), actual)) {
                problems.add("fragments of " + fragment);
            }

            actual = concatenate(readOutputWithFrameReader(new Fragments(stream.toByteArray(), fragment)));
            assertArrayEquals("FrameReader, fragments of " + fragment, expected.toByteArray(), actual);
        }
        Baseline.assertMatches("container-output", problems);
    }

    private static byte[] frame(byte[] payload) {
        ByteBuffer frame = ByteBuffer.allocate(8 + payload.length);
        frame.put((byte) 1).putInt(4, payload.length).position(8);
        return frame.put(payload).array();
    }

    /**
     * Containers with a terminal send their output as it is, without frames.
     */
    @Test
    public void terminalOutputSurvivesAnyFragmentation() throws Exception {
        Set<String> problems = new TreeSet<>();
        // Seven bytes are less than the header of a frame.
        for (String text : new String[] {"x", "$ exit\n", String.join("\r\n", Collections.nCopies(500, "\u001b[1mtext\u001b[0m"))}) {
            for (int fragment : new int[] {1, 3, 8, 1000, 1_000_000}) {
                byte[] bytes = text.getBytes(UTF_8);
                if (!Arrays.equals(bytes, concatenate(readOutput(new Fragments(bytes, fragment))))) {
                    problems.add("fragments of " + fragment);
                }
                if (!Arrays.equals(bytes, concatenate(readOutputWithFrameReader(new Fragments(bytes, fragment))))) {
                    problems.add("FrameReader loses " + bytes.length + " bytes");
                }
            }
        }
        Baseline.assertMatches("terminal-output", problems);
    }

    private List<Frame> readOutput(InputStream output) throws Exception {
        List<Frame> frames = new ArrayList<>();
        RecordingDockerHttpClient httpClient = new RecordingDockerHttpClient(200, "") {
            @Override
            InputStream body() {
                return output;
            }
        };
        client(httpClient).logContainerCmd("container").withStdOut(true).exec(new ResultCallback.Adapter<Frame>() {
            @Override
            public void onNext(Frame frame) {
                frames.add(frame);
            }
        }).awaitCompletion();
        return frames;
    }

    private static List<Frame> readOutputWithFrameReader(InputStream output) throws IOException {
        List<Frame> frames = new ArrayList<>();
        FrameReader reader = new FrameReader(output);
        Frame frame;
        while ((frame = reader.readFrame()) != null) {
            frames.add(frame);
        }
        return frames;
    }

    private static byte[] concatenate(List<Frame> frames) {
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        frames.forEach(frame -> result.write(frame.getPayload(), 0, frame.getPayload().length));
        return result.toByteArray();
    }

    private static final class Fragments extends ByteArrayInputStream {
        private final int size;

        private Fragments(byte[] content, int size) {
            super(content);
            this.size = size;
        }

        @Override
        public synchronized int read(byte[] buffer, int offset, int length) {
            return super.read(buffer, offset, Math.min(length, size));
        }
    }

    private DockerClient client(RecordingDockerHttpClient httpClient) {
        return DockerClientImpl.getInstance(ConfigFixture.builder(temporaryFolder.getRoot()).build(), httpClient);
    }
}
