package id.fatarc.portfolio.payflowreliability.devscenarios;

import id.fatarc.portfolio.payflowreliability.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The scenario seeder breaks data on purpose, so it exists only in a local, simulated setup. */
class DevScenarioGuardTest extends IntegrationTest {
    @Autowired
    private ApplicationContext context;

    private static MockEnvironment local(String... profiles) {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("payflow.provider-sim.enabled", "true")
                .withProperty("payflow.bank-sim.enabled", "true")
                .withProperty("payflow.merchant-sim.enabled", "true");
        environment.setActiveProfiles(profiles);
        return environment;
    }

    @Test
    void shouldNotExistWithoutTheDevScenariosProfile() {
        assertThat(context.getBeanNamesForType(ScenarioSeeder.class)).isEmpty();
    }

    @Test
    void shouldAcceptTheLocalSimulatedSetup() {
        assertThat(DevScenarioGuard.problems(local("dev-scenarios"))).isEmpty();
    }

    @Test
    void shouldRefuseToRunNextToAProductionProfile() {
        for (String profile : new String[]{"prod", "production", "PROD", "live"}) {
            assertThatThrownBy(() -> DevScenarioGuard.check(local("dev-scenarios", profile)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("'" + profile + "' profile is active");
        }
    }

    @Test
    void shouldRefuseARealProviderOrBankOrMissingSimulators() {
        assertThat(DevScenarioGuard.problems(local("dev-scenarios").withProperty("payflow.provider.base-url", "https://psp.example")))
                .singleElement().asString().contains("real payment provider");
        assertThat(DevScenarioGuard.problems(local("dev-scenarios").withProperty("payflow.bank.base-url", "https://bank.example")))
                .singleElement().asString().contains("real bank");
        assertThat(DevScenarioGuard.problems(local("dev-scenarios").withProperty("payflow.bank-sim.enabled", "false")))
                .singleElement().asString().contains("bank-sim");
    }
}
