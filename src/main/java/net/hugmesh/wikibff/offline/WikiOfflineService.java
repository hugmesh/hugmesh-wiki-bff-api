package net.hugmesh.wikibff.offline;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;
import net.hugmesh.commons.security.DomainRegistry;
import net.hugmesh.commons.web.ApiException;
import net.hugmesh.wikibff.security.PrincipalDomain;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The offline wiki's controls (hugmesh-generator#1607): what the admin console's wiki page
 * shows, and the three things it can change (Rebuild now, the schedule and retention, and
 * rolling back to a kept snapshot).
 *
 * <p>This service only writes requests and settings into {@code wiki_snapshot_state}. The
 * snapshot job (snapshot/run_snapshots.py), which runs every few minutes, reads them, acts,
 * and writes its results back. Nothing here starts a Job or touches the snapshot volume.
 *
 * <p><b>Which brand.</b> A scoped ADMIN always gets their own brand; a {@code targetDomain}
 * they send is ignored. A SUPERADMIN names a brand the deployment configures; with one
 * configured brand it may be left out; with none configured every principal is
 * {@code default}. This is the same rule as the access overlay's writes.
 */
@Service
public class WikiOfflineService {

    private static final Logger log = LoggerFactory.getLogger(WikiOfflineService.class);

    /** Where members read the offline copy on their brand's domain (the fe-gateway route). */
    public static final String READER_PATH = "/wiki/offline/";

    /** Where members download it as one file (the reader's own address, behind the same route). */
    public static final String DOWNLOAD_PATH = "/wiki/offline/download";

    /** The default limit past which the console warns that no rebuild has worked. */
    public static final int DEFAULT_ALERT_AFTER_HOURS = 48;

    private static final Pattern SNAPSHOT_FILE = Pattern.compile(WikiOfflineDto.SNAPSHOT_FILE_PATTERN);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final TypeReference<List<Map<String, Object>>> LIST_OF_MAPS = new TypeReference<>() { };

    private final WikiSnapshotStateDataRepository states;
    private final PrincipalDomain principalDomain;
    private final Clock clock;
    private final int jobCheckMinutes;
    private final WikiReaderHealth reader;
    private final int alertAfterHours;
    private final MeshDefaults mesh;

    /**
     * The mesh's defaults (hugmesh-generator#1607, set in the Studio): the schedule a brand
     * follows until an admin saves its own, and the snapshots volume's size cap. The snapshot
     * job gets the same three values (WIKI_SNAPSHOT_DEFAULT_HOUR, WIKI_SNAPSHOT_KEEP,
     * WIKI_SNAPSHOT_MAX_BYTES); a value out of range reads as the old default, as in the job.
     *
     * @param hourUtc  the default nightly hour, 0 to 23
     * @param keep     the default number of kept snapshots, 1 to 10
     * @param capBytes the size cap; 0 or less = none
     */
    record MeshDefaults(int hourUtc, int keep, long capBytes) {
        static final MeshDefaults OLD = new MeshDefaults(WikiSnapshotState.DEFAULT_HOUR_UTC,
                WikiSnapshotState.DEFAULT_KEEP, 0);

        MeshDefaults {
            hourUtc = hourUtc >= 0 && hourUtc <= 23 ? hourUtc : WikiSnapshotState.DEFAULT_HOUR_UTC;
            keep = keep >= 1 && keep <= 10 ? keep : WikiSnapshotState.DEFAULT_KEEP;
            capBytes = Math.max(0, capBytes);
        }
    }

    @Autowired
    public WikiOfflineService(WikiSnapshotStateDataRepository states, PrincipalDomain principalDomain,
                              @Value("${app.wiki.offline.job-check-minutes:10}") int jobCheckMinutes,
                              WikiReaderHealth reader,
                              @Value("${app.wiki.offline.alert-after-hours:48}") int alertAfterHours,
                              @Value("${app.wiki.offline.default-nightly-hour-utc:3}") int defaultHourUtc,
                              @Value("${app.wiki.offline.default-keep:3}") int defaultKeep,
                              @Value("${app.wiki.offline.size-cap-bytes:0}") long sizeCapBytes) {
        this(states, principalDomain, Clock.systemUTC(), jobCheckMinutes, reader, alertAfterHours,
                new MeshDefaults(defaultHourUtc, defaultKeep, sizeCapBytes));
    }

