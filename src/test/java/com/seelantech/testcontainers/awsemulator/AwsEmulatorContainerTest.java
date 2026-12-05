package com.seelantech.testcontainers.awsemulator;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.awscore.client.builder.AwsClientBuilder;
import software.amazon.awssdk.core.client.builder.SdkSyncClientBuilder;
import software.amazon.awssdk.core.client.config.SdkAdvancedClientOption;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.http.apache.ApacheHttpClient;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.StsException;

import java.net.URI;
import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AwsEmulatorContainerTest {

    @Test
    void servesAwsSdkClientsOverHttps() {
        try (AwsEmulatorContainer emulator = new AwsEmulatorContainer()) {
            emulator.start();

            try (
                S3Client s3 = client(S3Client.builder(), emulator, apache(emulator));
                SqsClient sqs = client(SqsClient.builder(), emulator, urlConnection(emulator))
            ) {
                s3.createBucket(r -> r.bucket("orders"));
                s3.putObject(r -> r.bucket("orders").key("1"), RequestBody.fromString("first"));
                assertThat(s3.getObjectAsBytes(r -> r.bucket("orders").key("1")).asUtf8String()).isEqualTo("first");

                String queueUrl = sqs.createQueue(r -> r.queueName("jobs")).queueUrl();
                sqs.sendMessage(r -> r.queueUrl(queueUrl).messageBody("job"));
                assertThat(sqs.receiveMessage(r -> r.queueUrl(queueUrl)).messages())
                    .extracting(m -> m.body())
                    .containsExactly("job");
            }
        }
    }

    @Test
    void rejectsWrongCredentialsUnlessAuthIsDisabled() {
        try (AwsEmulatorContainer emulator = new AwsEmulatorContainer()) {
            emulator.start();
            try (StsClient sts = wrongCredentials(emulator)) {
                assertThatThrownBy(sts::getCallerIdentity).isInstanceOf(StsException.class);
            }
        }
        try (AwsEmulatorContainer emulator = new AwsEmulatorContainer().withAuthDisabled()) {
            emulator.start();
            try (StsClient sts = wrongCredentials(emulator)) {
                assertThat(sts.getCallerIdentity().account()).isEqualTo("000000000000");
            }
        }
    }

    @Test
    void appliesSafeDefaults() {
        try (AwsEmulatorContainer emulator = new AwsEmulatorContainer()) {
            emulator.start();

            assertThat(emulator.getLogs()).contains("telemetry: disabled");
            assertThat(emulator.getContainerInfo().getHostConfig().getMemory()).isEqualTo(2L << 30);
            assertThat(emulator.getContainerInfo().getNetworkSettings().getPorts().getBindings().values())
                .allSatisfy(bindings -> {
                    assertThat(bindings).extracting(b -> b.getHostIp()).containsOnly("127.0.0.1");
                });
        }
    }

    @Test
    void picksUpNewCredentialsAndCertificateAfterRestart() {
        try (AwsEmulatorContainer emulator = new AwsEmulatorContainer()) {
            emulator.start();
            String certificate = emulator.getCaCertificatePem();
            String accessKey = emulator.getAccessKey();
            emulator.stop();
            assertThatThrownBy(emulator::getEndpoint).isInstanceOf(IllegalStateException.class);

            emulator.start();

            assertThat(emulator.getCaCertificatePem()).isNotEqualTo(certificate);
            assertThat(emulator.getAccessKey()).isNotEqualTo(accessKey);
            try (StsClient sts = client(StsClient.builder(), emulator, apache(emulator))) {
                assertThat(sts.getCallerIdentity().account()).isEqualTo("000000000000");
            }
        }
    }

    // The route used when Docker is on another host: SigV4 and TLS must both survive the extra hop.
    @Test
    void servesSignedRequestsThroughTheForwarder() throws Exception {
        try (AwsEmulatorContainer emulator = new AwsEmulatorContainer()) {
            emulator.start();

            try (
                LoopbackForwarder forwarder = new LoopbackForwarder("127.0.0.1", emulator.getMappedPort(9297));
                S3Client s3 = client(S3Client.builder(), emulator, apache(emulator),
                    URI.create("https://127.0.0.1:" + forwarder.getPort()))
            ) {
                s3.createBucket(r -> r.bucket("forwarded"));
                String body = String.join("", Collections.nCopies(1 << 20, "x"));
                s3.putObject(r -> r.bucket("forwarded").key("big"), RequestBody.fromString(body));
                assertThat(s3.getObjectAsBytes(r -> r.bucket("forwarded").key("big")).asUtf8String()).isEqualTo(body);
            }
        }
    }

    private static StsClient wrongCredentials(AwsEmulatorContainer emulator) {
        return StsClient
            .builder()
            .endpointOverride(emulator.getEndpoint())
            .region(Region.of(emulator.getRegion()))
            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("wrong", "wrong")))
            .httpClient(apache(emulator))
            .build();
    }

    private static SdkHttpClient apache(AwsEmulatorContainer emulator) {
        return ApacheHttpClient.builder().tlsTrustManagersProvider(emulator::getTrustManagers).build();
    }

    private static SdkHttpClient urlConnection(AwsEmulatorContainer emulator) {
        return UrlConnectionHttpClient.builder().tlsTrustManagersProvider(emulator::getTrustManagers).build();
    }

    private static <B extends AwsClientBuilder<B, C> & SdkSyncClientBuilder<B, C>, C> C client(
        B builder,
        AwsEmulatorContainer emulator,
        SdkHttpClient httpClient
    ) {
        return client(builder, emulator, httpClient, emulator.getEndpoint());
    }

    private static <B extends AwsClientBuilder<B, C> & SdkSyncClientBuilder<B, C>, C> C client(
        B builder,
        AwsEmulatorContainer emulator,
        SdkHttpClient httpClient,
        URI endpoint
    ) {
        return builder
            .endpointOverride(endpoint)
            .region(Region.of(emulator.getRegion()))
            .credentialsProvider(
                StaticCredentialsProvider.create(
                    AwsBasicCredentials.create(emulator.getAccessKey(), emulator.getSecretKey())
                )
            )
            .overrideConfiguration(c -> c.putAdvancedOption(SdkAdvancedClientOption.DISABLE_HOST_PREFIX_INJECTION, true))
            .httpClient(httpClient)
            .build();
    }
}
