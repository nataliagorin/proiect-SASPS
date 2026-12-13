package ro.saga.transfer.benchmark;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

@Component
@Profile("benchmark")
public class BenchmarkRunner implements CommandLineRunner {

    private final BenchmarkCampaign campaign;
    private final RecoveryCheck recoveryCheck;
    private final ConfigurableApplicationContext context;
    private final String mode;

    public BenchmarkRunner(BenchmarkCampaign campaign, RecoveryCheck recoveryCheck,
                           ConfigurableApplicationContext context,
                           @Value("${app.benchmark.mode:measure}") String mode) {
        if (!mode.equals("measure") && !mode.equals("recovery-only")) {
            throw new IllegalArgumentException("app.benchmark.mode must be measure or recovery-only: " + mode);
        }
        this.campaign = campaign;
        this.recoveryCheck = recoveryCheck;
        this.context = context;
        this.mode = mode;
    }

    @Override
    public void run(String... args) {
        boolean failed = mode.equals("recovery-only")
                ? !recoveryCheck.run().passedGate()
                : campaign.run().failedRuns() > 0;
        int exitCode = failed ? 1 : 0;
        // The scheduler threads (RecoveryJob) keep the JVM alive, so the exit is explicit.
        System.exit(SpringApplication.exit(context, () -> exitCode));
    }
}
