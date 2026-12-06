package net.nhiroki.bluesquarespeedometer

data class ComparisonRangeSummary(val count: Int,val validPairs: Int,val deliveryCount: Int,val deliveryMeanMs: Double?)

/** Prefix aggregates built on the IO executor; range changes require two binary searches. */
class ComparisonRangeIndex(private val pairs: List<PairedSpeed>) {
    private val deliveries=IntArray(pairs.size+1)
    private val valid=IntArray(pairs.size+1)
    private val sums=DoubleArray(pairs.size+1)
    init {
        pairs.forEachIndexed { index,pair ->
            val delay=pair.gps.deliveryNs?.takeIf { it>=0 }
            deliveries[index+1]=deliveries[index]+if(delay!=null) 1 else 0
            valid[index+1]=valid[index]+if(pair.difference!=null) 1 else 0
            sums[index+1]=sums[index]+(delay?.times(1e-6) ?: 0.0)
        }
    }
    private fun boundary(ns: Long,inclusive: Boolean): Int {
        var low=0; var high=pairs.size
        while(low<high) {
            val middle=(low+high)/2
            val t=pairs[middle].gps.receivedNs
            if(t<ns || (inclusive && t==ns)) low=middle+1 else high=middle
        }
        return low
    }
    fun slice(startNs: Long,endNs: Long): List<PairedSpeed> {
        val first=boundary(startNs,false)
        val last=boundary(endNs,true).coerceAtLeast(first)
        return pairs.subList(first,last)
    }
    fun summary(startNs: Long,endNs: Long): ComparisonRangeSummary {
        val first=boundary(startNs,false)
        val last=boundary(endNs,true).coerceAtLeast(first)
        val count=deliveries[last]-deliveries[first]
        return ComparisonRangeSummary(last-first,valid[last]-valid[first],count,
            if(count>0) (sums[last]-sums[first])/count else null)
    }
}
