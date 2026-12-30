package com.lagradost.cloudstream3.linux

import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * Personalises the discovery pool. The native Rust ranker is deliberately a small,
 * stateless process: Kotlin owns network access and listening data; Rust only ranks
 * metadata already collected by the app. A Kotlin fallback keeps development and
 * non-macOS builds fully functional when the native resource is unavailable.
 */
object MusicRecommendationEngine {
    @Volatile private var cachedNativeExecutable: File? = null

    data class Candidate(
        val item: MusicExtractor.SearchItem,
        val sourceWeight: Int = 50,
    )

    fun rank(
        candidates: List<Candidate>,
        history: List<MusicHistory.Entry>,
        liked: List<MusicExtractor.SearchItem>,
        seed: MusicExtractor.SearchItem?,
        blockedArtists: List<String>,
        limit: Int = 16,
    ): List<MusicExtractor.SearchItem> {
        val unique = candidates
            .filter { it.item.url.isNotBlank() && it.item.title.isNotBlank() }
            .groupBy { it.item.url }
            .map { (_, values) -> values.maxBy { it.sourceWeight } }
        if (unique.isEmpty()) return emptyList()

        val native = runNative(unique, history, liked, seed, blockedArtists, limit)
        val rankedIndices = native?.takeIf { it.isNotEmpty() }
            ?: rankInKotlin(unique, history, liked, seed, blockedArtists, limit)
        return rankedIndices.mapNotNull { unique.getOrNull(it)?.item }
    }

    private fun runNative(
        candidates: List<Candidate>,
        history: List<MusicHistory.Entry>,
        liked: List<MusicExtractor.SearchItem>,
        seed: MusicExtractor.SearchItem?,
        blockedArtists: List<String>,
        limit: Int,
    ): List<Int>? = runCatching {
        val executable = nativeExecutable() ?: return null
        val process = ProcessBuilder(executable.absolutePath).redirectErrorStream(true).start()
        val payload = buildString {
            appendLine("limit\t${limit.coerceIn(1, 80)}")
            seed?.let { appendLine("seed\t${field(it.uploader)}\t${field(it.title)}") }
            history.take(200).forEach {
                appendLine("history\t${field(it.url)}\t${field(it.artist)}\t${it.playCount.coerceAtLeast(1)}\t${it.lastPlayed}")
            }
            liked.forEach { appendLine("liked\t${field(it.uploader)}") }
            blockedArtists.forEach { appendLine("blocked\t${field(it)}") }
            candidates.forEachIndexed { index, candidate ->
                appendLine("candidate\t$index\t${field(candidate.item.uploader)}\t${field(candidate.item.title)}\t${field(candidate.item.url)}\t${candidate.sourceWeight}")
            }
        }
        process.outputStream.bufferedWriter(StandardCharsets.UTF_8).use { it.write(payload) }
        if (!process.waitFor(2, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            return null
        }
        if (process.exitValue() != 0) return null
        val output = process.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText().trim() }
        output.split(',').mapNotNull { it.trim().toIntOrNull() }
            .filter { it in candidates.indices }.distinct()
    }.getOrNull()

    private fun nativeExecutable(): File? {
        cachedNativeExecutable?.takeIf { it.isFile && it.canExecute() }?.let { return it }
        val stream = MusicRecommendationEngine::class.java.getResourceAsStream("/native/roar-music-engine")
            ?: return null
        val directory = File(AppDirs.data, "music-engine")
        if (!directory.exists() && !directory.mkdirs()) {
            stream.close()
            return null
        }
        val executable = File(directory, "roar-music-engine")
        stream.use { input ->
            executable.outputStream().use { output -> input.copyTo(output) }
        }
        executable.setExecutable(true, true)
        return executable.takeIf { it.isFile && it.canExecute() }?.also { cachedNativeExecutable = it }
    }

    private fun field(value: String): String =
        value.replace('\t', ' ').replace('\r', ' ').replace('\n', ' ').trim()

    private fun rankInKotlin(
        candidates: List<Candidate>,
        history: List<MusicHistory.Entry>,
        liked: List<MusicExtractor.SearchItem>,
        seed: MusicExtractor.SearchItem?,
        blockedArtists: List<String>,
        limit: Int,
    ): List<Int> {
        val now = System.currentTimeMillis()
        val plays = history.groupBy { it.artist.normalized() }.mapValues { (_, entries) ->
            entries.sumOf { kotlin.math.sqrt(it.playCount.coerceAtLeast(1).toDouble()) * 5.0 }
        }
        val likedArtists = liked.mapTo(HashSet()) { it.uploader.normalized() }
        val blocked = blockedArtists.mapTo(HashSet()) { it.normalized() }
        val recent = history.associateBy { it.url }
        val seedArtist = seed?.uploader?.normalized().orEmpty()
        val seedWords = seed?.title?.tokens().orEmpty()
        val scored = candidates.mapIndexed { index, candidate ->
            val item = candidate.item
            val artist = item.uploader.normalized()
            val old = recent[item.url]
            val ageDays = old?.let { ((now - it.lastPlayed).coerceAtLeast(0L) / 86_400_000.0) } ?: Double.MAX_VALUE
            val titleWords = item.title.tokens()
            val intersection = titleWords.intersect(seedWords).size.toDouble()
            val union = (titleWords + seedWords).size.toDouble().coerceAtLeast(1.0)
            var score = candidate.sourceWeight * 0.28 + minOf(plays[artist] ?: 0.0, 32.0)
            if (artist.isNotBlank() && artist == seedArtist) score += 24.0
            if (artist in likedArtists) score += 27.0
            score += intersection / union * 18.0
            if (old != null) {
                score -= when {
                    ageDays < 2 -> 65.0
                    ageDays < 7 -> 42.0
                    ageDays < 30 -> 18.0
                    else -> 5.0
                }
                score -= old.playCount.coerceAtMost(10)
            } else score += 5.0
            index to if (artist in blocked) Double.NEGATIVE_INFINITY else score
        }.filter { it.second.isFinite() }.toMutableList()

        val output = mutableListOf<Int>()
        val artistCounts = HashMap<String, Int>()
        while (output.size < limit.coerceIn(1, 80) && scored.isNotEmpty()) {
            val best = scored.indices
                .filter { artistCounts[candidates[scored[it].first].item.uploader.normalized()]?.let { n -> n < 3 } != false }
                .maxByOrNull { position ->
                    val (index, score) = scored[position]
                    score - (artistCounts[candidates[index].item.uploader.normalized()] ?: 0) * 11.0
                } ?: break
            val (index, _) = scored.removeAt(best)
            output += index
            val artist = candidates[index].item.uploader.normalized()
            artistCounts[artist] = (artistCounts[artist] ?: 0) + 1
        }
        return output
    }

    private fun String.normalized() = trim().lowercase()
    private fun String.tokens() = lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length > 1 }.toSet()
}
