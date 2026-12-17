package uk.co.getsotto.access.requests;

import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import uk.co.getsotto.access.identity.SottoIdentity;
import uk.co.getsotto.access.sotto.WorkflowDelegation;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class WorkflowActionControllerTest {
    private static final String API = "/api/workflow/v1";
    private static final String SUBMIT = API + "/orgs/team/environments/dev/requests";
    private static final String TOKEN = "A".repeat(43);
    private final UUID key = UUID.randomUUID();
    private final SottoIdentity actor = new SottoIdentity("https://sotto.test", "viewer");
    private final WorkflowDelegation delegation = mock(WorkflowDelegation.class);
    private final AccessRequests requests = mock(AccessRequests.class);
    private MockMvc mvc;

    @BeforeEach
    void configure() {
        when(delegation.authenticateForAction(TOKEN)).thenReturn(actor);
        mvc = MockMvcBuilders.standaloneSetup(new WorkflowActionController(delegation, requests)).build();
    }

    @Test
    void submitsWithActionAuthorityAndReturnsTheCommittedResult() throws Exception {
        UUID id = UUID.randomUUID();
        when(requests.workflowSubmit(actor, "team", "dev", key, "handover"))
                .thenReturn(new AccessRequests.Open(id, "Pending"));
        mvc.perform(post(SUBMIT).header(HttpHeaders.AUTHORIZATION, "Bearer " + TOKEN)
                        .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"handover\"}"))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"id\":\"" + id + "\",\"state\":\"Pending\"}"));
        verify(delegation).authenticateForAction(TOKEN);
        verify(requests).workflowSubmit(actor, "team", "dev", key, "handover");
    }

    @Test
    void returnsTheCurrentStateForAStaleDecision() throws Exception {
        UUID id = UUID.randomUUID();
        when(requests.workflowAct(actor, id, key, AccessRequests.Action.APPROVE, "Pending", null))
                .thenThrow(new AccessRequests.WorkflowConflict("Withdrawn"));
        mvc.perform(post(API + "/requests/" + id + "/actions").header(HttpHeaders.AUTHORIZATION, "Bearer " + TOKEN)
                        .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"approve\",\"expectedState\":\"Pending\"}"))
                .andExpect(status().isConflict())
                .andExpect(content().json("{\"error\":\"conflict\",\"currentState\":\"Withdrawn\"}"));
    }

    @Test
    void rejectsMalformedInputAndMissingKeysBeforeAnyMutation() throws Exception {
        mvc.perform(post(SUBMIT).header(HttpHeaders.AUTHORIZATION, "Bearer " + TOKEN)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest());
        for (String invalid : new String[]{"{\"reason\":123}", "{\"reason\":null,\"reason\":null}", "{}{}",
                "{\"actor\":\"owner\"}", "{\"reason\":\"" + "a".repeat(8192) + "\"}"}) {
            mvc.perform(post(SUBMIT).header(HttpHeaders.AUTHORIZATION, "Bearer " + TOKEN)
                            .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(invalid))
                    .andExpect(status().isBadRequest());
        }
        verifyNoInteractions(requests);
    }

    @Test
    void rejectsMissingOrWrongScopeAuthorityBeforeAnyMutation() throws Exception {
        mvc.perform(post(SUBMIT).header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
        when(delegation.authenticateForAction(TOKEN)).thenThrow(new WorkflowDelegation.Invalid());
        mvc.perform(post(SUBMIT).header(HttpHeaders.AUTHORIZATION, "Bearer " + TOKEN)
                        .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(requests);
    }
}
