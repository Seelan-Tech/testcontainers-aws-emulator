package com.seelantech.testcontainers.emulator;

import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.PortBinding;
import com.github.dockerjava.api.model.Ports;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.ImageFromDockerfile;
import org.testcontainers.utility.DockerImageName;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Future;

import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;

/**
 * Testcontainers implementation for the AWS Emulator.
 * <p>
 * With the no-argument constructor the image is built from AWS's signed package at {@link #DEFAULT_VERSION}.
 * A prebuilt image must be named {@code aws-emulator}, or declare itself a compatible substitute for it, and have
 * the emulator as its entrypoint.
 * <p>
 * Exposed ports: 9297 (HTTPS)
 * <p>
 * Telemetry is off unless {@code EMULATOR_TELEMETRY} is set to {@code on}. The container is limited to 2 GiB of
 * memory without swap. Credentials and the TLS certificate change on every start.
 */
public class EmulatorContainer extends GenericContainer<EmulatorContainer> {

    /**
     * Emulator version installed by the no-argument constructor.
     */
    public static final String DEFAULT_VERSION = "1.0.1046";

    private static final int PORT = 9297;

    private static final DockerImageName IMAGE_NAME = DockerImageName.parse("aws-emulator");

    private static final String HOME = "/home/emulator";

    private static final String REGION = "us-east-1";

    private static final String UNCHECKED_CREDENTIAL = "test";

    private static final long DEFAULT_MEMORY_BYTES = 2L * 1024 * 1024 * 1024;

    private long memoryLimitBytes = DEFAULT_MEMORY_BYTES;

    private boolean authEnabled = true;

    private String accessKey;

    private String secretKey;

    private String caCertificatePem;

    private URI endpoint;

    private LoopbackForwarder forwarder;

    private URI consoleUrl;

    private String consoleTargetId;

    /**
     * Builds the emulator image on first use. Later runs reuse Docker's build cache.
     */
    public EmulatorContainer() {
        super(buildImage());
        init();
    }

    /**
     * @param dockerImageName a prebuilt emulator image
     */
    public EmulatorContainer(String dockerImageName) {
        this(DockerImageName.parse(dockerImageName));
    }

    /**
     * @param dockerImageName a prebuilt emulator image
     */
    public EmulatorContainer(DockerImageName dockerImageName) {
        super(dockerImageName);
        dockerImageName.assertCompatibleWith(IMAGE_NAME);
        init();
    }

    private static Future<String> buildImage() {
        return new ImageFromDockerfile("localhost/testcontainers-emulator:" + DEFAULT_VERSION, false)
            .withFileFromClasspath("Dockerfile", "com/seelantech/testcontainers/emulator/Dockerfile")
            .withBuildArg("EMULATOR_VERSION", DEFAULT_VERSION);
    }

    private void init() {
        withExposedPorts(PORT);
        withEnv("HOME", HOME);
        withEnv("EMULATOR_TELEMETRY", "off");
        withEnv("EMULATOR_BIND_ADDRESS", "0.0.0.0");
        waitingFor(
            Wait
                .forHttps("/__admin/health")
                .forPort(PORT)
                .allowInsecure()
                .forStatusCode(200)
                .forResponsePredicate("ok"::equals)
        );
        withCreateContainerCmdModifier(this::applyHostConfig);
    }

    private void applyHostConfig(CreateContainerCmd cmd) {
        HostConfig hostConfig = cmd.getHostConfig();
        hostConfig.withMemory(memoryLimitBytes).withMemorySwap(memoryLimitBytes);
        // With a local Docker daemon, keep the emulator off the network.
        if (resolveHost().isLoopbackAddress()) {
            Ports ports = new Ports();
            ExposedPort exposedPort = ExposedPort.tcp(PORT);
            ports.add(new PortBinding(Ports.Binding.bindIp("127.0.0.1"), exposedPort));
            hostConfig.withPortBindings(ports);
        }
    }

