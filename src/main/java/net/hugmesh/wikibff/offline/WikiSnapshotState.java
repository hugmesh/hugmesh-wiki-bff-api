package net.hugmesh.wikibff.offline;

import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.relational.core.mapping.Table;

import java.time.Instant;

/**
 * One brand's row in {@code wiki_snapshot_state} (Liquibase changelog 009): the offline
 * wiki's schedule and requests, written by this service, and the snapshot job's last
 * results, written by the job ({@code snapshot/run_snapshots.py}). A brand with no row uses
 * the column defaults ({@link #defaults}).
 *
 * @param domain               the brand
 * @param nightly              whether the nightly build runs
 * @param nightlyHourUtc       the hour (UTC) of the nightly build, 0 to 23
 * @param afterPublishes       rebuild after this many publishes since the last attempt; null = off
 * @param keepSnapshots        snapshots kept on the volume, 1 to 10
 * @param rebuildRequestedAt   when an admin pressed Rebuild now; null once the job has run
 * @param rebuildRequestedBy   who pressed it
 * @param rollbackRequestedFile the kept snapshot an admin asked to serve again; null once done
 * @param rollbackRequestedAt  when that was asked
 * @param rollbackRequestedBy  who asked
 * @param lastAttemptAt        when the job last looked at this brand
 * @param lastOutcome          {@code built}, {@code unchanged}, {@code failed} or {@code rolled_back}
 * @param lastDurationMs       how long that attempt took
 * @param lastBuiltAt          when the last snapshot that passed its check was built
 * @param lastFile             that snapshot's file name
 * @param lastPages            its page count
 * @param lastAttachments      its attachment count
 * @param lastSizeBytes        its size
 * @param lastSha256           its checksum
 * @param lastFailureAt        when the job last failed for this brand
 * @param lastFailureReason    why, as the job reported it
 * @param currentFile          the snapshot readers are served now
 * @param snapshotsJson        the kept snapshots, as the job last listed them (a JSON array)
 * @param updatedAt            the row's last change
 * @param lastOkAt             the job's last look that did not fail (changelog 010, kept by a trigger)
 * @param scheduleSavedAt      when an admin last saved the schedule (changelog 011); null = the brand
 *                             follows the mesh's default schedule ({@link #withMeshDefaults})
 */
@Table("wiki_snapshot_state")
public record WikiSnapshotState(
        @Id @Column("domain") String domain,
        @Column("nightly") boolean nightly,
        @Column("nightly_hour_utc") int nightlyHourUtc,
        @Column("after_publishes") Integer afterPublishes,
        @Column("keep_snapshots") int keepSnapshots,
        @Column("rebuild_requested_at") Instant rebuildRequestedAt,
        @Column("rebuild_requested_by") String rebuildRequestedBy,
        @Column("rollback_requested_file") String rollbackRequestedFile,
        @Column("rollback_requested_at") Instant rollbackRequestedAt,
        @Column("rollback_requested_by") String rollbackRequestedBy,
        @Column("last_attempt_at") Instant lastAttemptAt,
        @Column("last_outcome") String lastOutcome,
        @Column("last_duration_ms") Long lastDurationMs,
        @Column("last_built_at") Instant lastBuiltAt,
        @Column("last_file") String lastFile,
        @Column("last_pages") Integer lastPages,
        @Column("last_attachments") Integer lastAttachments,
        @Column("last_size_bytes") Long lastSizeBytes,
        @Column("last_sha256") String lastSha256,
        @Column("last_failure_at") Instant lastFailureAt,
        @Column("last_failure_reason") String lastFailureReason,
        @Column("current_file") String currentFile,
        @Column("snapshots_json") String snapshotsJson,
        @Column("updated_at") Instant updatedAt,
        @Column("last_ok_at") Instant lastOkAt,
        @Column("schedule_saved_at") Instant scheduleSavedAt) {

    /** The nightly hour a brand with no row uses (the column default). */
    public static final int DEFAULT_HOUR_UTC = 3;
    /** Snapshots kept for a brand with no row (the column default, and the job's old default). */
    public static final int DEFAULT_KEEP = 3;

    /**
     * The values a brand with no row behaves as.
     *
     * @param domain the brand
     * @return a row holding only the column defaults
     */
    public static WikiSnapshotState defaults(String domain) {
        return new WikiSnapshotState(domain, true, DEFAULT_HOUR_UTC, null, DEFAULT_KEEP,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null);
    }

    /**
     * The row as the job and the console act on it: when no admin has saved this brand's
     * schedule, the mesh's defaults (set in the Studio, hugmesh-generator#1607) take the place of
     * the schedule columns, which then hold only the column defaults. The job's plan.sql applies
     * the same rule.
     *
     * @param hourUtc the mesh's default nightly hour, 0 to 23
     * @param keep    the mesh's default number of kept snapshots, 1 to 10
     * @return this row, or a copy with the mesh's schedule
     */
    public WikiSnapshotState withMeshDefaults(int hourUtc, int keep) {
        if (scheduleSavedAt != null) {
            return this;
        }
        return new WikiSnapshotState(domain, true, hourUtc, null, keep,
                rebuildRequestedAt, rebuildRequestedBy, rollbackRequestedFile, rollbackRequestedAt,
                rollbackRequestedBy, lastAttemptAt, lastOutcome, lastDurationMs, lastBuiltAt, lastFile,
                lastPages, lastAttachments, lastSizeBytes, lastSha256, lastFailureAt, lastFailureReason,
                currentFile, snapshotsJson, updatedAt, lastOkAt, null);
    }
}
