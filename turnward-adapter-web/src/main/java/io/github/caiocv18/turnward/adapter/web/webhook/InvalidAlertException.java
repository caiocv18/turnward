package io.github.caiocv18.turnward.adapter.web.webhook;

import java.util.List;

/** The body cannot start a turn; nothing was written. Answered with 400, so the sender does not retry it as is. */
final class InvalidAlertException extends RuntimeException {

    private final List<String> problems;

    InvalidAlertException(List<String> problems) {
        super(String.join("; ", problems));
        this.problems = List.copyOf(problems);
    }

    List<String> problems() {
        return problems;
    }
}
