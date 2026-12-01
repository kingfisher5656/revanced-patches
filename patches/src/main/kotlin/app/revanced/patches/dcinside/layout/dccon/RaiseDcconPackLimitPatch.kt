package app.revanced.patches.dcinside.layout.dccon

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstruction
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.util.getReference
import app.revanced.patches.dcinside.shared.Constants.COMPATIBILITY_DC_INSIDE
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.StringReference

internal const val DCCON_PACK_LIMIT = 150

private const val MAX_COUNT_KEY = "dccon_config_max_count"

// Reads the RemoteConfig value "dccon_config_max_count", the number of packs the DCCon settings screen lets you tick.
// 5.3.20 has a getter for it; 5.3.30 inlines the read into the check that runs when a pack is ticked.
internal object DcconMaxCountFingerprint : Fingerprint(
    strings = listOf(MAX_COUNT_KEY),
)

@Suppress("unused")
val raiseDcconPackLimitPatch = bytecodePatch(
    name = "Raise DCCon pack limit",
    description = "Lets you turn on up to $DCCON_PACK_LIMIT DCCon packs in 디시콘 설정 instead of 100. " +
        "$DCCON_PACK_LIMIT is the most the server accepts. Select Fix DCCon list loading too, or the picker can't load that many.",
) {
    compatibleWith(COMPATIBILITY_DC_INSIDE)

    execute {
        DcconMaxCountFingerprint.method.apply {
            val keyIndex = instructions.indexOfFirst {
                it.opcode == Opcode.CONST_STRING && it.getReference<StringReference>()?.string == MAX_COUNT_KEY
            }
            // The RemoteConfig read: the first long result after the key is loaded.
            val resultIndex = instructions.withIndex().indexOfFirst { (index, instruction) ->
                index > keyIndex && instruction.opcode == Opcode.MOVE_RESULT_WIDE
            }
            if (keyIndex < 0 || resultIndex < 0) throw PatchException("Could not find the $MAX_COUNT_KEY read")

            val register = (instructions[resultIndex] as OneRegisterInstruction).registerA
            addInstruction(resultIndex + 1, "const-wide/16 v$register, $DCCON_PACK_LIMIT")
        }
    }
}
