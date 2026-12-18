package id.fatarc.portfolio.payflowreliability.security;

import id.fatarc.portfolio.payflowreliability.common.Hashing;
import id.fatarc.portfolio.payflowreliability.payment.PaymentIntent;
import id.fatarc.portfolio.payflowreliability.payment.PaymentState;
import id.fatarc.portfolio.payflowreliability.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The external agent's trust boundary (ADR 031): it reads an allow-list of investigation views and calls nothing that
 * changes state. Checked against every endpoint the application actually maps, so an endpoint added later is
 * operator-only until someone adds it to the agent's list on purpose.
 */
class AgentAccessTest extends IntegrationTest {
    static final String AGENT_KEY = "pf_a_test_ops-agent";

    /** Exactly what the agent may read, as the controllers declare it. */
    private static final Set<String> AGENT_READS = Set.of(
            "/api/payment-intents", "/api/payment-intents/{paymentIntentId}", "/api/payment-intents/{paymentIntentId}/case-file",
            "/api/ledger/journals", "/api/ledger/balances", "/api/ledger/invariants",
            "/api/outbox", "/api/outbox/{commandId}",
            "/api/events", "/api/events/{eventId}", "/api/webhook-attempts",
            "/api/bank/statements", "/api/bank/lines",
            "/api/reconciliation/breaks", "/api/reconciliation/breaks/{breakId}", "/api/reconciliation/three-way/batches/{batchId}",
            "/api/review-cases", "/api/review-cases/{reviewCaseId}",
            "/api/settlements/batches", "/api/settlements/batches/{batchId}/items", "/api/settlements/backlog",
            "/api/operations/worklist", "/api/operations/money-at-risk", "/api/operations/invariants", "/api/operations/summary");

    /** The only call the agent makes that is not a read: a reversal proposal, which moves no money. */
    static final Set<String> AGENT_WRITES = Set.of("/api/payment-intents/{paymentIntentId}/reversal-requests");

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping mappings;

    private record Endpoint(RequestMethod method, String pattern) {
        String path() {
            return pattern.replaceAll("\\{[^}]+}", UUID.randomUUID().toString());
        }
    }

    private List<Endpoint> apiEndpoints() {
        TreeSet<String> seen = new TreeSet<>();
        return mappings.getHandlerMethods().keySet().stream()
                .flatMap(info -> endpoints(info).stream())
                .filter(endpoint -> endpoint.pattern().startsWith("/api/"))
                .filter(endpoint -> seen.add(endpoint.method() + " " + endpoint.pattern()))
                .toList();
    }

    private static List<Endpoint> endpoints(RequestMappingInfo info) {
        Set<RequestMethod> methods = info.getMethodsCondition().getMethods();
        return info.getPathPatternsCondition().getPatternValues().stream()
                .flatMap(pattern -> (methods.isEmpty() ? Set.of(RequestMethod.GET) : methods).stream()
                        .map(method -> new Endpoint(method, pattern)))
                .toList();
    }

    private MockHttpServletResponse call(Endpoint endpoint) throws Exception {
        return mockMvc.perform(json(as(AGENT_KEY, request(endpoint.method().asHttpMethod(), endpoint.path())), "{}")
                        .header("Idempotency-Key", "agent-probe-" + UUID.randomUUID()))
                .andReturn().getResponse();
    }

    @Test
    void shouldReadTheInvestigationViewsAndNothingElse() throws Exception {
        List<Endpoint> endpoints = apiEndpoints();
        assertThat(endpoints).as("the mapping scan found the API").hasSizeGreaterThan(40);

        for (Endpoint endpoint : endpoints) {
            int status = call(endpoint).getStatus();
            boolean allowed = endpoint.method() == RequestMethod.GET ? AGENT_READS.contains(endpoint.pattern())
                    : AGENT_WRITES.contains(endpoint.pattern());
            if (allowed) {
                assertThat(status).as(endpoint + " is open to the agent").isNotIn(401, 403);
            } else {
                assertThat(status).as(endpoint + " is closed to the agent").isEqualTo(403);
            }
        }
        assertThat(endpoints).as("every allowed read still exists")
                .extracting(Endpoint::pattern).containsAll(AGENT_READS);
    }

    @Test
    void shouldSeeEveryMerchantsPaymentAsTheAgentAndChangeNothing() throws Exception {
        PaymentIntent intent = paidIntent("ORDER-AGENT-1", "125000");
        long auditEvents = auditEventRepository.count();

        mockMvc.perform(as(AGENT_KEY, get("/api/payment-intents/" + intent.getId())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("SUCCESS"));
        mockMvc.perform(as(AGENT_KEY, get("/api/payment-intents/" + intent.getId() + "/case-file")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.payment.id").value(intent.getId().toString()));
        mockMvc.perform(as(AGENT_KEY, get("/api/events").param("paymentIntentId", intent.getId().toString())))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(3));
        mockMvc.perform(as(AGENT_KEY, request(org.springframework.http.HttpMethod.POST, "/api/payment-intents/" + intent.getId() + "/cancel")))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        assertThat(stateOf(intent)).isEqualTo(PaymentState.SUCCESS);
        assertThat(auditEventRepository.count()).as("reads leave no trace in the books").isEqualTo(auditEvents);
    }

    @Test
    void shouldRefuseAKeyConfiguredAsBothOperatorAndAgent() {
        String hash = Hashing.sha256Hex("pf_shared_key");
        SecurityProperties properties = new SecurityProperties(List.of(new SecurityProperties.Operator("ops-x", hash)),
                List.of(new SecurityProperties.Agent("agent-x", hash.toUpperCase())));

        assertThatThrownBy(() -> new ApiKeyAuthenticator(properties, null, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("both as an operator and as an agent");
    }

    @Test
    void shouldNameTheAgentInTheCallerNotAsAnOperator() {
        Caller agent = Caller.agent("ops-agent");

        assertThat(agent.name()).isEqualTo("agent:ops-agent");
        assertThat(agent.isOperator()).isFalse();
        assertThat(agent.isMerchant()).isFalse();
        assertThat(agent.isAgent()).isTrue();
    }
}
