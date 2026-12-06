package org.agentos.lab;

/**
 * Starts the slow device reads a turn's context needs as soon as the turn is known (broker start,
 * a task's dispatch), so they run while the agent connection and session open instead of after.
 * Everything here only warms caches; the turn's preparation still reads them under its own budget.
 */
final class TurnPrefetch {
    private TurnPrefetch() {}

    /** Build properties and the app catalog: once at broker start, refreshed in the background after. */
    static void device() {
        try { HarnessEnvironment.warm(); PhoneAppCatalog.warm(); }
        catch (RuntimeException unavailable) { System.err.println("turn prefetch unavailable: " + unavailable.getClass().getSimpleName()); }
    }

    /** Everything a turn for [prompt] reads: the device reads and the memory board and card. */
    static void turn(String prompt) {
        device();
        try { MemoryContext.shared().prefetch(prompt); }
        catch (RuntimeException unavailable) { System.err.println("memory prefetch unavailable: " + unavailable.getClass().getSimpleName()); }
    }
}