    WikiOfflineService(WikiSnapshotStateDataRepository states, PrincipalDomain principalDomain,
                       Clock clock, int jobCheckMinutes) {
        this(states, principalDomain, clock, jobCheckMinutes, null, DEFAULT_ALERT_AFTER_HOURS);
    }

    WikiOfflineService(WikiSnapshotStateDataRepository states, PrincipalDomain principalDomain,
                       Clock clock, int jobCheckMinutes, WikiReaderHealth reader, int alertAfterHours) {
        this(states, principalDomain, clock, jobCheckMinutes, reader, alertAfterHours, MeshDefaults.OLD);
    }

    WikiOfflineService(WikiSnapshotStateDataRepository states, PrincipalDomain principalDomain,
                       Clock clock, int jobCheckMinutes, WikiReaderHealth reader, int alertAfterHours,
                       MeshDefaults mesh) {
        this.mesh = mesh == null ? MeshDefaults.OLD : mesh;
        this.states = states;
        this.principalDomain = principalDomain;
        this.clock = clock;
        this.jobCheckMinutes = jobCheckMinutes;
        this.reader = reader;
        this.alertAfterHours = Math.max(1, alertAfterHours);
    }

    /**
     * The brand's offline wiki as it stands.
     *
     * @param auth         the caller
     * @param targetDomain SUPERADMIN only: the brand
     * @return the status
     */
    public Mono<WikiOfflineDto.Status> status(Authentication auth, String targetDomain) {
        return brandOf(auth, targetDomain).flatMap(domain -> states.findById(domain)
                .defaultIfEmpty(WikiSnapshotState.defaults(domain))
                .map(this::effective)
                .flatMap(state -> Mono.zip(
                                states.countPublished(domain).defaultIfEmpty(0L),
                                states.countPublishesSince(domain, since(state.lastAttemptAt())).defaultIfEmpty(0L),
                                readerOf(domain))
                        .map(t -> toStatus(state, t.getT1(), t.getT2(), t.getT3()))));
    }

    /**
     * Press Rebuild now. The job builds the brand on its next run, or reports it unchanged
     * when nothing was published since the snapshot readers have.
     *
     * @param auth         the caller
     * @param targetDomain SUPERADMIN only: the brand
     * @return the status after the request
     */
    public Mono<WikiOfflineDto.Status> requestRebuild(Authentication auth, String targetDomain) {
        String by = PrincipalDomain.resolveSubject(auth, "@system");
        return brandOf(auth, targetDomain)
                .flatMap(domain -> states.requestRebuild(domain, by)
                        .doOnNext(n -> log.info("[wiki-offline] rebuild requested (domain={}, by={})", domain, by))
                        .then(status(auth, domain)));
    }

    /**
     * Save the schedule and retention.
     *
     * @param auth the caller
     * @param body the new settings
     * @return the status after the change
     */
    public Mono<WikiOfflineDto.Status> saveSchedule(Authentication auth, WikiOfflineDto.ScheduleUpdate body) {
        return brandOf(auth, body.targetDomain())
                .flatMap(domain -> states.saveSchedule(domain, body.nightly(), body.nightlyHourUtc(),
                                body.afterPublishes(), body.keepSnapshots())
                        .doOnNext(n -> log.info("[wiki-offline] schedule saved (domain={}, nightly={}, hour={}, "
                                        + "afterPublishes={}, keep={})", domain, body.nightly(),
                                body.nightlyHourUtc(), body.afterPublishes(), body.keepSnapshots()))
                        .then(status(auth, domain)));
    }

    /**
     * Ask the job to serve a kept snapshot again. The file must be one the job last listed
     * for this brand, so a typo is a 400 here rather than a silent no-op on the volume.
     *
     * @param auth the caller
     * @param body the snapshot to serve
     * @return the status after the request
     */
    public Mono<WikiOfflineDto.Status> requestRollback(Authentication auth, WikiOfflineDto.RollbackRequest body) {
        String by = PrincipalDomain.resolveSubject(auth, "@system");
        return brandOf(auth, body.targetDomain()).flatMap(domain -> states.findById(domain)
                .defaultIfEmpty(WikiSnapshotState.defaults(domain))
                .flatMap(state -> checkRollback(state, body.file()))
                .then(states.requestRollback(domain, body.file(), by))
                .doOnNext(n -> log.info("[wiki-offline] roll-back requested (domain={}, file={}, by={})",
                        domain, body.file(), by))
                .then(status(auth, domain)));
    }

