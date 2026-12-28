package io.github.caiocv18.turnward.worker;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.awaitility.Awaitility.await;

import io.github.caiocv18.turnward.domain.TurnId;
import io.github.caiocv18.turnward.domain.tool.RiskLevel;
import io.github.caiocv18.turnward.domain.turn.AlertContext;
import io.github.caiocv18.turnward.domain.turn.LlmToolCall;
import io.github.caiocv18.turnward.domain.turn.Turn;
import io.github.caiocv18.turnward.domain.turn.TurnEvent;
import io.github.caiocv18.turnward.domain.turn.TurnState;
import io.github.caiocv18.turnward.domain.turn.command.TurnDecider;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class TurnPollerTest {

    private static final Duration FIRST_WAIT = Duration.ofSeconds(10);
    private static final Duration LONGEST_WAIT = Duration.ofMinutes(5);
    private static final TurnId FIRST = new TurnId(new UUID(0, 1));
    private static final TurnId SECOND = new TurnId(new UUID(0, 2));

    private static final TurnState COMPLETED = Turn.fold(List.of(started(), new TurnEvent.LlmCallStarted("llm-2", "m"),
            new TurnEvent.LlmCallCompleted("llm-2", 1, 1, List.of(), "Done."),
            new TurnEvent.TurnCompleted("Done.", "no tool ran")));

    private final MovingClock clock = new MovingClock();
    private final List<TurnId> ran = new CopyOnWriteArrayList<>();
    private TurnPoller poller;

    @AfterEach
    void stop() {
        if (poller != null) {
            poller.stop();
        }
    }

    private TurnPoller polling(Supplier<List<TurnId>> openTurns, Function<TurnId, TurnState> run) {
        return polling(openTurns, run, Duration.ofSeconds(10));
    }

    private TurnPoller polling(Supplier<List<TurnId>> openTurns, Function<TurnId, TurnState> run, Duration grace) {
        poller = new TurnPoller(openTurns, turn -> {
            ran.add(turn);
            return run.apply(turn);
        }, new WorkerProperties(Duration.ofMillis(5), FIRST_WAIT, LONGEST_WAIT, grace), clock);
        return poller;
    }

    private static TurnEvent started() {
        return new TurnEvent.TurnStarted("fp-1", "acme", "critical", new AlertContext("HighErrorRate", Map.of(),
                Map.of(), Instant.parse("2026-12-28T12:00:00Z")));
    }

    private static TurnState afterFailedCalls(int calls) {
        return Turn.fold(withFailedCalls(List.of(started()), calls));
    }

    private static List<TurnEvent> withFailedCalls(List<TurnEvent> before, int calls) {
        List<TurnEvent> events = new ArrayList<>(before);
        for (int i = 0; i < calls; i++) {
            String callId = "llm-" + (events.size() + 1);
            events.add(new TurnEvent.LlmCallStarted(callId, "m"));
            events.add(new TurnEvent.LlmCallFailed(callId, "connection refused"));
        }
        return List.copyOf(events);
    }

    /** The model answered: it asked for a metric, and the metric was read. */
    private static List<TurnEvent> withAToolThatRan(List<TurnEvent> before) {
        List<TurnEvent> events = new ArrayList<>(before);
        String callId = "llm-" + (events.size() + 1);
        String toolCallId = callId + "_0";
        events.add(new TurnEvent.LlmCallStarted(callId, "m"));
        events.add(new TurnEvent.LlmCallCompleted(callId, 1, 1,
                List.of(new LlmToolCall(toolCallId, "query_metrics", Map.of())), ""));
        events.add(new TurnEvent.ToolCallProposed(toolCallId, "query_metrics", Map.of(), RiskLevel.READ_ONLY));
        events.add(new TurnEvent.ToolCallStarted(toolCallId, "key"));
        events.add(new TurnEvent.ToolCallCompleted(toolCallId, "5% of errors"));
        return List.copyOf(events);
    }

    private static TurnState waitingForAHuman() {
        return Turn.fold(List.of(started(), new TurnEvent.LlmCallStarted("llm-2", "m"),
                new TurnEvent.LlmCallCompleted("llm-2", 1, 1, List.of(new LlmToolCall("t", "rollback", Map.of())), ""),
                new TurnEvent.ToolCallProposed("t", "rollback", Map.of(), RiskLevel.DANGEROUS),
                new TurnEvent.ApprovalRequested("t")));
    }

    /** How long the poller leaves the turn alone from now on, to the second. */
    private Duration waitUntilItRunsAgain() {
        int before = ran.size();
        Instant from = clock.instant();
        while (ran.size() == before) {
            clock.advance(Duration.ofSeconds(1));
            poller.poll();
        }
        return Duration.between(from, clock.instant());
    }

    @Test
    void aTurnThatThrowsDoesNotStopTheOthers() {
        polling(() -> List.of(FIRST, SECOND), turn -> {
            if (turn.equals(FIRST)) {
                throw new IllegalStateException("stream rejected the event");
            }
            return COMPLETED;
        });

        poller.poll();

        assertThat(ran).containsExactly(FIRST, SECOND);
    }

    /** An Error too: a class that fails to load for one turn must not cost the rest of the list. */
    @Test
    void anErrorDoesNotStopTheOthersEither() {
        polling(() -> List.of(FIRST, SECOND), turn -> {
            if (turn.equals(FIRST)) {
                throw new NoClassDefFoundError("provider");
            }
            return COMPLETED;
        });

        poller.poll();

        assertThat(ran).containsExactly(FIRST, SECOND);
    }

    @Test
    void eachFailedModelCallWaitsLongerThanTheLastOneUpToTheLongestWait() {
        polling(() -> List.of(FIRST), turn -> afterFailedCalls(1));
        poller.poll();

        List<Duration> waits = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            waits.add(waitUntilItRunsAgain());
        }

        assertThat(waits).extracting(Duration::toSeconds).containsExactly(10L, 20L, 40L, 80L, 160L, 300L, 300L);
    }

    @Test
    void aTurnThatKeepsThrowingIsRetriedLessAndLessToo() {
        polling(() -> List.of(FIRST), turn -> {
            throw new IllegalArgumentException("unknown event type");
        });
        poller.poll();

        assertThat(waitUntilItRunsAgain()).isEqualTo(FIRST_WAIT);
        assertThat(waitUntilItRunsAgain()).isEqualTo(FIRST_WAIT.multipliedBy(2));
    }

    @Test
    void theWaitOfOneTurnDoesNotHoldAnother() {
        polling(() -> List.of(FIRST, SECOND), turn -> turn.equals(FIRST) ? afterFailedCalls(1) : waitingForAHuman());

        poller.poll();
        poller.poll();

        assertThat(ran).containsExactly(FIRST, SECOND, SECOND);
    }

    @Test
    void aTurnThatMovesOnForgetsItsFailures() {
        List<TurnState> outcomes = new ArrayList<>(List.of(afterFailedCalls(1), afterFailedCalls(2),
                waitingForAHuman(), afterFailedCalls(1), COMPLETED));
        polling(() -> List.of(FIRST), turn -> outcomes.removeFirst());
        poller.poll();

        assertThat(waitUntilItRunsAgain()).isEqualTo(FIRST_WAIT);
        assertThat(waitUntilItRunsAgain()).isEqualTo(FIRST_WAIT.multipliedBy(2));
        assertThat(waitUntilItRunsAgain()).as("parked: looked at on every poll").isEqualTo(Duration.ofSeconds(1));
        assertThat(waitUntilItRunsAgain()).as("counted from the start again").isEqualTo(FIRST_WAIT);
    }

    /** One run goes on after each answer, so the failure that ends it may not follow the one before it. */
    @Test
    void anAnswerBetweenTwoFailuresStartsTheWaitAgain() {
        List<TurnEvent> down = withFailedCalls(List.of(started()), 2);
        List<TurnEvent> backAndDownAgain = withFailedCalls(withAToolThatRan(down), 1);
        List<TurnState> outcomes = new ArrayList<>(List.of(afterFailedCalls(1), Turn.fold(down),
                Turn.fold(backAndDownAgain), Turn.fold(withFailedCalls(backAndDownAgain, 1)), COMPLETED));
        polling(() -> List.of(FIRST), turn -> outcomes.removeFirst());
        poller.poll();

        assertThat(waitUntilItRunsAgain()).isEqualTo(FIRST_WAIT);
        assertThat(waitUntilItRunsAgain()).isEqualTo(FIRST_WAIT.multipliedBy(2));
        assertThat(waitUntilItRunsAgain()).as("the model had answered").isEqualTo(FIRST_WAIT);
        assertThat(waitUntilItRunsAgain()).as("and then it did not").isEqualTo(FIRST_WAIT.multipliedBy(2));
    }

    /** An error comes with no state, so it cannot tell that the model answered: the wait keeps growing. */
    @Test
    void anErrorIsOneMoreFailureInTheRow() {
        List<TurnEvent> withTools = withAToolThatRan(List.of(started()));
        List<Supplier<TurnState>> outcomes = new ArrayList<>(List.of(TurnPollerTest::storeIsDown,
                () -> Turn.fold(withFailedCalls(withTools, 1)), TurnPollerTest::storeIsDown,
                () -> Turn.fold(withFailedCalls(withTools, 2)),
                () -> Turn.fold(withFailedCalls(withAToolThatRan(withFailedCalls(withTools, 2)), 1)),
                () -> COMPLETED));
        polling(() -> List.of(FIRST), turn -> outcomes.removeFirst().get());
        poller.poll();

        List<Duration> waits = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            waits.add(waitUntilItRunsAgain());
        }

        assertThat(waits).extracting(Duration::toSeconds).containsExactly(10L, 20L, 40L, 80L, 10L);
    }

    private static TurnState storeIsDown() {
        throw new IllegalStateException("connection refused");
    }

    /** The next run only writes TurnFailed, so waiting would leave a dead turn open for minutes. */
    @Test
    void aTurnWithNoModelCallLeftIsClosedOnTheNextPoll() {
        polling(() -> List.of(FIRST), turn -> afterFailedCalls(TurnDecider.MAX_LLM_CALLS));

        poller.poll();
        poller.poll();

        assertThat(ran).containsExactly(FIRST, FIRST);
    }

    @Test
    void aStoreThatIsDownIsAskedAgainOnTheNextPoll() {
        AtomicBoolean down = new AtomicBoolean(true);
        polling(() -> {
            if (down.get()) {
                throw new IllegalStateException("connection refused");
            }
            return List.of(FIRST);
        }, turn -> COMPLETED);

        assertThatCode(() -> poller.poll()).doesNotThrowAnyException();
        down.set(false);
        poller.poll();

        assertThat(ran).containsExactly(FIRST);
    }

    @Test
    void pollsOnOneThreadOfItsOwnUntilStopped() {
        List<String> threads = new CopyOnWriteArrayList<>();
        polling(() -> List.of(FIRST), turn -> {
            threads.add(Thread.currentThread().getName());
            return waitingForAHuman();
        });

        poller.start();
        assertThat(poller.isRunning()).isTrue();
        await().until(() -> threads.size() > 3);
        poller.stop();

        assertThat(poller.isRunning()).isFalse();
        int whenStopped = threads.size();
        assertThat(threads).containsOnly("turn-poller");
        assertThat(ran).as("nothing runs after stop returns").hasSize(whenStopped);
    }

    /** A paused context is started again, so a stop must not be the end of the poller. */
    @Test
    void startsAgainAfterAStop() {
        polling(() -> List.of(FIRST), turn -> waitingForAHuman());
        poller.start();
        await().until(() -> !ran.isEmpty());
        poller.stop();
        ran.clear();

        poller.start();

        await().until(() -> !ran.isEmpty());
    }

    @Test
    void stoppingLetsTheRunInProgressFinishAndStartsNoOther() throws InterruptedException {
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch answer = new CountDownLatch(1);
        List<TurnId> finished = new CopyOnWriteArrayList<>();
        polling(() -> List.of(FIRST, SECOND), turn -> {
            running.countDown();
            awaitQuietly(answer);
            finished.add(turn);
            return COMPLETED;
        });
        poller.start();
        assertThat(running.await(10, TimeUnit.SECONDS)).isTrue();

        Thread stopping = Thread.ofPlatform().start(poller::stop);
        await().until(() -> stopping.getState() == Thread.State.TIMED_WAITING);
        answer.countDown();
        stopping.join(Duration.ofSeconds(10));

        assertThat(finished).containsExactly(FIRST);
        assertThat(ran).containsExactly(FIRST);
    }

    @Test
    void stoppingGivesUpOnARunLongerThanTheGrace() throws InterruptedException {
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch answer = new CountDownLatch(1);
        polling(() -> List.of(FIRST), turn -> {
            running.countDown();
            awaitQuietly(answer);
            return COMPLETED;
        }, Duration.ofMillis(50));
        poller.start();
        assertThat(running.await(10, TimeUnit.SECONDS)).isTrue();

        poller.stop();

        assertThat(poller.isRunning()).isFalse();
        answer.countDown();
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException interrupted) {
            throw new AssertionError("the run in progress must not be interrupted", interrupted);
        }
    }

    private static final class MovingClock extends Clock {

        private Instant now = Instant.parse("2026-12-28T12:00:00Z");

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
