package net.hugmesh.wikibff.offline;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

import java.time.Instant;
import java.util.List;

/**
 * The wire shapes of the offline wiki controls ({@code /bff/wiki/admin/offline/**}).
 */
public final class WikiOfflineDto {

    private WikiOfflineDto() {
    }

    /** A snapshot file name as the job writes it: {@code <brand>_wiki_<YYYYMMDDTHHMMSSZ>.zim}. */
    public static final String SNAPSHOT_FILE_PATTERN = "^[a-z0-9][a-z0-9.-]{0,62}_wiki_[0-9]{8}T[0-9]{6}Z\\.zim$";

    /**
     * One brand's offline wiki, as the admin console shows it.
     *
     * @param domain                 the brand
     * @param readerPath             where members read the offline copy on the brand's domain
     * @param publishedPages         published pages now (what the next snapshot would hold)
     * @param lastBuild              the last snapshot that passed its check; null before the first
     * @param currentFile            the snapshot readers are served now; null before the first
     * @param lastAttempt            the job's last look at this brand; null before the first
     * @param lastFailure            the job's last failure for this brand; null if none
     * @param schedule               the schedule and retention
     * @param nextScheduledAt        the next nightly build; in the past when it is due and waiting
     *                               for the job's next run; null when the nightly build is off
     * @param publishesSinceAttempt  publishes since the job last looked at this brand
     * @param rebuildRequestedAt     a pending Rebuild now; null when none is waiting
     * @param rollbackRequestedFile  a pending roll-back; null when none is waiting
     * @param snapshots              the kept snapshots, newest first, as the job last listed them
     * @param jobCheckMinutes        how often the job looks for work, so the console can say
     *                               when a request will be picked up
     * @param downloadPath           where members download the offline copy as one file, on the
     *                               brand's domain (behind the same gateway check as the reader)
     * @param reader                 what the reader said about this brand just now
     * @param lastOkAt               the job's last look at this brand that did not fail; null
     *                               before the first
     * @param alert                  the warning the console shows when no rebuild has worked for
     *                               a while; null when all is well
     * @param sizeCapBytes           the snapshots volume's size cap, set in the Studio: the job
     *                               refuses a snapshot that would take the volume (every brand's
     *                               snapshots together) past it; null when there is none
     */
    public record Status(String domain, String readerPath, long publishedPages, Build lastBuild,
                         String currentFile, Attempt lastAttempt, Failure lastFailure,
                         Schedule schedule, Instant nextScheduledAt, long publishesSinceAttempt,
                         Instant rebuildRequestedAt, String rollbackRequestedFile,
                         List<Snapshot> snapshots, int jobCheckMinutes, String downloadPath,
                         Reader reader, Instant lastOkAt, Alert alert, Long sizeCapBytes) {
        /** Copies the list in, so the record cannot be changed through the caller's list. */
        public Status {
            snapshots = snapshots == null ? List.of() : List.copyOf(snapshots);
        }

        @Override
        public List<Snapshot> snapshots() {
            return List.copyOf(snapshots);
        }
    }

    /**
     * The reader's word on the brand.
     *
     * @param state     {@code serving}, {@code not_built}, {@code down}, {@code unknown_brand},
     *                  {@code not_running}, {@code unreachable} or {@code not_checked}
     * @param checkedAt when it was asked; null when it was not
     */
    public record Reader(String state, Instant checkedAt) {
    }

    /**
     * No rebuild has worked for a while.
     *
     * @param kind       {@code failing}: every look since {@code lastOkAt} failed (or none has
     *                   ever worked); {@code not_running}: the job has not looked at the brand
     *                   since {@code lastOkAt} although the nightly build is on
     * @param since      the last look that worked; null when none ever has
     * @param afterHours the limit, in hours, past which this warning shows
     */
    public record Alert(String kind, Instant since, int afterHours) {
    }

