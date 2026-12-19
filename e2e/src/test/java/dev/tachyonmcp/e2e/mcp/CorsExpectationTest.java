/* Copyright (c) 2026 Konstantin Pavlov/IT Staff and contributors. */
package dev.tachyonmcp.e2e.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import dev.tachyonmcp.testkit.Mcp20251125Client;
import java.io.ByteArrayOutputStream;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class CorsExpectationTest extends AbstractStatelessMcpE2eTest<Mcp20251125Client> {

    private static final String APP = "https://app.example.com";
    private static final String SECOND_APP = "https://second.example.com";
    private static final String UNLISTED = "http://localhost:4000";

    @Override
    protected Mcp20251125Client createTestClient() {
        return createTestClient(port);
    }

    @Override
    protected Mcp20251125Client createTestClient(int port) {
        return new Mcp20251125Client(port);
    }

    @Override
    protected void startDefaultServer() {
        startServer(b -> b.network(n -> n.allowedOrigins(APP, SECOND_APP).maxContentLength(1024)));
    }

    @ParameterizedTest
    @CsvSource({"100-continue,2048,413", "unsupported,0,417"})
    void expectationErrorsKeepTheirOwnCorsDecision(String expectation, int length, int status) throws Exception {
        for (var origin : new String[] {APP, SECOND_APP, UNLISTED}) {
            try (var socket = new Socket("localhost", port)) {
                socket.setSoTimeout(5000);
                var request = headers(origin, length, "Expect: " + expectation + "\r\n");
                socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
                socket.getOutputStream().flush();
                var response = CorsRawResponse.read(socket.getInputStream());
                assertThat(response.status()).isEqualTo(status);
                assertThat(response.header("vary")).containsIgnoringCase("origin");
                assertThat(response.header("access-control-allow-credentials")).isNull();
                assertThat(response.body()).isEmpty();
                // A body sent after the refusal must never be read as the next request (GHSA-q5q7-jv2r-2vfm).
                assertThat(response.header("connection")).isEqualToIgnoringCase("close");
                assertThat(socket.getInputStream().read()).isEqualTo(-1);
                if (origin.equals(UNLISTED)) {
                    assertThat(response.header("access-control-allow-origin")).isNull();
                    assertThat(response.header("access-control-expose-headers")).isNull();
                } else {
                    assertThat(response.header("access-control-allow-origin")).isEqualTo(origin);
                    assertThat(response.header("access-control-expose-headers"))
                            .contains("MCP-Session-Id", "MCP-Protocol-Version");
                }
            }
        }
        try (var socket = new Socket("localhost", port)) {
            socket.setSoTimeout(5000);
            // language=JSON
            var body = """
                    {"jsonrpc":"2.0","id":7,"method":"ping"}""";
            socket.getOutputStream()
                    .write((headers(APP, body.length(), "") + body).getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            var response = CorsRawResponse.read(socket.getInputStream());
            assertThat(response.status()).isEqualTo(200);
            assertThat(response.header("access-control-allow-origin")).isEqualTo(APP);
            assertThat(response.body()).isEqualTo("{\"jsonrpc\":\"2.0\",\"id\":7,\"result\":{}}");
        }
    }

    /** GHSA-q5q7-jv2r-2vfm: a body pipelined after a refused {@code Expect} must never run as a request. */
    @ParameterizedTest
    @CsvSource({"100-continue,413,2048", "unsupported,417,0"})
    void rejectedExpectationBodyIsNeverParsedAsNextRequest(String expectation, int status, int minLength)
            throws Exception {
        // language=JSON
        var ping = """
                {"jsonrpc":"2.0","id":9,"method":"ping"}""";
        var padded = ping + " ".repeat(Math.max(0, minLength - ping.length()));
        var smuggled = headers(APP, padded.length(), "") + padded;
        var request = headers(APP, smuggled.length(), "Expect: " + expectation + "\r\n") + smuggled;
        try (var socket = new Socket("localhost", port)) {
            socket.setSoTimeout(5000);
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            var received = new ByteArrayOutputStream();
            try {
                socket.getInputStream().transferTo(received);
            } catch (SocketException reset) {
                // closing with the unread body may reset the connection; the bytes read so far still count
            }
            var text = received.toString(StandardCharsets.US_ASCII);
            assertThat(text).doesNotContain("\"id\":9").doesNotContain("HTTP/1.1 200");
            assertThat(text.split("HTTP/1\\.1 ", -1)).hasSizeLessThanOrEqualTo(2);
            if (!text.isEmpty()) {
                assertThat(text).startsWith("HTTP/1.1 " + status).containsIgnoringCase("connection: close");
            }
        }
    }

    private String headers(String origin, int length, String extra) {
        return "POST /mcp HTTP/1.1\r\nHost: localhost:" + port + "\r\n"
                + "Origin: " + origin + "\r\n"
                + "MCP-Protocol-Version: 2025-11-25\r\n"
                + "Content-Type: application/json\r\n"
                + "Accept: application/json, text/event-stream\r\n"
                + "Content-Length: " + length + "\r\n" + extra + "\r\n";
    }
}
