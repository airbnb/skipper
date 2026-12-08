package com.airbnb.skipper

/**
 * Enum representing the different modes of checkpointing that can be applied to an action method.
 */
enum class CheckpointMode {
    /**
     * The action is not checkpointed on its own. Its result is saved together with the workflow
     * when a run ends.
     *
     * This behaves exactly like [EVENTUAL_CHECKPOINT] when a run stops before the workflow finishes:
     * 1. An action fails with a retryable error.
     * 2. The workflow reaches a conditional wait that is not fulfilled yet.
     *
     * In both cases the saved result is reused when the workflow resumes, so the action is not
     * executed again.
     *
     * An action with a compensation method always uses [EVENTUAL_CHECKPOINT] instead.
     */
    NO_CHECKPOINT,

    /**
     * Checkpointing will be performed immediately after the execution of the action method
     * completes. This is the recommended option for use-cases with a small number of actions that
     * want to provide a higher level of idempotence for their actions.
     */
    IMMEDIATE_CHECKPOINT,

    /**
     * Checkpointing will be performed after the workflow execution completes or gets to a state
     * where it cannot move execution further. This is the recommended option for use-cases with
     * lots of actions since it will alleviate I/O on the underlying storage.
     */
    EVENTUAL_CHECKPOINT,

    /** Default checkpointing mode. This will use the default mode set at the Guice module level. */
    DEFAULT
}
