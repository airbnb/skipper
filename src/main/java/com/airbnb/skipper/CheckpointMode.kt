package com.airbnb.skipper

/**
 * Enum representing the different modes of checkpointing that can be applied to an action method.
 */
enum class CheckpointMode {
    /**
     * Intended to skip checkpointing of the action method, but not implemented that way: the action's
     * result is still written with the workflow when the run ends, in the same write
     * [EVENTUAL_CHECKPOINT] uses. That saved result only has an effect when the run stops short and
     * the workflow is replayed later, which happens in two cases:
     * 1. The run hits a retryable error.
     * 2. The run reaches a conditional wait that is not fulfilled yet.
     *
     * In both cases the replay reuses the saved result instead of executing the action again,
     * exactly as with [EVENTUAL_CHECKPOINT]. A workflow that completes in a single run is never
     * replayed, so there the mode makes no observable difference. An action that has a compensation
     * method is always treated as [EVENTUAL_CHECKPOINT].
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
