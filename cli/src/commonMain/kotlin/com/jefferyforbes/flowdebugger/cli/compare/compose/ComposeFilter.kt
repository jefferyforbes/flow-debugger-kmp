package com.jefferyforbes.flowdebugger.cli.compare.compose

/** Builds the filter_complex graph: looped canvas, two scaled phone streams, time-bound overlays. */
object ComposeFilter {
    const val PHONE_W = 506
    const val PHONE_H = 900
    private const val LEFT_X = 50
    private const val RIGHT_X = 596
    private const val PHONE_Y = 152

    fun build(stepCount: Int, stepDuration: Double): String {
        require(stepCount >= 1) { "stepCount must be >= 1 (was $stepCount)" }
        require(stepDuration.isFinite() && stepDuration >= 0.2) {
            "stepDuration must be finite and >= 0.2 (was $stepDuration)"
        }
        val total = stepCount * stepDuration
        require(total.isFinite()) { "total duration must be finite (was $total)" }
        val parts = mutableListOf(
            "[0:v]loop=loop=-1:size=1:start=0,trim=duration=$total,fps=30[bg]",
            "[1:v]scale=$PHONE_W:$PHONE_H,fps=30,trim=duration=$total,setpts=PTS-STARTPTS[vbase]",
            "[2:v]scale=$PHONE_W:$PHONE_H,fps=30,trim=duration=$total,setpts=PTS-STARTPTS[vref]",
            "[bg][vbase]overlay=$LEFT_X:$PHONE_Y[tmp1]",
            "[tmp1][vref]overlay=$RIGHT_X:$PHONE_Y[tmp2]",
        )
        var last = "tmp2"
        for (i in 0 until stepCount) {
            val start = i * stepDuration
            val end = (i + 1) * stepDuration
            val next = if (i < stepCount - 1) "tmp_${i + 3}" else "outv"
            parts += "[$last][${i + 3}:v]overlay=0:0:enable='between(t,$start,$end)'[$next]"
            last = next
        }
        return parts.joinToString(";")
    }
}
