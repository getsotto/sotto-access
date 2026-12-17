package uk.co.getsotto.access.requests;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.CannotCreateTransactionException;
import uk.co.getsotto.access.environments.EnvironmentCatalogue;
import uk.co.getsotto.access.identity.SottoIdentity;
import uk.co.getsotto.access.organisations.WorkflowCursors;
import uk.co.getsotto.access.sotto.ConnectionApi.Eligibility;
import uk.co.getsotto.access.sotto.WorkflowDelegation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class WorkflowReadControllerTest {
    private static final String API = "/api/workflow/v1";
    private static final String TOKEN = "A".repeat(43);
    private final SottoIdentity actor = new SottoIdentity("https://sotto.test", "viewer");
    private final WorkflowDelegation delegation = mock(WorkflowDelegation.class);
    private final AccessRequests requests = mock(AccessRequests.class);
    private MockMvc mvc;

    @BeforeEach
    void configure() {
        when(delegation.authenticate(TOKEN)).thenReturn(actor);
        mvc = MockMvcBuilders.standaloneSetup(new WorkflowReadController(delegation, mock(WorkflowCursors.class),
                requests, mock(EnvironmentCatalogue.class))).addFilters(new WorkflowReadBudget()).build();
    }

    @Test
    void historyAcceptsMixedCaseUuidWithoutAcceptingShortenedForms() throws Exception {
        UUID id = UUID.fromString("abcdef01-abcd-abcd-abcd-abcdef012345");
        when(requests.detail(actor, id)).thenReturn(new AccessRequests.Detail(
                new AccessRequests.Request("Development", "viewer", null, "Pending"), List.of(),
                true, false, null, null, null, "team", "env"));
        mvc.perform(get(API + "/requests/ABCdef01-ABCD-abcd-ABCD-abcdef012345")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + TOKEN))
                .andExpect(status().isOk());
        mvc.perform(get(API + "/requests/1-1-1-1-1").header(HttpHeaders.AUTHORIZATION, "Bearer " + TOKEN))
                .andExpect(status().isNotFound());
        verify(requests).detail(actor, id);
        verifyNoMoreInteractions(requests);
    }

    @Test
    void historyExposesTemporaryStatusWithoutChangingPermanentHistory() throws Exception {
        UUID id = UUID.randomUUID();
        var request = new AccessRequests.Request("Development", "viewer", null, "Fulfilled");
        var end = Instant.parse("2099-12-01T10:00:00Z");
        when(requests.detail(actor, id)).thenReturn(
                new AccessRequests.Detail(request, List.of(), true, false, null, null, null, "team", "env"),
                new AccessRequests.Detail(request, List.of(), true, false, null, null, null, "team", "env",
                        new AccessRequests.Temporary(end.plusSeconds(60), end, "overdue", end), false));
        var lookup = get(API + "/requests/" + id).header(HttpHeaders.AUTHORIZATION, "Bearer " + TOKEN);
        mvc.perform(lookup).andExpect(status().isOk()).andExpect(jsonPath("$.temporaryAccess").doesNotHaveJsonPath());
        mvc.perform(lookup).andExpect(status().isOk())
                .andExpect(jsonPath("$.temporaryAccess.status").value("overdue"))
                .andExpect(jsonPath("$.temporaryAccess.recordedEnd").exists());
    }

    @Test
    void historyOffersTheBrowserHandoffOnlyToReviewersOfPendingTemporaryRequests() throws Exception {
        UUID id = UUID.randomUUID();
        var request = new AccessRequests.Request("Development", "requester", null, "Pending");
        var temporary = new AccessRequests.Temporary(Instant.parse("2099-12-01T10:00:00Z"), null, null, null);
        var canReview = new Eligibility(false, true, true, false);
        var cannotReview = new Eligibility(false, false, true, false);
        when(requests.detail(actor, id)).thenReturn(
                new AccessRequests.Detail(request, List.of(), false, false, null, null, canReview, "team", "env", temporary, true),
                new AccessRequests.Detail(request, List.of(), false, false, null, null, cannotReview, "team", "env", temporary, false),
                new AccessRequests.Detail(request, List.of(), false, false, null, null, canReview, "team", "env"));
        var lookup = get("/access" + API + "/requests/" + id).contextPath("/access")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + TOKEN);
        mvc.perform(lookup).andExpect(status().isOk())
                .andExpect(jsonPath("$.browserPath").value("/access/requests/" + id));
        mvc.perform(lookup).andExpect(status().isOk()).andExpect(jsonPath("$.browserPath").doesNotHaveJsonPath());
        mvc.perform(lookup).andExpect(status().isOk()).andExpect(jsonPath("$.browserPath").doesNotHaveJsonPath());
    }

    @Test
    void acceptsMultipleBearerSpacesAndRejectsDuplicateOrMalformedValues() throws Exception {
        var path = API + "/orgs/team/my-requests";
        when(requests.workflowOwnRequests(actor, "team", null, false))
                .thenReturn(new AccessRequests.OwnPage(List.of(), false));
        mvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, "bEaReR   " + TOKEN)).andExpect(status().isOk());
        mvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, "Bearer " + TOKEN, "Bearer " + TOKEN))
                .andExpect(status().isUnauthorized());
        mvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, "Bearer " + "-".repeat(42) + ","))
                .andExpect(status().isUnauthorized());
        verify(delegation).authenticate(TOKEN);
        verifyNoMoreInteractions(delegation);
    }

    @Test
    void limitsReadsWhileAuthorisedDatabaseWorkIsStillRunning() throws Exception {
        var path = API + "/orgs/team/my-requests";
        var started = new CountDownLatch(8);
        var release = new CountDownLatch(1);
        var reads = new AtomicInteger();
        when(requests.workflowOwnRequests(actor, "team", null, false)).thenAnswer(call -> {
            if (reads.incrementAndGet() <= 8) {
                started.countDown();
                assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            }
            return new AccessRequests.OwnPage(List.of(), false);
        });
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var inProgress = new ArrayList<Future<?>>();
            try {
                for (int i = 0; i < 8; i++) {
                    inProgress.add(workers.submit(() -> mvc.perform(
                            get(path).header(HttpHeaders.AUTHORIZATION, "Bearer " + TOKEN)).andExpect(status().isOk())));
                }
                assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                mvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, "Bearer " + TOKEN))
                        .andExpect(status().isServiceUnavailable())
                        .andExpect(content().json("{\"error\":\"unavailable\"}"));
                assertThat(reads).hasValue(8);
                verify(delegation, times(8)).authenticate(TOKEN);
            } finally {
                release.countDown();
            }
            for (var work : inProgress) work.get(5, TimeUnit.SECONDS);
        }
        mvc.perform(get(path).header(HttpHeaders.AUTHORIZATION, "Bearer " + TOKEN)).andExpect(status().isOk());
    }

    @Test
    void returnsRetryableErrorWhenTheDatabaseCannotStartATransaction() throws Exception {
        when(requests.workflowOwnRequests(actor, "team", null, false))
                .thenThrow(new CannotCreateTransactionException("could not get JDBC connection"));
        mvc.perform(get(API + "/orgs/team/my-requests").header(HttpHeaders.AUTHORIZATION, "Bearer " + TOKEN))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().json("{\"error\":\"unavailable\"}"));
    }
}
