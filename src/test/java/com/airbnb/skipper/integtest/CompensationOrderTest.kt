package com.airbnb.skipper.integtest

import com.airbnb.skipper.Actions
import com.airbnb.skipper.Compensate
import com.airbnb.skipper.Execute
import com.airbnb.skipper.FixedRetryStrategy
import com.airbnb.skipper.NonRetryableError
import com.airbnb.skipper.RetryableError
import com.airbnb.skipper.Workflow
import com.airbnb.skipper.WorkflowInstance
import com.airbnb.skipper.WorkflowMethod
import com.airbnb.skipper.testutils.TestRequestContext
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.parallel.Execution
import org.junit.jupiter.api.parallel.ExecutionMode

/**
 * Compensation after a workflow fails (not after a cancel), on a real runtime with the default
 * feature gates: which compensations run, in what order, with what arguments, and how often.
 */
@Execution(ExecutionMode.SAME_THREAD)
@Timeout(value = 2, unit = TimeUnit.MINUTES)
class CompensationOrderTest {
    open class TripWorkflow : Workflow() {
        private val actions = actions(TripActions::class.java)

        @WorkflowMethod
        open fun bookTrip(): String {
            actions.bookFlight("flight 714")
            actions.bookHotel("hotel 22")
            actions.bookCar("car 9")
            return actions.charge("card 4242")
        }

        @WorkflowMethod
        open fun bookFlakyFlightThenCharge(): String {
            actions.bookFlakyFlight("flight 815")
            return actions.charge("card 4242")
        }
    }

    open class TripActions : Actions() {
        @Inject
        private lateinit var journal: Journal

        val retryImmediately = FixedRetryStrategy(Duration.ZERO, 3)

        @Execute
        open fun bookFlight(flight: String): String {
            journal.add("bookFlight")
            return "booked $flight"
        }

        @Compensate(forExecute = "bookFlight")
        open fun cancelFlight(
            flight: String,
            booking: String,
        ) {
            journal.add("cancelFlight($flight, $booking)")
        }

        @Execute
        open fun bookHotel(hotel: String): String {
            journal.add("bookHotel")
            return "booked $hotel"
        }

        @Compensate(forExecute = "bookHotel")
        open fun cancelHotel(
            hotel: String,
            booking: String,
        ) {
            journal.add("cancelHotel($hotel, $booking)")
        }

        @Execute
        open fun bookCar(car: String): String {
            journal.add("bookCar")
            return "booked $car"
        }

        @Compensate(forExecute = "bookCar")
        open fun cancelCar(
            car: String,
            booking: String,
        ) {
            journal.add("cancelCar($car, $booking)")
        }

        /** Always fails. It has a compensation of its own, which must never run. */
        @Execute
        open fun charge(card: String): String {
            journal.add("charge")
            throw NonRetryableError("card declined")
        }

        @Compensate(forExecute = "charge")
        open fun refund(
            card: String,
            receipt: String,
        ) {
            journal.add("refund($card, $receipt)")
        }

        /** Fails its first attempt and succeeds on the retry. */
        @Execute(retryStrategy = "retryImmediately")
        open fun bookFlakyFlight(flight: String): String {
            journal.add("bookFlakyFlight")
            if (journal.count("bookFlakyFlight") == 1) {
                throw RetryableError("booking system timed out")
            }
            return "booked $flight"
        }

        @Compensate(forExecute = "bookFlakyFlight")
        open fun cancelFlakyFlight(
            flight: String,
            booking: String,
        ) {
            journal.add("cancelFlakyFlight($flight, $booking)")
        }
    }

    private val journal = Journal()
    private val handler = RecordingCallbackHandler()
    private lateinit var runtime: EndToEndRuntime
    private lateinit var workflowId: String

    @BeforeEach
    fun setUp() {
        runtime =
            EndToEndRuntime { deps ->
                deps.addBinding(Journal::class.java, journal)
                deps.addBinding(RecordingCallbackHandler::class.java, handler)
            }
        runtime.start()
        workflowId = UUID.randomUUID().toString()
    }

    @AfterEach
    fun tearDown() {
        runtime.stop()
    }

    private fun workflow(): TripWorkflow =
        runtime.workflowFactory
            .builder(TripWorkflow::class.java, workflowId)
            .requestContext(TestRequestContext.getCurrentRequestContext())
            .callbackHandler(RecordingCallbackHandler::class.java)
            .build()

    private fun awaitCompensated() {
        runtime.helper(workflowId).waitForWorkflowToReachStatus(WorkflowInstance.Status.COMPENSATION_COMPLETED)
        runtime.awaitQuiet(workflowId)
    }

    @Test
    fun aFailedWorkflowCompensatesItsCompletedActionsInReverseOrder() {
        val thrown = assertThrows<NonRetryableError> { workflow().bookTrip() }
        assertThat(thrown.message).contains("card declined")
        awaitCompensated()

        // Three actions completed and the fourth failed. The three are undone newest first, each
        // with the input it was called with and the result it returned. The failed one is not undone.
        assertThat(journal.all()).containsExactly(
            "bookFlight",
            "bookHotel",
            "bookCar",
            "charge",
            "cancelCar(car 9, booked car 9)",
            "cancelHotel(hotel 22, booked hotel 22)",
            "cancelFlight(flight 714, booked flight 714)",
        )
        assertThat(runtime.status(workflowId)).isEqualTo(WorkflowInstance.Status.COMPENSATION_COMPLETED)
        assertThat(handler.callbacks()).containsExactly("onNonRetryableError", "onCompensationCompleted")
    }

    @Test
    fun onCompensationCompletedThatThrowsIsRetriedWithoutCompensatingAgain() {
        handler.failNext("onCompensationCompleted")

        assertThrows<NonRetryableError> { workflow().bookTrip() }
        runtime.helper(workflowId).waitForCondition { handler.count("onCompensationCompleted") == 2 }
        awaitCompensated()

        assertThat(handler.callbacks())
            .containsExactly("onNonRetryableError", "onCompensationCompleted", "onCompensationCompleted")
        assertThat(runtime.status(workflowId)).isEqualTo(WorkflowInstance.Status.COMPENSATION_COMPLETED)
        // Each compensation ran once; retrying the notification did not repeat them.
        assertThat(journal.all().filter { it.startsWith("cancel") }).containsExactly(
            "cancelCar(car 9, booked car 9)",
            "cancelHotel(hotel 22, booked hotel 22)",
            "cancelFlight(flight 714, booked flight 714)",
        )
    }

    @Test
    fun anActionThatSucceededOnlyAfterARetryIsCompensatedOnce() {
        assertThrows<NonRetryableError> { workflow().bookFlakyFlightThenCharge() }
        awaitCompensated()

        assertThat(journal.all()).containsExactly(
            "bookFlakyFlight",
            "bookFlakyFlight",
            "charge",
            "cancelFlakyFlight(flight 815, booked flight 815)",
        )
        assertThat(runtime.status(workflowId)).isEqualTo(WorkflowInstance.Status.COMPENSATION_COMPLETED)
        assertThat(handler.count("onCompensationCompleted")).isEqualTo(1)
    }
}
