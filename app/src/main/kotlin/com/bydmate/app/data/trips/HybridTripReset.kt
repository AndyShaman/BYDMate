package com.bydmate.app.data.trips

import com.bydmate.app.data.local.entity.UsageCheckpointEntity
import com.bydmate.app.data.repository.UsageCutBaseline
import com.bydmate.app.data.repository.UsageDriveCut
import com.bydmate.app.data.repository.checkpointMetrics
import com.bydmate.app.data.usage.UsageMetric
import com.bydmate.app.domain.usage.MetricCoverage
import com.bydmate.app.domain.usage.ReadingProvenance
import org.json.JSONException
import org.json.JSONObject

/** The cumulative baseline must be descended from this specific producer frame. */
internal data class ResetFrame(
    val driveId: String,
    val legId: String,
    val installationId: String,
    val profileId: String?,
    val source: String,
    val startMs: Long,
    val revision: Long,
    val writer: String,
    val baseRevision: Long,
    val baseWriter: String?,
) {
    fun includes(earlier: ResetFrame): Boolean =
        driveId == earlier.driveId && legId == earlier.legId &&
            installationId == earlier.installationId && profileId == earlier.profileId &&
            source == earlier.source && startMs == earlier.startMs &&
            (if (writer == earlier.writer) {
                revision >= earlier.revision && baseRevision == earlier.baseRevision && baseWriter == earlier.baseWriter
            } else {
                baseWriter == earlier.writer && baseRevision >= earlier.revision
            })

    fun json() = JSONObject().put("drive", driveId).put("leg", legId).put("installation", installationId)
        .put("profile", profileId).put("source", source).put("start", startMs)
        .put("revision", revision).put("writer", writer).put("baseRevision", baseRevision).put("baseWriter", baseWriter)

    companion object {
        fun from(cp: UsageCheckpointEntity) = cp.frameWriterId?.let { writer ->
            ResetFrame(cp.driveId, cp.legId, cp.installationId, cp.profileId, cp.recordingSource, cp.startTs,
                cp.frameRevision, writer, cp.frameBaseRevision, cp.frameBaseWriterId)
        }

        fun parse(json: JSONObject) = ResetFrame(json.getString("drive"), json.getString("leg"),
            json.getString("installation"), json.optionalString("profile"), json.getString("source"),
            json.getLong("start"), json.getLong("revision"), json.getString("writer"),
            json.getLong("baseRevision"), json.optionalString("baseWriter")).also {
            require(it.driveId.isNotBlank() && it.legId.isNotBlank() && it.installationId.isNotBlank() &&
                it.writer.isNotBlank() && it.revision > it.baseRevision && it.baseRevision >= 0L &&
                (if (it.baseRevision == 0L) it.baseWriter == null else !it.baseWriter.isNullOrBlank() && it.baseWriter != it.writer))
        }
    }
}

internal data class ResetMetric(val requirement: UsageCutBaseline, val raw: Double?, val subtotal: MetricCoverage?) {
    fun json() = JSONObject().put("requirement", requirement.name).put("raw", raw).also { json ->
        subtotal?.let {
            json.put("amount", it.amount).put("km", it.coveredKm).put("ms", it.coveredMs)
                .put("partial", it.hasUnknown).put("matched", it.distanceMatchedAmount)
                .put("provenance", it.provenance.name)
        }
    }

    companion object {
        fun parse(json: JSONObject) = ResetMetric(UsageCutBaseline.valueOf(json.getString("requirement")),
            json.optionalDouble("raw"), json.optionalDouble("amount")?.let {
                MetricCoverage(it, json.getDouble("km"), json.getLong("ms"), json.getBoolean("partial"),
                    ReadingProvenance.valueOf(json.getString("provenance")), distanceMatchedAmount = json.optionalDouble("matched"))
            })
    }
}

/** Serialized in the same settings write as the five legacy reset fields. */
@ConsistentCopyVisibility
data class HybridTripReset internal constructor(
    val wallMs: Long,
    val monotonicMs: Long,
    val observationRunId: String,
    internal val frame: ResetFrame,
    internal val metrics: Map<UsageMetric, ResetMetric>,
) {
    internal fun encode(): String = JSONObject().put("v", 1).put("wall", wallMs).put("mono", monotonicMs)
        .put("run", observationRunId).put("frame", frame.json())
        .put("metrics", JSONObject().also { json -> metrics.forEach { (metric, baseline) -> json.put(metric.name, baseline.json()) } })
        .toString()

    companion object {
        internal fun fromCut(cut: UsageDriveCut?): HybridTripReset? {
            if (cut == null) return null
            val cp = cut.checkpoint
            val frame = ResetFrame.from(cp) ?: return null
            val point = cut.observation
            val subtotals = checkpointMetrics(cp)
            val raw = mapOf(UsageMetric.DISTANCE to point.odometerKm, UsageMetric.FUEL to point.fuelLitres,
                UsageMetric.ELECTRICITY to point.electricKwh, UsageMetric.ENGINE_DISTANCE to point.engineKm)
            val metrics = UsageMetric.entries.associateWith { metric ->
                val requirement = cut.baselines.getValue(metric)
                ResetMetric(requirement, raw[metric]?.takeIf { it.isFinite() && it >= 0 },
                    subtotals[metric]?.takeIf { requirement != UsageCutBaseline.UNAVAILABLE && it.amountKnown })
            }
            return HybridTripReset(point.wallMs, point.monotonicMs, point.observationRunId, frame, metrics)
        }

        internal fun decode(encoded: String?): HybridTripReset? = parseResetJson(encoded) { json ->
            require(json.getInt("v") == 1)
            val metrics = json.getJSONObject("metrics")
            HybridTripReset(json.getLong("wall"), json.getLong("mono"), json.getString("run"),
                ResetFrame.parse(json.getJSONObject("frame")), UsageMetric.entries.associateWith { ResetMetric.parse(metrics.getJSONObject(it.name)) })
        }
    }
}

internal fun JSONObject.optionalString(name: String): String? = if (isNull(name)) null else getString(name)
private fun JSONObject.optionalDouble(name: String): Double? = if (isNull(name)) null else getDouble(name)
internal fun <T> parseResetJson(encoded: String?, parse: (JSONObject) -> T): T? {
    if (encoded.isNullOrBlank()) return null
    return try {
        parse(JSONObject(encoded))
    } catch (_: JSONException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }
}
