package com.societix.copilot.internal;

import java.util.concurrent.Executor;

/**
 * Where conversation turns are answered, off the request thread (SOC-181 part 3). The default runs each
 * turn on its own virtual thread; {@link CopilotTurnWorker} bounds how many run at once.
 */
public interface CopilotTurnExecutor extends Executor {}
