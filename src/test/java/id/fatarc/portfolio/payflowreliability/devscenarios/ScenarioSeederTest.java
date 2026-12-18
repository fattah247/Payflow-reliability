package id.fatarc.portfolio.payflowreliability.devscenarios;

import com.fasterxml.jackson.databind.JsonNode;
import id.fatarc.portfolio.payflowreliability.devscenarios.ScenarioSeeder.Merchants;
import id.fatarc.portfolio.payflowreliability.devscenarios.ScenarioSeeder.Scenario;
import id.fatarc.portfolio.payflowreliability.support.IntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The seeded scenarios look, through the agent's own read-only API, the way docs/dev-scenarios.md says they do. The
 * seeder is run explicitly after the per-test reset, so its startup run is switched off here.
 */
@ActiveProfiles(value = {"test", "dev-scenarios"}, inheritProfiles = false)
// The test profile gives up on a webhook after 3 attempts; the scenario expects the default 20, so retries remain.
@TestPropertySource(properties = {"payflow.dev-scenarios.run-on-startup=false", "payflow.merchant-webhooks.max-attempts=20"})
class ScenarioSeederTest extends IntegrationTest {
    private static final String AGENT_KEY = "pf_a_test_ops-agent";

    @Autowired
    private ScenarioSeeder seeder;

    private Map<String, Scenario> scenarios;

    @BeforeEach
    void seed() {
        scenarios = seeder.seed().stream().collect(Collectors.toMap(Scenario::name, Function.identity()));
    }

    private JsonNode read(String path, String... params) throws Exception {
        var request = get(path);
        for (int i = 0; i < params.length; i += 2) {
            request.param(params[i], params[i + 1]);
        }
        return body(mockMvc.perform(as(AGENT_KEY, request)).andExpect(status().isOk()));
    }

    private UUID paymentOf(String scenario) {
        return scenarios.get(scenario).paymentIntentId();
    }

    private static List<JsonNode> list(JsonNode array) {
        return StreamSupport.stream(array.spliterator(), false).toList();
    }

    @Test
    void shouldSeedEveryScenarioOnceUnderItsOwnMerchant() {
        assertThat(scenarios).containsOnlyKeys("healthy-settled-payment", "missing-bank-statement-line",
                "duplicate-retry-same-idempotency-key", "unknown-outcome-needs-reversal", "missing-ledger-entry",
                "failing-webhook-endpoint", "stuck-outbox-command");
        assertThat(scenarios.values()).extracting(Scenario::merchantId).doesNotHaveDuplicates();
        assertThat(seeder.seed()).as("a seeded database is left alone").isEmpty();
    }

    @Test
    void shouldFindTheHealthyPaymentReconciledAndTheUnbankedOneBroken() throws Exception {
        assertThat(read("/api/payment-intents/" + paymentOf("healthy-settled-payment")).path("state").asText()).isEqualTo("RECONCILED");
        assertThat(read("/api/payment-intents", "merchantId", Merchants.HEALTHY, "merchantReference", "SCN-HEALTHY-1"))
                .as("found by the reference the docs give").hasSize(1);

        assertThat(read("/api/payment-intents/" + paymentOf("missing-bank-statement-line")).path("state").asText()).isEqualTo("SETTLED");
        List<JsonNode> breaks = list(read("/api/reconciliation/breaks", "status", "OPEN"));
        assertThat(breaks).singleElement().satisfies(found -> assertThat(found.path("category").asText()).isEqualTo("MISSING_CREDIT"));
        assertThat(read("/api/bank/lines")).as("only the healthy payout reached the bank").hasSize(1);
    }

    @Test
    void shouldShowOneChargeAndOneRefundDespiteTheRetries() throws Exception {
        UUID payment = paymentOf("duplicate-retry-same-idempotency-key");
        assertThat(read("/api/payment-intents", "merchantId", Merchants.DUPLICATE_RETRY, "merchantReference", "SCN-DUP-RETRY-1")).hasSize(1);
        JsonNode caseFile = read("/api/payment-intents/" + payment + "/case-file");
        assertThat(caseFile.path("refunds")).hasSize(1);
        assertThat(caseFile.path("refunds").get(0).path("status").asText()).isEqualTo("COMPLETED");
        assertThat(read("/api/outbox", "paymentIntentId", payment.toString())).hasSize(1);
        assertThat(list(caseFile.path("timeline"))).extracting(event -> event.path("eventType").asText())
                .contains("REFUND_REQUEST_REPLAYED");
    }

