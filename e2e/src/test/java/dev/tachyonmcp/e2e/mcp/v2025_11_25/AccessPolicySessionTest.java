/* Copyright (c) 2026 Konstantin Pavlov/IT Staff and contributors. */
package dev.tachyonmcp.e2e.mcp.v2025_11_25;

import static dev.tachyonmcp.e2e.mcp.GuardedFeatures.ADMIN_NOTES;
import static dev.tachyonmcp.e2e.mcp.GuardedFeatures.ADMIN_TOOL;
import static dev.tachyonmcp.e2e.mcp.GuardedFeatures.FILES_NOTES;
import static dev.tachyonmcp.e2e.mcp.GuardedFeatures.FILES_PROMPT;
import static dev.tachyonmcp.e2e.mcp.GuardedFeatures.FILES_TEMPLATE;
import static dev.tachyonmcp.e2e.mcp.GuardedFeatures.PUBLIC_NOTES;
import static dev.tachyonmcp.e2e.mcp.GuardedFeatures.USER;
import static dev.tachyonmcp.e2e.mcp.GuardedFeatures.WRITER;
import static org.assertj.core.api.Assertions.assertThat;

import dev.tachyonmcp.api.server.features.completions.CompletionResult;
import dev.tachyonmcp.e2e.mcp.GuardedFeatures;
import dev.tachyonmcp.e2e.mcp.TestBearerTokens;
import dev.tachyonmcp.testkit.JsonRpcResponseAssert;
import dev.tachyonmcp.testkit.Mcp20251125Client;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The access policy on a 2025-11-25 session: {@code resources/subscribe} to a resource the caller may
 * not see is accepted exactly like a subscription to a URI nothing names, and no update about it ever
 * reaches the session. A hidden tool answers like an unknown one here too.
 */
@Timeout(30)
class AccessPolicySessionTest extends AbstractStatefulMcpE2eTest {

    private GuardedFeatures guarded = new GuardedFeatures();

    @BeforeEach
    void startGuardedServer() {
        guarded = new GuardedFeatures();
        startServer(guarded::configure, guarded::register);
    }

    private static String subscribe(int id, String uri) {
        // language=JSON
        return """
                {"jsonrpc":"2.0","id":%d,"method":"resources/subscribe","params":{"uri":"%s"}}
                """.formatted(id, uri);
    }

    @Test
    void aSubscriptionToAHiddenResourceIsAcceptedLikeAnUnknownOneAndNeverDelivers() throws Exception {
        try (var user = new Mcp20251125Client(port, USER)) {
            user.initialize();
            final var hidden = user.sendRpc(subscribe(2, ADMIN_NOTES));
            final var unknown = user.sendRpc(subscribe(2, "notes://nothing"));
            final var visible = user.sendRpc(subscribe(3, PUBLIC_NOTES));

            assertThat(hidden.statusCode()).isEqualTo(unknown.statusCode()).isEqualTo(200);
            assertThat(hidden.body()).isEqualTo(unknown.body());
            assertThat(visible.statusCode()).isEqualTo(200);

            // The updates of a call travel on that call's stream, in the order they were reported.
            final var notified = user.post(user.sessionId(), """
                    {"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"%s","arguments":{}}}
                    """.formatted(GuardedFeatures.NOTIFY));

            assertThat(notified.body())
                    .contains("notifications/resources/updated", PUBLIC_NOTES)
                    .doesNotContain(ADMIN_NOTES);
        }
    }

    /** V1: visibility is decided when an update is delivered, so an early subscription reveals nothing. */
    @Test
    void aSubscriptionMadeBeforeAHiddenResourceExistedIsNotDeliveredOnceItDoes() throws Exception {
        try (var user = new Mcp20251125Client(port, USER)) {
            user.initialize();
            assertThat(user.sendRpc(subscribe(2, "notes://later-secret")).statusCode())
                    .isEqualTo(200);
            assertThat(user.sendRpc(subscribe(3, "notes://later-public")).statusCode())
                    .isEqualTo(200);
            GuardedFeatures.registerLater(server);

            final var notified = user.post(user.sessionId(), """
                    {"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"%s","arguments":{}}}
                    """.formatted(GuardedFeatures.NOTIFY_LATER));

            assertThat(notified.body())
                    .contains("notifications/resources/updated", "notes://later-public")
                    .doesNotContain("notes://later-secret");
        }
    }

    @Test
    void aHiddenToolAnswersLikeAnUnknownOne() throws Exception {
        try (var user = new Mcp20251125Client(port, USER)) {
            user.initialize();
            final var hidden = user.sendRpc("""
                    {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"%s","arguments":{}}}
                    """.formatted(ADMIN_TOOL));
            final var unknown = user.sendRpc("""
                    {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"no-such-tool","arguments":{}}}
                    """);

            assertThat(hidden.body().replace(ADMIN_TOOL, "<name>"))
                    .isEqualTo(unknown.body().replace("no-such-tool", "<name>"));
            assertThat(guarded.ran()).isEmpty();
        }
    }

