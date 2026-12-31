package net.hugmesh.wikibff.offline;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClient;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * The reader's health port, as wiki-bff reads it (hugmesh-generator#1607): each answer of
 * serve.sh's /ready/&lt;brand&gt; maps to one state, and no failure fails the caller.
 */
class WikiReaderHealthTest {

    private static final Instant NOW = Instant.parse("2026-12-31T12:00:00Z");
    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    private WikiReaderHealth against(int status, String body) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ready/", ex -> {
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("X-Path", ex.getRequestURI().getPath());
            ex.sendResponseHeaders(status, b.length == 0 ? -1 : b.length);
            if (b.length > 0) {
                ex.getResponseBody().write(b);
            }
            ex.close();
        });
        server.start();
        WebClient http = WebClient.builder().baseUrl("http://127.0.0.1:" + server.getAddress().getPort()).build();
        return new WikiReaderHealth(http, Duration.ofSeconds(2), Clock.fixed(NOW, ZoneOffset.UTC));
    }

    @Test
    void eachAnswerOfTheHealthPortIsOneState() throws IOException {
        assertThat(against(200, "").check("brandx").block()).isEqualTo(new WikiOfflineDto.Reader("serving", NOW));
        stop();
        assertThat(against(404, "not_built\n").check("brandx").block().state()).isEqualTo("not_built");
        stop();
        assertThat(against(404, "unknown_brand\n").check("brandx").block().state()).isEqualTo("unknown_brand");
        stop();
        assertThat(against(503, "down\n").check("brandx").block().state()).isEqualTo("down");
        stop();
        assertThat(against(500, "boom").check("brandx").block().state()).isEqualTo("unreachable");
    }

    @Test
    void theStatusMappingStandsAlone() {
        assertThat(WikiReaderHealth.stateOf(302, "")).isEqualTo(WikiReaderHealth.State.SERVING);
        assertThat(WikiReaderHealth.stateOf(404, "<html>")).isEqualTo(WikiReaderHealth.State.UNREACHABLE);
        assertThat(WikiReaderHealth.stateOf(503, "nope")).isEqualTo(WikiReaderHealth.State.UNREACHABLE);
    }

    @Test
    void noAddressMeansNotAskedAndABadBrandIsNeverSent() {
        WikiReaderHealth off = new WikiReaderHealth("", Duration.ofSeconds(1));
        assertThat(off.check("brandx").block()).isEqualTo(new WikiOfflineDto.Reader("not_checked", null));
        WikiReaderHealth on = new WikiReaderHealth(WebClient.builder().baseUrl("http://127.0.0.1:9").build(),
                Duration.ofSeconds(1), Clock.fixed(NOW, ZoneOffset.UTC));
        assertThat(on.check("../etc").block().state()).isEqualTo("unknown_brand");
    }

    @Test
    void aNameThatDoesNotResolveMeansTheReaderIsNotRunning() {
        WikiReaderHealth h = new WikiReaderHealth(
                WebClient.builder().baseUrl("http://wiki-offline.invalid:8081").build(),
                Duration.ofSeconds(5), Clock.fixed(NOW, ZoneOffset.UTC));
        assertThat(h.check("brandx").block().state()).isEqualTo("not_running");
    }

    @Test
    void aPortThatRefusesIsUnreachable() {
        WikiReaderHealth h = new WikiReaderHealth(WebClient.builder().baseUrl("http://127.0.0.1:9").build(),
                Duration.ofSeconds(2), Clock.fixed(NOW, ZoneOffset.UTC));
        assertThat(h.check("brandx").block().state()).isEqualTo("unreachable");
    }
}