    @Override
    protected void configure() {
        if (!authEnabled) {
            List<String> command = new ArrayList<>(Arrays.asList(getCommandParts()));
            if (!command.contains("--auth")) {
                command.add("--auth");
                command.add("off");
                setCommandParts(command.toArray(new String[0]));
            }
        }
    }

    @Override
    protected void containerIsCreated(String containerId) {
        if (consoleUrl == null) {
            return;
        }
        try {
            new EmulatorConsole(consoleUrl, getDockerClient()).joinNetwork(containerId);
        } catch (RuntimeException e) {
            logger().warn("Could not join the network of Emulator Console at {}: {}", consoleUrl, e.toString());
        }
    }

    // Overriding containerIsCreated disables reuse by default. It is safe here: a reused container keeps the
    // networks it was created with, and everything else is read again in containerIsStarted.
    @Override
    protected boolean canBeReused() {
        return true;
    }

    @Override
    protected void containerIsStarted(InspectContainerResponse containerInfo) {
        String stateDir = getEnvMap().get("HOME") + "/.aws/emulator/" + PORT;
        caCertificatePem = readFile(stateDir + "/ca.pem");
        if (authEnabled) {
            String credentials = readFile(stateDir + "/emulator_credentials");
            accessKey = iniValue(credentials, "aws_access_key_id");
            secretKey = iniValue(credentials, "aws_secret_access_key");
        } else {
            accessKey = UNCHECKED_CREDENTIAL;
            secretKey = UNCHECKED_CREDENTIAL;
        }
        endpoint = createEndpoint();
        addToConsole();
    }

    @Override
    protected void containerIsStopping(InspectContainerResponse containerInfo) {
        removeFromConsole();
        if (forwarder != null) {
            forwarder.close();
            forwarder = null;
        }
        accessKey = null;
        secretKey = null;
        caCertificatePem = null;
        endpoint = null;
    }

    private void addToConsole() {
        if (consoleUrl == null) {
            return;
        }
        EmulatorConsole console = new EmulatorConsole(consoleUrl, getDockerClient());
        try {
            consoleTargetId =
                console.addTarget(getContainerId(), PORT, endpoint, REGION, accessKey, secretKey, caCertificatePem);
            logger().info("Inspect this emulator at {}", console.targetPage(consoleTargetId));
        } catch (IOException | RuntimeException e) {
            // a debugging aid: it must never fail a test
            logger().warn("Could not add this emulator to Emulator Console at {}: {}", consoleUrl, e.toString());
        }
    }

    private void removeFromConsole() {
        if (consoleTargetId == null) {
            return;
        }
        try {
            new EmulatorConsole(consoleUrl, getDockerClient()).removeTarget(consoleTargetId);
        } catch (IOException | RuntimeException e) {
            logger().warn("Could not remove this emulator from Emulator Console: {}", e.toString());
        }
        consoleTargetId = null;
    }

    private InetAddress resolveHost() {
        try {
            return InetAddress.getByName(getHost());
        } catch (UnknownHostException e) {
            throw new IllegalStateException("Cannot resolve Docker host " + getHost(), e);
        }
    }

    // An IP address rather than "localhost", so that the AWS SDK uses path-style S3 requests.
    private URI createEndpoint() {
        if (resolveHost().isLoopbackAddress()) {
            return URI.create("https://127.0.0.1:" + getMappedPort(PORT));
        }
        try {
            forwarder = new LoopbackForwarder(getHost(), getMappedPort(PORT));
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot open a local port for the emulator", e);
        }
        return URI.create("https://127.0.0.1:" + forwarder.getPort());
    }

    private String readFile(String path) {
        return copyFileFromContainer(
            path,
            input -> {
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                byte[] buffer = new byte[1024];
                for (int read = input.read(buffer); read != -1; read = input.read(buffer)) {
                    output.write(buffer, 0, read);
                }
                return new String(output.toByteArray(), StandardCharsets.UTF_8);
            }
        );
    }

