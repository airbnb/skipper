package com.airbnb.skipper.internal.scheduler

import kotlin.random.Random

/**
 * Divides scheduler slots between fair-share queues (see [Task.queue]), so that no queue can take
 * the slots of another however many tasks it has ready.
 *
 * A queue's weight says how large its share is next to the others: a queue of weight 10 gets about
 * ten times the slots of a queue of weight 1 while both have work. Weights only matter between
 * queues that have work at the same moment; a queue with nothing ready takes no share.
 */
internal object FairShare {
    /** The weight of a queue that was given none. */
    const val DEFAULT_WEIGHT = 1

    /**
     * Splits [slots] between [queues], which all have work ready.
     *
     * 1. With at least one slot per queue, the slots are split in proportion to the weights, and a
     *    queue whose part comes to less than one slot gets one all the same. With 10 slots and
     *    weights 10, 1 and 1 the split is 8, 1 and 1. That one slot is what keeps a low-weight queue
     *    moving while a heavy one is flooded.
     * 2. With fewer slots than queues, each slot goes to a different queue, drawn at random with a
     *    chance in proportion to its weight. Every queue has a chance in every split, so over
     *    repeated splits every queue is served.
     *
     * @return the slots of each queue that got any; they add up to [slots].
     */
    fun split(
        slots: Int,
        queues: Collection<String>,
        weightOf: (String) -> Int,
        random: Random,
    ): Map<String, Int> {
        val contenders = queues.distinct()
        if (slots <= 0 || contenders.isEmpty()) {
            return emptyMap()
        }
        val weights = contenders.associateWith { weightOf(it).coerceAtLeast(1).toLong() }
        if (slots < contenders.size) {
            return drawDistinct(slots, weights, random).associateWith { 1 }
        }
        val totalWeight = weights.values.sum()
        // Each queue's exact part is slots * weight / totalWeight. Start from that part rounded down,
        // and from one where it rounds down to nothing.
        val shares = contenders.associateWithTo(LinkedHashMap()) { (slots * weights.getValue(it) / totalWeight).toInt().coerceAtLeast(1) }
        // How far a queue's share is below its exact part, scaled by totalWeight to stay in whole numbers.
        val shortfall = { queue: String -> slots * weights.getValue(queue) - shares.getValue(queue) * totalWeight }
        // Ties are broken at random so that the same queue does not win or lose them every time.
        val tieBreak = contenders.shuffled(random)
        // Rounding down leaves slots over: they go one at a time to the queue furthest below its part.
        while (shares.values.sum() < slots) {
            val queue = tieBreak.maxByOrNull(shortfall)!!
            shares[queue] = shares.getValue(queue) + 1
        }
        // Raising small parts to one can hand out too many: take them back one at a time from the
        // queue furthest above its part, never from a queue that is down to its one slot.
        while (shares.values.sum() > slots) {
            val queue = tieBreak.filter { shares.getValue(it) > 1 }.minByOrNull(shortfall)!!
            shares[queue] = shares.getValue(queue) - 1
        }
        return shares
    }

    /** Draws [count] different queues, each draw with a chance in proportion to the queue's weight. */
    private fun drawDistinct(
        count: Int,
        weights: Map<String, Long>,
        random: Random,
    ): List<String> {
        val remaining = LinkedHashMap(weights)
        val drawn = ArrayList<String>(count)
        repeat(count) {
            var ticket = random.nextLong(remaining.values.sum())
            var winner = remaining.keys.last()
            for ((queue, weight) in remaining) {
                if (ticket < weight) {
                    winner = queue
                    break
                }
                ticket -= weight
            }
            remaining.remove(winner)
            drawn.add(winner)
        }
        return drawn
    }
}
