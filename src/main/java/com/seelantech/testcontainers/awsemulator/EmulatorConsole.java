package com.seelantech.testcontainers.awsemulator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.ContainerPort;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.util.Arrays;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The parts of a running Emulator Console that are needed to show it a test emulator.
 */
final class EmulatorConsole {

    private static final String TARGET_PREFIX = "Test emulator ";

    private static final Pattern TARGET_NAME = Pattern.compile(TARGET_PREFIX + "([0-9a-f]{12})");

    private static final ObjectMapper JSON = new ObjectMapper();

    private final URI url;

    private final DockerClient docker;

    EmulatorConsole(URI url, DockerClient docker) {
        this.url = url;
        this.docker = docker;
    }

    /**
     * If the console runs in Docker, connects the emulator to its network. Call before the container starts:
     * connecting a running container can move its published ports.
     */
    void joinNetwork(String containerId) {
        String network = consoleNetwork();
        if (network != null && !networksOf(containerId).containsKey(network)) {
            docker.connectToNetworkCmd().withContainerId(containerId).withNetworkId(network).exec();
        }
    }

    /**
     * Adds a target for the emulator in {@code containerId}.
     *
     * @return the id of the new target
     */
    String addTarget(
        String containerId,
        int emulatorPort,
        URI hostEndpoint,
        String region,
        String accessKey,
        String secretKey,
        String caPem
    ) throws IOException {
        removeStaleTargets();

        ObjectNode target = JSON
            .createObjectNode()
            .put("name", TARGET_PREFIX + containerId.substring(0, 12))
            .put("endpointUrl", endpointFromConsole(containerId, emulatorPort, hostEndpoint))
            .put("region", region)
            .put("authMode", "static")
            .put("accessKeyId", accessKey)
            .put("secretAccessKey", secretKey)
            // the certificate names localhost, whatever address the console uses to get there
            .put("tlsServername", "localhost")
            .put("caPem", caPem);
        return request("POST", "/api/targets", target).path("id").asText();
    }

    void removeTarget(String targetId) throws IOException {
        request("DELETE", "/api/targets/" + targetId, null);
    }

    URI targetPage(String targetId) {
        return url.resolve("/t/" + targetId);
    }

    // A killed test JVM leaves its target behind. Drop those whose container no longer exists.
    private void removeStaleTargets() throws IOException {
        for (JsonNode target : request("GET", "/api/targets", null)) {
            Matcher name = TARGET_NAME.matcher(target.path("name").asText());
            if (!name.matches()) {
                continue;
            }
            try {
                docker.inspectContainerCmd(name.group(1)).exec();
            } catch (NotFoundException e) {
                removeTarget(target.path("id").asText());
            }
        }
    }

    // A console in Docker cannot reach the host's loopback, so it uses the emulator's address on its own network.
    private String endpointFromConsole(String containerId, int emulatorPort, URI hostEndpoint) throws IOException {
        String network = consoleNetwork();
        if (network == null) {
            // the console runs directly on this machine
            return hostEndpoint.toString();
        }
        ContainerNetwork attached = networksOf(containerId).get(network);
        if (attached == null) {
            // e.g. a reused container that was created without the console
            throw new IOException("The emulator was not connected to the console's network " + network);
        }
        return "https://" + attached.getIpAddress() + ":" + emulatorPort;
    }

    private String consoleNetwork() {
        return docker
            .listContainersCmd()
            .exec()
            .stream()
            .filter(this::publishesConsolePort)
            .map(Container::getNetworkSettings)
            .filter(Objects::nonNull)
            .flatMap(settings -> settings.getNetworks().keySet().stream())
            .filter(name -> !name.equals("host") && !name.equals("none"))
            .findFirst()
            .orElse(null);
    }

    private boolean publishesConsolePort(Container container) {
        ContainerPort[] ports = container.getPorts();
        return ports != null &&
        Arrays.stream(ports).anyMatch(port -> Objects.equals(port.getPublicPort(), url.getPort()));
    }

    private Map<String, ContainerNetwork> networksOf(String containerId) {
        return docker.inspectContainerCmd(containerId).exec().getNetworkSettings().getNetworks();
    }

    private JsonNode request(String method, String path, JsonNode body) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) url.resolve(path).toURL().openConnection();
        connection.setRequestMethod(method);
        connection.setConnectTimeout(5_000);
        connection.setReadTimeout(10_000);
        connection.setInstanceFollowRedirects(false);
        if (body != null) {
            connection.setDoOutput(true);
            connection.setRequestProperty("content-type", "application/json");
            try (OutputStream output = connection.getOutputStream()) {
                JSON.writeValue(output, body);
            }
        }
        int status = connection.getResponseCode();
        if (status / 100 != 2) {
            throw new IOException("Emulator Console answered " + status + " to " + method + " " + path);
        }
        try (InputStream input = connection.getInputStream()) {
            return JSON.readTree(input);
        }
    }
}
