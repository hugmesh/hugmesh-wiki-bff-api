package net.hugmesh.wikibff.offline;

import org.springframework.data.r2dbc.repository.Modifying;
import org.springframework.data.r2dbc.repository.Query;
import org.springframework.data.r2dbc.repository.R2dbcRepository;
import org.springframework.data.repository.query.Param;
import reactor.core.publisher.Mono;

import java.time.OffsetDateTime;

/**
 * Spring Data R2DBC store for {@code wiki_snapshot_state} (changelog 009). The read is the
 * derived {@code findById}. Every write is an upsert on the brand, because a brand has no row
 * until someone first changes one of its settings; each one sets only the columns this
 * service owns and never a {@code last_*} column, which belong to the snapshot job.
 */
public interface WikiSnapshotStateDataRepository extends R2dbcRepository<WikiSnapshotState, String> {

    /** Press Rebuild now: stamp the request; the job clears it once it has run. */
    String REQUEST_REBUILD = """
            INSERT INTO wiki_snapshot_state (domain, rebuild_requested_at, rebuild_requested_by, updated_at) \
            VALUES (:domain, now(), :by, now()) \
            ON CONFLICT (domain) DO UPDATE SET rebuild_requested_at = now(), \
            rebuild_requested_by = EXCLUDED.rebuild_requested_by, updated_at = now()""";

    /**
     * Save the schedule and retention. Stamps {@code schedule_saved_at} (changelog 011): from
     * then on the brand follows these values, not the mesh's defaults.
     */
    String SAVE_SCHEDULE = """
            INSERT INTO wiki_snapshot_state (domain, nightly, nightly_hour_utc, after_publishes, keep_snapshots, \
            schedule_saved_at, updated_at) \
            VALUES (:domain, :nightly, :hour, :after, :keep, now(), now()) \
            ON CONFLICT (domain) DO UPDATE SET nightly = EXCLUDED.nightly, \
            nightly_hour_utc = EXCLUDED.nightly_hour_utc, after_publishes = EXCLUDED.after_publishes, \
            keep_snapshots = EXCLUDED.keep_snapshots, schedule_saved_at = now(), updated_at = now()""";

    /** Ask the job to serve a kept snapshot again; it clears the request once it has acted. */
    String REQUEST_ROLLBACK = """
            INSERT INTO wiki_snapshot_state (domain, rollback_requested_file, rollback_requested_at, rollback_requested_by, updated_at) \
            VALUES (:domain, :file, now(), :by, now()) \
            ON CONFLICT (domain) DO UPDATE SET rollback_requested_file = EXCLUDED.rollback_requested_file, \
            rollback_requested_at = now(), rollback_requested_by = EXCLUDED.rollback_requested_by, updated_at = now()""";

    /** Publishes in a brand after a point in time: the "rebuild after N publishes" count. */
    String COUNT_PUBLISHES_SINCE = """
            SELECT count(*) FROM wiki_page \
            WHERE domain = :domain AND is_published AND published_html IS NOT NULL \
            AND published_at > :since""";

    /** Published pages in a brand (what the next snapshot would hold). */
    String COUNT_PUBLISHED = """
            SELECT count(*) FROM wiki_page \
            WHERE domain = :domain AND is_published AND published_html IS NOT NULL""";

    @Modifying
    @Query(REQUEST_REBUILD)
    Mono<Long> requestRebuild(@Param("domain") String domain, @Param("by") String by);

    @Modifying
    @Query(SAVE_SCHEDULE)
    Mono<Long> saveSchedule(@Param("domain") String domain, @Param("nightly") boolean nightly,
                            @Param("hour") int hour, @Param("after") Integer afterPublishes,
                            @Param("keep") int keep);

    @Modifying
    @Query(REQUEST_ROLLBACK)
    Mono<Long> requestRollback(@Param("domain") String domain, @Param("file") String file,
                               @Param("by") String by);

    @Query(COUNT_PUBLISHES_SINCE)
    Mono<Long> countPublishesSince(@Param("domain") String domain, @Param("since") OffsetDateTime since);

    @Query(COUNT_PUBLISHED)
    Mono<Long> countPublished(@Param("domain") String domain);
}
