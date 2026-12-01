package app.revanced.patches.dcinside.layout.dccon

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.patch.classDefByOrNull
import com.android.tools.smali.dexlib2.AccessFlags

internal const val DCCON_PICKER_CLASS = "Lcom/dcinside/app/view/dccon/DcConPickerView;"

// Kotlin data class toString of the DCCon model: "DcConIcon(detailIndex=…, packageIndex=…, title=…, imageUrl=…, …)"
internal object DcconIconToStringFingerprint : Fingerprint(
    name = "toString",
    parameters = listOf(),
    returnType = "Ljava/lang/String;",
    strings = listOf("DcConIcon(detailIndex="),
)

// "DcConPackage(packageIndex=…, title=…, imageUrl=…)"
internal object DcconPackageToStringFingerprint : Fingerprint(
    name = "toString",
    parameters = listOf(),
    returnType = "Ljava/lang/String;",
    strings = listOf("DcConPackage(packageIndex="),
)

// DcconListUtil reads the last selected picker tab from the preferences.
internal object DcconListUtilFingerprint : Fingerprint(
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.STATIC, AccessFlags.FINAL),
    parameters = listOf(),
    strings = listOf("lastSelectedTab"),
)

/**
 * DcconListUtil's handler for the owned DCCon list response (type=list), which files each pack's DCCons in the
 * per-pack cache and returns the packs: static List f(DcconListResponse).
 * The response holds the DCCon lists and the packs as its only two List fields, next to the hasFav flag.
 */
internal object DcconListResponseFingerprint : Fingerprint(
    definingClass = DcconListUtilFingerprint.originalClassDef.type,
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.STATIC, AccessFlags.FINAL),
    parameters = listOf("L"),
    returnType = "Ljava/util/List;",
    custom = { method, _ ->
        classDefByOrNull(method.parameterTypes[0].toString())?.fields?.let { fields ->
            fields.count { it.type == "Ljava/util/List;" } == 2 && fields.any { it.type == "Z" }
        } == true
    },
)

// The app's OkHttp interceptor, which sets per-request headers and timeouts and then proceeds.
internal object ApiInterceptorFingerprint : Fingerprint(
    name = "intercept",
    parameters = listOf("Lokhttp3/Interceptor\$Chain;"),
    returnType = "Lokhttp3/Response;",
    strings = listOf("dcinside.app", "/voice/download"),
)

internal object DcconPickerConstructorFingerprint : Fingerprint(
    definingClass = DCCON_PICKER_CLASS,
    name = "<init>",
    parameters = listOf("Landroid/content/Context;", "Landroid/util/AttributeSet;", "I"),
    returnType = "V",
)

// Loads a tab icon into an ImageView with the app's image loader.
internal object DcconPickerLoadImageFingerprint : Fingerprint(
    definingClass = DCCON_PICKER_CLASS,
    parameters = listOf("Landroid/widget/ImageView;", "Ljava/lang/String;"),
    returnType = "V",
)

// Handles a pick event (dccon, isLongPress) from the picker grid: static void f(DcConPickerView, PickEvent).
internal object DcconPickerSelectFingerprint : Fingerprint(
    definingClass = DCCON_PICKER_CLASS,
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.STATIC, AccessFlags.FINAL),
    parameters = listOf(DCCON_PICKER_CLASS, "L"),
    returnType = "V",
    strings = listOf("dccon_doublecon_enable"),
)
