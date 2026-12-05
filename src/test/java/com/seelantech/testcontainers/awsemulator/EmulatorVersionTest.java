package com.seelantech.testcontainers.awsemulator;

import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

class EmulatorVersionTest {

    // The image tag comes from DEFAULT_VERSION; a different default in the Dockerfile would mislead anyone building it.
    @Test
    void dockerfileDefaultsToTheSameVersionAsTheContainer() throws IOException {
        try (
            InputStream input = getClass().getResourceAsStream("Dockerfile");
            BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8))
        ) {
            assertThat(reader.lines().filter(line -> line.startsWith("ARG EMULATOR_VERSION=")).collect(Collectors.toList()))
                .containsExactly("ARG EMULATOR_VERSION=" + AwsEmulatorContainer.DEFAULT_VERSION);
        }
    }
}
