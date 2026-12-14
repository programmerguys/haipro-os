package org.agentos.lab;

/** The isolated bridge host runs the inbox explicitly. Production wakes its task scan. */
final class TaskBroker {
    static final TaskBroker WAKE = new TaskBroker();
    void post() {}
}
