package com.blueocean.ai.agent

import com.blueocean.ai.data.AgentTaskStatus
import com.blueocean.ai.engine.CanvasPayload
import com.blueocean.ai.engine.GeneratedArtifact
import com.blueocean.ai.search.WebPhoto
import com.blueocean.ai.search.WebSource

enum class SwarmWorkerRole(val shortLabel: String, val spokenLabel: String) {
    WEB_RESEARCH("Research", "research"),
    FACT_TIMELINE_EXTRACTOR("Facts", "fact extractor"),
    CANVAS_BUILDER("Canvas", "canvas builder"),
    SYNTHESIS("Synthesis", "synthesis")
}

enum class WorkerExecutionLane {
    IO_PARALLEL,
    LLM_SERIALIZED
}

data class SwarmWorkerSpec(
    val id: String,
    val role: SwarmWorkerRole,
    val title: String,
    val lane: WorkerExecutionLane,
    val queryOrObjective: String
)

data class SwarmWorkerState(
    val id: String,
    val role: SwarmWorkerRole,
    val title: String,
    val status: AgentTaskStatus,
    val progress: Float = 0f,
    val summary: String = "",
    val lane: WorkerExecutionLane = WorkerExecutionLane.IO_PARALLEL
)

data class SwarmExecutionResult(
    val workers: List<SwarmWorkerState>,
    val sources: List<WebSource>,
    val photos: List<WebPhoto>,
    val heroPhoto: WebPhoto?,
    val extractedFactsBlock: String,
    val finalAnswer: String,
    val builderOutput: String = "",
    val artifacts: List<GeneratedArtifact>,
    val canvasPayload: CanvasPayload? = null,
    val searchFailed: Boolean = false,
    val tokensPerSec: Double = 0.0
)

enum class SwarmOrigin { CHAT, VOICE_CALL }
