package io.github.caiocv18.turnward.worker;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * How the worker polls. The values and the reasons for them are in {@code application-worker.yml}.
 *
 * @param pollInterval pause between the end of one poll and the start of the next
 * @param firstRetry wait after a turn's first failure in a row; each one after it doubles the wait
 * @param longestRetry where the doubling stops
 * @param shutdownGrace how long a stop waits for the run in progress
 */
@ConfigurationProperties("turnward.worker")
record WorkerProperties(Duration pollInterval, Duration firstRetry, Duration longestRetry, Duration shutdownGrace) {
}
