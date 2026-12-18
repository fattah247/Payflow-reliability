package id.fatarc.portfolio.payflowreliability.security;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

/**
 * Operators and external agents are configured, not self-registered. Only SHA-256 hashes of their API keys are kept
 * in configuration, so the config file never contains a usable credential.
 *
 * @param agents programs such as payflow-ops-agent: read-only access plus reversal proposals (ADR 031)
 */
@ConfigurationProperties("payflow.security")
public record SecurityProperties(List<Operator> operators, List<Agent> agents) {
    public SecurityProperties {
        operators = operators == null ? List.of() : List.copyOf(operators);
        agents = agents == null ? List.of() : List.copyOf(agents);
    }

    public record Operator(String name, String keySha256) {
    }

    public record Agent(String name, String keySha256) {
    }
}
