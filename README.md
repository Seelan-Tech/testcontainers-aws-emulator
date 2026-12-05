# Testcontainers for the AWS Emulator

Starts a throwaway [AWS Emulator](https://github.com/aws/aws-emulator) for Java tests. Not affiliated with AWS.

## Usage

```java
try (AwsEmulatorContainer emulator = new AwsEmulatorContainer()) {
    emulator.start();

    S3Client s3 = S3Client.builder()
        .endpointOverride(emulator.getEndpoint())
        .region(Region.of(emulator.getRegion()))
        .credentialsProvider(StaticCredentialsProvider.create(
            AwsBasicCredentials.create(emulator.getAccessKey(), emulator.getSecretKey())))
        .overrideConfiguration(c -> c.putAdvancedOption(SdkAdvancedClientOption.DISABLE_HOST_PREFIX_INJECTION, true))
        .httpClient(ApacheHttpClient.builder().tlsTrustManagersProvider(emulator::getTrustManagers).build())
        .build();
}
```

Java 8 or later, and Docker. Publishing is not set up yet; use it as a source or composite build.

## Try it

With Docker running and Emulator Console on port 3000:

```sh
JAVA_HOME=$(/usr/libexec/java_home -v 17) ./gradlew demo --console=plain   # press Enter to stop
JAVA_HOME=$(/usr/libexec/java_home -v 17) ./gradlew test
```

`-PconsoleUrl=http://127.0.0.1:<port>` points the demo at another console.

## Behaviour

- **Image.** Built on first use from AWS's signed RPM, version `AwsEmulatorContainer.DEFAULT_VERSION`, with the
  GPG signature checked. To use a prebuilt one, such as Emulator Console's: `new AwsEmulatorContainer("aws-emulator")`.
- **Runs beside your own emulator.** It gets a random port and mounts nothing from your home directory.
- **Telemetry** is off. `withEnv("EMULATOR_TELEMETRY", "on")` allows it.
- **Memory** is capped at 2 GiB, without swap: `withMemoryLimit(bytes)`.
- **Network.** With a local Docker daemon the port is published on `127.0.0.1` only.
- **Credentials and certificate** are new on every start. Read them after `start()`.

## Inspecting a test emulator in Emulator Console

```java
try (AwsEmulatorContainer emulator = new AwsEmulatorContainer().withConsole()) {
    emulator.start();
    // set a breakpoint here, then open the link from the log
}
```

With your console running, a target named `Test emulator <container id>` appears and is removed when the container
stops. `withConsole(URI)` takes another local address. No change to the console is needed.

- The library joins the emulator to the console's Docker network before it starts, and gives the console this run's keys and
  certificate. Only a console on `localhost` is accepted.
- If no console answers, the test runs as usual and a warning is logged.
- A target left by a killed test run is removed the next time `withConsole` is used.
- `docker compose down` on the console cannot remove its network while a test emulator is still attached.

## TLS

The certificate names only `localhost`, `127.0.0.1` and `::1`. If Docker runs on another host, `getEndpoint()` points
at a forwarder in the test JVM, on loopback, which relays the encrypted bytes. Nothing needs to skip verification.

## Limitations

- Other containers cannot use `getEndpoint()`. Connecting by network alias fails the certificate's name check unless
  the client can verify it as `localhost`.
- Resource endpoints that the emulator opens on extra ports (databases, WebSocket APIs) are not published.
- The region is fixed at `us-east-1`.

## Changing the emulator version

Update `DEFAULT_VERSION` and `ARG EMULATOR_VERSION` in
`src/main/resources/com/seelantech/testcontainers/awsemulator/Dockerfile`.

## License

[MIT](LICENSE), copyright Seelan Technologies LLC. The AWS Emulator is a separate project with its own license; this
repository does not contain it.