    private static void assertStepUp(HttpResponse<String> response) {
        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(response.headers().allValues("WWW-Authenticate"))
                .containsExactly("Bearer error=\"insufficient_scope\", scope=\"files:read\", resource_metadata=\""
                        + TestBearerTokens.METADATA_URL + "\"");
        assertThat(response.body()).isEmpty();
    }

    /** Scopes step up on every way in, and stay listed: here the session paths, which need no extra header. */
    @Test
    @DisplayName(
            "[COMP-03] a prompt, resource and template whose scope the caller lacks are listed and answered 403, completions included")
    void aPromptResourceAndTemplateWhoseScopeTheCallerLacksAreListedAndAnsweredForbidden() throws Exception {
        try (var user = new Mcp20251125Client(port, USER);
                var writer = new Mcp20251125Client(port, WRITER)) {
            user.initialize();
            writer.initialize();
            final var promptGet = """
                    {"jsonrpc":"2.0","id":%d,"method":"prompts/get","params":{"name":"%s"}}
                    """;
            final var read = """
                    {"jsonrpc":"2.0","id":%d,"method":"resources/read","params":{"uri":"%s"}}
                    """;
            final var complete = """
                    {"jsonrpc":"2.0","id":%d,"method":"completion/complete","params":{
                      "ref":{"type":"%s","%s":"%s"},"argument":{"name":"a","value":"d"}}}
                    """;

            assertThat(user.sendRpc(list(2, "prompts/list")).body()).contains(FILES_PROMPT);
            assertThat(user.sendRpc(list(3, "resources/list")).body()).contains(FILES_NOTES);
            assertThat(user.sendRpc(list(4, "resources/templates/list")).body()).contains(FILES_TEMPLATE);

            assertStepUp(user.post(user.sessionId(), promptGet.formatted(5, FILES_PROMPT)));
            assertStepUp(user.post(user.sessionId(), read.formatted(6, FILES_NOTES)));
            assertStepUp(user.post(user.sessionId(), read.formatted(7, "files://7")));
            assertStepUp(user.post(user.sessionId(), complete.formatted(8, "ref/prompt", "name", FILES_PROMPT)));
            assertStepUp(user.post(user.sessionId(), complete.formatted(9, "ref/resource", "uri", FILES_TEMPLATE)));
            assertStepUp(user.post(user.sessionId(), subscribe(10, FILES_NOTES)));

            assertThat(writer.sendRpc(promptGet.formatted(5, FILES_PROMPT)).body())
                    .contains("\"messages\"");
            JsonRpcResponseAssert.assertThat(writer.sendRpc(read.formatted(6, FILES_NOTES)))
                    .isSuccess()
                    .hasResult(
                            "{\"contents\":[{\"uri\":\"notes://files\",\"mimeType\":\"text/plain\",\"text\":\"files\"}]}");
            JsonRpcResponseAssert.assertThat(writer.sendRpc(read.formatted(7, "files://7")))
                    .isSuccess()
                    .hasResult(
                            "{\"contents\":[{\"uri\":\"files://7\",\"mimeType\":\"text/plain\",\"text\":\"files\"}]}");
            assertThat(writer.sendRpc(complete.formatted(8, "ref/prompt", "name", FILES_PROMPT))
                            .body())
                    .contains("docs");
            assertThat(writer.sendRpc(complete.formatted(9, "ref/resource", "uri", FILES_TEMPLATE))
                            .body())
                    .contains("\"9\"");
            assertThat(writer.sendRpc(subscribe(10, FILES_NOTES)).statusCode()).isEqualTo(200);
        }
    }

    /** A completion goes with the feature it completes: removing a scoped feature cannot leave it open. */
    @Test
    @DisplayName(
            "[COMP-01] removing a scoped prompt, template or resource removes its completion; a standalone one stays")
    void removingAScopedPromptOrTemplateRemovesItsCompletionButKeepsAStandaloneOne() throws Exception {
        final var complete = """
                {"jsonrpc":"2.0","id":%d,"method":"completion/complete","params":{
                  "ref":{"type":"%s","%s":"%s"},"argument":{"name":"a","value":"d"}}}
                """;
        server.completions()
                .registerForPrompt("standalone-prompt", (ctx, request) -> CompletionResult.of(List.of("free")));
        try (var user = new Mcp20251125Client(port, USER)) {
            user.initialize();
            assertStepUp(user.post(user.sessionId(), complete.formatted(2, "ref/prompt", "name", FILES_PROMPT)));
            assertStepUp(user.post(user.sessionId(), complete.formatted(3, "ref/resource", "uri", FILES_TEMPLATE)));
            assertThat(user.sendRpc(complete.formatted(4, "ref/prompt", "name", "standalone-prompt"))
                            .body())
                    .contains("\"free\"");

            assertThat(server.prompts().unregister(FILES_PROMPT)).isTrue();
            assertThat(server.resources().unregisterTemplate("files-template")).isTrue();

            var prompt = user.sendRpc(complete.formatted(5, "ref/prompt", "name", FILES_PROMPT));
            var template = user.sendRpc(complete.formatted(6, "ref/resource", "uri", FILES_TEMPLATE));
            assertThat(prompt.statusCode()).isEqualTo(200);
            assertThat(template.statusCode()).isEqualTo(200);
            assertThat(prompt.body()).contains("\"values\":[]").doesNotContain("\"docs\"");
            assertThat(template.body()).contains("\"values\":[]").doesNotContain("\"9\"");
            server.completions().registerForResource(FILES_NOTES, (ctx, request) -> CompletionResult.of(List.of("n")));
            assertThat(server.resources().unregisterByUri(FILES_NOTES)).isTrue();
            assertThat(server.completions().unregisterForResource(FILES_NOTES))
                    .as("a static resource's completion went with it")
                    .isFalse();
            assertThat(user.sendRpc(complete.formatted(7, "ref/prompt", "name", "standalone-prompt"))
                            .body())
                    .as("a completion registered for no feature is untouched")
                    .contains("\"free\"");
        }
    }

