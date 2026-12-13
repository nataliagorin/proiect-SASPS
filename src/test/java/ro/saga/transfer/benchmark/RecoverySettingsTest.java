package ro.saga.transfer.benchmark;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RecoverySettingsTest {

    @Test
    void defaultsAreTheApplicationYmlOnes() {
        RecoverySettings settings = RecoverySettings.from(new MockEnvironment());

        assertThat(settings.enabled()).extracting(RecoverySettings.Recovery::variant).containsExactly("V1");
        assertThat(settings.of("V2").orElseThrow().flag()).isEqualTo("app.orchestration.recovery.enabled");
        assertThat(settings.of("V3").orElseThrow().flag()).isEqualTo("app.choreography.replay.enabled");
        assertThat(settings.of("V4").orElseThrow().flag()).isEqualTo("app.twophase.recovery.enabled");
        assertThat(settings.of("V1").orElseThrow().quiescenceBound()).isEqualTo(Duration.ofMillis(11_000));
        assertThat(settings.of("STUB")).isEmpty();
    }

    @Test
    void boundFollowsTheVariantsOwnSettings() {
        RecoverySettings settings = RecoverySettings.from(new MockEnvironment()
                .withProperty("app.recovery.enabled", "false")
                .withProperty("app.choreography.replay.enabled", "true")
                .withProperty("app.choreography.replay.stale-after-ms", "6000")
                .withProperty("app.choreography.replay.interval-ms", "500"));

        assertThat(settings.of("V3").orElseThrow().quiescenceBound()).isEqualTo(Duration.ofMillis(12_500));
        assertThat(settings.of("V2").orElseThrow().quiescenceBound()).isEqualTo(Duration.ZERO);
    }

    @Test
    void acceptsTheMeasuredVariantsOwnRecoveryOrNoneAtAll() {
        RecoverySettings v2Only = RecoverySettings.from(new MockEnvironment()
                .withProperty("app.recovery.enabled", "false")
                .withProperty("app.orchestration.recovery.enabled", "true"));
        RecoverySettings none = RecoverySettings.from(new MockEnvironment()
                .withProperty("app.recovery.enabled", "false"));

        assertThatCode(() -> v2Only.requireConsistent(List.of("V2"))).doesNotThrowAnyException();
        assertThatCode(() -> none.requireConsistent(List.of("V1", "V2", "V3", "V4"))).doesNotThrowAnyException();
        assertThatCode(() -> RecoverySettings.from(new MockEnvironment()).requireConsistent(List.of("V1")))
                .doesNotThrowAnyException();
    }

    @Test
    void refusesAnotherVariantsRecovery() {
        RecoverySettings defaults = RecoverySettings.from(new MockEnvironment());

        assertThatThrownBy(() -> defaults.requireConsistent(List.of("V2")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("app.recovery.enabled=true, but V1 is not measured")
                .hasMessageContaining("V2 is measured without its recovery");
    }

    @Test
    void refusesTwoRecoveriesAndMixedCampaigns() {
        RecoverySettings two = RecoverySettings.from(new MockEnvironment()
                .withProperty("app.twophase.recovery.enabled", "true"));

        assertThatThrownBy(() -> two.requireConsistent(List.of("V1", "V4")))
                .hasMessageContaining("more than one recovery");
        assertThatThrownBy(() -> RecoverySettings.from(new MockEnvironment()).requireConsistent(List.of("V1", "V3")))
                .hasMessageContaining("V3 is measured without its recovery")
                .hasMessageContaining("scripts/run-m2.sh");
    }
}
