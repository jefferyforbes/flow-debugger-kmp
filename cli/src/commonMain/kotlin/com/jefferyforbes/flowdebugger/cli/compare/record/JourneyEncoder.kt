package com.jefferyforbes.flowdebugger.cli.compare.record

import com.jefferyforbes.flowdebugger.cli.CliRuntime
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
            filter.append("[$i:v]setpts=PTS-STARTPTS,fps=fps=30:round=near,scale=trunc(iw/2)*2:trunc(ih/2)*2,setsar=1[v$i];")
        }
        filter.append(frames.indices.joinToString("") { "[v$it]" }).append("concat=n=${frames.size}:v=1:a=0[v]")
        args += listOf("-filter_complex", filter.toString(), "-map", "[v]", "-fps_mode", "cfr", "-c:v", "libx264", "-preset", "fast",
            "-crf", "18", "-pix_fmt", "yuv420p", "-r", "30", out)
        check(CliRuntime.runProcess(args) == 0) { "ffmpeg encode failed" }
        val (_, probe) = CliRuntime.captureProcess(listOf(ffprobe, "-v", "error", "-show_entries",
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

        val anchorDim = probeDimensions(ffprobe, videos.first())
        val targetW = anchorDim?.first?.let { (it / 2) * 2 }
        val targetH = anchorDim?.second?.let { (it / 2) * 2 }

        videos.forEachIndexed { i, v ->
            args += listOf("-i", v)
            if (targetW != null && targetH != null) {
                filter.append("[$i:v]setpts=PTS-STARTPTS,fps=fps=30:round=near,scale=$targetW:$targetH:force_original_aspect_ratio=decrease,pad=$targetW:$targetH:(ow-iw)/2:(oh-ih)/2:color=black,setsar=1[v$i];")
            } else {
                filter.append("[$i:v]setpts=PTS-STARTPTS,fps=fps=30:round=near,scale=trunc(iw/2)*2:trunc(ih/2)*2,setsar=1[v$i];")
            }
        }
        filter.append(videos.indices.joinToString("") { "[v$it]" }).append("concat=n=${videos.size}:v=1:a=0[v]")
        args += listOf("-filter_complex", filter.toString(), "-map", "[v]", "-fps_mode", "cfr", "-c:v", "libx264", "-preset", "fast",
            "-crf", "18", "-pix_fmt", "yuv420p", "-r", "30", out)
        check(CliRuntime.runProcess(args) == 0) { "ffmpeg concat failed" }
        val (_, probe) = CliRuntime.captureProcess(listOf(ffprobe, "-v", "error", "-show_entries",
            "format=duration,size:stream=width,height,codec_name,nb_frames,r_frame_rate", "-of", "default=noprint_wrappers=1", out))
        println("Verification for $out:\n$probe")
    }

    private fun probeDimensions(ffprobe: String, video: String): Pair<Int, Int>? {
        val (code, out) = CliRuntime.captureProcess(listOf(
            ffprobe, "-v", "error", "-select_streams", "v:0",
            "-show_entries", "stream=width,height",
            "-of", "csv=s=x:p=0", video
        ))
        if (code != 0 || out.isBlank()) return null
        val parts = out.trim().split("x")
        if (parts.size == 2) {
            val w = parts[0].toIntOrNull()
            val h = parts[1].toIntOrNull()
            if (w != null && h != null && w > 0 && h > 0) return w to h
        }
        return null
    }
}
