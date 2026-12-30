package com.example.asr.boot.health;

import com.example.asr.application.port.output.ModelReadinessPort;
import com.example.asr.application.scheduler.BoundedRecognitionScheduler;
import com.example.asr.core.enums.ModelLifecycleState;
import java.util.Objects;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;

/**
 * Custom Readiness indicator (`asrModel`).
 * Included ONLY in the `readiness` group, never in `liveness`, preventing Kubernetes from
 * restarting pods during model warmup, draining or transient queue saturation.
 */
@Component("asrModel")
public class AsrModelHealthIndicator implements HealthIndicator {

    private final ModelReadinessPort readinessPort;
    private final BoundedRecognitionScheduler scheduler;

    public AsrModelHealthIndicator(
            ModelReadinessPort readinessPort,
            BoundedRecognitionScheduler scheduler) {
        this.readinessPort = Objects.requireNonNull(readinessPort, "readinessPort must not be null");
        this.scheduler = Objects.requireNonNull(scheduler, "scheduler must not be null");
    }

    @Override
    public Health health() {
        ModelLifecycleState current = readinessPort.currentState();
        Health.Builder builder = current.isReadyForTraffic() ? Health.up() : Health.outOfService();
        builder.withDetail("lifecycleState", current.name())
                .withDetail("activeTasks", scheduler.activeTasks())
                .withDetail("queuedTasks", scheduler.queuedTasks());
        String reason = readinessPort.failureReason();
        if (reason != null && !reason.isBlank()) {
            builder.withDetail("reason", reason);
        }
        return builder.build();
    }
}
