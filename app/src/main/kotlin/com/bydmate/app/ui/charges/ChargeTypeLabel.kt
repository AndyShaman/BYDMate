package com.bydmate.app.ui.charges

/**
 * Type badge on a charge row.
 *
 * `type` wins over `gunState`: the session classifier resolves it (gun → observed power →
 * heuristic) and the user can override it in the edit dialog. The list filter and the
 * details/editor headers already follow `type`; the badge used to read `gunState` first,
 * so a manual DC session (created with the draft's gunState=2) showed "AC" while the
 * filter, the details header and the editor all said "DC" (#562).
 *
 * `gunState` stays as the fallback for a session that has no resolved type yet
 * (2 = AC, 3/4 = DC, per ChargingTypeClassifier.fromGunState).
 */
internal fun chargeTypeLabel(type: String?, gunState: Int?): String = when {
    type == "AC" || type == "DC" -> type
    gunState == 2 -> "AC"
    gunState == 3 || gunState == 4 -> "DC"
    !type.isNullOrBlank() -> type
    else -> "—"
}