    /** Refuses a roll-back to a file that is not a kept, non-current snapshot of this brand. */
    private static Mono<Void> checkRollback(WikiSnapshotState state, String file) {
        WikiOfflineDto.Snapshot target = snapshots(state).stream()
                .filter(s -> s.file().equals(file))
                .findFirst().orElse(null);
        if (target == null || !file.startsWith(state.domain() + "_wiki_")) {
            return Mono.error(ApiException.badRequest("that snapshot is not one of this brand's kept snapshots"));
        }
        if (target.current()) {
            return Mono.error(ApiException.conflict("readers are already served that snapshot"));
        }
        return Mono.empty();
    }

    // ── helpers ─────────────────────────────────────────────────────────

    WikiOfflineDto.Status toStatus(WikiSnapshotState s, long published, long publishesSince) {
        return toStatus(s, published, publishesSince, new WikiOfflineDto.Reader("not_checked", null));
    }

    /** The row as the job acts on it: the mesh's default schedule until an admin saves one. */
    WikiSnapshotState effective(WikiSnapshotState s) {
        return s.withMeshDefaults(mesh.hourUtc(), mesh.keep());
    }

    WikiOfflineDto.Status toStatus(WikiSnapshotState s, long published, long publishesSince,
                                   WikiOfflineDto.Reader readerSaid) {
        WikiOfflineDto.Build build = s.lastBuiltAt() == null ? null
                : new WikiOfflineDto.Build(s.lastBuiltAt(), s.lastFile(), s.lastPages(), s.lastAttachments(),
                        s.lastSizeBytes(), s.lastSha256());
        WikiOfflineDto.Attempt attempt = s.lastAttemptAt() == null ? null
                : new WikiOfflineDto.Attempt(s.lastAttemptAt(), s.lastOutcome(), s.lastDurationMs());
        WikiOfflineDto.Failure failure = s.lastFailureAt() == null ? null
                : new WikiOfflineDto.Failure(s.lastFailureAt(), s.lastFailureReason());
        WikiOfflineDto.Schedule schedule = new WikiOfflineDto.Schedule(
                s.nightly(), s.nightlyHourUtc(), s.afterPublishes(), s.keepSnapshots(),
                s.scheduleSavedAt() == null ? WikiOfflineDto.SCHEDULE_FROM_MESH : WikiOfflineDto.SCHEDULE_FROM_ADMIN);
        return new WikiOfflineDto.Status(s.domain(), READER_PATH, published, build, s.currentFile(),
                attempt, failure, schedule, nextScheduled(s), publishesSince,
                s.rebuildRequestedAt(), s.rollbackRequestedFile(), snapshots(s), jobCheckMinutes,
                DOWNLOAD_PATH, readerSaid, s.lastOkAt(), alert(s, published),
                mesh.capBytes() > 0 ? mesh.capBytes() : null);
    }

    /** The reader's word on the brand; not asked when no reader health address is set. */
    private Mono<WikiOfflineDto.Reader> readerOf(String domain) {
        return reader == null ? Mono.just(new WikiOfflineDto.Reader("not_checked", null)) : reader.check(domain);
    }

    /**
     * The warning that no rebuild has worked for a while (hugmesh-generator#1607, item 6), or
     * null. Only a brand with published pages can need a snapshot. It shows when:
     * <ul>
     *   <li>the job's last look failed, and no look has worked for longer than the limit (or
     *       none ever has): {@code failing};</li>
     *   <li>the nightly build is on, and the job has not had a good look at the brand for longer
     *       than the limit, so it has stopped running: {@code not_running}. A brand whose nightly
     *       build is off may rightly go unlooked-at, so it gets this one only when it fails.</li>
     * </ul>
     * A brand the job has never looked at gets no warning: the job has not had its first night.
     */
    WikiOfflineDto.Alert alert(WikiSnapshotState s, long published) {
        if (published <= 0 || s.lastAttemptAt() == null) {
            return null;
        }
        Instant cutoff = clock.instant().minus(java.time.Duration.ofHours(alertAfterHours));
        Instant ok = s.lastOkAt();
        boolean oldOk = ok == null || ok.isBefore(cutoff);
        if ("failed".equals(s.lastOutcome()) && oldOk) {
            return new WikiOfflineDto.Alert("failing", ok, alertAfterHours);
        }
        if (s.nightly() && ok != null && oldOk && s.lastAttemptAt().isBefore(cutoff)) {
            return new WikiOfflineDto.Alert("not_running", ok, alertAfterHours);
        }
        return null;
    }

