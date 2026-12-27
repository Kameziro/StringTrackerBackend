package br.com.stringtracker.service;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Um servidor S3 de verdade (S3Mock, o mesmo do desenvolvimento) para as fotos dos testes. */
public final class S3TestServer implements AutoCloseable {

    private static final String BUCKET = "fotos";

    private final GenericContainer<?> container = new GenericContainer<>("adobe/s3mock:5.2.3")
            .withEnv("COM_ADOBE_TESTING_S3MOCK_STORE_INITIAL_BUCKETS", BUCKET)
            .withExposedPorts(9090)
            .waitingFor(Wait.forHttp("/favicon.ico").forStatusCodeMatching(status -> status < 500));

    private final ObjectStorage storage;

    public S3TestServer() {
        container.start();
        storage = storageAt(endpoint());
    }

    public ObjectStorage storage() {
        return storage;
    }

    private String endpoint() {
        return "http://" + container.getHost() + ":" + container.getMappedPort(9090);
    }

    static ObjectStorage storageAt(String endpoint) {
        ObjectStorage created = new ObjectStorage();
        created.endpoint = endpoint;
        created.region = "auto";
        created.bucket = BUCKET;
        created.accessKeyId = "local";
        created.secretAccessKey = "local";
        created.init();
        return created;
    }

    /** Grava o objeto como está, sem passar pela API: é assim que as fotos antigas ficaram. */
    public void put(String objectKey, byte[] content, String contentType) throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint() + "/" + BUCKET + "/" + objectKey))
                .header("Content-Type", contentType)
                .PUT(HttpRequest.BodyPublishers.ofByteArray(content)).build();
        assertEquals(200, HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
    }

    @Override
    public void close() {
        storage.close();
        container.stop();
    }
}
