package net.hugmesh.wikibff.offline;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webflux.test.autoconfigure.WebFluxTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.reactive.server.WebTestClient;
import reactor.core.publisher.Mono;
import net.hugmesh.wikibff.config.SecurityConfig;
import net.hugmesh.wikibff.web.ApiExceptionHandler;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.mockJwt;
import static org.springframework.security.test.web.reactive.server.SecurityMockServerConfigurers.springSecurity;

/**
 * The offline wiki controls' gate and validation (hugmesh-generator#1607): ADMIN and
 * SUPERADMIN only (a MOD with ROLE_WIKI, who can read the wiki, cannot rebuild it), and the
 * schedule and roll-back bodies refused before the service sees them.
 */
@WebFluxTest(controllers = WikiOfflineController.class)
@Import({SecurityConfig.class, ApiExceptionHandler.class})
class WikiOfflineControllerTest {

    @Autowired ApplicationContext context;

    WebTestClient web;

    @MockitoBean WikiOfflineService offline;
    @MockitoBean ReactiveJwtDecoder jwtDecoder;

    private static final WikiOfflineDto.Status STATUS = new WikiOfflineDto.Status("brandx", "/wiki/offline/", 0,
            null, null, null, null, new WikiOfflineDto.Schedule(true, 3, null, 3, "mesh"), null, 0, null, null, List.of(), 10,
            "/wiki/offline/download", new WikiOfflineDto.Reader("not_checked", null), null, null, null);

    @BeforeEach
    void setUp() {
        web = WebTestClient.bindToApplicationContext(context).apply(springSecurity()).build();
        when(offline.status(any(), any())).thenReturn(Mono.just(STATUS));
        when(offline.status(any(), isNull())).thenReturn(Mono.just(STATUS));
        when(offline.requestRebuild(any(), any())).thenReturn(Mono.just(STATUS));
        when(offline.requestRebuild(any(), isNull())).thenReturn(Mono.just(STATUS));
        when(offline.saveSchedule(any(), any())).thenReturn(Mono.just(STATUS));
        when(offline.requestRollback(any(), any())).thenReturn(Mono.just(STATUS));
    }

    private WebTestClient as(String... roles) {
        SimpleGrantedAuthority[] auths = new SimpleGrantedAuthority[roles.length + 1];
        auths[0] = new SimpleGrantedAuthority("ROLE_USER");
        for (int i = 0; i < roles.length; i++) {
            auths[i + 1] = new SimpleGrantedAuthority("ROLE_" + roles[i]);
        }
        return web.mutateWith(mockJwt().authorities(auths));
    }

    @Test
    void adminAndSuperadminReadTheStatus() {
        as("ADMIN").get().uri("/bff/wiki/admin/offline").exchange()
                .expectStatus().isOk().expectBody().jsonPath("$.readerPath").isEqualTo("/wiki/offline/");
        as("SUPERADMIN").get().uri("/bff/wiki/admin/offline?targetDomain=brandy").exchange().expectStatus().isOk();
    }

    @Test
    void aWikiReaderOrAPlainUserCannotReachTheControls() {
        as("MOD", "WIKI").get().uri("/bff/wiki/admin/offline").exchange().expectStatus().isForbidden();
        as("MOD", "WIKI").post().uri("/bff/wiki/admin/offline/rebuild").exchange().expectStatus().isForbidden();
        as().put().uri("/bff/wiki/admin/offline/schedule").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"nightly\":true,\"nightlyHourUtc\":3,\"keepSnapshots\":3}")
                .exchange().expectStatus().isForbidden();
        web.get().uri("/bff/wiki/admin/offline").exchange().expectStatus().isUnauthorized();
        verify(offline, never()).requestRebuild(any(), any());
    }

    @Test
    void rebuildNowNeedsNoBody() {
        as("ADMIN").post().uri("/bff/wiki/admin/offline/rebuild").exchange().expectStatus().isOk();
        verify(offline).requestRebuild(any(), isNull());
    }

    @Test
    void anOutOfRangeScheduleIsRefused() {
        for (String body : List.of(
                "{\"nightly\":true,\"nightlyHourUtc\":24,\"keepSnapshots\":3}",
                "{\"nightly\":true,\"nightlyHourUtc\":3,\"keepSnapshots\":0}",
                "{\"nightly\":true,\"nightlyHourUtc\":3,\"keepSnapshots\":11}",
                "{\"nightly\":true,\"nightlyHourUtc\":3,\"keepSnapshots\":3,\"afterPublishes\":0}")) {
            as("ADMIN").put().uri("/bff/wiki/admin/offline/schedule").contentType(MediaType.APPLICATION_JSON)
                    .bodyValue(body).exchange().expectStatus().isBadRequest();
        }
        verify(offline, never()).saveSchedule(any(), any());
        as("ADMIN").put().uri("/bff/wiki/admin/offline/schedule").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"nightly\":false,\"nightlyHourUtc\":0,\"keepSnapshots\":10,\"afterPublishes\":1000}")
                .exchange().expectStatus().isOk();
    }

    @Test
    void aRollbackMustNameASnapshotFile() {
        for (String file : List.of("", "current.zim", "../brandx_wiki_20261230T030100Z.zim",
                "brandx_wiki_2026-12-30.zim", "brandx_wiki_20261230T030100Z.json")) {
            as("ADMIN").post().uri("/bff/wiki/admin/offline/rollback").contentType(MediaType.APPLICATION_JSON)
                    .bodyValue("{\"file\":\"" + file + "\"}").exchange().expectStatus().isBadRequest();
        }
        verify(offline, never()).requestRollback(any(), any());
        as("ADMIN").post().uri("/bff/wiki/admin/offline/rollback").contentType(MediaType.APPLICATION_JSON)
                .bodyValue("{\"file\":\"brandx_wiki_20261230T030100Z.zim\"}").exchange().expectStatus().isOk();
    }
}
