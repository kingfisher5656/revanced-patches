package app.revanced.patches.dcinside.layout.dccon

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.bytecodePatch
import app.revanced.patches.dcinside.shared.Constants.COMPATIBILITY_DC_INSIDE

internal const val DCCON_PACK_LIMIT = 150

// RemoteConfig getter for "dccon_config_max_count", the number of packs the DCCon settings screen lets you tick.
internal object DcconMaxCountFingerprint : Fingerprint(
    parameters = listOf(),
    returnType = "J",
    strings = listOf("dccon_config_max_count"),
)

@Suppress("unused")
val raiseDcconPackLimitPatch = bytecodePatch(
    name = "Raise DCCon pack limit",
    description = "Lets you turn on up to $DCCON_PACK_LIMIT DCCon packs in 디시콘 설정 instead of 100. " +
        "$DCCON_PACK_LIMIT is the most the server accepts. Select Fix DCCon list loading too, or the picker can't load that many.",
) {
    compatibleWith(COMPATIBILITY_DC_INSIDE)

    execute {
        DcconMaxCountFingerprint.method.addInstructions(
            0,
            """
                const-wide/16 v0, $DCCON_PACK_LIMIT
                return-wide v0
            """.trimIndent(),
        )
    }
}
