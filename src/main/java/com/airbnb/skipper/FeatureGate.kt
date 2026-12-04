package com.airbnb.skipper

/**
 * A simple component that allows the gating of new features at a per-app level.
 *
 * This is useful to prevent new features from being enabled for all apps at once, and instead
 * allow for a controlled rollout.
 *
 * The way you would typically use this is by injecting `FeatureGate` into the component that
 * needs to check if a feature is enabled, and then calling `isEnabled` with the feature key.
 *
 * ```
 * @Inject
 * private lateinit var featureGate: FeatureGate
 *
 * fun myMethod() {
 *   if (featureGate.isEnabled(FeatureGate.Keys.TEST_FEATURE)) {
 *     // Feature is enabled
 *   } else {
 *     // Feature is not enabled
 *   }
 * }
 * ```
 */
interface FeatureGate {
    /**
     * Check if a feature is enabled for the current app.
     *
     * @param featureKey The key of the feature to check
     * @return true if the feature is enabled, false otherwise
     */
    fun isEnabled(featureKey: Keys): Boolean

    /**
     * The feature object that is stored in the config as a JSON object.
     */
    class Feature {
        /**
         * The list of apps for which the feature is enabled. If the list contains either the name of
         * the app or "all", the feature is enabled for the app. The name of the app is the value for
         * [SkipperConfig.serviceName].
         */
        @JvmField var enabledApps: MutableList<String> = mutableListOf()
    }

    /**
     * The keys of the features that can be enabled.
     *
     * The name of the key must match the name of the feature in the feature-gate configuration
     * (e.g. `feature_gates.<feature_key>`).
     *
     * `enabledByDefault` is what [InMemoryFeatureGate] answers unless overridden.
     */
    enum class Keys(val key: String, val enabledByDefault: Boolean = true) {
        TEST_FEATURE("test_feature"),
        AUTOMATIC_LEASE_RENEWAL("automatic_lease_renewal"),
        FORCE_SIGNAL_WORKFLOW_EXEC_IN_SCHEDULER("force_signal_workflow_exec_in_scheduler"),
        CREATE_EXISTING_WORKFLOW_IS_NOOP("create_existing_workflow_is_noop"),
        TASK_PARTITIONING("task_partitioning"),

        /**
         * Fetch scheduler tasks one fair-share queue at a time, each workflow class being its own
         * queue, so that a workflow class with a huge backlog cannot keep the tasks of the others from
         * being fetched. See [SkipperConfig.schedulerQueueWeights]. Turning it off goes back to one
         * random sample of everything that is ready.
         *
         * Like the other keys it is on only where the gate answers true. [InMemoryFeatureGate] does by
         * default. A host gate that answers false for keys it has not been told about must enable
         * `fair_share_fetch`; until it does, fetches are the random sample and the weights do nothing.
         */
        FAIR_SHARE_FETCH("fair_share_fetch"),

        /**
         * Kill switch for signal persistence. When enabled for an app, signals annotated with
         * `@SignalMethod(persist = true)` are executed without being persisted, reverting to the
         * legacy behavior. Persistence is on by default for opted-in signals.
         */
        DISABLE_SIGNAL_PERSISTENCE("disable_signal_persistence", enabledByDefault = false),

        /**
         * When the engine reschedules a workflow task honouring an active lease (the path a signal
         * takes to wake a workflow), ask the scheduler to also bump the task row's version instead of
         * returning the row untouched (`ScheduleRequest.isBumpVersionWhenHonoringLease`). The lease
         * holder's final versioned `remove` then fails, the row survives, and the task is rescheduled
         * to run right away (or at lease expiry as a fallback). Without this, a signal that lands between the handler
         * persisting WAITING and removing its task is silently lost.
         */
        BUMP_TASK_VERSION_ON_HONORED_LEASE("bump_task_version_on_honored_lease"),

        /**
         * Re-check the workflow status between actions and stop once it is cancelled, instead of
         * only at the next scheduling boundary. Off by default. Also gates compensation on cancel
         * (`@WorkflowMethod(compensateOnCancel)`): if the gate is turned off after a cancel but
         * before the instance reaches its final status, it stays CANCELLED without compensation.
         */
        INFLIGHT_CANCELLATION_CHECKPOINTS("inflight_cancellation_checkpoints", enabledByDefault = false),

        /**
         * Interrupt the thread running a synchronous action when its workflow is cancelled, and stop waiting
         * on the future a non-compensable action returned. That future is not cancelled, so the work behind it
         * and anyone else holding it carry on. A cancel taken in another process reaches the action within
         * about one [SkipperConfig.inflightCancellationPollInterval]. An action that ignores the interrupt
         * still completes. The interrupt can close an NIO channel the action is blocked on, and a library
         * not written for interrupts can put a broken connection back in a pool other workflows share, so
         * check what your actions block on before opting in. Requires [INFLIGHT_CANCELLATION_CHECKPOINTS],
         * which stops actions that start after the cancel.
         */
        INFLIGHT_CANCELLATION_INTERRUPT("inflight_cancellation_interrupt", enabledByDefault = false),

        /**
         * When enabled, [Workflow.version] stops an instance whose stored version is outside
         * `minVersion..maxVersion`. Below the range, the instance fails with a [NonRetryableError] and its
         * compensations run. Above it, the instance is retried every five minutes until newer code resumes
         * it or [SkipperConfig.schedulerTaskMaxRetries] is reached. Off by default. Mismatches are always
         * logged and counted, so check the metric first.
         */
        ENFORCE_VERSION_GATE_RANGE("enforce_version_gate_range", enabledByDefault = false),
    }
}
