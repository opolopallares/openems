package io.openems.edge.controller.evse.handover;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import io.openems.edge.controller.evse.handover.RestFailoverMonitor.State;

public class RestFailoverMonitorTest {

    private final RestFailoverMonitor monitor = new RestFailoverMonitor();

    private State update(boolean healthy, long seconds) {
        return this.monitor.update(healthy, seconds * 1000L, 120, 300);
    }

    private void initializeHealthy() {
        this.update(true, 0);
        assertEquals(State.HEALTHY, this.update(true, 300));
    }

    @Test
    public void testStartupRecovery() {
        assertEquals(State.RECOVERING, this.update(true, 0));
        assertFalse(this.monitor.isLocalControlAllowed());

        assertEquals(State.RECOVERING, this.update(true, 299));
        assertEquals(State.HEALTHY, this.update(true, 300));

        assertTrue(this.monitor.isLocalControlAllowed());
        assertFalse(this.monitor.isFailoverRequired());
    }

    @Test
    public void testShortOutage() {
        this.initializeHealthy();

        assertEquals(State.DEGRADED, this.update(false, 310));
        assertFalse(this.monitor.isLocalControlAllowed());

        assertEquals(State.DEGRADED, this.update(false, 429));
        assertFalse(this.monitor.isFailoverRequired());

        assertEquals(State.RECOVERING, this.update(true, 430));
        assertFalse(this.monitor.isFailoverRequired());
        assertFalse(this.monitor.isLocalControlAllowed());

        assertEquals(State.HEALTHY, this.update(true, 730));
        assertTrue(this.monitor.isLocalControlAllowed());
    }

    @Test
    public void testFailureTimeout() {
        this.initializeHealthy();

        assertEquals(State.DEGRADED, this.update(false, 310));
        assertEquals(State.DEGRADED, this.update(false, 429));
        assertFalse(this.monitor.isFailoverRequired());

        assertEquals(State.FAILED, this.update(false, 430));
        assertTrue(this.monitor.isFailoverRequired());
        assertFalse(this.monitor.isLocalControlAllowed());
    }

    @Test
    public void testRecoveryAfterFailover() {
        this.initializeHealthy();

        this.update(false, 310);
        this.update(false, 430);

        assertEquals(State.RECOVERING, this.update(true, 500));
        assertTrue(this.monitor.isFailoverRequired());

        assertEquals(State.RECOVERING, this.update(true, 799));
        assertTrue(this.monitor.isFailoverRequired());
        assertFalse(this.monitor.isLocalControlAllowed());

        assertEquals(State.HEALTHY, this.update(true, 800));
        assertFalse(this.monitor.isFailoverRequired());
        assertTrue(this.monitor.isLocalControlAllowed());
    }

    @Test
    public void testInterruptedRecovery() {
        this.initializeHealthy();

        this.update(false, 310);
        this.update(false, 430);

        assertEquals(State.RECOVERING, this.update(true, 500));
        assertEquals(State.RECOVERING, this.update(true, 799));

        assertEquals(State.FAILED, this.update(false, 800));
        assertTrue(this.monitor.isFailoverRequired());

        assertEquals(State.RECOVERING, this.update(true, 810));
        assertEquals(State.RECOVERING, this.update(true, 1109));
        assertFalse(this.monitor.isLocalControlAllowed());

        assertEquals(State.HEALTHY, this.update(true, 1110));
        assertTrue(this.monitor.isLocalControlAllowed());
        assertFalse(this.monitor.isFailoverRequired());
    }
}
