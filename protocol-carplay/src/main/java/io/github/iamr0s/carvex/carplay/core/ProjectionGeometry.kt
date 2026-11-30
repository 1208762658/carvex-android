package io.github.iamr0s.carvex.carplay.core
/** No guessed rotation/crop/view-area. Full-display scaling only when aspect ratios match. */
data class ProjectionGeometry(val receiverWidth:Int,val receiverHeight:Int,val width:Int,val height:Int,
    /** 宽高比容差（百分比）。0 = 严格等比（历史行为）。「同步宿主分辨率」用它接受 1720x860 对
     *  1354x666 这类 1~2% 的差异；映射按线性比例走，最大偏差也就是这个百分点量级。 */
    val ratioTolerancePct:Double=0.0) {
    init {
        require(receiverWidth>1&&receiverHeight>1&&width>1&&height>1){"Invalid projection dimensions"}
        val lhs=receiverWidth.toLong()*height
        val rhs=receiverHeight.toLong()*width
        val deltaPct=if(rhs==0L)100.0 else kotlin.math.abs(lhs-rhs).toDouble()*100.0/rhs.toDouble()
        require(lhs==rhs||deltaPct<=ratioTolerancePct){
            "Host ${width}x$height and receiver ${receiverWidth}x$receiverHeight have different aspect ratios; explicit rotation/view-area mapping needed"
        }
    }
    fun map(sample:TouchSample):TouchSample=TouchSample(sample.pressed,
        sample.x.coerceIn(0f,(receiverWidth-1).toFloat())/(receiverWidth-1)*(width-1),
        sample.y.coerceIn(0f,(receiverHeight-1).toFloat())/(receiverHeight-1)*(height-1))
}
