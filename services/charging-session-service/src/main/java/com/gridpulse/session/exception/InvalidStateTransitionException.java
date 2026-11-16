package com.gridpulse.session.exception;

import com.gridpulse.session.domain.SessionStatus;

public class InvalidStateTransitionException extends RuntimeException {

    private final SessionStatus from;
    private final SessionStatus to;
    private final SessionStatus.TransitionTrigger trigger;

    public InvalidStateTransitionException(SessionStatus from, SessionStatus to,
                                            SessionStatus.TransitionTrigger trigger) {
        super("Cannot transition from " + from + " to " + to + " via " + trigger);
        this.from = from;
        this.to = to;
        this.trigger = trigger;
    }

    public SessionStatus getFrom() { return from; }
    public SessionStatus getTo() { return to; }
    public SessionStatus.TransitionTrigger getTrigger() { return trigger; }
}
