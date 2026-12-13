package org.agentos.assistant

import java.io.File

internal object TaskRuntime {
    @JvmField val ROOT = org.agentos.lab.RuntimeQueueRoot.select()
    @JvmField val TASKS = File(ROOT, "tasks")
}
