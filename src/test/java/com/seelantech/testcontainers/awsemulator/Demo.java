package com.seelantech.testcontainers.awsemulator;

import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.apache.ApacheHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;

/**
 * Starts an emulator, shows it in Emulator Console and waits. Run with {@code ./gradlew demo}.
 */
public class Demo {

    public static void main(String[] args) throws IOException {
        URI console = URI.create(System.getProperty("consoleUrl", "http://127.0.0.1:3000"));
        try (AwsEmulatorContainer emulator = new AwsEmulatorContainer().withConsole(console)) {
            emulator.start();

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
                    .httpClient(ApacheHttpClient.builder().tlsTrustManagersProvider(emulator::getTrustManagers).build())
                    .build()
            ) {
                s3.createBucket(r -> r.bucket("demo-from-java"));
                s3.putObject(r -> r.bucket("demo-from-java").key("hello.txt"), RequestBody.fromString("hello"));

                System.out.println("Emulator running at " + emulator.getEndpoint());
                System.out.println("Console: " + console + "  (press Enter here to stop)");
                new BufferedReader(new InputStreamReader(System.in)).readLine();
                System.out.println("Buckets now: " + s3.listBuckets().buckets().stream().map(b -> b.name()).toList());
            }
        }
    }
}