    /** The limit, in hours, past which a brand's offline copy is warned about. */
    int alertAfterHours() {
        return alertAfterHours;
    }

    /**
     * The nightly build's slot the job will act on next: the latest slot at or before now when
     * the job has not looked at the brand since it (due, waiting for the job's next run),
     * otherwise the next slot after now. The same rule as the job's plan.sql.
     */
    Instant nextScheduled(WikiSnapshotState s) {
        if (!s.nightly()) {
            return null;
        }
        ZonedDateTime now = ZonedDateTime.now(clock).withZoneSameInstant(ZoneOffset.UTC);
        ZonedDateTime slot = now.truncatedTo(ChronoUnit.DAYS).withHour(s.nightlyHourUtc());
        if (slot.isAfter(now)) {
            slot = slot.minusDays(1);
        }
        Instant latest = slot.toInstant();
        if (s.lastAttemptAt() == null || s.lastAttemptAt().isBefore(latest)) {
            return latest;
        }
        return slot.plusDays(1).toInstant();
    }

    /** The kept snapshots the job last listed, newest first; a malformed list reads as none. */
    static List<WikiOfflineDto.Snapshot> snapshots(WikiSnapshotState s) {
        if (s.snapshotsJson() == null || s.snapshotsJson().isBlank()) {
            return List.of();
        }
        List<Map<String, Object>> raw;
        try {
            raw = JSON.readValue(s.snapshotsJson(), LIST_OF_MAPS);
        } catch (IOException e) {
            log.warn("[wiki-offline] the snapshot list for {} is not readable: {}", s.domain(), e.getMessage());
            return List.of();
        }
        List<WikiOfflineDto.Snapshot> out = new ArrayList<>();
        for (Map<String, Object> m : raw) {
            Object file = m.get("file");
            if (!(file instanceof String name) || !SNAPSHOT_FILE.matcher(name).matches()) {
                continue;
            }
            out.add(new WikiOfflineDto.Snapshot(name, instant(m.get("built_at")), integer(m.get("pages")),
                    longValue(m.get("size_bytes")), name.equals(s.currentFile())));
        }
        out.sort((a, b) -> b.file().compareTo(a.file()));
        return out;
    }

    private static OffsetDateTime since(Instant lastAttempt) {
        return (lastAttempt == null ? Instant.EPOCH : lastAttempt).atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(Object v) {
        if (v instanceof String str) {
            try {
                return Instant.parse(str);
            } catch (RuntimeException e) {
                return null;
            }
        }
        return null;
    }

    private static Integer integer(Object v) {
        return v instanceof Number n ? n.intValue() : null;
    }

    private static Long longValue(Object v) {
        return v instanceof Number n ? n.longValue() : null;
    }

    /**
     * The brand a request acts on. A scoped ADMIN: their own, whatever they sent. A
     * SUPERADMIN: as described on the class.
     */
    Mono<String> brandOf(Authentication auth, String targetDomain) {
        String scope = principalDomain.resolveScope(auth, DomainRegistry.DEFAULT_DOMAIN);
        if (scope != null) {
            return Mono.just(scope);
        }
        if (!principalDomain.isMultiIssuer()) {
            String sole = principalDomain.soleConfiguredBrand();
            if (sole == null) {
                return Mono.just(DomainRegistry.DEFAULT_DOMAIN);
            }
            if (targetDomain == null || targetDomain.isBlank() || sole.equals(targetDomain)) {
                return Mono.just(sole);
            }
            return Mono.error(ApiException.badRequest(
                    "this deployment has one brand, '" + sole + "'; leave targetDomain unset to use it"));
        }
        String resolved = principalDomain.resolveKnownDomain(targetDomain);
        return resolved != null
                ? Mono.just(resolved)
                : Mono.error(ApiException.badRequest("a SUPERADMIN must name a known brand in targetDomain"));
    }
}
