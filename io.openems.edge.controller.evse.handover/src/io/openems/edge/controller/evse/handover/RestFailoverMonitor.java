package io.openems.edge.controller.evse.handover;

final class RestFailoverMonitor {

    enum State {
        HEALTHY,
        DEGRADED,
        FAILED,
        RECOVERING
    }

    private State state = State.RECOVERING;
    private long failureSince = -1;
    private long recoverySince = -1;
    private boolean failoverRequired;

    State update(boolean healthy, long now,
            int failureTimeoutSeconds, int recoverySeconds) {

        if (!healthy) {
            this.recoverySince = -1;

            if (this.failureSince < 0) {
                this.failureSince = now;
            }

            if (now - this.failureSince
                    >= Math.max(1L, failureTimeoutSeconds) * 1000L) {
                this.failoverRequired = true;
            }

            this.state = this.failoverRequired
                    ? State.FAILED : State.DEGRADED;

        } else {
            this.failureSince = -1;

            if (this.state == State.HEALTHY) {
                return this.state;
            }

            if (this.recoverySince < 0) {
                this.recoverySince = now;
            }

            if (now - this.recoverySince
                    >= Math.max(1L, recoverySeconds) * 1000L) {
                this.state = State.HEALTHY;
                this.failoverRequired = false;
            } else {
                this.state = State.RECOVERING;
            }
        }

        return this.state;
    }

    boolean isLocalControlAllowed() {
        return this.state == State.HEALTHY;
    }

    boolean isFailoverRequired() {
        return this.failoverRequired;
    }
}
