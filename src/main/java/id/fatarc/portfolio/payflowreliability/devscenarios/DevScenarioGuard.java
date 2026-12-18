package id.fatarc.portfolio.payflowreliability.devscenarios;

import org.springframework.core.env.Environment;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Refuses to start the scenario seeder anywhere but a local, simulated setup. The seeder corrupts data on purpose
 * (it deletes a ledger journal, backdates a provider call), so being switched on by mistake must stop the application,
 * not quietly seed a real database.
 */
final class DevScenarioGuard {
    static final Set<String> PRODUCTION_PROFILES = Set.of("prod", "production", "live");

    private DevScenarioGuard() {
    }

    static List<String> problems(Environment environment) {
        List<String> problems = new ArrayList<>();
        Arrays.stream(environment.getActiveProfiles())
                .filter(profile -> PRODUCTION_PROFILES.contains(profile.toLowerCase(Locale.ROOT)))
                .forEach(profile -> problems.add("The '" + profile + "' profile is active."));
        if (!blank(environment.getProperty("payflow.provider.base-url"))) {
            problems.add("A real payment provider is configured (payflow.provider.base-url).");
        }
        if (!blank(environment.getProperty("payflow.bank.base-url"))) {
            problems.add("A real bank statement feed is configured (payflow.bank.base-url).");
        }
        for (String simulator : List.of("provider-sim", "bank-sim", "merchant-sim")) {
            if (!environment.getProperty("payflow." + simulator + ".enabled", Boolean.class, false)) {
                problems.add("The scenarios need the " + simulator + " (payflow." + simulator + ".enabled=true).");
            }
        }
        return problems;
    }

    static void check(Environment environment) {
        List<String> problems = problems(environment);
        if (!problems.isEmpty()) {
            throw new IllegalStateException("The dev-scenarios profile seeds broken data on purpose and runs only against"
                    + " the local simulators: " + String.join(" ", problems));
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