    private static String iniValue(String ini, String key) {
        for (String line : ini.split("\n")) {
            int separator = line.indexOf('=');
            if (separator > 0 && line.substring(0, separator).trim().equals(key)) {
                return line.substring(separator + 1).trim();
            }
        }
        // Deliberately does not echo the file: it holds secrets.
        throw new IllegalStateException("No " + key + " in the emulator's credentials file");
    }

    /**
     * Turns off request signature checks. Any credentials are then accepted.
     *
     * @return this container
     */
    public EmulatorContainer withAuthDisabled() {
        this.authEnabled = false;
        return self();
    }

    /**
     * @param bytes memory limit for the container, without swap
     * @return this container
     */
    public EmulatorContainer withMemoryLimit(long bytes) {
        if (bytes <= 0) {
            throw new IllegalArgumentException("Memory limit must be positive");
        }
        this.memoryLimitBytes = bytes;
        return self();
    }

    /**
     * Shows this emulator in an Emulator Console running at {@code http://127.0.0.1:3000}.
     *
     * @return this container
     */
    public EmulatorContainer withConsole() {
        return withConsole(URI.create("http://127.0.0.1:3000"));
    }

    /**
     * Shows this emulator in a running Emulator Console, as a target that is removed when the container stops.
     * Meant for debugging: if the console cannot be reached, a warning is logged and the container still starts.
     * The console receives this run's credentials, so it must be on this machine.
     *
     * @param url the console's address, with a port
     * @return this container
     */
    public EmulatorContainer withConsole(URI url) {
        boolean loopback = Arrays.asList("localhost", "127.0.0.1", "[::1]").contains(url.getHost());
        if (!"http".equals(url.getScheme()) || !loopback || url.getPort() == -1) {
            throw new IllegalArgumentException("Expected a local console such as http://127.0.0.1:3000, got " + url);
        }
        this.consoleUrl = url;
        return self();
    }

    /**
     * For clients running in the test JVM or on the same machine, not for other containers.
     *
     * @return the HTTPS endpoint serving every emulated service
     */
    public URI getEndpoint() {
        return started(endpoint);
    }

    /**
     * @return the only region the emulator serves
     */
    public String getRegion() {
        return REGION;
    }

    /**
     * @return this run's access key ID
     */
    public String getAccessKey() {
        return started(accessKey);
    }

    /**
     * @return this run's secret access key
     */
    public String getSecretKey() {
        return started(secretKey);
    }

    /**
     * @return this run's certificate in PEM form, e.g. to write to a file for {@code AWS_CA_BUNDLE}
     */
    public String getCaCertificatePem() {
        return started(caCertificatePem);
    }

    /**
     * @return a new key store holding only this run's certificate
     */
    public KeyStore getTrustStore() {
        byte[] pem = getCaCertificatePem().getBytes(StandardCharsets.UTF_8);
        try (InputStream input = new ByteArrayInputStream(pem)) {
            X509Certificate certificate = (X509Certificate) CertificateFactory
                .getInstance("X.509")
                .generateCertificate(input);
            KeyStore keyStore = KeyStore.getInstance(KeyStore.getDefaultType());
            keyStore.load(null, null);
            keyStore.setCertificateEntry("aws-emulator", certificate);
            return keyStore;
        } catch (GeneralSecurityException | IOException e) {
            throw new IllegalStateException("Cannot load the emulator's certificate", e);
        }
    }

    /**
     * Trust managers for an HTTP client talking to this emulator. They trust nothing else, and the JVM's default
     * trust store is left alone.
     *
     * @return trust managers for this run's certificate
     */
    public TrustManager[] getTrustManagers() {
        KeyStore trustStore = getTrustStore();
        try {
            TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            factory.init(trustStore);
            return factory.getTrustManagers();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Cannot create trust managers", e);
        }
    }

    private static <T> T started(T value) {
        if (value == null) {
            throw new IllegalStateException("The AWS Emulator container is not started");
        }
        return value;
    }
}
