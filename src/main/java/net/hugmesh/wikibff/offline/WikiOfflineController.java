package net.hugmesh.wikibff.offline;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Size;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;
import net.hugmesh.wikibff.wiki.WikiController;

/**
 * The offline wiki's controls (hugmesh-generator#1607), under {@code /bff/wiki/admin/offline}:
 * the snapshot status, Rebuild now, the schedule and retention, and rolling back to a kept
 * snapshot. ADMIN for their own brand, SUPERADMIN for a named brand (WIKI_WRITE, and the
 * {@code /bff/wiki/admin/**} path gate in SecurityConfig). The admin console reaches it
 * through admin-bff.
 *
 * <p>Every change is a request the snapshot job acts on at its next run (every few minutes;
 * {@code jobCheckMinutes} in the status says how often), so each answer is the status as it
 * stands right after the request, with the request shown as waiting.
 */
@RestController
@RequestMapping("/bff/wiki/admin/offline")
@Validated
@Tag(name = "Wiki Offline", description = "The offline wiki (kiwix-serve snapshots): status, Rebuild now, schedule, retention and roll-back")
public class WikiOfflineController {

    private final WikiOfflineService offline;

    public WikiOfflineController(WikiOfflineService offline) {
        this.offline = offline;
    }

    @Operation(operationId = "wikiOfflineStatus",
            summary = "The offline wiki's last snapshot, schedule, waiting requests and kept snapshots. "
                    + "ADMIN: own brand. SUPERADMIN: the brand named in targetDomain.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "The brand's offline wiki status."),
            @ApiResponse(responseCode = "400", description = "A SUPERADMIN named no known brand.", content = @Content),
            @ApiResponse(responseCode = "401", description = "No valid JWT present in the request.", content = @Content),
            @ApiResponse(responseCode = "403", description = "Caller does not hold ADMIN or SUPERADMIN role.", content = @Content)
    })
    @PreAuthorize(WikiController.WIKI_WRITE)
    @GetMapping
    public Mono<WikiOfflineDto.Status> status(
            @RequestParam(name = "targetDomain", required = false)
            @Size(max = 64, message = "targetDomain is too long") String targetDomain,
            Authentication auth) {
        return offline.status(auth, targetDomain);
    }

    @Operation(operationId = "wikiOfflineRebuild",
            summary = "Rebuild now: the snapshot job builds the brand at its next run, or reports it "
                    + "unchanged when nothing was published since a kept snapshot.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "The status, with the rebuild shown as waiting."),
            @ApiResponse(responseCode = "400", description = "A SUPERADMIN named no known brand.", content = @Content),
            @ApiResponse(responseCode = "401", description = "No valid JWT present in the request.", content = @Content),
            @ApiResponse(responseCode = "403", description = "Caller does not hold ADMIN or SUPERADMIN role.", content = @Content)
    })
    @PreAuthorize(WikiController.WIKI_WRITE)
    @PostMapping("/rebuild")
    public Mono<WikiOfflineDto.Status> rebuild(@Valid @RequestBody(required = false) WikiOfflineDto.RebuildRequest body,
                                               Authentication auth) {
        return offline.requestRebuild(auth, body == null ? null : body.targetDomain());
    }

    @Operation(operationId = "wikiOfflineSchedule",
            summary = "Save the nightly build's hour (UTC) or turn it off, the optional rebuild after N "
                    + "publishes, and how many snapshots are kept.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "The status with the new settings."),
            @ApiResponse(responseCode = "400", description = "A setting is out of range, or a SUPERADMIN named no known brand.", content = @Content),
            @ApiResponse(responseCode = "401", description = "No valid JWT present in the request.", content = @Content),
            @ApiResponse(responseCode = "403", description = "Caller does not hold ADMIN or SUPERADMIN role.", content = @Content)
    })
    @PreAuthorize(WikiController.WIKI_WRITE)
    @PutMapping("/schedule")
    public Mono<WikiOfflineDto.Status> schedule(@Valid @RequestBody WikiOfflineDto.ScheduleUpdate body,
                                                Authentication auth) {
        return offline.saveSchedule(auth, body);
    }

    @Operation(operationId = "wikiOfflineRollback",
            summary = "Serve a kept snapshot again. The job switches readers to it at its next run, and "
                    + "keeps serving it until something new is published.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "The status, with the roll-back shown as waiting."),
            @ApiResponse(responseCode = "400", description = "The file is not one of the brand's kept snapshots, or a SUPERADMIN named no known brand.", content = @Content),
            @ApiResponse(responseCode = "401", description = "No valid JWT present in the request.", content = @Content),
            @ApiResponse(responseCode = "403", description = "Caller does not hold ADMIN or SUPERADMIN role.", content = @Content),
            @ApiResponse(responseCode = "409", description = "Readers are already served that snapshot.", content = @Content)
    })
    @PreAuthorize(WikiController.WIKI_WRITE)
    @PostMapping("/rollback")
    public Mono<WikiOfflineDto.Status> rollback(@Valid @RequestBody WikiOfflineDto.RollbackRequest body,
                                                Authentication auth) {
        return offline.requestRollback(auth, body);
    }
}
