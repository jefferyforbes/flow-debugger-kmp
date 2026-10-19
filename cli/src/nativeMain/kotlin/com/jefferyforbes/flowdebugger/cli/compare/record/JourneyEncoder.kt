package com.jefferyforbes.flowdebugger.cli.compare.record

import com.jefferyforbes.flowdebugger.cli.compare.evidence.ToolLocator

internal object JourneyEncoder {
    fun encode(frames: List<String>, stepDuration: Double, out: String) {
        if (frames.isEmpty()) {
            println("[-] Warning: No frames to encode for $out")
            return
        }
        val ffmpeg = ToolLocator.ffmpeg() ?: error("ffmpeg not found on PATH or standard directories")
        val ffprobe = ToolLocator.ffprobe() ?: error("ffprobe not found on PATH or standard directories")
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
        val (_, probe) = Proc.capture(listOf(ffprobe, "-v", "error", "-show_entries",
            "format=duration,size:stream=width,height,codec_name,nb_frames,r_frame_rate", "-of", "default=noprint_wrappers=1", out))
        println("Verification for $out:\n$probe")
    }

    fun concatVideos(videos: List<String>, out: String) {
        if (videos.isEmpty()) {
            println("[-] Warning: No videos to concatenate for $out")
            return
        }
        val ffmpeg = ToolLocator.ffmpeg() ?: error("ffmpeg not found on PATH or standard directories")
        val ffprobe = ToolLocator.ffprobe() ?: error("ffprobe not found on PATH or standard directories")
        val args = mutableListOf(ffmpeg, "-y")
        val filter = StringBuilder()
        videos.forEachIndexed { i, v ->
            args += listOf("-i", v)
            filter.append("[$i:v]fps=30,scale=trunc(iw/2)*2:trunc(ih/2)*2,setsar=1[v$i];")
        }
        filter.append(videos.indices.joinToString("") { "[v$it]" }).append("concat=n=${videos.size}:v=1:a=0[v]")
        args += listOf("-filter_complex", filter.toString(), "-map", "[v]", "-c:v", "libx264", "-preset", "fast",
            "-crf", "18", "-pix_fmt", "yuv420p", "-r", "30", out)
        check(Proc.run(args) == 0) { "ffmpeg concat failed" }
        val (_, probe) = Proc.capture(listOf(ffprobe, "-v", "error", "-show_entries",
            "format=duration,size:stream=width,height,codec_name,nb_frames,r_frame_rate", "-of", "default=noprint_wrappers=1", out))
        println("Verification for $out:\n$probe")
    }
}
