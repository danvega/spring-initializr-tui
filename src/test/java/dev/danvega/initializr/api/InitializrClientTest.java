package dev.danvega.initializr.api;

import com.sun.net.httpserver.HttpServer;
import dev.danvega.initializr.model.ProjectConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InitializrClientTest {

    @TempDir
    Path tempDir;

    private HttpServer server;
    private HttpClient httpClient;

    @AfterEach
    void tearDown() {
        if (httpClient != null) {
            httpClient.close();
        }
        if (server != null) {
            server.stop(0);
        }
    }

    private InitializrClient clientWithMockServer(int statusCode, byte[] responseBytes) throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/starter.zip", exchange -> {
            long contentLength = responseBytes.length > 0 ? responseBytes.length : -1;
            exchange.sendResponseHeaders(statusCode, contentLength);
            try (OutputStream out = exchange.getResponseBody()) {
                if (responseBytes.length > 0) {
                    out.write(responseBytes);
                }
            }
        });
        server.start();

        httpClient = HttpClient.newHttpClient();
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        return new InitializrClient(httpClient, baseUrl);
    }

    @Test
    void generateProject_doesNotOverwriteExistingZipAndReturnsUniqueTempPath() throws Exception {
        byte[] existingBytes = "existing-demo-zip".getBytes(StandardCharsets.UTF_8);
        Path existingZip = tempDir.resolve("demo.zip");
        Files.write(existingZip, existingBytes);

        byte[] serverBytes = "generated-project-zip".getBytes(StandardCharsets.UTF_8);
        InitializrClient client = clientWithMockServer(200, serverBytes);

        var config = new ProjectConfig();
        config.setArtifactId("demo");

        Path firstGenerated = client.generateProject(config, tempDir);
        Path secondGenerated = client.generateProject(config, tempDir);

        assertThat(firstGenerated).exists();
        assertThat(firstGenerated.getParent()).isEqualTo(tempDir);
        assertThat(firstGenerated).isNotEqualTo(existingZip);
        assertThat(firstGenerated).isNotEqualTo(secondGenerated);
        assertThat(firstGenerated).hasBinaryContent(serverBytes);

        assertThat(secondGenerated).exists();
        assertThat(secondGenerated).isNotEqualTo(existingZip);
        assertThat(secondGenerated).hasBinaryContent(serverBytes);

        assertThat(existingZip).exists();
        assertThat(existingZip).hasBinaryContent(existingBytes);
    }

    @Test
    void generateProject_non200ThrowsIOExceptionAndPreservesExistingZip() throws Exception {
        byte[] existingBytes = "existing-demo-zip".getBytes(StandardCharsets.UTF_8);
        Path existingZip = tempDir.resolve("demo.zip");
        Files.write(existingZip, existingBytes);

        InitializrClient client = clientWithMockServer(500, "Internal Server Error".getBytes(StandardCharsets.UTF_8));

        var config = new ProjectConfig();
        config.setArtifactId("demo");

        assertThatThrownBy(() -> client.generateProject(config, tempDir))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("500");

        assertThat(existingZip).exists();
        assertThat(existingZip).hasBinaryContent(existingBytes);
        try (var files = Files.list(tempDir)) {
            assertThat(files.toList()).containsExactly(existingZip);
        }
    }
}
