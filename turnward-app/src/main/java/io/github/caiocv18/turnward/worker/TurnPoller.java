package io.github.caiocv18.turnward.worker;

import io.github.caiocv18.turnward.domain.TurnId;
import io.github.caiocv18.turnward.domain.turn.LlmOutcome;
import io.github.caiocv18.turnward.domain.turn.TurnState;
import io.github.caiocv18.turnward.domain.turn.TurnStatus;
import io.github.caiocv18.turnward.domain.turn.command.TurnDecider;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.SmartLifecycle;

/**
 * Runs every open turn, one after the other, on one thread. A turn that waits for a human is run too and stays where
 * it is, which is how an approval written by the api role is noticed.
 *
 * <p>This is where a turn waits when the model is down: {@code AdvanceTurn} ends the run at the first failed call, and
 * that call is one of the {@link TurnDecider#MAX_LLM_CALLS} of the turn. A fixed short pause would spend them all in
 * seconds, so the wait doubles with every failure in a row, and starts again once the model has answered. It lives in
 * memory: a worker that restarts tries at once, which costs each waiting turn one call.
 *
 * <p>One worker process at a time until the lease exists (ADR-0006): two would run the same turn.
 */
final class TurnPoller implements SmartLifecycle {

    private static final Logger LOG = LoggerFactory.getLogger(TurnPoller.class);

    private final Supplier<List<TurnId>> openTurns;
    private final Function<TurnId, TurnState> run;
    private final WorkerProperties settings;
    private final Clock clock;

    // Only the polling thread touches it.
    private final Map<TurnId, Wait> waits = new HashMap<>();

    private volatile ScheduledExecutorService thread;
    private volatile boolean stopping;

    TurnPoller(Supplier<List<TurnId>> openTurns, Function<TurnId, TurnState> run, WorkerProperties settings,
            Clock clock) {
        this.openTurns = Objects.requireNonNull(openTurns, "openTurns");
        this.run = Objects.requireNonNull(run, "run");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** The thread is not a daemon: the worker has no web server, so it is what keeps the process up. */
    @Override
    public void start() {
        stopping = false;
        thread = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("turn-poller").daemon(false).factory());
        thread.scheduleWithFixedDelay(this::poll, 0, settings.pollInterval().toMillis(), TimeUnit.MILLISECONDS);
    }

    /**
     * Starts no other turn and waits for the one in progress. The run is never interrupted: past the grace it is left
     * behind, and its stream reads as a crash, which the next worker knows how to take over.
     */
    @Override
    public void stop() {
        ScheduledExecutorService polling = thread;
        if (polling == null) {
            return;
        }
        stopping = true;
        polling.shutdown();
        try {
            if (!polling.awaitTermination(settings.shutdownGrace().toMillis(), TimeUnit.MILLISECONDS)) {
                LOG.warn("a turn is still running after {}: leaving it for the next worker", settings.shutdownGrace());
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        thread = null;
    }

    @Override
    public boolean isRunning() {
        return thread != null;
    }

    /** Never throws: the executor drops a task that did, and the worker would stay up doing nothing. */
    void poll() {
        List<TurnId> open;
        try {
            open = openTurns.get();
        } catch (RuntimeException | Error failure) {
            LOG.error("could not list the open turns; asking again in {}", settings.pollInterval(), failure);
            return;
        }
        waits.keySet().retainAll(Set.copyOf(open));
        for (TurnId turn : open) {
            if (stopping) {
                return;
            }
            Wait wait = waits.get(turn);
            if (wait == null || !clock.instant().isBefore(wait.until())) {
                advance(turn);
            }
        }
    }

    private void advance(TurnId turn) {
        try {
            TurnState state = run.apply(turn);
            if (state.status().isTerminal()) {
                LOG.info("turn {} ended: {}", turn, state.status());
            }
            if (modelFailedWithCallsLeft(state)) {
                LOG.warn("turn {}: model call {} of {} failed; trying again in {}", turn, state.llmCallsStarted(),
                        TurnDecider.MAX_LLM_CALLS, waitLonger(turn, state.toolCalls().size()));
            } else {
                waits.remove(turn);
            }
        } catch (RuntimeException | Error failure) {
            // No state came back, so the count stays the one last seen, if any.
            Wait last = waits.get(turn);
            int toolCalls = last == null ? Integer.MAX_VALUE : last.toolCalls();
            LOG.error("turn {} stopped with an error; trying again in {}", turn, waitLonger(turn, toolCalls), failure);
        }
    }

    /** With no call left the next run only writes the failure, so there is nothing to wait for. */
    private static boolean modelFailedWithCallsLeft(TurnState state) {
        return state.status() == TurnStatus.ACTIVE && state.lastLlmOutcome() == LlmOutcome.FAILED
                && state.llmCallsStarted() < TurnDecider.MAX_LLM_CALLS;
    }

    /**
     * More tool calls than at the last failure mean that the model answered in between, which starts a new row: an
     * answer without a tool ends the turn, and a tool call never leaves the state.
     */
    private Duration waitLonger(TurnId turn, int toolCalls) {
        Wait last = waits.get(turn);
        boolean inARow = last != null && toolCalls <= last.toolCalls();
        Duration length = inARow ? last.length().multipliedBy(2) : settings.firstRetry();
        if (length.compareTo(settings.longestRetry()) > 0) {
            length = settings.longestRetry();
        }
        waits.put(turn, new Wait(length, clock.instant().plus(length), toolCalls));
        return length;
    }

    /** @param toolCalls how many tool calls the turn had when it failed; the largest int when an error hid it */
    private record Wait(Duration length, Instant until, int toolCalls) {
    }
}