    @Test
    void aPublicTemplateDoesNotGrantAccessToAScopedExactResource() throws Exception {
        GuardedFeatures.registerPublicNotesTemplate(server);
        try (var user = new Mcp20251125Client(port, USER)) {
            user.initialize();
            assertStepUp(user.post(user.sessionId(), subscribe(2, FILES_NOTES)));
        }
    }

    @Test
    void aSubscriptionStopsReceivingUpdatesWhenAResourceBecomesScoped() throws Exception {
        GuardedFeatures.registerPublicNotesTemplate(server);
        try (var user = new Mcp20251125Client(port, USER)) {
            user.initialize();
            assertThat(user.sendRpc(subscribe(2, PUBLIC_NOTES)).statusCode()).isEqualTo(200);
            assertThat(user.sendRpc(subscribe(3, ADMIN_NOTES)).statusCode()).isEqualTo(200);
            final var notify = """
                    {"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"%s","arguments":{}}}
                    """.formatted(GuardedFeatures.NOTIFY);
            assertThat(user.post(user.sessionId(), notify).body()).contains(PUBLIC_NOTES);

            GuardedFeatures.scopePublicNotes(server);
            assertThat(user.post(user.sessionId(), notify).body())
                    .contains("notified")
                    .doesNotContain(PUBLIC_NOTES);
        }
    }

    @Test
    void sameOwnerWithFewerScopesCannotReceiveUpdatesOnAPostStream() throws Exception {
        GuardedFeatures.scopePublicNotes(server);
        try (var writer = new Mcp20251125Client(port, WRITER);
                var downgraded = new Mcp20251125Client(port, GuardedFeatures.WRITER_DOWNGRADED)) {
            writer.initialize();
            assertThat(writer.sendRpc(subscribe(2, PUBLIC_NOTES)).statusCode()).isEqualTo(200);
            var notify = """
                    {"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"%s","arguments":{}}}
                    """.formatted(GuardedFeatures.NOTIFY);
            assertThat(downgraded.post(writer.sessionId(), notify).body())
                    .contains("notified")
                    .doesNotContain(PUBLIC_NOTES);
            assertThat(writer.post(writer.sessionId(), notify).body()).contains("notified", PUBLIC_NOTES);
        }
    }

    @Test
    void reconnectWithFewerScopesDoesNotReplayOrDeliverScopedUpdates() throws Exception {
        try (var writer = new Mcp20251125Client(port, WRITER);
                var http = HttpClient.newHttpClient()) {
            writer.initialize();
            assertThat(writer.sendRpc(subscribe(2, FILES_NOTES)).statusCode()).isEqualTo(200);
            assertThat(writer.sendRpc(subscribe(3, PUBLIC_NOTES)).statusCode()).isEqualTo(200);
            server.resources().notifyResourceUpdated(FILES_NOTES);
            var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/mcp"))
                    .header("Authorization", "Bearer " + GuardedFeatures.WRITER_DOWNGRADED)
                    .header("MCP-Session-Id", writer.sessionId())
                    .header("MCP-Protocol-Version", "2025-11-25")
                    .header("Accept", "text/event-stream")
                    .header("Last-Event-ID", "0")
                    .GET()
                    .build();
            var response = http.send(request, HttpResponse.BodyHandlers.ofLines());
            try (var lines = response.body()) {
                assertThat(response.statusCode()).isEqualTo(200);
                server.resources().notifyResourceUpdated(FILES_NOTES);
                server.resources().notifyResourceUpdated(PUBLIC_NOTES);
                var updates = lines.filter(line -> line.contains("notifications/resources/updated"));
                assertThat(updates.findFirst().orElseThrow())
                        .contains(PUBLIC_NOTES)
                        .doesNotContain(FILES_NOTES);
            }
        }
    }

    private static String list(int id, String method) {
        // language=JSON
        return """
                {"jsonrpc":"2.0","id":%d,"method":"%s"}
                """.formatted(id, method);
    }
}
