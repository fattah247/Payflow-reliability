package id.fatarc.portfolio.payflowreliability.security;

import id.fatarc.portfolio.payflowreliability.common.ErrorCode;
import id.fatarc.portfolio.payflowreliability.idempotency.IdempotencyFilter;
import id.fatarc.portfolio.payflowreliability.idempotency.IdempotencyService;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.authentication.AnonymousAuthenticationFilter;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.List;

/**
 * Stateless API-key authentication. Merchants may only create and read their own payments and
 * refunds, and manage their own webhook endpoint and events; everything operational needs an operator. An external
 * agent reads the listed investigation views and may propose a reversal, nothing else (ADR 031). The
 * provider webhook and the provider and bank simulators authenticate themselves (HMAC signature, simulator keys),
 * so they bypass API keys; the local merchant simulator stands in for shops' public webhook receivers.
 */
@Configuration
public class SecurityConfig implements WebMvcConfigurer {
    private static final String MERCHANT = Role.MERCHANT.name();
    private static final String OPERATOR = Role.OPERATOR.name();
    private static final String AGENT = Role.AGENT.name();

    /**
     * What an external agent may read, besides payments and merchant events (listed with their own rules). An allow-list:
     * an endpoint added later stays operator-only until it is added here on purpose. Every one of these is a GET.
     */
    static final String[] AGENT_READS = {
            "/api/payment-intents/*/case-file",
            "/api/ledger/journals", "/api/ledger/balances", "/api/ledger/invariants",
            "/api/outbox", "/api/outbox/*",
            "/api/webhook-attempts",
            "/api/bank/statements", "/api/bank/lines",
            "/api/reconciliation/breaks", "/api/reconciliation/breaks/*", "/api/reconciliation/three-way/batches/*",
            "/api/review-cases", "/api/review-cases/*",
            "/api/settlements/batches", "/api/settlements/batches/*/items", "/api/settlements/backlog",
            "/api/operations/worklist", "/api/operations/money-at-risk", "/api/operations/invariants", "/api/operations/summary"
    };

    @Bean
    public SecurityFilterChain apiSecurity(HttpSecurity http, ApiKeyAuthenticator authenticator,
                                           ApiErrorWriter errorWriter, IdempotencyService idempotencyService)
            throws Exception {
        http
                .csrf(AbstractHttpConfigurer::disable)
                .httpBasic(AbstractHttpConfigurer::disable)
                .formLogin(AbstractHttpConfigurer::disable)
                .logout(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .addFilterBefore(new ApiKeyAuthenticationFilter(authenticator), AnonymousAuthenticationFilter.class)
                .addFilterAfter(new IdempotencyFilter(idempotencyService, errorWriter), AuthorizationFilter.class)
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint((request, response, ex) -> {
                            response.setHeader("WWW-Authenticate", "Bearer");
                            errorWriter.write(response, ErrorCode.UNAUTHENTICATED,
                                    "Send a valid API key as 'Authorization: Bearer <key>'.");
                        })
                        .accessDeniedHandler((request, response, ex) ->
                                errorWriter.write(response, ErrorCode.FORBIDDEN, "This API key may not call this endpoint.")))
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers("/error", "/actuator/health", "/actuator/health/**", "/actuator/info").permitAll()
                        .requestMatchers(HttpMethod.POST, "/fake-provider/webhook").permitAll()
                        .requestMatchers("/provider-sim/**", "/bank-sim/**", "/merchant-sim/**").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/payment-intents").hasRole(MERCHANT)
                        .requestMatchers(HttpMethod.POST, "/api/payment-intents/*/start").hasAnyRole(MERCHANT, OPERATOR)
                        .requestMatchers(HttpMethod.POST, "/api/payment-intents/*/cancel").hasAnyRole(MERCHANT, OPERATOR)
                        // Only the shop can relay the customer's confirmation: an operator confirming a step-up would defeat it.
                        .requestMatchers(HttpMethod.POST, "/api/payment-intents/*/confirm").hasRole(MERCHANT)
                        .requestMatchers(HttpMethod.GET, "/api/payment-intents", "/api/payment-intents/*").hasAnyRole(MERCHANT, OPERATOR, AGENT)
                        .requestMatchers(HttpMethod.POST, "/api/refunds/payment-intents/*").hasAnyRole(MERCHANT, OPERATOR)
                        .requestMatchers(HttpMethod.GET, "/api/refunds/**").hasAnyRole(MERCHANT, OPERATOR)
                        .requestMatchers(HttpMethod.POST, "/api/refunds/*/cancel").hasAnyRole(MERCHANT, OPERATOR)
                        // The shop's own notifications: its endpoint and secret are its own; operators read and redeliver events.
                        .requestMatchers("/api/webhook-endpoint", "/api/webhook-endpoint/**").hasRole(MERCHANT)
                        .requestMatchers(HttpMethod.GET, "/api/events", "/api/events/*").hasAnyRole(MERCHANT, OPERATOR, AGENT)
                        .requestMatchers(HttpMethod.POST, "/api/events/*/redeliver").hasAnyRole(MERCHANT, OPERATOR)
                        .requestMatchers(HttpMethod.GET, AGENT_READS).hasAnyRole(OPERATOR, AGENT)
                        // The agent's one write: a reversal proposal (maker only). Approving stays with operators.
                        .requestMatchers(HttpMethod.POST, "/api/payment-intents/*/reversal-requests").hasAnyRole(OPERATOR, AGENT)
                        .anyRequest().hasRole(OPERATOR));
        return http.build();
    }

    @Override
    public void addArgumentResolvers(List<HandlerMethodArgumentResolver> resolvers) {
        resolvers.add(new CallerArgumentResolver());
    }
}
