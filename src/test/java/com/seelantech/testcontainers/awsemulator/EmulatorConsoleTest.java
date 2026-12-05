package com.seelantech.testcontainers.awsemulator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.ExposedPort;
import org.junit.jupiter.api.Test;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.apache.ApacheHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

// Runs against a throwaway console, never the developer's own.
class EmulatorConsoleTest {

    private static final DockerImageName CONSOLE_IMAGE = DockerImageName.parse(
        "ghcr.io/seelan-tech/emulator-console:0.5.0-rc.1"
    );

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void consoleCanWorkWithTheTestEmulatorUntilItStops() throws Exception {
        assumeConsoleImage();
        try (
            Network network = Network.newNetwork();
            GenericContainer<?> console = console().withNetwork(network)
        ) {
            console.start();
            URI url = URI.create("http://127.0.0.1:" + console.getMappedPort(3000));
            // as left behind by a killed test run
            send(
                url.resolve("/api/targets"),
                "{\"name\":\"Test emulator 000000000000\",\"endpointUrl\":\"https://gone:9297\"," +
                "\"authMode\":\"static\",\"accessKeyId\":\"a\",\"secretAccessKey\":\"b\"}"
            );

            try (AwsEmulatorContainer emulator = new AwsEmulatorContainer().withConsole(url)) {
                emulator.start();

                JsonNode targets = send(url.resolve("/api/targets"), null);
                assertThat(targets).hasSize(1);
                assertThat(targets.get(0).path("name").asText())
                    .isEqualTo("Test emulator " + emulator.getContainerId().substring(0, 12));

                String targetId = targets.get(0).path("id").asText();
                JsonNode created = send(
                    url.resolve("/api/targets/" + targetId + "/s3/CreateBucket"),
                    "{\"Bucket\":\"made-in-console\"}"
                );
                assertThat(created.path("ok").asBoolean()).as(created.toString()).isTrue();

                // joining the console's network must not have moved the published port
                assertThat(
                    emulator
                        .getCurrentContainerInfo()
                        .getNetworkSettings()
                        .getPorts()
                        .getBindings()
                        .get(ExposedPort.tcp(9297))[0].getHostPortSpec()
                )
                    .isEqualTo(String.valueOf(emulator.getMappedPort(9297)));

                // the host's endpoint sees what the console did
                try (
                    S3Client s3 = S3Client
                        .builder()
                        .endpointOverride(emulator.getEndpoint())
                        .region(Region.of(emulator.getRegion()))
                        .credentialsProvider(
                            StaticCredentialsProvider.create(
                                AwsBasicCredentials.create(emulator.getAccessKey(), emulator.getSecretKey())
                            )
                        )
                        .httpClient(
                            ApacheHttpClient.builder().tlsTrustManagersProvider(emulator::getTrustManagers).build()
                        )
                        .build()
                ) {
                    assertThat(s3.listBuckets().buckets()).extracting(b -> b.name()).contains("made-in-console");
                }
            }

            assertThat(send(url.resolve("/api/targets"), null)).isEmpty();
        }
    }

    @Test
    void startsWithoutAConsole() {
        try (
            AwsEmulatorContainer emulator = new AwsEmulatorContainer().withConsole(URI.create("http://127.0.0.1:1"))
        ) {
            emulator.start();

            assertThat(emulator.isRunning()).isTrue();
            assertThat(emulator.getContainerInfo().getNetworkSettings().getNetworks()).hasSize(1);
        }
    }

    @Test
    void refusesToSendCredentialsToAnotherMachine() {
        try (AwsEmulatorContainer emulator = new AwsEmulatorContainer()) {
            assertThatThrownBy(() -> emulator.withConsole(URI.create("http://console.example.com:3000")))
                .isInstanceOf(IllegalArgumentException.class);
        }
    }

    private static GenericContainer<?> console() {
        return new GenericContainer<>(CONSOLE_IMAGE)
            .withExposedPorts(3000)
            .withEnv("APP_SECRET", "test-only-secret-0123456789-abcdefghij")
            .waitingFor(Wait.forHttp("/api/health"));
    }

    private static void assumeConsoleImage() {
        boolean present = true;
        try {
            DockerClientFactory.instance().client().inspectImageCmd(CONSOLE_IMAGE.asCanonicalNameString()).exec();
        } catch (NotFoundException e) {
            present = false;
        }
        assumeTrue(present, "Emulator Console image is not available locally");
    }

    private static JsonNode send(URL url, String body) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        if (body != null) {
            connection.setDoOutput(true);
            connection.setRequestProperty("content-type", "application/json");
            try (OutputStream output = connection.getOutputStream()) {
                output.write(body.getBytes(StandardCharsets.UTF_8));
            }
        }
        try (InputStream input = connection.getInputStream()) {
            return JSON.readTree(input);
        }
    }

    private static JsonNode send(URI url, String body) throws IOException {
        return send(url.toURL(), body);
    }
}