    /**
     * A built snapshot.
     *
     * @param builtAt     when it was built
     * @param file        its file name
     * @param pages       pages in it
     * @param attachments attachments in it
     * @param sizeBytes   its size
     * @param sha256      its checksum
     */
    public record Build(Instant builtAt, String file, Integer pages, Integer attachments,
                        Long sizeBytes, String sha256) {
    }

    /**
     * The job's last look at a brand.
     *
     * @param at         when
     * @param outcome    {@code built}, {@code unchanged}, {@code failed} or {@code rolled_back}
     * @param durationMs how long it took
     */
    public record Attempt(Instant at, String outcome, Long durationMs) {
    }

    /**
     * The job's last failure for a brand.
     *
     * @param at     when
     * @param reason what the job reported
     */
    public record Failure(Instant at, String reason) {
    }

    /**
     * A kept snapshot on the volume.
     *
     * @param file      its file name
     * @param builtAt   when it was built
     * @param pages     pages in it
     * @param sizeBytes its size
     * @param current   whether readers are served this one now
     */
    public record Snapshot(String file, Instant builtAt, Integer pages, Long sizeBytes, boolean current) {
    }

    /** {@link Schedule#source()}: an admin saved this brand's schedule. */
    public static final String SCHEDULE_FROM_ADMIN = "admin";
    /** {@link Schedule#source()}: no admin has; the brand follows the mesh's default (the Studio). */
    public static final String SCHEDULE_FROM_MESH = "mesh";

    /**
     * The schedule and retention the job acts on.
     *
     * @param nightly        whether the nightly build runs
     * @param nightlyHourUtc its hour, 0 to 23, UTC
     * @param afterPublishes also rebuild after this many publishes; null for never
     * @param keepSnapshots  snapshots kept, 1 to 10
     * @param source         {@code admin} when an admin saved it on this page, {@code mesh} while the
     *                       brand follows the mesh's default schedule set in the Studio
     */
    public record Schedule(boolean nightly, int nightlyHourUtc, Integer afterPublishes, int keepSnapshots,
                           String source) {
    }

    /**
     * Save the schedule and retention.
     *
     * @param nightly        whether the nightly build runs
     * @param nightlyHourUtc its hour, 0 to 23, UTC
     * @param afterPublishes also rebuild after this many publishes (1 to 1000); null for never
     * @param keepSnapshots  snapshots kept, 1 to 10
     * @param targetDomain   SUPERADMIN only: the brand to change; an ADMIN always changes their own
     */
    public record ScheduleUpdate(
            boolean nightly,
            @Min(value = 0, message = "nightlyHourUtc must be 0 to 23")
            @Max(value = 23, message = "nightlyHourUtc must be 0 to 23")
            int nightlyHourUtc,
            @Min(value = 1, message = "afterPublishes must be 1 to 1000, or left out")
            @Max(value = 1000, message = "afterPublishes must be 1 to 1000, or left out")
            Integer afterPublishes,
            @Min(value = 1, message = "keepSnapshots must be 1 to 10")
            @Max(value = 10, message = "keepSnapshots must be 1 to 10")
            int keepSnapshots,
            @Size(max = 64, message = "targetDomain is too long")
            String targetDomain) {
    }

    /**
     * Ask for a rebuild.
     *
     * @param targetDomain SUPERADMIN only: the brand; an ADMIN always rebuilds their own
     */
    public record RebuildRequest(@Size(max = 64, message = "targetDomain is too long") String targetDomain) {
    }

    /**
     * Ask the job to serve a kept snapshot again.
     *
     * @param file         the kept snapshot's file name
     * @param targetDomain SUPERADMIN only: the brand; an ADMIN always rolls back their own
     */
    public record RollbackRequest(
            @NotBlank(message = "file is required")
            @Pattern(regexp = SNAPSHOT_FILE_PATTERN, message = "file is not a snapshot file name")
            String file,
            @Size(max = 64, message = "targetDomain is too long")
            String targetDomain) {
    }
}
