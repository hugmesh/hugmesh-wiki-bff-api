package net.hugmesh.wikibff.offline;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.r2dbc.test.autoconfigure.DataR2dbcTest;
import org.springframework.context.annotation.Import;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import net.hugmesh.commons.security.DomainRegistry;
import net.hugmesh.commons.testsupport.PostgresTestSupport;
import net.hugmesh.commons.web.ApiException;
import net.hugmesh.wikibff.security.PrincipalDomain;
import net.hugmesh.wikibff.support.TestDatabaseConfig;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * The offline wiki controls (hugmesh-generator#1607) against the real changelog on Postgres:
 * what the status shows, that each request lands in the brand's row (and only there), that a
 * scoped ADMIN can never act on another brand, and the nightly slot rule the console shows.
 */
@DataR2dbcTest
@Import(TestDatabaseConfig.class)
class WikiOfflineServiceTest extends PostgresTestSupport {

    @Autowired WikiSnapshotStateDataRepository states;
    @Autowired DatabaseClient db;

    private static final DomainRegistry MULTI = new DomainRegistry(
            "https://id.brandx.example",
            "https://id.brandx.example=brandx,https://id.brandy.example=brandy");

    /** 2026-12-30 12:00 UTC. */
    private static final Instant NOON = Instant.parse("2026-12-30T12:00:00Z");

    private static final AtomicInteger SEQ = new AtomicInteger();

    private WikiOfflineService service;

    @BeforeEach
    void setUp() {
        service = new WikiOfflineService(states, new PrincipalDomain(MULTI), Clock.fixed(NOON, ZoneOffset.UTC), 10);
        db.sql("DELETE FROM wiki_snapshot_state").then().block();
        db.sql("DELETE FROM wiki_page WHERE domain IN ('brandx', 'brandy')").then().block();
    }

    private static Authentication principal(String issuer, String subject, String... roles) {
        Jwt jwt = Jwt.withTokenValue("t").header("alg", "none")
                .issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(3600))
                .subject(subject).claim("iss", issuer).issuer(issuer)
                .claim("roles", List.of(roles)).build();
        List<GrantedAuthority> auths = new ArrayList<>();
        auths.add(new SimpleGrantedAuthority("ROLE_USER"));
        for (String r : roles) {
            auths.add(new SimpleGrantedAuthority("ROLE_" + r.toUpperCase()));
        }
        return new UsernamePasswordAuthenticationToken(jwt, "n/a", auths);
    }

    private static Authentication adminX() {
        return principal("https://id.brandx.example", "admin-x", "admin");
    }

    private static Authentication superadmin() {
        return principal("https://id.brandx.example", "root", "superadmin");
    }

    private void publish(String domain, String publishedAt) {
        int n = SEQ.incrementAndGet();
        db.sql("INSERT INTO wiki_page (domain, slug, title, content_markdown, content_html, author_subject, "
                        + "is_published, published_at, published_title, published_html) "
                        + "VALUES (:d, :s, 'T', 'md', '<p>x</p>', 'a', true, CAST(:at AS timestamp), 'T', '<p>x</p>')")
                .bind("d", domain).bind("s", "offline-" + n).bind("at", publishedAt)
                .then().block();
    }

    @Test
    void aBrandWithNoRowShowsTheDefaultsAndIsDueAtTodaysSlot() {
        WikiOfflineDto.Status s = service.status(adminX(), null).block();
        assertThat(s.domain()).isEqualTo("brandx");
        assertThat(s.readerPath()).isEqualTo("/wiki/offline/");
        assertThat(s.schedule()).isEqualTo(new WikiOfflineDto.Schedule(true, 3, null, 3, "mesh"));
        assertThat(s.lastBuild()).isNull();
        assertThat(s.lastAttempt()).isNull();
        // Never looked at: today's 03:00 slot is due and waiting for the job.
        assertThat(s.nextScheduledAt()).isEqualTo(Instant.parse("2026-12-30T03:00:00Z"));
        assertThat(s.jobCheckMinutes()).isEqualTo(10);
        assertThat(s.snapshots()).isEmpty();
    }

    // ── hugmesh-generator#1607 item 4: the mesh's default schedule and size cap (the Studio) ──

    private WikiOfflineService withMesh(int hour, int keep, long cap) {
        return new WikiOfflineService(states, new PrincipalDomain(MULTI), Clock.fixed(NOON, ZoneOffset.UTC), 10,
                null, 48, new WikiOfflineService.MeshDefaults(hour, keep, cap));
    }

    @Test
    void aBrandNoAdminHasSavedFollowsTheMeshsDefaultSchedule() {
        WikiOfflineService mesh = withMesh(22, 6, 5L << 30);
        WikiOfflineDto.Status s = mesh.status(adminX(), null).block();
        assertThat(s.schedule()).isEqualTo(new WikiOfflineDto.Schedule(true, 22, null, 6, "mesh"));
        // Never looked at: the latest 22:00 slot at or before noon on the 30th is the 29th's.
        assertThat(s.nextScheduledAt()).isEqualTo(Instant.parse("2026-12-29T22:00:00Z"));
        assertThat(s.sizeCapBytes()).isEqualTo(5L << 30);

        // The job's report and a Rebuild now create the row with the column defaults (3, 3):
        // that is not an admin's choice, so the mesh's schedule still applies.
        look("brandx", "2026-12-29T22:05:00Z", "built");
        mesh.requestRebuild(adminX(), null).block();
        s = mesh.status(adminX(), null).block();
        assertThat(s.schedule()).isEqualTo(new WikiOfflineDto.Schedule(true, 22, null, 6, "mesh"));
        assertThat(s.nextScheduledAt()).isEqualTo(Instant.parse("2026-12-30T22:00:00Z"));
    }

    @Test
    void anAdminsSavedScheduleWinsOverTheMeshsDefault() {
        WikiOfflineService mesh = withMesh(22, 6, 0);
        mesh.saveSchedule(adminX(), new WikiOfflineDto.ScheduleUpdate(true, 3, null, 3, null)).block();
        assertThat(states.findById("brandx").block().scheduleSavedAt()).isNotNull();
        WikiOfflineDto.Status s = mesh.status(adminX(), null).block();
        // Saved as 3 and 3, the same as the old column defaults: still the admin's choice.
        assertThat(s.schedule()).isEqualTo(new WikiOfflineDto.Schedule(true, 3, null, 3, "admin"));
        assertThat(s.nextScheduledAt()).isEqualTo(Instant.parse("2026-12-30T03:00:00Z"));
        assertThat(s.sizeCapBytes()).as("no cap").isNull();
    }

    @Test
    void meshDefaultsOutOfRangeReadAsTheOldOnes() {
        assertThat(new WikiOfflineService.MeshDefaults(24, 0, -1))
                .isEqualTo(new WikiOfflineService.MeshDefaults(3, 3, 0));
        assertThat(new WikiOfflineService.MeshDefaults(-1, 11, 7))
                .isEqualTo(new WikiOfflineService.MeshDefaults(3, 3, 7));
    }

    @Test
    void theWatchUsesTheMeshsScheduleForABrandNoAdminHasSaved() {
        // A row an admin never saved, holding nightly=false (as no release of this service writes):
        // the mesh's schedule is nightly, so a job that stopped looking is warned about.
        publish("brandx", "2026-12-20 08:00:00");
        db.sql("INSERT INTO wiki_snapshot_state (domain, nightly, last_attempt_at, last_outcome) "
                + "VALUES ('brandx', false, '2026-12-27T03:01:00Z', 'unchanged')").then().block();
        assertThat(new WikiOfflineWatch(states, withMesh(3, 3, 0)).check().block()).isEqualTo(1L);
    }

    @Test
    void anAdminsRequestsLandInTheirOwnBrandWhateverTheySend() {
        service.requestRebuild(adminX(), "brandy").block();
        assertThat(states.findById("brandx").block().rebuildRequestedAt()).isNotNull();
        assertThat(states.findById("brandx").block().rebuildRequestedBy()).isEqualTo("admin-x");
        assertThat(states.findById("brandy").blockOptional()).isEmpty();

        service.saveSchedule(adminX(), new WikiOfflineDto.ScheduleUpdate(false, 5, 20, 4, "brandy")).block();
        WikiSnapshotState x = states.findById("brandx").block();
        assertThat(x.nightly()).isFalse();
        assertThat(x.nightlyHourUtc()).isEqualTo(5);
        assertThat(x.afterPublishes()).isEqualTo(20);
        assertThat(x.keepSnapshots()).isEqualTo(4);
        assertThat(x.rebuildRequestedAt()).as("saving the schedule keeps a waiting rebuild").isNotNull();
        assertThat(states.findById("brandy").blockOptional()).isEmpty();
    }

    @Test
    void aSuperadminNamesTheBrandOrIsRefused() {
        service.requestRebuild(superadmin(), "brandy").block();
        assertThat(states.findById("brandy").block().rebuildRequestedAt()).isNotNull();
        assertThatThrownBy(() -> service.status(superadmin(), null).block()).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> service.status(superadmin(), "unknown.example").block())
                .isInstanceOf(ApiException.class);
    }

    @Test
    void theStatusShowsTheJobsResultsAndCountsPublishesSinceItsLastLook() {
        publish("brandx", "2026-12-29 08:00:00");
        publish("brandx", "2026-12-30 09:00:00");
        publish("brandx", "2026-12-30 10:00:00");
        publish("brandy", "2026-12-30 10:00:00");
        db.sql("INSERT INTO wiki_snapshot_state (domain, last_attempt_at, last_outcome, last_duration_ms, "
                        + "last_built_at, last_file, last_pages, last_attachments, last_size_bytes, last_sha256, "
                        + "current_file, snapshots_json) VALUES ('brandx', '2026-12-30T03:01:00Z', 'built', 900, "
                        + "'2026-12-30T03:01:00Z', 'brandx_wiki_20261230T030100Z.zim', 1, 0, 4096, :sha, "
                        + "'brandx_wiki_20261230T030100Z.zim', :list)")
                .bind("sha", "ab".repeat(32))
                .bind("list", "[{\"file\":\"brandx_wiki_20261229T030100Z.zim\",\"built_at\":\"2026-12-29T03:01:00Z\","
                        + "\"pages\":1,\"size_bytes\":4000},{\"file\":\"brandx_wiki_20261230T030100Z.zim\","
                        + "\"built_at\":\"2026-12-30T03:01:00Z\",\"pages\":1,\"size_bytes\":4096},"
                        + "{\"file\":\"../etc/passwd\"}]")
                .then().block();

        WikiOfflineDto.Status s = service.status(adminX(), null).block();
        assertThat(s.publishedPages()).isEqualTo(3);
        assertThat(s.publishesSinceAttempt()).isEqualTo(2);
        assertThat(s.lastBuild().file()).isEqualTo("brandx_wiki_20261230T030100Z.zim");
        assertThat(s.lastBuild().sizeBytes()).isEqualTo(4096L);
        assertThat(s.lastAttempt().outcome()).isEqualTo("built");
        // Looked at after today's slot: the next one is tomorrow's.
        assertThat(s.nextScheduledAt()).isEqualTo(Instant.parse("2026-12-31T03:00:00Z"));
        // Newest first; the entry that is not a snapshot name is dropped.
        assertThat(s.snapshots()).extracting(WikiOfflineDto.Snapshot::file)
                .containsExactly("brandx_wiki_20261230T030100Z.zim", "brandx_wiki_20261229T030100Z.zim");
        assertThat(s.snapshots().get(0).current()).isTrue();
        assertThat(s.snapshots().get(1).builtAt()).isEqualTo(Instant.parse("2026-12-29T03:01:00Z"));
    }

    @Test
    void aRollbackMustNameAKeptSnapshotThatIsNotTheCurrentOne() {
        db.sql("INSERT INTO wiki_snapshot_state (domain, current_file, snapshots_json) VALUES ('brandx', "
                        + "'brandx_wiki_20261230T030100Z.zim', :list)")
                .bind("list", "[{\"file\":\"brandx_wiki_20261229T030100Z.zim\"},"
                        + "{\"file\":\"brandx_wiki_20261230T030100Z.zim\"}]")
                .then().block();

        assertThatThrownBy(() -> service.requestRollback(adminX(),
                new WikiOfflineDto.RollbackRequest("brandx_wiki_20261201T030100Z.zim", null)).block())
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> service.requestRollback(adminX(),
                new WikiOfflineDto.RollbackRequest("brandx_wiki_20261230T030100Z.zim", null)).block())
                .isInstanceOf(ApiException.class);

        WikiOfflineDto.Status s = service.requestRollback(adminX(),
                new WikiOfflineDto.RollbackRequest("brandx_wiki_20261229T030100Z.zim", null)).block();
        assertThat(s.rollbackRequestedFile()).isEqualTo("brandx_wiki_20261229T030100Z.zim");
        assertThat(states.findById("brandx").block().rollbackRequestedBy()).isEqualTo("admin-x");
    }

    @Test
    void theNightlySlotRuleMatchesTheJob() {
        WikiSnapshotState off = new WikiSnapshotState("brandx", false, 3, null, 3, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, NOON);
        assertThat(service.nextScheduled(off)).isNull();

        WikiSnapshotState late = new WikiSnapshotState("brandx", true, 22, null, 3, null, null, null, null, null,
                Instant.parse("2026-12-29T22:05:00Z"), null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, NOON);
        // 22:00 has not come yet today; yesterday's was looked at, so today's is next.
        assertThat(service.nextScheduled(late)).isEqualTo(Instant.parse("2026-12-30T22:00:00Z"));

        WikiSnapshotState missed = new WikiSnapshotState("brandx", true, 22, null, 3, null, null, null, null, null,
                Instant.parse("2026-12-29T21:00:00Z"), null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, NOON);
        // Yesterday's 22:00 came after the last look: it is due now.
        assertThat(service.nextScheduled(missed)).isEqualTo(Instant.parse("2026-12-29T22:00:00Z"));
    }

    // ── hugmesh-generator#1607 items 3, 5 and 6: reader health, download, the stale warning ──

    private void look(String domain, String at, String outcome) {
        db.sql("INSERT INTO wiki_snapshot_state AS s (domain, last_attempt_at, last_outcome) "
                        + "VALUES (:d, CAST(:at AS timestamptz), :o) ON CONFLICT (domain) DO UPDATE SET "
                        + "last_attempt_at = EXCLUDED.last_attempt_at, last_outcome = EXCLUDED.last_outcome")
                .bind("d", domain).bind("at", at).bind("o", outcome).then().block();
    }

    @Test
    void theTriggerKeepsTheLastLookThatDidNotFail() {
        look("brandx", "2026-12-28T03:01:00Z", "built");
        assertThat(states.findById("brandx").block().lastOkAt()).isEqualTo(Instant.parse("2026-12-28T03:01:00Z"));
        look("brandx", "2026-12-29T03:01:00Z", "unchanged");
        assertThat(states.findById("brandx").block().lastOkAt()).isEqualTo(Instant.parse("2026-12-29T03:01:00Z"));
        look("brandx", "2026-12-30T03:01:00Z", "failed");
        assertThat(states.findById("brandx").block().lastOkAt())
                .as("a failed look keeps the last good one").isEqualTo(Instant.parse("2026-12-29T03:01:00Z"));
        service.requestRebuild(adminX(), null).block();
        service.saveSchedule(adminX(), new WikiOfflineDto.ScheduleUpdate(true, 4, null, 3, null)).block();
        assertThat(states.findById("brandx").block().lastOkAt())
                .as("this service's own writes never move it").isEqualTo(Instant.parse("2026-12-29T03:01:00Z"));
        look("brandx", "2026-12-30T11:00:00Z", "rolled_back");
        assertThat(states.findById("brandx").block().lastOkAt()).isEqualTo(Instant.parse("2026-12-30T11:00:00Z"));
    }

    @Test
    void theStatusNamesTheDownloadAndSaysTheReaderWasNotAskedWhenNoAddressIsSet() {
        WikiOfflineDto.Status s = service.status(adminX(), null).block();
        assertThat(s.downloadPath()).isEqualTo("/wiki/offline/download");
        assertThat(s.reader()).isEqualTo(new WikiOfflineDto.Reader("not_checked", null));
        assertThat(s.alert()).isNull();
    }

    @Test
    void theStatusCarriesWhatTheReaderSaid() {
        WikiReaderHealth said = new WikiReaderHealth(null, java.time.Duration.ofSeconds(1), Clock.fixed(NOON, ZoneOffset.UTC)) {
            @Override
            public reactor.core.publisher.Mono<WikiOfflineDto.Reader> check(String brand) {
                return reactor.core.publisher.Mono.just(new WikiOfflineDto.Reader("serving:" + brand, NOON));
            }
        };
        WikiOfflineService withReader = new WikiOfflineService(states, new PrincipalDomain(MULTI),
                Clock.fixed(NOON, ZoneOffset.UTC), 10, said, 48);
        assertThat(withReader.status(adminX(), null).block().reader())
                .isEqualTo(new WikiOfflineDto.Reader("serving:brandx", NOON));
    }

    @Test
    void aBrandWhoseRebuildsHaveFailedForOverTheLimitIsWarnedAbout() {
        publish("brandx", "2026-12-20 08:00:00");
        look("brandx", "2026-12-28T03:01:00Z", "built");        // 57 hours before noon on the 30th
        look("brandx", "2026-12-30T03:01:00Z", "failed");
        WikiOfflineDto.Status s = service.status(adminX(), null).block();
        assertThat(s.lastOkAt()).isEqualTo(Instant.parse("2026-12-28T03:01:00Z"));
        assertThat(s.alert()).isEqualTo(new WikiOfflineDto.Alert("failing", Instant.parse("2026-12-28T03:01:00Z"), 48));

        look("brandx", "2026-12-30T11:00:00Z", "unchanged");
        assertThat(service.status(adminX(), null).block().alert()).as("a good look clears it").isNull();
    }

    @Test
    void oneFailureInsideTheLimitIsNotWarnedAbout() {
        publish("brandx", "2026-12-20 08:00:00");
        look("brandx", "2026-12-29T03:01:00Z", "built");        // 33 hours before
        look("brandx", "2026-12-30T03:01:00Z", "failed");
        assertThat(service.status(adminX(), null).block().alert()).isNull();
    }

    @Test
    void aJobThatStoppedLookingIsWarnedAboutOnlyWhileTheNightlyBuildIsOn() {
        publish("brandx", "2026-12-20 08:00:00");
        look("brandx", "2026-12-27T03:01:00Z", "unchanged");    // three days without a look
        assertThat(service.status(adminX(), null).block().alert())
                .isEqualTo(new WikiOfflineDto.Alert("not_running", Instant.parse("2026-12-27T03:01:00Z"), 48));
        service.saveSchedule(adminX(), new WikiOfflineDto.ScheduleUpdate(false, 3, null, 3, null)).block();
        assertThat(service.status(adminX(), null).block().alert()).as("nightly off: no look is expected").isNull();
    }

    @Test
    void noWarningBeforeTheFirstLookOrWithoutPublishedPages() {
        assertThat(service.status(adminX(), null).block().alert()).as("never looked at").isNull();
        look("brandx", "2026-12-25T03:01:00Z", "failed");
        assertThat(service.status(adminX(), null).block().alert()).as("nothing published").isNull();
        publish("brandx", "2026-12-20 08:00:00");
        assertThat(service.status(adminX(), null).block().alert())
                .as("never worked, and the last look failed")
                .isEqualTo(new WikiOfflineDto.Alert("failing", null, 48));
    }

    @Test
    void theWatchCountsTheBrandsItWarnsAbout() {
        publish("brandx", "2026-12-20 08:00:00");
        publish("brandy", "2026-12-20 08:00:00");
        look("brandx", "2026-12-26T03:01:00Z", "failed");
        look("brandy", "2026-12-30T03:01:00Z", "built");
        assertThat(new WikiOfflineWatch(states, service).check().block()).isEqualTo(1L);
    }
}
