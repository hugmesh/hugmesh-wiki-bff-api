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
        assertThat(s.schedule()).isEqualTo(new WikiOfflineDto.Schedule(true, 3, null, 3));
        assertThat(s.lastBuild()).isNull();
        assertThat(s.lastAttempt()).isNull();
        // Never looked at: today's 03:00 slot is due and waiting for the job.
        assertThat(s.nextScheduledAt()).isEqualTo(Instant.parse("2026-12-30T03:00:00Z"));
        assertThat(s.jobCheckMinutes()).isEqualTo(10);
        assertThat(s.snapshots()).isEmpty();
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
                null, null, null, null, null, null, null, null, null, null, null, null, null, null);
        assertThat(service.nextScheduled(off)).isNull();

        WikiSnapshotState late = new WikiSnapshotState("brandx", true, 22, null, 3, null, null, null, null, null,
                Instant.parse("2026-12-29T22:05:00Z"), null, null, null, null, null, null, null, null, null, null,
                null, null, null);
        // 22:00 has not come yet today; yesterday's was looked at, so today's is next.
        assertThat(service.nextScheduled(late)).isEqualTo(Instant.parse("2026-12-30T22:00:00Z"));

        WikiSnapshotState missed = new WikiSnapshotState("brandx", true, 22, null, 3, null, null, null, null, null,
                Instant.parse("2026-12-29T21:00:00Z"), null, null, null, null, null, null, null, null, null, null,
                null, null, null);
        // Yesterday's 22:00 came after the last look: it is due now.
        assertThat(service.nextScheduled(missed)).isEqualTo(Instant.parse("2026-12-29T22:00:00Z"));
    }
}
