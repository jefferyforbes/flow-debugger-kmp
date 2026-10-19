package com.jefferyforbes.flowdebugger.cli.compare.record

internal object JourneyEncoder {
    fun encode(frames: List<String>, stepDuration: Double, out: String) {
        val ffmpeg = Proc.resolveBinary("ffmpeg")
        val args = mutableListOf(ffmpeg, "-y")
        val filter = StringBuilder()
        frames.forEachIndexed { i, f ->
            args += listOf("-loop", "1", "-t", stepDuration.toString(), "-i", f)
            filter.append("[$i:v]fps=30,scale=trunc(iw/2)*2:trunc(ih/2)*2[v$i];")
        }
        filter.append(frames.indices.joinToString("") { "[v$it]" }).append("concat=n=${frames.size}:v=1:a=0[v]")
        args += listOf("-filter_complex", filter.toString(), "-map", "[v]", "-c:v", "libx264", "-preset", "fast",
            "-crf", "18", "-pix_fmt", "yuv420p", "-r", "30", out)
        check(Proc.run(args) == 0) { "ffmpeg encode failed" }
        val (_, probe) = Proc.capture(listOf(Proc.resolveBinary("ffprobe"), "-v", "error", "-show_entries",
            "format=duration,size:stream=width,height,codec_name,nb_frames,r_frame_rate", "-of", "default=noprint_wrappers=1", out))
        println("Verification for $out:\n$probe")
    }
}
