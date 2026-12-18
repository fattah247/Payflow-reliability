package id.fatarc.portfolio.payflowreliability.security;

import id.fatarc.portfolio.payflowreliability.common.Hashing;
import id.fatarc.portfolio.payflowreliability.merchant.MerchantApiKeyRepository;
import id.fatarc.portfolio.payflowreliability.merchant.MerchantRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/** Resolves a bearer API key to a {@link Caller}: configured operators first, then merchant keys in the database. */
@Component
public class ApiKeyAuthenticator {
    private static final Logger log = LoggerFactory.getLogger(ApiKeyAuthenticator.class);
    /** Hashes of the keys documented for local use; seeing them configured outside development is a mistake. */
    private static final Set<String> LOCAL_DEMO_KEY_HASHES = Set.of(
            Hashing.sha256Hex("pf_o_local_ops-ana"),
            Hashing.sha256Hex("pf_o_local_ops-budi"),
            Hashing.sha256Hex("pf_a_local_ops-agent"));

    private final Map<String, String> operatorNamesByKeyHash;
    private final Map<String, String> agentNamesByKeyHash;
    private final MerchantApiKeyRepository apiKeyRepository;
    private final MerchantRepository merchantRepository;

    public ApiKeyAuthenticator(SecurityProperties properties, MerchantApiKeyRepository apiKeyRepository,
                               MerchantRepository merchantRepository) {
        this.operatorNamesByKeyHash = properties.operators().stream()
                .collect(Collectors.toUnmodifiableMap(
                        operator -> operator.keySha256().toLowerCase(Locale.ROOT), SecurityProperties.Operator::name));
        this.agentNamesByKeyHash = properties.agents().stream()
                .collect(Collectors.toUnmodifiableMap(
                        agent -> agent.keySha256().toLowerCase(Locale.ROOT), SecurityProperties.Agent::name));
        if (agentNamesByKeyHash.keySet().stream().anyMatch(operatorNamesByKeyHash::containsKey)) {
            // One key must never be both: the agent's narrow scope would silently become an operator's.
            throw new IllegalStateException("An API key is configured both as an operator and as an agent.");
        }
        this.apiKeyRepository = apiKeyRepository;
        this.merchantRepository = merchantRepository;
        if (operatorNamesByKeyHash.keySet().stream().anyMatch(LOCAL_DEMO_KEY_HASHES::contains)
                || agentNamesByKeyHash.keySet().stream().anyMatch(LOCAL_DEMO_KEY_HASHES::contains)) {
            log.warn("Local demo operator or agent API keys are configured. Replace payflow.security.operators and"
                    + " payflow.security.agents outside local development.");
        }
    }

    public Optional<Caller> authenticate(String apiKey) {
        if (apiKey == null || apiKey.isBlank() || apiKey.length() > 200) {
            return Optional.empty();
        }
        String hash = Hashing.sha256Hex(apiKey);
        String operator = operatorNamesByKeyHash.get(hash);
        if (operator != null) {
            return Optional.of(Caller.operator(operator));
        }
        String agent = agentNamesByKeyHash.get(hash);
        if (agent != null) {
            return Optional.of(Caller.agent(agent));
        }
        return apiKeyRepository.findByKeyHashAndRevokedAtIsNull(hash)
                .filter(key -> merchantRepository.findById(key.getMerchantId()).map(m -> m.isActive()).orElse(false))
                .map(key -> Caller.merchant(key.getMerchantId()));
    }
}
