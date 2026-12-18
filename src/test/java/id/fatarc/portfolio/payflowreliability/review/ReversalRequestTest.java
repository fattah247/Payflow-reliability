package id.fatarc.portfolio.payflowreliability.review;

import com.fasterxml.jackson.databind.JsonNode;
import id.fatarc.portfolio.payflowreliability.audit.AuditEvent;
import id.fatarc.portfolio.payflowreliability.outbox.CommandType;
import id.fatarc.portfolio.payflowreliability.outbox.OutboxCommand;
import id.fatarc.portfolio.payflowreliability.payment.PaymentIntent;
import id.fatarc.portfolio.payflowreliability.payment.PaymentState;
import id.fatarc.portfolio.payflowreliability.payment.ProviderStatus;
import id.fatarc.portfolio.payflowreliability.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * An API client (the external agent, or an operator scripting it) asks for a reversal. That is the maker step only: a
 * REQUIRE_REVERSAL proposal on the held payment's case, recorded with who asked and under which key. Nothing moves
 * until a different operator approves through the usual checker call.
 */
class ReversalRequestTest extends IntegrationTest {
    private static final String AGENT_KEY = "pf_a_test_ops-agent";
    private static final String NOTE = """
            {"note": "Provider charged back after payout; ledger and bank agree the money left. Reverse."}""";

    /** Paid out, then the provider asks for the money back: held from SETTLED, and a reversal is a valid decision. */
    private PaymentIntent chargedBackAfterPayout(String reference) {
        PaymentIntent intent = settledIntent(reference, "60000");
        providerSimulator.chargeback(intent.getId(), null);
        deliverWebhooks();
        return reload(intent);
    }

    private ResultActions requestReversal(String apiKey, PaymentIntent intent, String key, String body) throws Exception {
        MockHttpServletRequestBuilder request = json(as(apiKey, post("/api/payment-intents/" + intent.getId() + "/reversal-requests")), body);
        if (key != null) {
            request.header("Idempotency-Key", key);
        }
        return mockMvc.perform(request);
    }

    private List<AuditEvent> proposals(PaymentIntent intent) {
        return auditFor(intent).stream().filter(event -> event.getEventType().equals("MANUAL_REVIEW_PROPOSED")).toList();
    }

    private List<OutboxCommand> reversals(PaymentIntent intent) {
        return outboxCommandRepository.findByPaymentIntentIdAndCommandTypeOrderByCreatedAtAsc(intent.getId(), CommandType.REVERSAL);
    }

    @Test
    void shouldRecordTheAgentsRequestAsAProposalAndMoveNothing() throws Exception {
        PaymentIntent intent = chargedBackAfterPayout("ORDER-REV-1");

        JsonNode proposed = body(requestReversal(AGENT_KEY, intent, "agent-run-41:reverse", NOTE)
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("AWAITING_APPROVAL"))
                .andExpect(jsonPath("$.proposedAction").value("REQUIRE_REVERSAL"))
                .andExpect(jsonPath("$.proposedBy").value("agent:ops-agent"))
                .andExpect(jsonPath("$.paymentIntentId").value(intent.getId().toString())));