    @Test
    void shouldHoldTheContradictedPaymentAndAcceptTheAgentsReversalProposal() throws Exception {
        UUID payment = paymentOf("unknown-outcome-needs-reversal");
        assertThat(read("/api/payment-intents/" + payment).path("state").asText()).isEqualTo("MANUAL_REVIEW");
        JsonNode cases = read("/api/review-cases", "paymentIntentId", payment.toString());
        assertThat(list(cases.get(0).path("allowedActions"))).extracting(JsonNode::asText).contains("REQUIRE_REVERSAL");

        mockMvc.perform(json(as(AGENT_KEY, post("/api/payment-intents/" + payment + "/reversal-requests")),
                        "{\"note\": \"FAILED after SUCCESS; customer may have been charged.\"}")
                        .header("Idempotency-Key", "scenario-test-reverse-1"))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.proposedBy").value("agent:ops-agent"));
        assertThat(read("/api/payment-intents/" + payment).path("state").asText()).isEqualTo("MANUAL_REVIEW");
    }

    @Test
    void shouldReportTheMissingCaptureJournal() throws Exception {
        UUID payment = paymentOf("missing-ledger-entry");
        assertThat(read("/api/payment-intents/" + payment).path("state").asText()).isEqualTo("SUCCESS");
        assertThat(read("/api/ledger/journals", "paymentIntentId", payment.toString())).isEmpty();

        JsonNode invariants = read("/api/ledger/invariants");
        assertThat(invariants.path("healthy").asBoolean()).isFalse();
        assertThat(list(invariants.path("violations"))).anySatisfy(violation ->
                assertThat(violation.path("merchantId").asText()).isEqualTo(Merchants.MISSING_LEDGER_ENTRY));
    }

    @Test
    void shouldShowEveryDeliveryToTheBrokenShopFailing() throws Exception {
        JsonNode attempts = read("/api/webhook-attempts", "merchantId", Merchants.FAILING_WEBHOOK);
        assertThat(attempts).as("three events, three attempts each").hasSize(9);
        assertThat(list(attempts)).allSatisfy(attempt -> {
            assertThat(attempt.path("statusCode").asInt()).isEqualTo(500);
            assertThat(attempt.path("succeeded").asBoolean()).isFalse();
        });
        assertThat(list(read("/api/events", "merchantId", Merchants.FAILING_WEBHOOK))).allSatisfy(event -> {
            assertThat(event.path("status").asText()).isEqualTo("PENDING");
            assertThat(event.path("attempts").asInt()).isEqualTo(3);
        });
        assertThat(read("/api/payment-intents/" + paymentOf("failing-webhook-endpoint")).path("state").asText()).isEqualTo("SUCCESS");
    }

    @Test
    void shouldShowAProviderCallStuckForTwoHours() throws Exception {
        UUID payment = paymentOf("stuck-outbox-command");
        JsonNode calls = read("/api/outbox", "paymentIntentId", payment.toString());
        assertThat(calls).hasSize(1);
        assertThat(calls.get(0).path("status").asText()).isEqualTo("PENDING");
        assertThat(calls.get(0).path("commandType").asText()).isEqualTo("REFUND");
        Instant queued = Instant.parse(calls.get(0).path("createdAt").asText());
        assertThat(Duration.between(queued, clock.instant())).isGreaterThanOrEqualTo(Duration.ofHours(2));

        JsonNode providerCalls = read("/api/operations/summary").path("providerCalls");
        assertThat(providerCalls.path("pending").asLong()).isEqualTo(1);
        assertThat(Instant.parse(providerCalls.path("oldestPendingSince").asText())).isEqualTo(queued);
    }
}
