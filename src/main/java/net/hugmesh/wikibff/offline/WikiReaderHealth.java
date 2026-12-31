package net.hugmesh.wikibff.offline;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Mono;

import java.net.UnknownHostException;
import java.time.Clock;
import java.time.Duration;
import java.util.regex.Pattern;

/**
 * Asks the offline wiki reader whether it serves a brand (hugmesh-generator#1607, item 3: the
 * reader's health on the admin console's Offline wiki page).
 *
 * <p>The reader (the generator's wiki-offline serve.sh, on a cluster the wiki-kiwix pod) has a
 * health port that answers {@code /ready/<brand>} and nothing else: 2xx or 3xx while the brand's
 * kiwix-serve answers, 404 {@code not_built} before the brand's first snapshot, 404
 * {@code unknown_brand} for a brand it does not know, and 503 {@code down} when a snapshot is
 * there but its server does not answer. Its NetworkPolicy admits only this service there.
 *
 * <p>{@code app.wiki.offline.reader-health-url} names the port ({@code http://host:8081}); empty,
 * the reader is not asked and the console shows nothing about it. A name that does not resolve
 * means the reader is not running (a Docker mesh with WIKI_OFFLINE=0). Any other failure reads
 * as {@code unreachable}. The answer never fails the status call.
 */
@Component
public class WikiReaderHealth {

    private static final Logger log = LoggerFactory.getLogger(WikiReaderHealth.class);

    /** A brand name as the reader accepts it. */
    private static final Pattern BRAND = Pattern.compile("^[a-z0-9][a-z0-9.-]{0,62}$");

    /** What the reader said about a brand. */
    public enum State {
        /** The brand's server answers. */
        SERVING,
        /** The brand has no snapshot yet. */
        NOT_BUILT,
        /** A snapshot is there but its server does not answer. */
        DOWN,
        /** The reader does not know the brand: its host map and the gateways' differ. */
        UNKNOWN_BRAND,
        /** The reader is not running here. */
        NOT_RUNNING,
        /** The reader could not be asked. */
        UNREACHABLE,
        /** No reader health address is configured, so it was not asked. */
        NOT_CHECKED
    }

    private final WebClient http;
    private final boolean enabled;
    private final Duration timeout;
    private final Clock clock;

    @Autowired
    public WikiReaderHealth(@Value("${app.wiki.offline.reader-health-url:}") String baseUrl,
                            @Value("${app.wiki.offline.reader-health-timeout:3s}") Duration timeout) {
        this(baseUrl == null || baseUrl.isBlank() ? null : WebClient.builder().baseUrl(baseUrl.strip()).build(),
                timeout, Clock.systemUTC());
    }

    WikiReaderHealth(WebClient http, Duration timeout, Clock clock) {
        this.http = http;
        this.enabled = http != null;
        this.timeout = timeout;
        this.clock = clock;
    }

    /**
     * The reader's word on one brand.
     *
     * @param brand the brand
     * @return what it said, and when it was asked
     */
    public Mono<WikiOfflineDto.Reader> check(String brand) {
        if (!enabled) {
            return Mono.just(reader(State.NOT_CHECKED));
        }
        if (brand == null || !BRAND.matcher(brand).matches()) {
            return Mono.just(reader(State.UNKNOWN_BRAND));
        }
        return http.get().uri("/ready/{brand}", brand)
                .exchangeToMono(r -> r.bodyToMono(String.class).defaultIfEmpty("")
                        .map(body -> stateOf(r.statusCode().value(), body)))
                .timeout(timeout)
                .onErrorResume(e -> Mono.just(failed(e)))
                .map(this::reader);
    }

    /** The reader's status code and one-word body, as a state. */
    static State stateOf(int status, String body) {
        String word = body == null ? "" : body.strip();
        if (status >= 200 && status < 400) {
            return State.SERVING;
        }
        if (status == 404) {
            return "not_built".equals(word) ? State.NOT_BUILT
                    : "unknown_brand".equals(word) ? State.UNKNOWN_BRAND : State.UNREACHABLE;
        }
        if (status == 503 && "down".equals(word)) {
            return State.DOWN;
        }
        return State.UNREACHABLE;
    }

    private static State failed(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof UnknownHostException) {
                return State.NOT_RUNNING;
            }
        }
        if (!(e instanceof WebClientResponseException)) {
            log.warn("[wiki-offline] the reader's health port did not answer: {}", e.toString());
        }
        return State.UNREACHABLE;
    }

    private WikiOfflineDto.Reader reader(State state) {
        return new WikiOfflineDto.Reader(state.name().toLowerCase(java.util.Locale.ROOT),
                state == State.NOT_CHECKED ? null : clock.instant());
    }
}