        assertThat(stateOf(intent)).as("a proposal moves nothing").isEqualTo(PaymentState.MANUAL_REVIEW);
        assertThat(reversals(intent)).isEmpty();
        assertThat(proposals(intent)).singleElement().satisfies(event -> {
            assertThat(event.getActor()).isEqualTo("agent:ops-agent");
            assertThat(event.getMetadata()).contains("action=REQUIRE_REVERSAL", "requestedBy=agent:ops-agent",
                    "requestKey=agent-run-41:reverse", "reviewCaseId=" + proposed.path("id").asText());
        });
    }

    @Test
    void shouldReplayARetryWithTheSameKeyAndRefuseASecondProposal() throws Exception {
        PaymentIntent intent = chargedBackAfterPayout("ORDER-REV-2");
        String caseId = body(requestReversal(AGENT_KEY, intent, "agent-key-2", NOTE).andExpect(status().isAccepted())).path("id").asText();

        requestReversal(AGENT_KEY, intent, "agent-key-2", NOTE)
                .andExpect(status().isAccepted())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.id").value(caseId));
        requestReversal(AGENT_KEY, intent, "agent-key-2", NOTE.replace("Reverse.", "Reverse now."))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
        requestReversal(AGENT_KEY, intent, "agent-key-3", NOTE)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("REVERSAL_ALREADY_PROPOSED"))
                .andExpect(jsonPath("$.retryable").value(false))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString(caseId)));

        assertThat(proposals(intent)).hasSize(1);
    }

    @Test
    void shouldRequireAKeyAndANote() throws Exception {
        PaymentIntent intent = chargedBackAfterPayout("ORDER-REV-3");

        requestReversal(AGENT_KEY, intent, null, NOTE)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.message").value("Idempotency-Key header is required"));
        requestReversal(AGENT_KEY, intent, "agent-key-blank", "{\"note\": \" \"}")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));

        assertThat(proposals(intent)).isEmpty();
        assertThat(reviewWorkflowService.list(ReviewStatus.UNRESOLVED, null, intent.getId()))
                .extracting(view -> view.status()).containsOnly(ReviewStatus.OPEN);
    }

    @Test
    void shouldLeaveApprovalToADifferentOperator() throws Exception {
        PaymentIntent intent = chargedBackAfterPayout("ORDER-REV-4");
        String caseId = body(requestReversal(AGENT_KEY, intent, "agent-key-4", NOTE)).path("id").asText();

        for (String action : new String[]{"approve", "reject-proposal", "resolve"}) {
            mockMvc.perform(json(as(AGENT_KEY, post("/api/review-cases/" + caseId + "/" + action)),
                            "{\"note\": \"self-approval\", \"action\": \"REQUIRE_REVERSAL\"}"))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        }
        assertThat(stateOf(intent)).isEqualTo(PaymentState.MANUAL_REVIEW);

        mockMvc.perform(json(as(OPS_BUDI_KEY, post("/api/review-cases/" + caseId + "/approve")),
                        "{\"note\": \"Checked the chargeback notice and the bank statement.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("RESOLVED"))
                .andExpect(jsonPath("$.resolutionAction").value("REQUIRE_REVERSAL"))
                .andExpect(jsonPath("$.proposedBy").value("agent:ops-agent"))
                .andExpect(jsonPath("$.approvedBy").value("operator:ops-budi"));

        assertThat(stateOf(intent)).isEqualTo(PaymentState.REVERSAL_REQUIRED);
        assertThat(reversals(intent)).hasSize(1);
        assertThat(auditFor(intent)).filteredOn(event -> event.getEventType().equals("MANUAL_REVIEW_APPROVED"))
                .singleElement().satisfies(event -> assertThat(event.getMetadata()).contains("proposedBy=agent:ops-agent"));
    }

    @Test
    void shouldReopenTheCaseWhenAnOperatorRejectsTheAgentsProposal() throws Exception {
        PaymentIntent intent = chargedBackAfterPayout("ORDER-REV-5");
        String caseId = body(requestReversal(AGENT_KEY, intent, "agent-key-5", NOTE)).path("id").asText();

        mockMvc.perform(json(as(OPS_ANA_KEY, post("/api/review-cases/" + caseId + "/reject-proposal")),
                        "{\"note\": \"The chargeback was withdrawn.\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("OPEN"));

        assertThat(stateOf(intent)).isEqualTo(PaymentState.MANUAL_REVIEW);
        assertThat(reversals(intent)).isEmpty();
    }

    @Test
    void shouldStillNeedFourEyesWhenAnOperatorMakesTheRequest() throws Exception {
        PaymentIntent intent = chargedBackAfterPayout("ORDER-REV-6");
        String caseId = body(requestReversal(OPS_ANA_KEY, intent, "ops-ana-rev-6", NOTE)
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.proposedBy").value("operator:ops-ana"))).path("id").asText();

        mockMvc.perform(json(as(OPS_ANA_KEY, post("/api/review-cases/" + caseId + "/approve")), "{\"note\": \"mine\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FOUR_EYES_REQUIRED"));
        assertThat(stateOf(intent)).isEqualTo(PaymentState.MANUAL_REVIEW);
    }

    @Test
    void shouldRefuseWhatCannotBeReversedAndChangeNothing() throws Exception {
        PaymentIntent paid = paidIntent("ORDER-REV-7", "60000");
        requestReversal(AGENT_KEY, paid, "agent-key-7", NOTE)
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("REVERSAL_NOT_APPLICABLE"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("is SUCCESS, not held for review")));
        assertThat(stateOf(paid)).isEqualTo(PaymentState.SUCCESS);

        PaymentIntent heldBeforeCapture = startedIntent("ORDER-REV-8", "60000");
        webhook(heldBeforeCapture.getId(), "evt-rev-8", "tx-rev-8", ProviderStatus.SUCCESS, "59000");
        requestReversal(AGENT_KEY, heldBeforeCapture, "agent-key-8", NOTE)
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("REVERSAL_NOT_APPLICABLE"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("nothing to reverse")));
        assertThat(stateOf(heldBeforeCapture)).isEqualTo(PaymentState.MANUAL_REVIEW);

        mockMvc.perform(json(as(AGENT_KEY, post("/api/payment-intents/" + UUID.randomUUID() + "/reversal-requests")), NOTE)
                        .header("Idempotency-Key", "agent-key-9"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PAYMENT_INTENT_NOT_FOUND"));
        requestReversal(merchantAKey, paid, "merchant-key-1", NOTE)
                .andExpect(status().isForbidden());
        assertThat(proposals(paid)).isEmpty();
        assertThat(proposals(heldBeforeCapture)).isEmpty();
    }

    @Test
    void shouldProposeOnceWhenRequestsWithDifferentKeysRace() throws Exception {
        PaymentIntent intent = chargedBackAfterPayout("ORDER-REV-10");
        AtomicInteger keys = new AtomicInteger();

        List<Object> results = race(6, () -> requestReversal(AGENT_KEY, intent, "race-" + keys.incrementAndGet(), NOTE)
                .andReturn().getResponse().getStatus());

        assertThat(results).filteredOn(result -> result.equals(202)).hasSize(1);
        assertThat(results).filteredOn(result -> result.equals(409)).hasSize(5);
        assertThat(proposals(intent)).hasSize(1);
        assertThat(stateOf(intent)).isEqualTo(PaymentState.MANUAL_REVIEW);
    }
}
