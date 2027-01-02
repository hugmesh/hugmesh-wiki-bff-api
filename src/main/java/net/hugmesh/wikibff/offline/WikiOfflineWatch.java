package net.hugmesh.wikibff.offline;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

import java.time.Duration;

/**
 * Writes a warning line to this service's log for each brand whose offline wiki has had no
 * working rebuild for longer than {@code app.wiki.offline.alert-after-hours}
 * (hugmesh-generator#1607, item 6). The same rule as the console's warning
 * ({@link WikiOfflineService#alert}).
 *
 * <p>The mesh has no alerting system of its own; pod logs are what reaches observability
 * (the OpenTelemetry collector tails every pod). Each line starts with
 * {@code [wiki-offline] ALERT} so a log search or a rule there can match it. It runs once an
 * hour, first ten minutes after start, and only reads.
 */
@Component
@EnableScheduling
@ConditionalOnProperty(name = "app.wiki.offline.watch.enabled", havingValue = "true", matchIfMissing = true)
public class WikiOfflineWatch {

    private static final Logger log = LoggerFactory.getLogger(WikiOfflineWatch.class);

    private final WikiSnapshotStateDataRepository states;
    private final WikiOfflineService offline;

    public WikiOfflineWatch(WikiSnapshotStateDataRepository states, WikiOfflineService offline) {
        this.states = states;
        this.offline = offline;
    }

    @Scheduled(initialDelayString = "${app.wiki.offline.watch.initial-delay:PT10M}",
            fixedDelayString = "${app.wiki.offline.watch.every:PT1H}")
    public void look() {
        check().timeout(Duration.ofMinutes(2))
                .onErrorResume(e -> {
                    log.warn("[wiki-offline] the rebuild watch could not read the snapshot state: {}", e.toString());
                    return Mono.just(0L);
                })
                .block();
    }

    /**
     * One look at every brand with a state row.
     *
     * @return how many brands were warned about
     */
    Mono<Long> check() {
        return states.findAll()
                .concatMap(s -> states.countPublished(s.domain()).defaultIfEmpty(0L)
                        .mapNotNull(published -> offline.alert(offline.effective(s), published))
                        .doOnNext(a -> log.warn("[wiki-offline] ALERT domain={} kind={}: no rebuild of the offline wiki "
                                        + "has worked for over {} hours (last good look: {}); readers keep the last good snapshot",
                                s.domain(), a.kind(), a.afterHours(), a.since() == null ? "never" : a.since()))
                        .flux())
                .count();
    }
}
